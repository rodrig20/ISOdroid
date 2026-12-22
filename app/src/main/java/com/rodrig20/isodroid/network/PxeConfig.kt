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

        /** Replaced with the menu entry that is highlighted when the menu opens. */
        const val DEFAULT_ITEM_PLACEHOLDER = "__DEFAULT__"

        /** The app fills the menu entries of the files on the phone in here. */
        const val AUTO_FILES_MARKER = "# ISOdroid:auto-files"

        /** The app fills the boot commands of the files on the phone in here. */
        const val AUTO_HANDLERS_MARKER = "# ISOdroid:auto-handlers"

        /** The language of the menu, so the app can show the right one. */
        const val MENU_LANG_EN = "# ISOdroid:menu-lang=en"
        const val MENU_LANG_ZH = "# ISOdroid:menu-lang=zh"

        /**
         * A line of the menu of the older versions. A script that still has
         * it is replaced by the short menu of this version.
         */
        const val OLD_SCRIPT_MARKER = "# ISOdroid: __SERVER__ is replaced with http://<phone-ip>:<http-port>"

        /**
         * Default boot script: the menu of ISOdroid.
         *
         * The phone serves the files over HTTP and TFTP. Every file that is in
         * the "Boot files" list of the app is put into the menu automatically
         * and is booted over HTTP, so the size of the file does not matter.
         *
         * The menu text is plain ASCII on purpose: iPXE draws the text with
         * the font of the BIOS and that font has no Chinese characters.
         * __SERVER__ is replaced with http://<phone-ip>:<http-port> when the
         * PXE service starts, __DEFAULT__ with the entry that is selected by
         * default. The whole thing is editable on the PXE page.
         */
        val DEFAULT_SCRIPT = listOf(
            "#!ipxe",
            "# ISOdroid boot menu.",
            "# The phone serves the files over HTTP and TFTP. Every file of the",
            "# \"Boot files\" list of the app shows up in this menu and is booted",
            "# over HTTP, so a file of any size works.",
            "#",
            "# The text is plain ASCII on purpose: iPXE draws the menu with the",
            "# font of the BIOS, and that font has no Chinese characters.",
            MENU_LANG_EN,
            "isset \${net0/ip} || dhcp || goto failed",
            "set menu-timeout 600000",
            "set base-url __SERVER__",
            "set default-item __DEFAULT__",
            "",
            ":menu",
            "menu ISOdroid Boot Menu",
            AUTO_FILES_MARKER,
            "item --gap -- Tools",
            "item config        Show the network settings",
            "item shell         iPXE shell",
            "item reboot        Reboot the computer",
            "item poweroff      Turn the computer off",
            "item exit          Boot the local disk",
            "choose --timeout \${menu-timeout} --default \${default-item} selected || goto exit",
            "goto \${selected}",
            "",
            ":config",
            "config",
            "goto menu",
            "",
            ":shell",
            "echo Entering the iPXE shell. Type \"exit\" to return to the menu.",
            "shell",
            "goto menu",
            "",
            ":reboot",
            "reboot",
            "",
            ":poweroff",
            "poweroff",
            "",
            ":exit",
            "iseq \${platform} efi && exit ||",
            "sanboot --no-describe --drive 0x80 || goto local_boot_failed",
            "",
            ":local_boot_failed",
            "echo Local boot failed, entering shell...",
            "sleep 3",
            "shell",
            "",
            ":failed",
            "imgfree",
            "echo",
            "echo ##############################################",
            "echo #              BOOT FAILED                   #",
            "echo ##############################################",
            "echo",
            "echo Possible issues:",
            "echo   - The PC did not get an address",
            "echo   - The file is not on the phone",
            "echo   - The image does not fit this boot type",
            "echo",
            "echo Current network status:",
            "echo   IP: \${net0/ip}",
            "echo   Gateway: \${net0/gateway}",
            "echo   Server: \${base-url}",
            "sleep 5",
            "shell",
            "",
            AUTO_HANDLERS_MARKER
        ).joinToString("\n", postfix = "\n")

        /**
         * The same menu in Chinese.
         *
         * iPXE draws the text with the font of the firmware. A BIOS with a
         * Chinese font shows the Chinese menu, an old BIOS without Chinese
         * characters shows boxes. The app lets the user switch back to the
         * English menu at any time.
         */
        val DEFAULT_SCRIPT_ZH = listOf(
            "#!ipxe",
            "# ISOdroid 启动菜单。",
            "# 手机通过 HTTP 和 TFTP 提供文件。App 里“启动文件”列表的每个文件都会",
            "# 自动出现在这个菜单中，并通过 HTTP 引导，文件多大都可以。",
            "#",
            "# 注意：iPXE 用 BIOS/固件自带的点阵字库画字。老 BIOS 没有汉字，菜单里",
            "# 的中文会显示成方块，这时可以在 App 里把菜单语言切回 English。",
            MENU_LANG_ZH,
            "isset \${net0/ip} || dhcp || goto failed",
            "set menu-timeout 600000",
            "set base-url __SERVER__",
            "set default-item __DEFAULT__",
            "",
            ":menu",
            "menu ISOdroid 启动菜单",
            AUTO_FILES_MARKER,
            "item --gap -- 工具",
            "item config        显示网络配置",
            "item shell         iPXE 命令行",
            "item reboot        重启电脑",
            "item poweroff      关机",
            "item exit          从本地硬盘启动",
            "choose --timeout \${menu-timeout} --default \${default-item} selected || goto exit",
            "goto \${selected}",
            "",
            ":config",
            "config",
            "goto menu",
            "",
            ":shell",
            "echo 正在进入 iPXE 命令行，输入 \"exit\" 返回菜单。",
            "shell",
            "goto menu",
            "",
            ":reboot",
            "reboot",
            "",
            ":poweroff",
            "poweroff",
            "",
            ":exit",
            "iseq \${platform} efi && exit ||",
            "sanboot --no-describe --drive 0x80 || goto local_boot_failed",
            "",
            ":local_boot_failed",
            "echo 本地启动失败，进入命令行...",
            "sleep 3",
            "shell",
            "",
            ":failed",
            "imgfree",
            "echo",
            "echo ##############################################",
            "echo #              启动失败                     #",
            "echo ##############################################",
            "echo",
            "echo 可能的原因：",
            "echo   - 电脑没有拿到地址",
            "echo   - 手机上没有这个文件",
            "echo   - 镜像与启动方式不匹配",
            "echo",
            "echo 当前网络状态：",
            "echo   IP: \${net0/ip}",
            "echo   Gateway: \${net0/gateway}",
            "echo   Server: \${base-url}",
            "sleep 5",
            "shell",
            "",
            AUTO_HANDLERS_MARKER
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
