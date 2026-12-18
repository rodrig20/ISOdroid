package com.rodrig20.isodroid.network

import android.content.Context
import com.rodrig20.isodroid.manager.RootManager
import com.rodrig20.isodroid.util.IsoLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface

/** Escape a value so it stays one literal shell word. */
private fun shellQuote(value: String): String =
    "'" + value.replace("'", "'\"'\"'") + "'"

/**
 * Starts and stops the root-run SMB server and reports where it can be reached.
 *
 * The app never speaks SMB itself: it writes a private job file, hands it to
 * assets/scripts/smb_start.sh as root, and the script loop-mounts image shares
 * and launches the bundled SMB server binary (paltaio/rust-smb-server wrapper).
 */
class SmbManager(context: Context, private val rootManager: RootManager) {
    private val appContext = context.applicationContext

    /** Starts (or restarts) the server with [config]. Returns "Success" or "Error: ...". */
    suspend fun start(config: SmbConfig): String = withContext(Dispatchers.IO) {
        val shares = config.shares.filter { SmbShare.sanitizeName(it.name).isNotEmpty() }
        if (shares.isEmpty()) {
            IsoLog.w("smb start: rejected, no usable shares (configured=${config.shares.size})")
            return@withContext "Error: Add at least one share first"
        }
        if (shares.map { SmbShare.sanitizeName(it.name).lowercase() }.toSet().size != shares.size) {
            IsoLog.w("smb start: rejected, duplicate share names")
            return@withContext "Error: Share names must be unique"
        }
        // Never log paths, user names or the password: only the shape of the request.
        IsoLog.i(
            "smb start: shares=${shares.size} types=[${shares.joinToString(",") { it.type }}] " +
                "port=${config.port} guest=${config.isGuest} discovery=${config.discoveryEnabled}"
        )

        // The job file carries the password, so only the app (and root) may read it.
        val job = File.createTempFile("smb_job_", ".sh", appContext.cacheDir)
        try {
            job.setReadable(false, false)
            job.setWritable(false, false)
            job.setReadable(true, true)
            job.setWritable(true, true)
            job.writeText(buildJob(config, shares))
            val result = rootManager.runSmbScript("smb_start.sh", listOf(job.absolutePath))
            IsoLog.i("smb start: -> $result")
            if (result == "Success") applyDiscovery(config) else DiscoveryService.stop(appContext)
            result
        } finally {
            // smb_start.sh deletes it too; this covers a script that never ran.
            job.delete()
        }
    }

    suspend fun stop(): String {
        val result = rootManager.runSmbScript("smb_stop.sh")
        IsoLog.i("smb stop: -> $result")
        DiscoveryService.stop(appContext)
        IsoLog.i("smb discovery: stopped with server")
        return result
    }

    /** Announces the phone in the Windows Network folder, or withdraws it, per [config]. */
    fun applyDiscovery(config: SmbConfig) {
        IsoLog.i("smb discovery: enabled=${config.discoveryEnabled} name=${config.deviceName}")
        if (config.discoveryEnabled) {
            DiscoveryService.start(appContext, config.deviceName, deviceUuid())
        } else {
            DiscoveryService.stop(appContext)
        }
    }

    /** Stable per-device id, so Windows recognises the same "computer" across restarts. */
    private fun deviceUuid(): String {
        val androidId = android.provider.Settings.Secure.getString(
            appContext.contentResolver, android.provider.Settings.Secure.ANDROID_ID
        ).orEmpty()
        return java.util.UUID.nameUUIDFromBytes("isodroid-$androidId".toByteArray()).toString()
    }

    suspend fun isRunning(): Boolean {
        val running = rootManager.runSmbScript("smb_status.sh") == "Running"
        IsoLog.d("smb status: running=$running")
        return running
    }

    /**
     * IPv4 addresses the server can be reached on, as "ip (interface)". Mobile-data and
     * VPN interfaces are left out: with tethering, the PC reaches the phone on the
     * tether interface (rndis0, ap0, wlan1, bt-pan...), not on the cellular one.
     */
    suspend fun localAddresses(): List<String> {
        val all = interfaceAddresses().ifEmpty { rootAddresses() }
        val reachable = all.filter { (name, _) -> NOT_REACHABLE_PREFIXES.none { name.startsWith(it) } }
        val result = (reachable.ifEmpty { all }).map { (name, ip) -> "$ip ($name)" }.distinct()
        IsoLog.i("smb addresses: ${result.joinToString(", ").ifEmpty { "none" }}")
        return result
    }

    private fun interfaceAddresses(): List<Pair<String, String>> {
        return try {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { nif ->
                    nif.inetAddresses.toList()
                        .filterIsInstance<Inet4Address>()
                        .mapNotNull { it.hostAddress }
                        .map { nif.name to it }
                }
        } catch (e: Exception) {
            IsoLog.w("smb addresses: Java interface probe failed -> ${e.message}")
            emptyList()
        }
    }

    /** Fallback: ask root (`ip`), printed on one line as "iface=ip iface=ip" (only the last line is read). */
    private suspend fun rootAddresses(): List<Pair<String, String>> {
        if (!rootManager.isRooted) return emptyList()
        val out = rootManager.runAsRootForChecking(
            listOf("ip -4 -o addr show scope global 2>/dev/null | awk '{split(\$4,a,\"/\"); printf \"%s=%s \", \$2, a[1]}'")
        )
        val ipv4 = Regex("""\d+\.\d+\.\d+\.\d+""")
        return out.trim().split(Regex("\\s+")).mapNotNull { token ->
            val parts = token.split("=", limit = 2)
            if (parts.size == 2 && ipv4.matches(parts[1])) parts[0] to parts[1] else null
        }
    }

    private companion object {
        /** Interface name prefixes that are not where a LAN client connects (cellular, VPN, tunnels). */
        val NOT_REACHABLE_PREFIXES = listOf("rmnet", "v4-rmnet", "ccmni", "wwan", "pdp", "clat", "ppp", "tun", "dummy")
    }

    private fun buildJob(config: SmbConfig, shares: List<SmbShare>): String = buildString {
        appendLine("NATIVE_DIR=${shellQuote(appContext.applicationInfo.nativeLibraryDir)}")
        appendLine("PORT=${shellQuote(config.port.toString())}")
        appendLine("SMB_USER=${shellQuote(config.username)}")
        appendLine("SMB_PASS=${shellQuote(config.password)}")
        appendLine("SHARE_COUNT=${shares.size}")
        shares.forEachIndexed { i, share ->
            val n = i + 1
            appendLine("SHARE_${n}_NAME=${shellQuote(SmbShare.sanitizeName(share.name))}")
            appendLine("SHARE_${n}_PATH=${shellQuote(share.path)}")
            appendLine("SHARE_${n}_TYPE=${shellQuote(share.type)}")
            appendLine("SHARE_${n}_RO=${if (share.readOnly) "1" else "0"}")
        }
    }
}
