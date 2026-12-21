package com.rodrig20.isodroid

import android.os.Environment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

internal data class NetbootPreset(val label: String, val url: String)

/**
 * Turns an HTTPS direct link into a bootable disk image that ISOdroid can mount
 * as a regular USB drive.
 *
 * Three kinds of payload are accepted:
 *  - an iPXE script (#!ipxe): the official iPXE EFI loader is downloaded and
 *    packaged with an autoexec.ipxe that chains the original URL;
 *  - an EFI application (MZ header): packaged as EFI/BOOT/BOOTX64.EFI;
 *  - an already bootable disk image (MBR/GPT/ISO): saved unchanged.
 *
 * The generated image is a plain file on shared storage, so the existing
 * mount_item.sh can export it without any extra tooling.
 */
internal object Netboot {
    const val LOADER_URL = "https://boot.ipxe.org/x86_64-efi/ipxe.efi"
    const val MAX_BYTES = 32 * 1024 * 1024

    val PRESETS = listOf(
        NetbootPreset("netboot.xyz menu", "https://boot.netboot.xyz/menu.ipxe"),
        NetbootPreset("Arch Linux netboot", "https://archlinux.org/static/netboot/ipxe-arch.efi"),
        NetbootPreset("iPXE command line", "https://boot.ipxe.org/ipxe.usb"),
        NetbootPreset("netboot.xyz EFI", "https://boot.netboot.xyz/ipxe/netboot.xyz.efi")
    )

    fun validate(url: String): Boolean =
        url.startsWith("https://", ignoreCase = true) &&
            runCatching { URL(url).host.isNotBlank() && URL(url).userInfo == null }.getOrDefault(false)

    suspend fun create(url: String, onProgress: (String) -> Unit): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                require(validate(url)) { tr("Invalid HTTPS link") }
                onProgress(tr("Downloading..."))
                val data = download(url)
                require(data.isNotEmpty()) { tr("Download failed") }

                val dir = File(Environment.getExternalStorageDirectory(), "ISOdroid/Netboot")
                if (!dir.isDirectory && !dir.mkdirs()) error(tr("Not enough free space"))
                val out = File(dir, "${safeName(url)}.img")
                if (out.exists()) error(tr("Image already exists"))

                when {
                    isIpxeScript(data) -> {
                        onProgress(tr("Downloading iPXE loader..."))
                        val loader = download(LOADER_URL)
                        onProgress(tr("Creating bootable image..."))
                        val script = "dhcp && chain $url\n".toByteArray(Charsets.US_ASCII)
                        Fat32ImageWriter.write(loader, script, out)
                    }
                    isEfi(data) -> {
                        onProgress(tr("Creating bootable image..."))
                        Fat32ImageWriter.write(data, null, out)
                    }
                    isBootableDisk(data) -> {
                        onProgress(tr("Creating bootable image..."))
                        out.writeBytes(data)
                    }
                    else -> error(tr("Unsupported boot file"))
                }
                out.absolutePath
            }
        }

    private fun download(urlText: String): ByteArray {
        var url = URL(urlText)
        var redirects = 0
        while (true) {
            val conn = url.openConnection() as HttpURLConnection
            conn.connectTimeout = 15_000
            conn.readTimeout = 15_000
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("User-Agent", "ISOdroid-Netboot/1.0")
            when (val code = conn.responseCode) {
                in 300..399 -> {
                    val location = conn.getHeaderField("Location")
                    conn.disconnect()
                    if (location.isNullOrBlank() || ++redirects > 5) error(tr("Download failed"))
                    url = URL(url, location)
                    if (!url.protocol.equals("https", ignoreCase = true)) error(tr("Only HTTPS direct links are supported"))
                }
                200 -> {
                    if (conn.contentLength > MAX_BYTES) error(tr("Unsupported boot file"))
                    val out = java.io.ByteArrayOutputStream()
                    conn.inputStream.use { input ->
                        val buffer = ByteArray(64 * 1024)
                        var total = 0
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            total += n
                            if (total > MAX_BYTES) error(tr("Unsupported boot file"))
                            out.write(buffer, 0, n)
                        }
                    }
                    conn.disconnect()
                    return out.toByteArray()
                }
                else -> {
                    conn.disconnect()
                    val msg = tr("Download failed")
                    error("$msg (HTTP $code)")
                }
            }
        }
    }

    private fun isIpxeScript(d: ByteArray): Boolean =
        d.size >= 6 && String(d, 0, minOf(16, d.size), Charsets.US_ASCII).startsWith("#!ipxe")

    private fun isEfi(d: ByteArray): Boolean =
        d.size > 64 && d[0] == 'M'.code.toByte() && d[1] == 'Z'.code.toByte()

    private fun isBootableDisk(d: ByteArray): Boolean {
        if (d.size >= 512 && d[510] == 0x55.toByte() && d[511] == 0xAA.toByte()) return true
        if (d.size > 32774 && String(d, 32769, 5, Charsets.US_ASCII) == "CD001") return true
        if (d.size > 520 && String(d, 512, 8, Charsets.US_ASCII) == "EFI PART") return true
        return false
    }

    private fun safeName(urlText: String): String {
        val raw = runCatching { URL(urlText).path.substringAfterLast('/') }.getOrDefault("")
        val base = raw.substringBeforeLast('.', raw)
        val clean = base.replace(Regex("[^A-Za-z0-9_-]"), "_").take(40)
        return clean.ifBlank { "netboot" }
    }
}
