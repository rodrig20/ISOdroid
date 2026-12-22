package com.rodrig20.isodroid.network

import android.content.Context
import com.rodrig20.isodroid.manager.RootManager
import com.rodrig20.isodroid.util.IsoLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface

/** Escape a value so it stays one literal shell argument. */
private fun shellQuote(value: String): String =
    "'" + value.replace("'", "'\"'\"'") + "'"

/**
 * Runs the netboot server as root.
 *
 * The Rust helper answers PXE DHCP requests (proxy mode: the router keeps
 * handing out addresses; full mode: the phone allocates them), serves the
 * built-in iPXE loaders over TFTP and the boot script / image over HTTP.
 */
class PxeServer(context: Context, private val rootManager: RootManager) {
    private val appContext = context.applicationContext

    /** One image the server can hand out. */
    data class Entry(val name: String, val path: String)

    /** An IPv4 interface the server can bind to. */
    data class Iface(val name: String, val ip: String, val prefix: Int, val mac: String) {
        val label: String get() = "$ip/$prefix"
    }

    companion object {
        /** Built-in loaders shipped in assets/pxe (no runtime download needed). */
        val LOADERS = listOf("ipxe-x86_64.efi", "ipxe-arm64.efi", "undionly.kpxe")
        private const val BASE = "/data/local/tmp/isodroid-pxe"
    }

    fun loadConfig(): PxeConfig = PxeConfig.load(appContext)
    fun saveConfig(cfg: PxeConfig) = PxeConfig.save(appContext, cfg)

    /** All usable IPv4 interfaces, including USB tether ones (rmnet/rndis/ncm). */
    fun interfaces(): List<Iface> = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .mapNotNull { nif ->
                val addr = nif.inetAddresses.toList()
                    .filterIsInstance<Inet4Address>()
                    .firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
                    ?: return@mapNotNull null
                val prefix = nif.interfaceAddresses
                    .firstOrNull { it.address == addr }?.networkPrefixLength?.toInt() ?: 24
                val mac = runCatching {
                    nif.hardwareAddress?.joinToString(":") { "%02x".format(it.toInt() and 0xff) }.orEmpty()
                }.getOrDefault("")
                Iface(nif.name, addr.hostAddress ?: return@mapNotNull null, prefix, mac)
            }
            .sortedBy { i ->
                when {
                    i.name.startsWith("wlan") -> 0
                    i.name.startsWith("rndis") || i.name.startsWith("ncm") -> 1
                    i.name.startsWith("rmnet") -> 2
                    else -> 3
                }
            }
    } catch (e: Exception) {
        IsoLog.w("pxe: interface probe failed -> ${e.message}")
        emptyList()
    }

    private fun address(iface: String): Iface? {
        val all = interfaces()
        return if (iface.isBlank()) all.firstOrNull() else all.firstOrNull { it.name == iface }
    }

    /** Starts the server with the given settings. Returns "Success" or "Error: ...". */
    suspend fun start(cfg: PxeConfig): String = withContext(Dispatchers.IO) {
        val w = address(cfg.iface)
            ?: return@withContext "Error: No network interface found"
        val www = prepareWww(cfg)
            ?: return@withContext "Error: Could not prepare the boot files"
        val job = File.createTempFile("pxe_job_", ".sh", appContext.cacheDir)
        try {
            job.setReadable(false, false)
            job.setWritable(false, false)
            job.setReadable(true, true)
            job.setWritable(true, true)
            job.writeText(buildJob(cfg, www, w))
            val result = rootManager.runNetbootScript("netboot_pxe_start.sh", listOf(job.absolutePath))
            IsoLog.i("pxe start: -> $result")
            result
        } finally {
            job.delete()
        }
    }

    /** Legacy entry point: serve a single image with the saved settings. */
    suspend fun start(entry: Entry): String =
        start(loadConfig().copy(imagePath = entry.path, imageName = entry.name))

    suspend fun stop(): String {
        val result = rootManager.runNetbootScript("netboot_pxe_stop.sh")
        IsoLog.i("pxe stop: -> $result")
        return result
    }

    suspend fun isRunning(): Boolean {
        val out = rootManager.runAsRootForChecking(
            listOf("test -f $BASE/netboot.pid && [ -d /proc/\$(cat $BASE/netboot.pid) ] && echo Running || echo Stopped")
        )
        return out.trim() == "Running"
    }

    /** Last lines of the daemon log, for the status row in the UI. */
    suspend fun logTail(): String = rootManager.runAsRootForChecking(
        listOf("tail -n 3 $BASE/netboot.log 2>/dev/null | tr '\\n' '|' | cut -c1-180")
    ).trim()

    fun bootUrl(cfg: PxeConfig = loadConfig()): String {
        val ip = address(cfg.iface)?.ip ?: return ""
        return "http://$ip:${cfg.httpPort}/boot.ipxe"
    }

    fun localAddress(cfg: PxeConfig = loadConfig()): String = address(cfg.iface)?.ip.orEmpty()

    /** Fills the served folder with built-in loaders and the user's script. */
    private fun prepareWww(cfg: PxeConfig): File? {
        val www = File(appContext.cacheDir, "pxe_www").apply { mkdirs() }
        www.listFiles()?.forEach { it.delete() }
        for (name in LOADERS) {
            try {
                appContext.assets.open("pxe/$name").use { input ->
                    File(www, name).outputStream().use { output -> input.copyTo(output) }
                }
            } catch (e: Exception) {
                IsoLog.w("pxe: built-in loader missing: $name -> ${e.message}")
            }
        }
        val script = cfg.script.ifBlank { PxeConfig.DEFAULT_SCRIPT }
        File(www, "autoexec.ipxe").writeText(script)
        File(www, "boot.ipxe").writeText(script)
        return www
    }

    private fun buildJob(cfg: PxeConfig, www: File, w: Iface): String = buildString {
        appendLine("NATIVE_DIR=${shellQuote(appContext.applicationInfo.nativeLibraryDir)}")
        appendLine("WWW_SRC=${shellQuote(www.absolutePath)}")
        appendLine("IMAGE_PATH=${shellQuote(cfg.imagePath)}")
        appendLine("IMAGE_NAME=${shellQuote(if (cfg.imagePath.isBlank()) "" else safeName(cfg.imageName.ifBlank { File(cfg.imagePath).name }))}")
        appendLine("IFACE=${shellQuote(w.name)}")
        appendLine("MAC=${shellQuote(w.mac)}")
        appendLine("IP=${shellQuote(w.ip)}")
        appendLine("HTTP_PORT=${cfg.httpPort}")
        appendLine("DHCP_MODE=${shellQuote(cfg.mode)}")
        appendLine("BOOT_FILE=${shellQuote(cfg.bootFile)}")
    }

    private fun safeName(name: String): String {
        val cleaned = File(name).name.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80)
        return cleaned.ifBlank { "image.iso" }
    }
}
