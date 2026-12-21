package com.rodrig20.isodroid.manager

import android.content.Context
import android.os.SystemClock
import com.rodrig20.isodroid.data.SettingsRepository
import com.rodrig20.isodroid.util.IsoLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.InternalSerializationApi
import java.io.BufferedReader
import java.io.File
import java.io.DataOutputStream
import java.io.InputStreamReader
import java.util.zip.CRC32

/** Escape a value so it stays one literal shell argument. */
private fun shellQuote(value: String): String =
    "'" + value.replace("'", "'\"'\"'") + "'"

internal fun parseResultLine(output: String): String =
    output.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.lastOrNull() ?: ""

/**
 * Root manager class that handles all operations requiring root access
 * Manages USB gadget configuration, mounting/ejecting items, and checking root status
 */
class RootManager(context: Context) {
    private companion object {
        const val SMB_SCRIPT_TIMEOUT_MS = 30_000L
        const val NETBOOT_SCRIPT_TIMEOUT_MS = 30_000L
    }

    private val appContext = context.applicationContext

    // Tracks whether the device has root access
    var isRooted: Boolean = false
        private set

    // State flow for tracking whether the app is enabled
    private val _isAppEnabled = MutableStateFlow(false)
    val isAppEnabledFlow: StateFlow<Boolean> = _isAppEnabled

    private val _isChargingSuspended = MutableStateFlow(false)
    val isChargingSuspendedFlow: StateFlow<Boolean> = _isChargingSuspended

    // False when the kernel exposes no known charging-control node.
    private val _isChargingSupported = MutableStateFlow(true)
    val isChargingSupportedFlow: StateFlow<Boolean> = _isChargingSupported

    // Default value for maximum number of devices
    private var maxDevicesValue: Int = 1
    // Provider function to get the current maximum devices setting
    private var maxDevicesProvider: (() -> Int)? = null

    /**
     * Sets a provider function for getting the maximum devices value
     * @param provider Function that returns the current maximum devices setting
     */
    fun setMaxDevicesProvider(provider: () -> Int) {
        maxDevicesProvider = provider
    }

    /**
     * Gets the current maximum devices value
     * Uses the provider function if available, otherwise returns the default value
     * @return Current maximum devices value
     */
    private fun getMaxDevices(): Int {
        return maxDevicesProvider?.invoke() ?: maxDevicesValue
    }

    /**
     * Checks if the device has root access and updates the isRooted property
     */
    suspend fun checkRoot() {
        isRooted = isRooted()
    }

    /**
     * Initializes the app state by checking if the USB gadget is currently configured
     * Updates the isAppEnabled flow based on the check result
     */
    suspend fun initializeAppState() {
        checkGadgetStatus()
    }

    /** Probes the live gadget state and keeps the flow honest. */
    suspend fun checkGadgetStatus(): Boolean {
        val result = resultLine(runScriptAsRoot("check_gadget_status.sh"))
        val bound = result.equals("true", ignoreCase = true)
        _isAppEnabled.value = bound
        IsoLog.i("state probe: gadget status=$result rooted=$isRooted maxDevices=${getMaxDevices()}")
        return bound
    }

    /**
     * Re-binds an existing gadget if Android's USB HAL detached the UDC when a
     * cable was plugged. Does not touch LUNs, so active items stay mounted.
     */
    suspend fun ensureGadgetBound(): String {
        if (!isRooted) return "Error: Device is not rooted"
        if (checkGadgetStatus()) return "Success"
        val result = resultLine(runScriptAsRoot("rebind_gadget.sh"))
        _isAppEnabled.value = result.startsWith("Success")
        IsoLog.i("ensureGadgetBound: -> ${result.ifBlank { "Error" }}")
        return result.ifBlank { "Error: Could not re-bind USB gadget" }
    }

    /**
     * Turns on the USB gadget app by configuring the USB gadget system
     * Creates the necessary configuration and enables the gadget.
     * The script verifies the bind stuck; the flow is only set on success
     * so the UI toggle never shows a phantom "on" state.
     * @return "Success" or "Error: ..." for UI feedback
     */
    suspend fun turnOnApp(): String {
        if (!isRooted) return "Error: Device is not rooted"
        val maxDevices = getMaxDevices()
        // USB identity shown to the host (empty fields keep Android defaults).
        val identity = SettingsRepository(appContext).usbIdentityFlow.first()
        IsoLog.i(
            "turnOnApp: start maxDevices=$maxDevices " +
                "identity=[manufacturer=${identity.manufacturer.isNotBlank()} product=${identity.product.isNotBlank()} serial=${identity.serial.isNotBlank()}]"
        )

        // Scripts print a single trailing status line ("Success..." / "Error: ..."); parse the last non-blank line.
        val result = resultLine(
            runScriptAsRoot(
                "turn_on_gadget.sh",
                listOf(
                    maxDevices.toString(),
                    identity.manufacturer,
                    identity.product,
                    identity.serial
                )
            )
        )
        if (result.startsWith("Success")) {
            _isAppEnabled.value = true
            // "Success" or "Success:waiting-host" (bound, host not enumerated yet).
            IsoLog.i("turnOnApp: -> $result")
            return result
        }
        // A transient HAL rebind may have settled in our favour; do one read-only re-check before giving up.
        delay(1000)
        val lateCheck = resultLine(runScriptAsRoot("check_gadget_status.sh"))
        IsoLog.w("turnOnApp: script reported ($result); late re-check=$lateCheck")
        if (lateCheck.equals("true", ignoreCase = true)) {
            _isAppEnabled.value = true
            IsoLog.i("turnOnApp: recovered -> Success, ${linkStatus()}")
            return "Success"
        }
        _isAppEnabled.value = false
        IsoLog.e("turnOnApp: failed -> ${result.ifBlank { "Error: Could not enable USB gadget" }}, ${linkStatus()}")
        logFailureContext("turnOnApp")
        return result.ifBlank { "Error: Could not enable USB gadget" }
    }

    /**
     * Turns off the USB gadget app by disabling the USB gadget system
     * Cleans up the configuration and resets to default USB mode
     * @return "Success" or "Error: ..." for UI feedback
     */
    @OptIn(InternalSerializationApi::class)
    suspend fun turnOffApp(): String {
        if (!isRooted) return "Error: Device is not rooted"
        val result = resultLine(runScriptAsRoot("turn_off_gadget.sh"))
        // Always reflect off locally; report script errors to the UI.
        _isAppEnabled.value = false
        IsoLog.i("turnOffApp: -> ${result.ifBlank { "Success" }}")
        return result.ifBlank { "Success" }
    }

    /**
     * Extracts the trailing status line from a script's merged stdout+stderr.
     * Every script prints its result ("Success..." / "Error: ..." / "true" /
     * "false" / "VALID_...") as the last non-blank line.
     */
    fun resultLine(output: String): String = parseResultLine(output)

    /**
     * Mounts a file (ISO or disk image) to a LUN for USB mass storage
     * @param filePath Path to the file to mount
     * @param displayName Display name for the mounted device (defaults to empty string)
     * @param mode Mode of the item - either "ISO" or "Disk" (defaults to "ISO")
     * @return Result string indicating success or error
     */
    suspend fun mountItem(
        filePath: String,
        displayName: String = "",
        mode: String = "ISO",
        readOnly: Boolean? = null, // Null = derive from mode (Disk rw, else ro)
        cdrom: Boolean = false,
        imagePath: String? = null // Fixed Disk image path (display renames never touch the file)
    ): String {
        if (!isRooted) return "Error: Device is not rooted"

        // Display names are quoted by shellQuote inside runScriptAsRoot;
        // escaping here too would double-quote any apostrophe.
        // Disk images live at a fixed path from creation time; display
        // renames must not move them, so prefer the stored path.
        val actualFilePath = if (mode.equals("Disk", ignoreCase = true)) {
            imagePath?.takeIf { it.isNotBlank() } ?: "$filePath/$displayName.img"
        } else {
            filePath
        }
        val maxDevices = getMaxDevices()
        val roArg = when (readOnly) {
            true -> "1"
            false -> "0"
            null -> ""
        }
        val cdromArg = if (cdrom) "1" else "0"

        // A freshly plugged cable can make Android's HAL detach the UDC.
        // Re-bind the existing gadget (LUNs untouched) before mounting.
        val bound = ensureGadgetBound()
        if (bound.startsWith("Error")) return bound

        val result = resultLine(runScriptAsRoot("mount_item.sh", listOf(filePath, displayName, mode, actualFilePath, (maxDevices - 1).toString(), roArg, cdromArg)))
        IsoLog.i("mount: mode=$mode cdrom=$cdrom ro=${roArg.ifEmpty { "auto" }} -> $result")
        if (result.startsWith("Error")) logFailureContext("mountItem")
        return result
    }

    /**
     * Creates a disk image file in the specified folder with the given size
     * @param folderPath Path to the folder where the image will be created
     * @param diskName Name of the disk (without extension)
     * @param sizeGB Size of the disk in gigabytes
     * @return Result string indicating success or error
     */
    suspend fun createDiskImage(
        folderPath: String,
        diskName: String,
        sizeGB: Double,
        formatOverride: String? = null // Null = read from settings
    ): String {
        if (!isRooted) return "Error: Device is not rooted"
        if (folderPath.isEmpty()) return "Error: Folder path is empty"
        if (sizeGB <= 0) return "Error: Disk size must be greater than 0"

        // Convert size from GB to bytes
        val sizeInBytes = (sizeGB * 1000 * 1000 * 1000).toLong()
        val format = formatOverride
            ?: SettingsRepository(appContext).diskFormatFlow.first()

        return resultLine(
            runScriptAsRoot(
                "create_disk_image.sh",
                listOf(folderPath, diskName, sizeInBytes.toString(), format)
            )
        )
    }

    /**
     * Ejects a mounted item by clearing its file path from the LUN
     * @param lunId ID of the LUN to eject
     * @return Result string indicating success or error
     */
    suspend fun ejectItem(lunId: String): String {
        if (!isRooted) return "Error: Device is not rooted"
        val cleanLunId = lunId.trim()

        val bound = ensureGadgetBound()
        if (bound.startsWith("Error")) return bound

        val result = resultLine(runScriptAsRoot("eject_item.sh", listOf(cleanLunId)))
        IsoLog.i("eject: lun=$cleanLunId -> $result")
        return result
    }

    /**
     * Force-ejects one LUN via the kernel's forced_eject node, bypassing the
     * host's PREVENT-ALLOW MEDIUM REMOVAL lock. Per-LUN: other LUNs keep
     * serving. Like yanking a pen without safe-remove, host-cached writes
     * for THIS lun may be lost.
     * @param lunId ID of the LUN to force-eject
     * @return Result string indicating success or error
     */
    suspend fun forceEjectItem(lunId: String): String {
        if (!isRooted) return "Error: Device is not rooted"
        val cleanLunId = lunId.trim()

        val bound = ensureGadgetBound()
        if (bound.startsWith("Error")) return bound

        val result = resultLine(runScriptAsRoot("force_eject_item.sh", listOf(cleanLunId)))
        IsoLog.i("forceEject: lun=$cleanLunId -> $result")
        return result
    }

    /**
     * Copies a file into a shared-storage folder as root and returns the new
     * absolute path, or null when the copy did not complete.
     *
     * On Android 11+ the app itself cannot create folders in the root of
     * shared storage (scoped storage), but root can, so netboot images land
     * in the same visible folder as the other disk images. The copy goes to
     * a temp name first, so a failed copy never leaves a truncated image.
     */
    suspend fun publishToSharedFolder(source: File, folder: String, fileName: String): String? {
        if (!isRooted) return null
        if (!source.exists()) return null
        val folderQ = shellQuote(folder)
        val srcQ = shellQuote(source.absolutePath)
        val dstQ = shellQuote(File(folder, fileName).absolutePath)
        val tmpQ = shellQuote(File(folder, "$fileName.part").absolutePath)
        val script = "mkdir -p $folderQ; rm -f $tmpQ; " +
            "if cp -f $srcQ $tmpQ 2>/dev/null; then mv -f $tmpQ $dstQ; rm -f $srcQ; echo PUBLISHED; " +
            "else rm -f $tmpQ; echo FAILED; fi"
        val result = runAsRootForChecking(listOf(script)).trim()
        val target = File(folder, fileName).absolutePath
        return if (result == "PUBLISHED") target else null
    }

    /**
     * Probes the kernel's max LUN count via a throwaway unlinked function
     * instance. No UDC touch, no host-visible change; safe anytime.
     * @return "Success:<max>" or "Error: ..." for UI feedback
     */
    suspend fun probeMaxLuns(): String {
        if (!isRooted) return "Error: Device is not rooted"

        val result = resultLine(runScriptAsRoot("probe_max_luns.sh"))
        IsoLog.i("probeMaxLuns: -> $result")
        return result
    }

    /**
     * Deletes a file or image from storage as root.
     * For Disk-mode items pass the full image path (folder/name.img);
     * only the file is removed, never its parent folder.
     * @param path Absolute path of the file to delete
     * @return "Success" or "Error: ..." for UI feedback
     */
    suspend fun deleteFile(path: String): String {
        if (!isRooted) return "Error: Device is not rooted"
        if (path.isBlank()) return "Error: Empty path"
        val quoted = shellQuote(path)
        val result = runAsRootForChecking(
            listOf(
                "rm -f $quoted",
                "if [ -e $quoted ]; then echo FAILED; else echo DELETED; fi"
            )
        )
        return if (result.trim() == "DELETED") {
            IsoLog.i("deleteFile: $path -> deleted")
            "Success"
        } else {
            IsoLog.w("deleteFile: $path -> failed (raw=$result)")
            "Error: Could not delete file"
        }
    }

    /**
     * Probes which disk image formats this kernel can create (tool layer).
     * Read-only: creates nothing.
     * @return "Success:<fmt>=<0|1>[:reason] ..." or "Error: ..." for UI feedback
     */
    suspend fun probeFsTools(): String {
        if (!isRooted) return "Error: Device is not rooted"

        val result = resultLine(runScriptAsRoot("probe_fs_tools.sh"))
        IsoLog.i("probeFsTools: -> $result")
        return result
    }

    /**
     * Checks if the device has root access by running a simple command with su
     * @return True if the device is rooted, false otherwise
     */
    private suspend fun isRooted(): Boolean = withContext(Dispatchers.IO) {
        return@withContext try {
            val process = Runtime.getRuntime().exec(arrayOf("su", "-c", "id"))
            val exitCode = process.waitFor()
            exitCode == 0
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Executes shell commands as root user for checking purposes
     * Used to validate file paths and other checks
     * @param commands List of commands to execute
     * @return The last line of output from the executed commands
     */
    suspend fun runAsRootForChecking(commands: List<String>): String = withContext(Dispatchers.IO) {
        var lastLine = ""
        try {
            val process = Runtime.getRuntime().exec("su")
            val os = DataOutputStream(process.outputStream)
            val reader = BufferedReader(InputStreamReader(process.inputStream))

            for (command in commands) {
                os.writeBytes("$command\n")
            }
            os.writeBytes("exit\n")
            os.flush()
            os.close()

            var line: String?
            while (reader.readLine().also { line = it } != null) {
                lastLine = line!!
            }
            process.waitFor()
        } catch (e: Exception) {
            e.printStackTrace()
        }
        lastLine
    }

    /**
     * Validates if a path exists and is of the correct type based on the selected mode
     * @param path The file or directory path to validate
     * @param selectedMode The mode - either "ISO" (expects a file) or "Disk" (expects a directory)
     * @return True if the path exists and is of the expected type, false otherwise
     */
    suspend fun validatePath(path: String?, selectedMode: String): Boolean = withContext(Dispatchers.IO) {
        if (path.isNullOrBlank()) {
            return@withContext false
        }

        try {
            // Determine expected type based on selected mode
            val expectedType = if (selectedMode == "ISO") "file" else "dir"
            val result = runScriptAsRoot("validate_path.sh", listOf(path, expectedType))

            // Check if the path matches the expected type
            val isValid = if (selectedMode == "ISO") {
                result.trim() == "VALID_FILE"
            } else {
                result.trim() == "VALID_DIR"
            }
            isValid
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    /**
     * Gets the current charging suspension state
     * Probes known kernel backends (input_suspend, charging_enabled, ...);
     * marks control unsupported when none exists.
     * Updates the isChargingSuspendedFlow/isChargingSupportedFlow values.
     * @return True if charging is suspended, false otherwise
     */
    suspend fun getChargingState(): Boolean {
        if (!isRooted) {
            _isChargingSuspended.value = false
            _isChargingSupported.value = false
            return false
        }

        val result = resultLine(runScriptAsRoot("get_charging_state.sh"))
        if (result.equals("unsupported", ignoreCase = true)) {
            _isChargingSupported.value = false
            _isChargingSuspended.value = false
            return false
        }
        _isChargingSupported.value = true
        val isSuspended = result == "1"
        _isChargingSuspended.value = isSuspended
        return isSuspended
    }

    /**
     * Sets the charging suspension state
     * @param suspend True to suspend charging, false to allow charging
     * @return "Success" or "Error: ..." for UI feedback
     */
    suspend fun setChargingState(suspend: Boolean): String {
        if (!isRooted) return "Error: Device is not rooted"

        val value = if (suspend) "1" else "0"
        val result = resultLine(runScriptAsRoot("set_charging_state.sh", listOf(value)))

        // Update the flow with the new state if the operation was successful
        if (!result.contains("Error")) {
            _isChargingSupported.value = true
            _isChargingSuspended.value = suspend
        }

        return result.ifBlank { "Error: Could not set charging state" }
    }

    /**
     * Stable short fingerprint of a script's body.
     *
     * Bug reports arrive with the app version but not with the script version,
     * and the scripts are the part that actually differs between builds and
     * devices. Logging this lets a report be matched to the exact script that
     * ran without shipping the whole body to logcat.
     */
    private fun scriptFingerprint(content: String): String {
        val crc = CRC32()
        crc.update(content.toByteArray())
        return "%08x(%d bytes)".format(crc.value, content.length)
    }

    /**
     * Logs the root-visible facts that decide whether this device can run the
     * gadget: kernel release, ConfigFS root, UDC controller, LUN ceiling,
     * available mkfs tools and the charging backend.
     *
     * These are the values that differ between a working and a broken setup,
     * and they are exactly what a bug report needs. Without them the log says
     * "Error: ConfigFS usb_gadget not found" with no hint of which half failed.
     * Every probe is read-only and leaves the gadget and ConfigFS untouched.
     */
    suspend fun logRootEnvironment() {
        if (!isRooted) return
        IsoLog.i("env: kernel=${unameRelease()} ${linkStatus()}")
        IsoLog.i("env: gadgetCaps=${gadgetCapabilitySummary()}")
        IsoLog.i("env: smb=${runSmbScript("smb_status.sh")}")
        // Both probes log their own results; probing LUNs uses a throwaway
        // unbound function instance, so it is safe to run while the gadget is on.
        probeMaxLuns()
        probeFsTools()
    }

    /**
     * Collects a human-readable debug report for bug reports. It includes
     * device/app identity and read-only capability probes (what works / what
     * doesn't) so issues can be diagnosed without reproducing locally.
     */
    suspend fun collectDebugReport(): String {
        val appVersion = try {
            val p = appContext.packageManager.getPackageInfo(appContext.packageName, 0)
            val code = if (android.os.Build.VERSION.SDK_INT >= 28) p.longVersionCode else @Suppress("DEPRECATION") p.versionCode.toLong()
            "${p.versionName ?: "unknown"} ($code)"
        } catch (_: Exception) {
            "unknown"
        }
        val androidVersion = android.os.Build.VERSION.RELEASE ?: "unknown"
        val sdk = android.os.Build.VERSION.SDK_INT
        val device = listOf(android.os.Build.MANUFACTURER, android.os.Build.MODEL)
            .filter { !it.isNullOrBlank() }.joinToString(" ")
            .ifBlank { android.os.Build.DEVICE ?: "unknown" }
        val buildId = android.os.Build.DISPLAY ?: "unknown"
        val fingerprint = android.os.Build.FINGERPRINT ?: "unknown"
        val kernel = unameAll()
        val rooted = isRooted
        val gadgetStatus = if (rooted) resultLine(runScriptAsRoot("check_gadget_status.sh")).ifBlank { "unknown" } else "skipped (not rooted)"
        val smbStatus = if (rooted) runSmbScript("smb_status.sh") else "skipped (not rooted)"
        val smbDetail = if (rooted) smbCapabilitySummary() else "skipped (not rooted)"
        val link = if (rooted) linkStatus() else "skipped (not rooted)"
        val caps = gadgetCapabilitySummary()
        val maxLuns = if (rooted) probeMaxLuns() else "skipped (not rooted)"
        val fsTools = if (rooted) probeFsTools() else "skipped (not rooted)"
        val charging = if (rooted) resultLine(runScriptAsRoot("get_charging_state.sh")).ifBlank { "unknown" } else "skipped (not rooted)"
        val usbProps = usbSystemProperties()
        val modules = if (rooted) kernelModuleSummary() else "skipped (not rooted)"
        val gadgetDetail = if (rooted) gadgetDetailSummary() else "skipped (not rooted)"

        val report = buildString {
            appendLine("ISOdroid debug report")
            appendLine("generatedAtUtc=${java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }.format(java.util.Date())}")
            appendLine("appVersion=$appVersion")
            appendLine("package=${appContext.packageName}")
            appendLine("android=$androidVersion (sdk=$sdk)")
            appendLine("device=$device")
            appendLine("build=$buildId")
            appendLine("fingerprint=$fingerprint")
            appendLine("kernel=$kernel")
            appendLine("rooted=$rooted")
            appendLine("gadgetStatus=$gadgetStatus")
            appendLine("link=$link")
            appendLine("gadgetCaps=$caps")
            appendLine("maxLuns=$maxLuns")
            appendLine("fsTools=$fsTools")
            appendLine("chargingState=$charging")
            appendLine("maxDevicesSetting=${getMaxDevices()}")
            appendLine("usbProps=$usbProps")
            appendLine("modules=$modules")
            appendLine("gadgetDetail=$gadgetDetail")
            appendLine("smbStatus=$smbStatus")
            appendLine("smb=$smbDetail")
        }.trimEnd()
        IsoLog.i("debug report:\n$report")
        return report
    }

    /** Collects debug report plus the in-app execution log into one exportable blob. */
    suspend fun collectExecutionLogReport(): String {
        val report = collectDebugReport()
        val log = IsoLog.dump()
        return buildString {
            appendLine(report)
            appendLine()
            appendLine("=== execution log (in-app ring buffer, newest last) ===")
            appendLine("bufferedEntries=${IsoLog.bufferedCount()}")
            appendLine(if (log.isBlank()) "(no log entries captured)" else log)
        }.trimEnd()
    }

    /** Writes the execution log report to cache and returns a shareable content URI. */
    /**
     * Read-only summary of gadget capabilities: configfs presence, gadget path,
     * available functions, mass_storage support, and UDCs. Never mutates state.
     */
    private suspend fun gadgetCapabilitySummary(): String {
        if (!isRooted) return "skipped (not rooted)"
        return runScriptAsRoot("collect_gadget_diag.sh", listOf("caps")).trim().ifEmpty { "unavailable" }
    }

    /**
     * Read-only SMB/daemon facts for bug reports. The job file is never read:
     * it contains the SMB password. Only counts and the daemon log tail are kept.
     */
    private suspend fun smbCapabilitySummary(): String {
        if (!isRooted) return "skipped (not rooted)"
        return runAsRootForChecking(
            listOf(
                "B=/data/local/tmp/isodroid-smb; echo " +
                    "pidfile=\$( [ -f \$B/smbd.pid ] && echo present || echo none ) " +
                    "loops=\$(wc -l < \$B/loops 2>/dev/null || echo 0) " +
                    "job=\$( [ -f \$B/job.conf ] && echo pending || echo none ) " +
                    "log=\$(tail -n 5 \$B/smbd.log 2>/dev/null | tr '\\n' '|' | cut -c1-500)"
            )
        ).trim().ifEmpty { "unavailable" }
    }

    /** Extra device/kernel/USB details useful in bug reports (read-only). */
    private suspend fun usbSystemProperties(): String {
        val keys = listOf(
            "sys.usb.config",
            "sys.usb.state",
            "sys.usb.controller",
            "persist.sys.usb.config",
            "ro.boot.usbcontroller",
            "ro.serialno",
            "ro.boot.serialno",
            "ro.product.manufacturer",
            "ro.product.model",
            "ro.product.device",
            "ro.build.fingerprint",
            "ro.boot.selinux",
        )
        val props = keys.map { k -> "$k=${getSystemProp(k)}" }
        val selinux = if (isRooted) runAsRootForChecking(listOf("getenforce 2>/dev/null || echo unknown")).trim().ifEmpty { "unknown" } else "skipped (not rooted)"
        return (props + "selinux=$selinux").joinToString(" ")
    }

    private fun getSystemProp(key: String): String = try {
        val p = Runtime.getRuntime().exec(arrayOf("getprop", key))
        val v = p.inputStream.bufferedReader().readText().trim()
        p.waitFor()
        v.ifEmpty { "(empty)" }
    } catch (_: Exception) {
        "(unavailable)"
    }

    private suspend fun kernelModuleSummary(): String {
        if (!isRooted) return "skipped (not rooted)"
        return runScriptAsRoot("collect_gadget_diag.sh", listOf("modules")).trim().ifEmpty { "unavailable" }
    }

    /** Detailed gadget/LUN/UDC snapshot (read-only). */
    private suspend fun gadgetDetailSummary(): String {
        if (!isRooted) return "skipped (not rooted)"
        return runScriptAsRoot("collect_gadget_diag.sh", listOf("detail")).trim().ifEmpty { "unavailable" }
    }

    /**
     * Logs extra read-only context after a failure so bug reports show why a
     * specific action failed (capabilities, UDC/link state, recent dmesg).
     */
    private suspend fun logFailureContext(operation: String) {
        if (!isRooted) return
        IsoLog.w("failureContext($operation): ${linkStatus()}")
        IsoLog.w("failureContext($operation): caps=${gadgetCapabilitySummary()}")
        val dmesg = runAsRootForChecking(
            listOf("dmesg 2>/dev/null | grep -iE 'mass_storage|usb_f_mass|configfs|gadget|udc|function' | tail -n 20 | tr '\\n' '|' | cut -c1-800")
        ).trim()
        IsoLog.w("failureContext($operation): dmesg=${dmesg.ifEmpty { "none" }}")
    }

    /** Kernel release string, or "unknown" when it cannot be read. */
    private suspend fun unameRelease(): String =
        runAsRootForChecking(listOf("uname -r")).trim().ifEmpty { "unknown" }

    /** Full uname line for bug reports. */
    private suspend fun unameAll(): String {
        val all = runAsRootForChecking(listOf("uname -a 2>/dev/null || uname -r 2>/dev/null || echo unknown")).trim()
        return all.ifEmpty { "unknown" }
    }

    /**
     * One-line description of the USB link: where ConfigFS is mounted, which
     * UDC controllers exist, and what state each is in.
     *
     * The state is what separates "the gadget is bound" from "the host actually
     * enumerated it": the app's own status check only proves the first, so a
     * gadget that is up but invisible to the PC looks identical without it.
     * `configured` means the host finished enumeration; anything else means the
     * drive will not show up yet.
     *
     * Deliberately a single command producing a single line: runAsRootForChecking
     * returns only the last non-empty line, so emitting two echo lines would
     * silently drop the first one.
     */
    private suspend fun linkStatus(): String {
        val out = runAsRootForChecking(
            listOf(
                "echo cfg=\$( [ -d /sys/kernel/config/usb_gadget ] && echo /sys/kernel/config" +
                        " || { [ -d /config/usb_gadget ] && echo /config || echo none; } )" +
                        " udc=\$(ls -1 /sys/class/udc 2>/dev/null | tr '\\n' ',')" +
                        " state=\$(cat /sys/class/udc/*/state 2>/dev/null | tr '\\n' ',')"
            )
        ).trim()
        return out.ifEmpty { "unknown" }
    }

    /**
     * Runs one of the SMB scripts from assets/scripts as root.
     * @return The script's trailing status line ("Success", "Running", "Error: ...")
     */
    suspend fun runSmbScript(scriptName: String, args: List<String> = emptyList()): String {
        if (!isRooted) return "Error: Device is not rooted"
        // Bounded: a su/daemon that never closes the pipe must not hang the UI lock forever.
        val result = resultLine(runScriptAsRoot(scriptName, args, timeoutMs = SMB_SCRIPT_TIMEOUT_MS))
        // SMB failures used to be a bare "Error: ..." with no daemon context.
        if (result.startsWith("Error")) logSmbFailureContext(scriptName)
        return result
    }

    /**
     * Runs one of the netboot scripts from assets/scripts as root.
     * @return The script's trailing status line ("Success", "Error: ...")
     */
    suspend fun runNetbootScript(scriptName: String, args: List<String> = emptyList()): String {
        if (!isRooted) return "Error: Device is not rooted"
        return resultLine(runScriptAsRoot(scriptName, args, timeoutMs = NETBOOT_SCRIPT_TIMEOUT_MS))
    }

    /**
     * Read-only SMB context after a failed script: pid/liveness, port state,
     * leftover loop mounts and the tail of the daemon log (the daemon writes
     * there, not to stdout). One shell line because runAsRootForChecking only
     * returns its last line. Never prints the job file: it holds the password.
     */
    private suspend fun logSmbFailureContext(operation: String) {
        if (!isRooted) return
        val facts = runAsRootForChecking(
            listOf(
                "B=/data/local/tmp/isodroid-smb; P=\$(cat \$B/smbd.pid 2>/dev/null || echo); " +
                    "echo smb pid=\${P:-none} alive=\$([ -n \"\$P\" ] && [ -d /proc/\$P ] && echo yes || echo no) " +
                    "listen445=\$(grep -qi ':01BD ' /proc/net/tcp /proc/net/tcp6 2>/dev/null && echo yes || echo no) " +
                    "loops=\$(wc -l < \$B/loops 2>/dev/null || echo 0) " +
                    "log=\$(tail -n 5 \$B/smbd.log 2>/dev/null | tr '\\n' '|' | cut -c1-500)"
            )
        ).trim()
        IsoLog.w("failureContext($operation): ${facts.ifEmpty { "unavailable" }}")
    }

    /**
     * Loads and executes as root a script from the assets folder
     * @param scriptName The name of the script file in assets/scripts/
     * @param args List of arguments to pass to the script
     * @return The output from the script execution
     */
    private suspend fun runScriptAsRoot(
        scriptName: String,
        args: List<String> = emptyList(),
        timeoutMs: Long? = null
    ): String = withContext(Dispatchers.IO) {
        var output: String
        var watchdog: kotlinx.coroutines.Job? = null
        var timedOut = false
        val startedAt = SystemClock.elapsedRealtime()
        try {
            // Read the script content from assets
            val scriptContent = appContext.assets.open("scripts/$scriptName").bufferedReader().readText().replace("\r\n", "\n")

            // Inject shared gadget helpers to avoid duplicated shell logic.
            val fullContent = if (scriptName == "gadget_common.sh") {
                scriptContent
            } else {
                val common = try {
                    appContext.assets.open("scripts/gadget_common.sh").bufferedReader().readText().replace("\r\n", "\n")
                } catch (_: Exception) {
                    ""
                }
                common + "\n" + scriptContent
            }

            // Create a temporary file for the script
            val tempScript = java.io.File.createTempFile("temp_script_", ".sh", appContext.cacheDir)
            tempScript.writeText(fullContent)
            tempScript.setExecutable(true)

            // Keep the script path as its own argv[0]; joining it with a
            // pre-quoted arg string would glue them together into one token.
            // Redirect stderr into stdout so ordering is preserved and stderr
            // diagnostics never "win" as the trailing status line.
            val fullCommand = (listOf(tempScript.absolutePath) + args)
                .joinToString(" ") { shellQuote(it) } + " 2>&1"

            IsoLog.d(
                "script $scriptName: start ${scriptFingerprint(fullContent)} " +
                        "args=${args.joinToString(prefix = "[", postfix = "]")} " +
                        "rooted=$isRooted maxDevices=${getMaxDevices()}"
            )

            val process = Runtime.getRuntime().exec(arrayOf("su", "-c", fullCommand))
            // Nothing is ever written to the script's stdin; closing it keeps background
            // children from inheriting an open pipe.
            try { process.outputStream.close() } catch (_: Exception) {}
            if (timeoutMs != null) {
                watchdog = kotlinx.coroutines.CoroutineScope(Dispatchers.Default).launch {
                    delay(timeoutMs)
                    timedOut = true
                    process.destroyForcibly() // closes the pipes, so the reads below return
                }
            }

            val reader = BufferedReader(InputStreamReader(process.inputStream))
            val errorReader = BufferedReader(InputStreamReader(process.errorStream))
            val outputBuilder = StringBuilder()

            // Read standard output using useLines to prevent infinite blocking
            reader.useLines { lines ->
                lines.forEach { line ->
                    outputBuilder.appendLine(line)
                }
            }

            // Read error output if any using useLines to prevent infinite blocking
            errorReader.useLines { lines ->
                lines.forEach { line ->
                    outputBuilder.appendLine(line)
                }
            }

            process.waitFor()
            val exitCode = process.exitValue()
            watchdog?.cancel()

            // Clean up the temporary file
            tempScript.delete()

            output = outputBuilder.toString().trim()
            if (timedOut) {
                IsoLog.w("script $scriptName: timed out after ${timeoutMs}ms")
                output = "Error: $scriptName timed out"
            }

            IsoLog.d("script $scriptName: end exit=$exitCode tookMs=${SystemClock.elapsedRealtime() - startedAt}")
            IsoLog.block("script $scriptName", output)
        } catch (e: Exception) {
            watchdog?.cancel()
            IsoLog.e("script $scriptName: threw after ${SystemClock.elapsedRealtime() - startedAt}ms", e)
            e.printStackTrace()
            output = "Error: Could not execute script - ${e.message}"
        }

        output
    }
}