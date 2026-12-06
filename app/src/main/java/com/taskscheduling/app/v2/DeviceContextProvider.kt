package com.taskscheduling.app.v2

import android.content.Context
import android.os.Build
import com.taskscheduling.app.accessibility.AccessibilityUtils
import com.taskscheduling.app.domain.model.DeviceProfile
import org.json.JSONObject

data class DeviceContextInfo(
    val manufacturer: String,
    val model: String,
    val uiSkin: String,
    val androidVersion: String,
    val apiLevel: Int,
    val screenWidth: Int,
    val screenHeight: Int,
    val density: Float,
    val orientation: String
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("manufacturer", manufacturer)
        put("model", model)
        put("ui_skin", uiSkin)
        put("android_version", androidVersion)
        put("api_level", apiLevel)
        put("screen_width", screenWidth)
        put("screen_height", screenHeight)
        put("density", density.toDouble())
        put("orientation", orientation)
    }
}

/**
 * Collects rich device & UI-skin metadata so the v2 AI server understands
 * manufacturer-specific layouts (OneUI, MIUI/HyperOS, ColorOS, Pixel, etc.).
 */
object DeviceContextProvider {

    fun collect(context: Context): DeviceContextInfo {
        val profile: DeviceProfile = AccessibilityUtils.getDeviceProfile(context)
        return fromProfile(
            profile = profile,
            brand = Build.BRAND ?: "",
            display = Build.DISPLAY ?: "",
            fingerprint = Build.FINGERPRINT ?: ""
        )
    }

    fun fromProfile(
        profile: DeviceProfile,
        brand: String = "",
        display: String = "",
        fingerprint: String = ""
    ): DeviceContextInfo {
        val uiSkin = detectUiSkin(profile.manufacturer, brand, display, fingerprint)
        return DeviceContextInfo(
            manufacturer = profile.manufacturer,
            model = profile.model,
            uiSkin = uiSkin,
            androidVersion = profile.androidVersion,
            apiLevel = profile.apiLevel,
            screenWidth = profile.screenWidth,
            screenHeight = profile.screenHeight,
            density = profile.density,
            orientation = profile.orientation
        )
    }

    fun detectUiSkin(
        manufacturer: String,
        brand: String = "",
        display: String = "",
        fingerprint: String = ""
    ): String {
        val combined = "$manufacturer $brand $display $fingerprint".lowercase()
        return when {
            "samsung" in combined -> "OneUI"
            "hyperos" in combined -> "HyperOS"
            "xiaomi" in combined || "redmi" in combined || "poco" in combined || "miui" in combined -> "MIUI"
            "oneplus" in combined || "oxygen" in combined -> "OxygenOS"
            "oppo" in combined || "realme" in combined || "coloros" in combined -> "ColorOS"
            "vivo" in combined || "iqoo" in combined || "funtouch" in combined -> "FuntouchOS"
            "motorola" in combined || "moto" in combined -> "MyUX"
            "google" in combined || "pixel" in combined -> "Pixel UI"
            else -> "Stock Android"
        }
    }
}
