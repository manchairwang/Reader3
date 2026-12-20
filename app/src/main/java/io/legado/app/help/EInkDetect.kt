package io.legado.app.help

import android.os.Build
import java.io.File

object EInkDetect {
    private val keywords = arrayOf(
        "onyx", "boox", "boyue", "likebook", "meebook", "kobo", "remarkable",
        "pocketbook", "supernote", "dasung", "ireader", "hanvon", "yotaphone",
        "eink", "e-ink", "epd"
    )

    private val systemProps = arrayOf(
        "ro.onyx.product", "ro.onyx.model", "ro.onyx.device", "ro.onyx.device_type",
        "ro.build.onyx.version", "ro.product.manufacturer", "ro.product.brand",
        "ro.product.model", "ro.product.device", "ro.product.name",
        "ro.product.system.brand", "ro.product.vendor.brand", "ro.product.odm.brand",
        "ro.boot.hardware"
    )

    private val epdNodes = arrayOf(
        "/sys/class/onyx_epd", "/sys/devices/virtual/onyx_epd",
        "/sys/devices/platform/onyx_epd", "/sys/onyx_epd",
        "/sys/class/eink", "/sys/class/epd"
    )

    fun isEInkDevice(): Boolean {
        val ids = listOf(
            Build.MANUFACTURER, Build.BRAND, Build.MODEL, Build.DEVICE, Build.PRODUCT
        )
        if (ids.any { it.isEInkTag() }) return true
        if (systemProps.any { getSystemProperty(it).isEInkTag() }) return true
        return epdNodes.any { File(it).exists() }
    }

    private fun String?.isEInkTag(): Boolean =
        this != null && keywords.any { contains(it, ignoreCase = true) }

    private fun getSystemProperty(key: String): String? = try {
        Class.forName("android.os.SystemProperties")
            .getMethod("get", String::class.java)
            .invoke(null, key) as? String
    } catch (_: Throwable) {
        null
    }
}
