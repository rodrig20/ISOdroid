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

        /** Replaced with http://&lt;phone-ip&gt;:&lt;http-port&gt; when the server starts. */
        const val SERVER_PLACEHOLDER = "__SERVER__"

        /**
         * Full iPXE menu shipped as the default boot script. __SERVER__ points
         * at the phone's own HTTP server, so every entry that reads a file from
         * ${base-url} works with a file imported in the "Boot files" section.
         * The labels below are templates: they stay useful out of the box and
         * can be edited freely in the PXE page.
         */
        val DEFAULT_SCRIPT = listOf(
            "#!ipxe",
            "# =====================================================================",
            "# ISOdroid network boot menu",
            "# __SERVER__ is replaced with http://<phone-ip>:<http-port> at",
            "# startup, so \${base-url} always points at this phone.",
            "# Files referenced with \${base-url}/xxx must be added in the",
            "# \"Boot files\" list on the PXE page (they are served by both TFTP",
            "# and HTTP). Edit anything here, save, then restart PXE.",
            "# =====================================================================",
            "",
            "set base-url __SERVER__",
            "set menu-timeout 30000",
            "set menu-default netboot",
            "set arch \${buildarch}",
            "",
            "# An address is needed for the HTTP fetches below. In ProxyDHCP mode",
            "# the router already handed one out, in Full DHCP mode we did.",
            "isset \${net0/ip} || dhcp || goto failed",
            "",
            ":main",
            "menu ISOdroid PXE  [ \${net0/ip} | \${arch} | \${base-url} ]",
            "item --gap --  ---------- Online (phone needs internet) ----------",
            "item netboot         netboot.xyz online menu (recommended)",
            "item netboot-efi     netboot.xyz (EFI entry)",
            "item --gap --  ---------- Files on the phone ----------",
            "item custom          Run custom.ipxe (your own script)",
            "item images          Boot an image from the phone (images.ipxe)",
            "item wimboot         wimboot + WinPE components",
            "item memdisk         memdisk + ISO/IMG image",
            "item --gap --  ---------- Maintenance tools ----------",
            "item memtest         Memtest86+ memory test",
            "item hdt             HDT hardware detection",
            "item --gap --  ---------- Local disk and debug ----------",
            "item disk0           Exit and boot from local disk",
            "item shell           iPXE shell",
            "item config          Show network config (config)",
            "item reboot          Reboot",
            "item poweroff        Power off",
            "choose --timeout \${menu-timeout} --default \${menu-default} target || goto failed",
            "goto \${target}",
            "",
            "# -------------------------------------------------------------------",
            "# Online menus. Everything after the first line only runs if the",
            "# phone has internet access; the PC itself does not need a router.",
            "# -------------------------------------------------------------------",
            ":netboot",
            "echo Loading netboot.xyz ...",
            "chain https://boot.netboot.xyz/menu.ipxe || goto failed",
            "",
            ":netboot-efi",
            "chain https://boot.netboot.xyz/ipxe/netboot.xyz.efi || goto failed",
            "",
            "# -------------------------------------------------------------------",
            "# Files on the phone. Import them in \"Boot files\" on the PXE page.",
            "# -------------------------------------------------------------------",
            ":custom",
            "echo Running \${base-url}/custom.ipxe ...",
            "chain \${base-url}/custom.ipxe || goto failed",
            "",
            ":images",
            "chain \${base-url}/images.ipxe || goto failed",
            "",
            ":wimboot",
            "# Needs wimboot, bootmgr.exe (or bootmgfw.efi), BCD, boot.sdi,",
            "# boot.wim imported as boot files. Rename the files to match.",
            "kernel \${base-url}/wimboot || goto failed",
            "initrd \${base-url}/bootmgr.exe  bootmgr.exe || goto failed",
            "initrd \${base-url}/BCD          BCD || goto failed",
            "initrd \${base-url}/boot.sdi     boot.sdi || goto failed",
            "initrd \${base-url}/boot.wim     boot.wim || goto failed",
            "boot || goto failed",
            "",
            ":memdisk",
            "# Needs memdisk and an ISO/IMG imported as boot files.",
            "# Change memdisk.iso to the name of the imported image.",
            "kernel \${base-url}/memdisk iso raw || goto failed",
            "initrd \${base-url}/memdisk.iso || goto failed",
            "boot || goto failed",
            "",
            ":memtest",
            "chain \${base-url}/memtest.efi || kernel \${base-url}/memtest86+ || goto failed",
            "boot || goto failed",
            "",
            ":hdt",
            "chain \${base-url}/hdt.c32 || chain \${base-url}/hdt.efi || goto failed",
            "",
            "# -------------------------------------------------------------------",
            "# Local disk and diagnostics",
            "# -------------------------------------------------------------------",
            ":disk0",
            "echo Returning to firmware / booting local disk ...",
            "exit || sanboot --no-describe --drive 0x80 || goto failed",
            "",
            ":shell",
            "echo Type 'exit' to come back to the menu.",
            "shell || goto main",
            "goto main",
            "",
            ":config",
            "config",
            "goto main",
            "",
            ":reboot",
            "reboot",
            "",
            ":poweroff",
            "poweroff",
            "",
            ":failed",
            "echo",
            "echo Boot failed: \${target}",
            "echo Server: \${base-url}   Client: \${net0/ip}   Arch: \${arch}",
            "echo Check the boot file name, the log on the PXE page, and that",
            "echo the phone and the PC are on the same network.",
            "prompt --timeout 15000 Press any key to return to the menu",
            "goto main"
        ).joinToString("\n", postfix = "\n")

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
