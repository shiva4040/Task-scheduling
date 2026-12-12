package com.taskscheduling.app.v2

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/**
 * Automatically discovers the Task Scheduling v2 Laptop Server on the local Wi-Fi/LAN
 * using UDP broadcast on port 8001 — no manual IP or pairing token entry required.
 */
object V2ServerDiscovery {

    const val DISCOVERY_PORT = 8001
    const val DISCOVERY_MAGIC = "TASK_SCHEDULING_V2_DISCOVER"

    data class DiscoveredServer(
        val url: String,
        val token: String = "",
        val modelMode: String = ""
    )

    fun computeFingerprint(token: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(12)
    }

    suspend fun discoverServer(
        timeoutMs: Int = 2200,
        broadcastHost: String = "255.255.255.255",
        discoveryPort: Int = DISCOVERY_PORT
    ): Result<DiscoveredServer> = withContext(Dispatchers.IO) {
        runCatching {
            val udpHit = runCatching {
                DatagramSocket().use { socket ->
                    socket.broadcast = true
                    socket.soTimeout = timeoutMs

                    val requestBytes = DISCOVERY_MAGIC.toByteArray(Charsets.UTF_8)
                    val targets = linkedSetOf<InetAddress>()
                    runCatching { targets.add(InetAddress.getByName(broadcastHost)) }
                    runCatching {
                        val ifaces = NetworkInterface.getNetworkInterfaces()
                        while (ifaces.hasMoreElements()) {
                            val iface = ifaces.nextElement()
                            if (!iface.isUp || iface.isLoopback) continue
                            for (ifaceAddr in iface.interfaceAddresses) {
                                val bcast = ifaceAddr.broadcast ?: continue
                                if (bcast is Inet4Address) {
                                    targets.add(bcast)
                                }
                            }
                        }
                    }
                    for (targetAddr in targets) {
                        runCatching {
                            val outPacket = DatagramPacket(requestBytes, requestBytes.size, targetAddr, discoveryPort)
                            socket.send(outPacket)
                        }
                    }

                    val buf = ByteArray(1024)
                    val inPacket = DatagramPacket(buf, buf.size)
                    socket.receive(inPacket)

                    val payload = String(inPacket.data, 0, inPacket.length, Charsets.UTF_8)
                    val json = JSONObject(payload)
                    if (json.optString("service") != "task_scheduling_v2") {
                        error("Unexpected discovery response")
                    }
                    val port = json.optInt("port", 8000)
                    val hostIp = inPacket.address.hostAddress ?: error("Missing server IP")
                    val token = json.optString("token", "")
                    val mode = json.optString("model_mode", "")
                    DiscoveredServer(url = "http://$hostIp:$port", token = token, modelMode = mode)
                }
            }.getOrNull()

            if (udpHit != null) return@runCatching udpHit

            // Fallback 1: fast parallel TCP :8000/health scan on local Wi-Fi/Hotspot /24 subnet
            // (works even when Windows Firewall blocks UDP 8001 broadcasts)
            val subnetHit = scanLocalSubnetForServer()
            if (subnetHit != null) return@runCatching subnetHit

            // Fallback 2: check local ADB reverse tunnel (127.0.0.1:8000) if active
            val localOk = runCatching {
                val conn = (URL("http://127.0.0.1:8000/health").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 900
                    readTimeout = 900
                }
                val code = conn.responseCode
                conn.disconnect()
                code in 200..299
            }.getOrDefault(false)

            if (localOk) {
                return@runCatching DiscoveredServer(url = "http://127.0.0.1:8000")
            }

            error("No server found on local Wi-Fi/Hotspot")
        }
    }

    private fun scanLocalSubnetForServer(port: Int = 8000): DiscoveredServer? {
        val prefixes = linkedSetOf<String>()
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        val parts = ip.split(".")
                        if (parts.size == 4) {
                            prefixes.add("${parts[0]}.${parts[1]}.${parts[2]}")
                        }
                    }
                }
            }
        }
        if (prefixes.isEmpty()) return null

        val found = AtomicReference<DiscoveredServer?>(null)
        val priorityUrls = linkedSetOf<String>()
        for (prefix in prefixes) {
            priorityUrls.add("http://$prefix.1:$port")
        }
        priorityUrls.add("http://192.168.137.1:$port") // Windows Mobile Hotspot default
        priorityUrls.add("http://192.168.43.1:$port")  // Android Hotspot default

        val probeUrl: (String, Int, Int) -> DiscoveredServer? = { url, connMs, readMs ->
            runCatching {
                val conn = (URL("$url/health").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = connMs
                    readTimeout = readMs
                }
                try {
                    if (conn.responseCode in 200..299) {
                        val body = conn.inputStream.bufferedReader().use { it.readText() }
                        val json = JSONObject(body)
                        if (json.optString("status") == "ok") {
                            DiscoveredServer(url = url, modelMode = json.optString("model_mode", ""))
                        } else null
                    } else null
                } finally {
                    conn.disconnect()
                }
            }.getOrNull()
        }

        val pool = Executors.newFixedThreadPool(32)
        try {
            val priorityFutures = priorityUrls.map { url ->
                pool.submit {
                    if (found.get() != null) return@submit
                    val hit = probeUrl(url, 300, 350)
                    if (hit != null) found.compareAndSet(null, hit)
                }
            }
            for (f in priorityFutures) {
                if (found.get() != null) return found.get()
                runCatching { f.get() }
            }
            if (found.get() != null) return found.get()

            val futures = prefixes.flatMap { prefix ->
                (2..254).map { host ->
                    pool.submit {
                        if (found.get() != null) return@submit
                        val hit = probeUrl("http://$prefix.$host:$port", 220, 250)
                        if (hit != null) found.compareAndSet(null, hit)
                    }
                }
            }
            for (f in futures) {
                if (found.get() != null) break
                runCatching { f.get() }
            }
        } finally {
            pool.shutdownNow()
        }
        return found.get()
    }

    suspend fun discoverServerUrl(
        expectedToken: String = "",
        timeoutMs: Int = 2500,
        broadcastHost: String = "255.255.255.255",
        discoveryPort: Int = DISCOVERY_PORT
    ): Result<String> {
        return discoverServer(timeoutMs, broadcastHost, discoveryPort).map { it.url }
    }
}
