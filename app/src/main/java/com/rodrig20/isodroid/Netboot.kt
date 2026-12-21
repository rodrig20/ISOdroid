package com.rodrig20.isodroid

import android.content.Context
import android.os.Environment
import android.os.StatFs
import com.rodrig20.isodroid.manager.RootManager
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
 * The generated image is a plain file on storage, so the existing
 * mount_item.sh can export it without any extra tooling. It is published to
 * /sdcard/ISOdroid/Netboot as root, with the app's own folder as fallback.
 */
internal object Netboot {
    const val LOADER_URL = "https://boot.ipxe.org/x86_64-efi/ipxe.efi"
    const val MAX_BYTES = 32 * 1024 * 1024

    /** Free space kept in reserve on the target volume, so a nearly full disk fails early. */
    private const val SPACE_MARGIN = 4L * 1024 * 1024

    val PRESETS = listOf(
        NetbootPreset("netboot.xyz menu", "https://boot.netboot.xyz/menu.ipxe"),
        NetbootPreset("Arch Linux netboot", "https://archlinux.org/static/netboot/ipxe-arch.efi"),
        NetbootPreset("iPXE command line", "https://boot.ipxe.org/ipxe.usb"),
        NetbootPreset("netboot.xyz EFI", "https://boot.netboot.xyz/ipxe/netboot.xyz.efi")
    )

    fun validate(url: String): Boolean =
        url.startsWith("https://", ignoreCase = true) &&
            runCatching { URL(url).host.isNotBlank() && URL(url).userInfo == null }.getOrDefault(false)

    suspend fun create(
        context: Context,
        rootManager: RootManager,
        url: String,
        onProgress: (String) -> Unit
    ): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                require(validate(url)) { tr("Invalid HTTPS link") }
                onProgress(tr("Downloading..."))
                val data = download(url)
                require(data.isNotEmpty()) { tr("Download failed") }

                val dir = resolveOutputDir(context)
                val fileName = "${safeName(url)}.img"
                val out = File(dir, fileName)
                // The published copy may still be there from an earlier run.
                if (out.exists() || File(sharedFolder(), fileName).exists()) {
                    error(tr("Image already exists"))
                }

                when {
                    isIpxeScript(data) -> {
                        onProgress(tr("Downloading iPXE loader..."))
                        val loader = download(LOADER_URL)
                        onProgress(tr("Creating bootable image..."))
                        val script = "dhcp && chain $url\n".toByteArray(Charsets.US_ASCII)
                        requireFreeSpace(dir, Fat32ImageWriter.imageSizeFor(loader.size + script.size).toLong())
                        writeImage(out) { Fat32ImageWriter.write(loader, script, it) }
                    }
                    isEfi(data) -> {
                        onProgress(tr("Creating bootable image..."))
                        requireFreeSpace(dir, Fat32ImageWriter.imageSizeFor(data.size, 0).toLong())
                        writeImage(out) { Fat32ImageWriter.write(data, null, it) }
                    }
                    isBootableDisk(data) -> {
                        onProgress(tr("Creating bootable image..."))
                        requireFreeSpace(dir, data.size.toLong())
                        writeImage(out) { it.writeBytes(data) }
                    }
                    else -> error(tr("Unsupported boot file"))
                }
                // Put the image where the user can see it: root can write to
                // shared storage even when scoped storage blocks the app.
                val published = publishToShared(rootManager, out)
                (published ?: out).absolutePath
            }
        }

    /** Folder that holds the netboot images, next to the other disk images. */
    private fun sharedFolder(): File =
        File(Environment.getExternalStorageDirectory(), "ISOdroid/Netboot")

    /**
     * Copies the finished image into the shared folder as root and returns it.
     * Returns null when that did not work out (no root, no space, ...), in
     * which case the app's own copy stays where it is and is used instead.
     */
    private suspend fun publishToShared(rootManager: RootManager, image: File): File? {
        val folder = sharedFolder()
        if (folder.absolutePath == image.parentFile?.absolutePath) return null
        val published = rootManager.publishToSharedFolder(image, folder.absolutePath, image.name)
        return published?.let { File(it) }
    }

    /**
     * Picks the first directory that can really be written to.
     *
     * /sdcard/ISOdroid is preferred so the images stay easy to find, but
     * Android 11+ (scoped storage) blocks apps without "All files access"
     * from creating folders in the root of shared storage: mkdirs() fails
     * with EACCES even when the volume is wide empty. The app-specific
     * directories are always writable, so they are used as a fallback
     * instead of reporting a bogus "not enough free space".
     */
    private fun resolveOutputDir(context: Context): File {
        val candidates = listOfNotNull(
            Environment.getExternalStorageDirectory()?.let { File(it, "ISOdroid/Netboot") },
            context.getExternalFilesDir(null)?.let { File(it, "Netboot") },
            File(context.filesDir, "netboot")
        )
        for (candidate in candidates) {
            val dir = try {
                if (candidate.isDirectory || candidate.mkdirs()) candidate else null
            } catch (_: SecurityException) {
                null
            }
            if (dir != null && isWritable(dir)) return dir
        }
        error(tr("No writable storage location"))
    }

    /**
     * Probes the directory with a real write: canWrite() reports true for
     * folders the app cannot actually create files in.
     */
    private fun isWritable(dir: File): Boolean = try {
        val probe = File(dir, ".isodroid-write-test")
        probe.delete()
        val created = probe.createNewFile()
        probe.delete()
        created
    } catch (_: Exception) {
        false
    }

    /** Fails early, and honestly, when the target volume cannot hold the image. */
    private fun requireFreeSpace(dir: File, neededBytes: Long) {
        val available = try {
            StatFs(dir.absolutePath).availableBytes
        } catch (_: Exception) {
            Long.MAX_VALUE
        }
        if (available < neededBytes + SPACE_MARGIN) error(tr("Not enough free space"))
    }

    /** Writes through a temp file, so a failed run never leaves a half image behind. */
    private fun writeImage(target: File, writer: (File) -> Unit) {
        val tmp = File(target.parentFile, "${target.name}.part")
        try {
            tmp.delete()
            writer(tmp)
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
            }
        } finally {
            tmp.delete()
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
