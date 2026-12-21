package com.rodrig20.isodroid.network

import android.content.Context
import com.rodrig20.isodroid.manager.RootManager
import com.rodrig20.isodroid.util.IsoLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URL

/** Escape a value so it stays one literal shell argument. */
private fun shellQuote(value: String): String =
    "'" + value.replace("'", "'\"'\"'") + "'"

/**
 * Runs the netboot server as root.
 *
 * The phone answers the PXE DHCP requests of the other computers in proxy
 * mode: the router keeps handing out the addresses, the phone only adds the
 * boot file options and points them at its own TFTP server. The iPXE loader is
 * fetched once and then served over TFTP, the boot script and the chosen
 * image over HTTP - so a computer on the same network boots the image the
 * phone hands out.
 */
class PxeServer(context: Context, private val rootManager: RootManager) {
    private val appContext = context.applicationContext

    /** One image the server can hand out. */
    data class Entry(val name: String, val path: String)

    /** The Wi-Fi address the server advertises. */
    data class Wifi(val iface: String, val ip: String, val mac: String)

    companion object {
        /** iPXE loader per client architecture, fetched on demand. */
        private val LOADERS = mapOf(
            "ipxe-x86_64.efi" to "https://boot.ipxe.org/x86_64-efi/ipxe.efi",
            "ipxe-arm64.efi" to "https://boot.ipxe.org/arm64-efi/ipxe.efi",
            "undionly.kpxe" to "https://boot.ipxe.org/undionly.kpxe"
        )

        /** Port the boot script and the image are served on. */
        const val HTTP_PORT = 8080
    }

    /** Starts the server for [entry]. Returns "Success" or "Error: ...". */
    suspend fun start(entry: Entry): String = withContext(Dispatchers.IO) {
        if (!File(entry.path).exists()) {
            return@withContext "Error: Image not found"
        }
        val wifi = wifiAddress()
        if (wifi == null) {
            return@withContext "Error: The phone is not on Wi-Fi"
        }
        val www = prepareWww(entry, wifi.ip)
        if (www == null) {
            return@withContext "Error: Could not prepare the boot files"
        }
        val job = File.createTempFile("pxe_job_", ".sh", appContext.cacheDir)
        try {
            // Only the app (and root) may read the job file.
            job.setReadable(false, false)
            job.setWritable(false, false)
            job.setReadable(true, true)
            job.setWritable(true, true)
            job.writeText(buildJob(entry, www, wifi))
            val result = rootManager.runNetbootScript("netboot_pxe_start.sh", listOf(job.absolutePath))
            IsoLog.i("pxe start: -> $result")
            result
        } finally {
            job.delete()
        }
    }

    /** Stops the server. Returns "Success" or "Error: ...". */
    suspend fun stop(): String {
        val result = rootManager.runNetbootScript("netboot_pxe_stop.sh")
        IsoLog.i("pxe stop: -> $result")
        return result
    }

    /** True while the server process is alive. */
    suspend fun isRunning(): Boolean {
        val out = rootManager.runAsRootForChecking(
            listOf("test -f /data/local/tmp/isodroid-pxe/netboot.pid && echo Running || echo Stopped")
        )
        return out.trim() == "Running"
    }

    /** The URL a computer can boot from by hand, empty when there is no Wi-Fi. */
    fun bootUrl(): String {
        val wifi = wifiAddress() ?: return ""
        return "http://${wifi.ip}:$HTTP_PORT/boot.ipxe"
    }

    /** The Wi-Fi address of the phone, empty when it is not on Wi-Fi. */
    fun localAddress(): String = wifiAddress()?.ip.orEmpty()

    /** The first up Wi-Fi interface with an IPv4 address. */
    private fun wifiAddress(): Wifi? {
        val interfaces = try {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        } catch (e: Exception) {
            IsoLog.w("pxe: interface probe failed -> ${e.message}")
            emptyList()
        }
        for (nif in interfaces) {
            if (!nif.isUp || nif.isLoopback) continue
            if (!nif.name.startsWith("wlan")) continue
            val ip = nif.inetAddresses.toList()
                .filterIsInstance<Inet4Address>()
                .firstOrNull { !it.isLoopbackAddress }
                ?.hostAddress ?: continue
            // Android hides the MAC from apps, so this can be empty; the
            // start script reads it from sysfs as root instead.
            val mac = nif.hardwareAddress
                ?.joinToString(":") { byte -> "%02x".format(byte.toInt() and 0xff) }
                .orEmpty()
            return Wifi(nif.name, ip, mac)
        }
        return null
    }

    /**
     * Fills the served folder with the iPXE loader and the boot script.
     * The loaders are cached, the script is rebuilt for every start.
     */
    private fun prepareWww(entry: Entry, ip: String): File? {
        val cache = File(appContext.cacheDir, "pxe_cache").apply { mkdirs() }
        val www = File(appContext.cacheDir, "pxe_www").apply { mkdirs() }
        www.listFiles()?.forEach { it.delete() }
        for ((name, url) in LOADERS) {
            val cached = File(cache, name)
            if (!cached.exists() || cached.length() == 0L) {
                if (!download(url, cached)) {
                    // The HTTP boot URL still works without the loader.
                    IsoLog.w("pxe: iPXE loader download failed: $name")
                    continue
                }
            }
            cached.copyTo(File(www, name), overwrite = true)
        }
        val script = buildScript(entry, ip)
        File(www, "autoexec.ipxe").writeText(script)
        File(www, "boot.ipxe").writeText(script)
        return www
    }

    /** The iPXE script the booting computer runs. */
    private fun buildScript(entry: Entry, ip: String): String {
        val name = safeName(entry.name)
        val base = "http://$ip:$HTTP_PORT"
        // A raw disk image has to be booted as a hard disk, an ISO as an image.
        val boot = if (name.endsWith(".img")) {
            "sanboot --drive 0x80 $base/$name"
        } else {
            "sanboot $base/$name"
        }
        return """#!ipxe
# Served by ISOdroid: the phone hands out this image.
set base $base
echo Booting $base/$name
$boot || shell
"""
    }

    private fun buildJob(entry: Entry, www: File, wifi: Wifi): String = buildString {
        appendLine("NATIVE_DIR=${shellQuote(appContext.applicationInfo.nativeLibraryDir)}")
        appendLine("WWW_SRC=${shellQuote(www.absolutePath)}")
        appendLine("IMAGE_PATH=${shellQuote(entry.path)}")
        appendLine("IMAGE_NAME=${shellQuote(safeName(entry.name))}")
        appendLine("IFACE=${shellQuote(wifi.iface)}")
        appendLine("MAC=${shellQuote(wifi.mac)}")
        appendLine("IP=${shellQuote(wifi.ip)}")
        appendLine("HTTP_PORT=$HTTP_PORT")
    }

    /** Keeps the served name simple: it is used as a file name and in a URL. */
    private fun safeName(name: String): String {
        val base = File(name).name
        val cleaned = base.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80)
        return cleaned.ifBlank { "image.iso" }
    }

    private fun download(url: String, target: File): Boolean = try {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 30_000
        connection.instanceFollowRedirects = true
        if (connection.responseCode == 200) {
            val temp = File(target.absolutePath + ".part")
            connection.inputStream.use { input ->
                temp.outputStream().use { output -> input.copyTo(output) }
            }
            if (temp.length() > 0L) {
                temp.renameTo(target)
            } else {
                temp.delete()
            }
        } else {
            false
        }
    } catch (e: Exception) {
        IsoLog.w("pxe: download failed for $url -> ${e.message}")
        false
    }
}
