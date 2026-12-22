package com.rodrig20.isodroid.network

import android.content.Context
import android.net.Uri
import android.system.Os
import com.rodrig20.isodroid.manager.RootManager
import com.rodrig20.isodroid.util.IsoLog
import com.rodrig20.isodroid.utils.getDisplayName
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

    /** A file that can be handed out over TFTP and HTTP as a boot file. */
    data class BootFile(val name: String, val size: Long, val builtIn: Boolean) {
        val sizeLabel: String
            get() = when {
                builtIn -> "built-in"
                size >= 1024 * 1024 -> "%.1f MiB".format(size / 1024.0 / 1024.0)
                size >= 1024 -> "%.0f KiB".format(size / 1024.0)
                else -> "$size B"
            }

    }

    companion object {
        /** Built-in loaders shipped in assets/pxe (no runtime download needed). */
        val LOADERS = listOf("ipxe-x86_64.efi", "ipxe-arm64.efi", "undionly.kpxe")
        private const val BASE = "/data/local/tmp/isodroid-pxe"
        /** Script names the server generates itself, never accept them as imports. */
        private val RESERVED = setOf("boot.ipxe", "autoexec.ipxe")
    }

    /** Private folder holding user-imported boot files, persisted across restarts. */
    private fun customDir(): File = File(appContext.filesDir, "pxe_boot").apply { mkdirs() }

    /** Built-in loaders first, then every file the user imported. */
    fun bootFiles(): List<BootFile> = try {
        val built = LOADERS.map { BootFile(it, 0L, true) }
        val custom = customDir().listFiles().orEmpty()
            .filter { it.isFile && !RESERVED.contains(it.name) }
            .map { BootFile(it.name, it.length(), false) }
            .sortedBy { it.name.lowercase() }
        built + custom
    } catch (e: Exception) {
        IsoLog.w("pxe: cannot list boot files -> ${e.message}")
        LOADERS.map { BootFile(it, 0L, true) }
    }

    /**
     * Imports a file picked by the user into the private boot folder.
     * Returns the name it was stored under, or null on failure.
     */
    fun addBootFile(uri: Uri): String? {
        return try {
            val raw = getDisplayName(appContext, uri) ?: uri.lastPathSegment ?: "boot.bin"
            val name = File(raw).name
                .replace(Regex("[^A-Za-z0-9._+-]"), "_")
                .take(80)
                .ifBlank { "boot.bin" }
            if (RESERVED.contains(name)) {
                null
            } else {
                val target = File(customDir(), name)
                val input = appContext.contentResolver.openInputStream(uri)
                if (input == null) {
                    null
                } else {
                    input.use { src -> target.outputStream().use { dst -> src.copyTo(dst) } }
                    IsoLog.i("pxe: imported boot file $name (${target.length()} bytes)")
                    name
                }
            }
        } catch (e: Exception) {
            IsoLog.w("pxe: import failed -> ${e.message}")
            null
        }
    }

    fun removeBootFile(name: String): Boolean {
        if (RESERVED.contains(name)) return false
        val f = File(customDir(), File(name).name)
        return f.isFile && f.delete()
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
            // Keep the screen on and the Wi-Fi radio out of its broadcast-
            // filtering sleep state for as long as the daemon runs.
            if (result.startsWith("Success")) PxeKeepAliveService.start(appContext)
            result
        } finally {
            job.delete()
        }
    }

    /**
     * Rebuilds the boot script and the file list of a running server, so a
     * file that was added or removed shows up in the menu at the next boot of
     * the computer. The server keeps running.
     */
    suspend fun refreshMenu(cfg: PxeConfig): Boolean {
        val www = prepareWww(cfg) ?: return false
        val job = File.createTempFile("pxe_refresh_", ".sh", appContext.cacheDir)
        return try {
            job.setReadable(false, false)
            job.setWritable(false, false)
            job.setReadable(true, true)
            job.setWritable(true, true)
            job.writeText(
                "WWW_SRC=${shellQuote(www.absolutePath)}\n" +
                "WWW_DIR=${shellQuote("$BASE/www")}\n"
            )
            val result = rootManager.runNetbootScript("netboot_pxe_refresh.sh", listOf(job.absolutePath))
            IsoLog.i("pxe refresh: -> $result")
            result.startsWith("Success")
        } catch (e: Exception) {
            IsoLog.w("pxe refresh failed -> ${e.message}")
            false
        } finally {
            job.delete()
        }
    }

    /** Legacy entry point: serve a single image with the saved settings. */
    suspend fun start(entry: Entry): String =
        start(loadConfig().copy(imagePath = entry.path, imageName = entry.name))

    suspend fun stop(): String {
        PxeKeepAliveService.stop(appContext)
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

    /** Full daemon log, for the log dialog (DHCP / TFTP / HTTP activity). */
    suspend fun logFull(): String = withContext(Dispatchers.IO) {
        // runAsRootForChecking keeps only the last line of the output, so
        // the shell joins the log with '|' and the UI turns it back into
        // lines. Without this the dialog shows a single line only.
        rootManager.runAsRootForChecking(
            listOf("tail -n 60 $BASE/netboot.log 2>/dev/null | tr '\\n' '|'")
        ).replace("|", "\n").trim().ifBlank { "(no log yet)" }
    }

    /**
     * One-shot network diagnostics: interfaces, routes, UDP listeners and the
     * daemon log. runAsRootForChecking returns only the last line, so the
     * shell joins everything with '|' and the UI turns them back into lines.
     */
    suspend fun diagnostics(): String = withContext(Dispatchers.IO) {
        val cmd =
            "O=\"=== interfaces === \"\$(ip -4 addr 2>/dev/null | tr '\\n' '|'); " +
                "O=\"\$O === routes === \"\$(ip route 2>/dev/null | tr '\\n' '|'); " +
                "O=\"\$O === server.conf === \"\$(cat $BASE/server.conf 2>/dev/null | tr '\\n' '|'); " +
                "O=\"\$O === udp listeners === \"\$(head -25 /proc/net/udp 2>/dev/null | tr '\\n' '|'); " +
                "O=\"\$O === log === \"\$(tail -n 50 $BASE/netboot.log 2>/dev/null | tr '\\n' '|'); " +
                "echo \"\$O\" | cut -c1-6000"
        rootManager.runAsRootForChecking(listOf(cmd))
            .replace("|", "\n")
            .trim()
            .ifBlank { "(no diagnostics)" }
    }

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
        // User-imported files come last so they can replace a built-in loader.
        // They are linked and not copied: an image of several gigabytes would
        // be copied a second time by the start script and the phone would
        // run out of space.
        customDir().listFiles().orEmpty()
            .filter { it.isFile && !RESERVED.contains(it.name) }
            .forEach { f ->
                val target = File(www, f.name)
                try {
                    target.delete()
                    Os.symlink(f.absolutePath, target.absolutePath)
                } catch (e: Exception) {
                    try {
                        f.copyTo(target, overwrite = true)
                    } catch (copyError: Exception) {
                        IsoLog.w("pxe: cannot stage ${f.name} -> ${copyError.message}")
                    }
                }
            }
        // The script may point at the phone's own HTTP server; resolve the
        // placeholder with the address the daemon is actually bound to.
        val ip = address(cfg.iface)?.ip ?: "127.0.0.1"
        val baseUrl = "http://$ip:${cfg.httpPort}"
        val script = buildScript(cfg, baseUrl)
        File(www, "autoexec.ipxe").writeText(script)
        File(www, "boot.ipxe").writeText(script)
        return www
    }

    /**
     * The files the phone serves over HTTP. They go into the iPXE menu
     * automatically: a file that is added or replaced on the phone shows up
     * as a new entry, nobody has to write a menu by hand.
     */
    private fun httpEntries(cfg: PxeConfig): List<BootFile> {
        val entries = bootFiles().filter { !it.builtIn }.toMutableList()
        if (cfg.imagePath.isNotBlank()) {
            val name = safeName(cfg.imageName.ifBlank { File(cfg.imagePath).name })
            if (entries.none { it.name == name }) {
                val size = runCatching { File(cfg.imagePath).length() }.getOrDefault(0L)
                entries.add(0, BootFile(name, size, false))
            }
        }
        return entries
    }

    /**
     * Builds the iPXE script: the script of the user with the entries for
     * the files on the phone filled in.
     *
     * The files are booted with sanboot, so the BIOS reads the disk over the
     * network. Their size does not matter and they do not have to fit into
     * the memory of the option ROM.
     */
    private fun buildScript(cfg: PxeConfig, baseUrl: String): String {
        var raw = cfg.script.ifBlank { PxeConfig.DEFAULT_SCRIPT }
            .replace(PxeConfig.SERVER_PLACEHOLDER, baseUrl)
        val entries = httpEntries(cfg)
        val chinese = raw.contains(PxeConfig.MENU_LANG_ZH)
        // The first file of the phone is the entry that is selected when the
        // menu opens. Without any file the menu starts on the local disk.
        raw = raw.replace(
            PxeConfig.DEFAULT_ITEM_PLACEHOLDER,
            if (entries.isEmpty()) "exit" else "file0"
        )
        if (entries.isEmpty()) {
            return raw
                .replace(PxeConfig.AUTO_FILES_MARKER, "")
                .replace(PxeConfig.AUTO_HANDLERS_MARKER, "")
        }
        // The heading of the section with the files of the phone and the
        // messages of the boot, in the language of the menu.
        val heading = if (chinese) "item --gap -- 手机上的文件" else "item --gap -- Files on the phone"
        val booting = if (chinese) "正在从手机启动 " else "Booting "
        val failed = if (chinese) "启动 " else "Booting "
        val failedTail = if (chinese) " 失败。" else " failed."
        val items = StringBuilder()
        val handlers = StringBuilder()
        entries.forEachIndexed { index, entry ->
            val value = "file$index"
            items.append("item ").append(value).append("        ").append(entry.name)
                .append(" (").append(entry.sizeLabel).append(")").append("\n")
            handlers.append(":").append(value).append("\n")
            handlers.append("echo ").append(booting).append(entry.name)
                .append(if (chinese) "..." else " from the phone...").append("\n")
            // An ISO carries its own boot entry, a raw image is booted as a
            // hard disk.
            val sanboot = if (entry.name.endsWith(".iso", ignoreCase = true)) {
                "sanboot"
            } else {
                "sanboot --drive 0x80"
            }
            handlers.append(sanboot).append(" \${base-url}/").append(entry.name)
                .append(" || chain \${base-url}/").append(entry.name)
                .append(" || goto ").append(value).append("_failed").append("\n")
            handlers.append(":").append(value).append("_failed").append("\n")
            handlers.append("echo ").append(failed).append(entry.name).append(failedTail).append("\n")
            handlers.append("sleep 5").append("\n")
            handlers.append("shell").append("\n")
        }
        if (raw.contains(PxeConfig.AUTO_FILES_MARKER)) {
            return raw
                .replace(PxeConfig.AUTO_FILES_MARKER, (heading + "\n" + items.toString()).trimEnd())
                .replace(PxeConfig.AUTO_HANDLERS_MARKER, handlers.toString().trimEnd())
        }
        // A script that was written before the markers existed: the entries
        // go into the first menu, the boot commands to the end.
        val lines = raw.lines()
        val choose = lines.indexOfFirst { it.trimStart().startsWith("choose ") }
        val newLines = if (choose >= 0) {
            lines.subList(0, choose) + items.toString().trimEnd().lines() + lines.subList(choose, lines.size)
        } else {
            listOf(heading) + items.toString().trimEnd().lines() +
                listOf("choose --default file0 selected || goto isodroid_continue", ":isodroid_continue") +
                lines
        }
        return newLines.joinToString("\n") + "\n" + handlers
    }

    private fun buildJob(cfg: PxeConfig, www: File, w: Iface): String = buildString {
        appendLine("NATIVE_DIR=${shellQuote(appContext.applicationInfo.nativeLibraryDir)}")
        appendLine("WWW_SRC=${shellQuote(www.absolutePath)}")
        appendLine("IMAGE_PATH=${shellQuote(cfg.imagePath)}")
        appendLine("IMAGE_NAME=${shellQuote(if (cfg.imagePath.isBlank()) "" else safeName(cfg.imageName.ifBlank { File(cfg.imagePath).name }))}")
        // Empty IFACE means "listen on every interface" (no SO_BINDTODEVICE).
        // The advertised IP still comes from the preferred (Wi-Fi) interface.
        // MAC_IFACE and ROUTE_IFACE always name that interface: the MAC is
        // read from sysfs (Android hides it from apps) and the relayed DHCP
        // requests have to leave through the Wi-Fi link, not through the
        // cellular one.
        appendLine("IFACE=${shellQuote(if (cfg.iface.isBlank()) "" else w.name)}")
        appendLine("MAC_IFACE=${shellQuote(w.name)}")
        appendLine("ROUTE_IFACE=${shellQuote(w.name)}")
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
