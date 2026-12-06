package com.taskscheduling.app.v2

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.security.MessageDigest

/**
 * Automatically discovers the Task Scheduling v2 Laptop Server on the local Wi-Fi/LAN
 * using UDP broadcast on port 8001 — no manual IP entry required.
 *
 * When [expectedToken] is provided, verifies that the responding server's `server_id`
 * matches SHA-256(expectedToken).take(12) so only the user's own laptop server is accepted.
 */
object V2ServerDiscovery {

    const val DISCOVERY_PORT = 8001
    const val DISCOVERY_MAGIC = "TASK_SCHEDULING_V2_DISCOVER"

    fun computeFingerprint(token: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(12)
    }

    suspend fun discoverServerUrl(
        expectedToken: String = "",
        timeoutMs: Int = 2500,
        broadcastHost: String = "255.255.255.255",
        discoveryPort: Int = DISCOVERY_PORT
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val expectedFingerprint = expectedToken.trim().takeIf { it.isNotEmpty() }?.let(::computeFingerprint)
            DatagramSocket().use { socket ->
                socket.broadcast = true
                socket.soTimeout = timeoutMs

                val requestBytes = DISCOVERY_MAGIC.toByteArray(Charsets.UTF_8)
                val targetAddr = InetAddress.getByName(broadcastHost)
                val outPacket = DatagramPacket(requestBytes, requestBytes.size, targetAddr, discoveryPort)
                socket.send(outPacket)

                val buf = ByteArray(1024)
                val inPacket = DatagramPacket(buf, buf.size)
                socket.receive(inPacket)

                val payload = String(inPacket.data, 0, inPacket.length, Charsets.UTF_8)
                val json = JSONObject(payload)
                if (json.optString("service") != "task_scheduling_v2") {
                    error("Unexpected discovery response")
                }
                if (expectedFingerprint != null) {
                    val actualId = json.optString("server_id", "")
                    if (actualId != expectedFingerprint) {
                        error("Server fingerprint mismatch — rejected untrusted server")
                    }
                }
                val port = json.optInt("port", 8000)
                val hostIp = inPacket.address.hostAddress ?: error("Missing server IP")
                "http://$hostIp:$port"
            }
        }
    }
}
