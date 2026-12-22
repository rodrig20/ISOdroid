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

        /** The app fills the menu entries of the files on the phone in here. */
        const val AUTO_FILES_MARKER = "# ISOdroid:auto-files"

        /** The app fills the boot commands of the files on the phone in here. */
        const val AUTO_HANDLERS_MARKER = "# ISOdroid:auto-handlers"

        /**
         * Default boot script: the full embedded menu from NetBoot
         * (sky22333/netboot-android, app/src/main/assets/pxe/autoexec.ipxe)
         * plus ISOdroid's phone-hosted entries. __SERVER__ is replaced with
         * http://&lt;phone-ip&gt;:&lt;http-port&gt; when the PXE service starts, so every
         * ${base-url}/xxx entry works with a file imported in "Boot files".
         * The whole thing is editable on the PXE page.
         */
        val DEFAULT_SCRIPT = listOf(
            "#!ipxe",
            "",
            "isset \${net0/ip} || dhcp || goto failed",
            "set menu-timeout 600000",
            "# ISOdroid: __SERVER__ is replaced with http://<phone-ip>:<http-port>",
            "# when the PXE service starts. Every \${base-url}/xxx file below can be",
            "# imported in the \"Boot files\" list on the PXE page.",
            "set base-url __SERVER__",
            "# Official iPXE BIOS builds do not include HTTPS.",
            "set mirror-protocol https",
            "iseq \${platform} pcbios && set mirror-protocol http ||",
            "set public-mirror \${mirror-protocol}://mirrors.nju.edu.cn",
            "",
            "set debian-mirror-host mirrors.nju.edu.cn",
            "set debian-mirror-dir /debian",
            "set debian-security-path /debian-security",
            "set debian-release trixie",
            "",
            "cpuid --ext 29 && set debian_arch amd64 || set debian_arch arm64",
            "iseq \${debian_arch} amd64 && set alpine_arch x86_64 || set alpine_arch aarch64",
            "",
            ":main_menu",
            "menu Embedded iPXE Boot Menu - Arch:\${debian_arch} Mode:\${platform}",
            "item --gap -- OS Installation",
            "item public_debian Debian 13 (Trixie) Stable Install",
            "item public_alpine Alpine Linux v3.23 Standard Install (LTS)",
            "item public_alpine_virt Alpine Linux v3.23 VPS Install (Low RAM)",
            "item public_netbootxyz netboot.xyz Multi-distro Boot Menu",
            "item --gap -- Tools",
            "item --gap -- Files on the phone",
            "# ISOdroid:auto-files",
            "item custom          Run custom.ipxe (your own script)",
            "item images          Boot an image (images.ipxe)",
            "item wimboot         wimboot + WinPE components",
            "item memdisk         memdisk + ISO/IMG image",
            "item memtest         Memtest86+ memory test",
            "item hdt             HDT hardware detection",
            "item config          Show network config (config)",
            "item reboot          Reboot",
            "item poweroff        Power off",
            "item show_info Show Boot Information",
            "item shell iPXE Shell",
            "item exit Exit and Boot Local Disk",
            "choose --timeout \${menu-timeout} --default public_debian selected || goto exit",
            "goto \${selected}",
            "",
            ":public_debian",
            "echo Starting Debian 13 installer...",
            "echo arch=\${debian_arch} mode=\${platform}",
            "imgfree",
            "",
            "set debian-base \${public-mirror}/debian/dists/\${debian-release}/main/installer-\${debian_arch}/current/images/netboot/debian-installer/\${debian_arch}",
            "",
            "kernel \${debian-base}/linux \\",
            "    initrd=initrd.gz \\",
            "    ip=dhcp \\",
            "    auto=true \\",
            "    priority=critical \\",
            "    mirror/country=manual \\",
            "    mirror/http/hostname=\${debian-mirror-host} \\",
            "    mirror/http/directory=\${debian-mirror-dir} \\",
            "    apt-setup/services-select=security \\",
            "    apt-setup/security_host=\${debian-mirror-host} \\",
            "    apt-setup/security_path=\${debian-security-path} \\",
            "    locale=zh_CN.UTF-8 \\",
            "    keymap=us \\",
            "    time/zone=Asia/Shanghai \\",
            "    hostname=debian \\",
            "    passwd/root-login=true \\",
            "    passwd/make-user=false \\",
            "    partman-auto/method=regular \\",
            "    partman-auto/choose_recipe=atomic \\",
            "    partman-partitioning/confirm_write_new_label=true \\",
            "    partman/choose_partition=finish \\",
            "    partman/confirm=true \\",
            "    partman/confirm_nooverwrite=true \\",
            "    grub-installer/bootdev=default \\",
            "    pkgsel/run_tasksel=false \\",
            "    pkgsel/include=openssh-server,curl,wget,sudo \\",
            "    pkgsel/upgrade=none \\",
            "    openssh-server:openssh-server/permit-root-login=false \\",
            "    openssh-server:openssh-server/password-authentication=true \\",
            "    finish-install/reboot_in_progress=note",
            "",
            "initrd \${debian-base}/initrd.gz",
            "boot || goto failed",
            "",
            ":public_alpine",
            "echo Starting Alpine Linux standard installer (LTS)...",
            "echo arch=\${alpine_arch} mode=\${platform}",
            "imgfree",
            "set alpine-base \${public-mirror}/alpine/v3.23/releases/\${alpine_arch}/netboot",
            "kernel \${alpine-base}/vmlinuz-lts initrd=initramfs-lts ip=dhcp alpine_repo=\${public-mirror}/alpine/v3.23/main modloop=\${alpine-base}/modloop-lts",
            "initrd \${alpine-base}/initramfs-lts",
            "boot || goto failed",
            "",
            ":public_alpine_virt",
            "echo Starting Alpine Linux VPS installer (Low RAM)...",
            "echo arch=\${alpine_arch} mode=\${platform}",
            "imgfree",
            "set alpine-base \${public-mirror}/alpine/v3.23/releases/\${alpine_arch}/netboot",
            "kernel \${alpine-base}/vmlinuz-virt initrd=initramfs-virt ip=dhcp alpine_repo=\${public-mirror}/alpine/v3.23/main modloop=\${alpine-base}/modloop-virt",
            "initrd \${alpine-base}/initramfs-virt",
            "boot || goto failed",
            "",
            ":public_netbootxyz",
            "chain --autofree \${mirror-protocol}://boot.netboot.xyz || goto failed",
            "goto main_menu",
            "",
            ":show_info",
            "echo",
            "echo Embedded iPXE boot information",
            "echo debian_arch: \${debian_arch}",
            "echo alpine_arch: \${alpine_arch}",
            "echo platform: \${platform}",
            "echo mac: \${net0/mac}",
            "echo ip: \${net0/ip}",
            "echo next-server: \${next-server}",
            "echo proxydhcp next-server: \${proxydhcp/next-server}",
            "echo filename: \${filename}",
            "echo proxydhcp filename: \${proxydhcp/filename}",
            "echo mirror: \${public-mirror}",
            "echo release: \${debian-release}",
            "sleep 8",
            "goto main_menu",
            "",
            ":shell",
            "echo Entering iPXE shell. Type \"exit\" to return to the menu.",
            "shell",
            "goto main_menu",
            "",
            "",
            "# -------------------------------------------------------------------",
            "# ISOdroid: files served by the phone over HTTP and TFTP.",
            "# Import them in \"Boot files\" on the PXE page before using these entries.",
            "# -------------------------------------------------------------------",
            "# ISOdroid:auto-handlers",
            ":custom",
            "chain \${base-url}/custom.ipxe || goto failed",
            "",
            ":images",
            "chain \${base-url}/images.ipxe || goto failed",
            "",
            ":wimboot",
            "# Needs wimboot, bootmgr.exe (or bootmgfw.efi), BCD, boot.sdi, boot.wim.",
            "kernel \${base-url}/wimboot || goto failed",
            "initrd \${base-url}/bootmgr.exe bootmgr.exe || goto failed",
            "initrd \${base-url}/BCD BCD || goto failed",
            "initrd \${base-url}/boot.sdi boot.sdi || goto failed",
            "initrd \${base-url}/boot.wim boot.wim || goto failed",
            "boot || goto failed",
            "",
            ":memdisk",
            "# Needs memdisk and an ISO/IMG; rename memdisk.iso to your file.",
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
            ":config",
            "config",
            "goto main_menu",
            "",
            ":reboot",
            "reboot",
            "",
            ":poweroff",
            "poweroff",
            "",
            ":failed",
            "imgfree",
            "echo",
            "echo ##############################################",
            "echo #              BOOT FAILED                   #",
            "echo ##############################################",
            "echo",
            "echo Possible issues:",
            "echo   - Network connectivity",
            "echo   - File not found on mirror",
            "echo   - Unsupported architecture",
            "echo   - Incorrect boot parameters",
            "echo",
            "echo Current network status:",
            "echo   IP: \${net0/ip}",
            "echo   Gateway: \${net0/gateway}",
            "echo   Mirror: \${public-mirror}",
            "echo   Arch: \${debian_arch}",
            "sleep 5",
            "shell",
            "",
            ":exit",
            "iseq \${platform} efi && exit ||",
            "sanboot --no-describe --drive 0x80 || goto local_boot_failed",
            "",
            ":local_boot_failed",
            "echo Local boot failed, entering shell...",
            "sleep 3",
            "shell"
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
