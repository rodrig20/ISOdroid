package com.rodrig20.isodroid.network

import android.content.Context
import java.io.File
import java.util.Properties

/** User-editable PXE server settings, persisted in the app's private storage. */
data class PxeConfig(
    val iface: String = "",
    val mode: String = MODE_PROXY,
    val httpPort: Int = 8080,
    val bootFile: String = "",
    val script: String = DEFAULT_SCRIPT,
    val imagePath: String = "",
    val imageName: String = ""
) {
    companion object {
        const val MODE_PROXY = "proxy"
        const val MODE_FULL = "full"
        val DEFAULT_SCRIPT = "#!ipxe\n" +
                "isset \${net0/ip} || dhcp || goto failed\n" +
                "set menu-timeout 600000\n" +
                "chain https://boot.netboot.xyz/menu.ipxe\n"

        private fun file(context: Context) = File(context.filesDir, "pxe.properties")

        fun load(context: Context): PxeConfig = try {
            val p = Properties()
            file(context).inputStream().use { p.load(it) }
            PxeConfig(
                iface = p.getProperty("iface", ""),
                mode = p.getProperty("mode", MODE_PROXY),
                httpPort = p.getProperty("httpPort", "8080").toIntOrNull() ?: 8080,
                bootFile = p.getProperty("bootFile", ""),
                script = p.getProperty("script", DEFAULT_SCRIPT),
                imagePath = p.getProperty("imagePath", ""),
                imageName = p.getProperty("imageName", "")
            )
        } catch (e: Exception) {
            PxeConfig()
        }

        fun save(context: Context, cfg: PxeConfig) {
            val p = Properties()
            p.setProperty("iface", cfg.iface)
            p.setProperty("mode", cfg.mode)
            p.setProperty("httpPort", cfg.httpPort.toString())
            p.setProperty("bootFile", cfg.bootFile)
            p.setProperty("script", cfg.script)
            p.setProperty("imagePath", cfg.imagePath)
            p.setProperty("imageName", cfg.imageName)
            file(context).outputStream().use { p.store(it, "ISOdroid PXE") }
        }
    }
}
