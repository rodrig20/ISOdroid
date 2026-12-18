@file:OptIn(InternalSerializationApi::class)

package com.rodrig20.isodroid.network

import android.content.Context
import com.rodrig20.isodroid.manager.RootManager
import com.rodrig20.isodroid.models.DiskItem
import kotlinx.coroutines.flow.first
import kotlinx.serialization.InternalSerializationApi
import java.io.File

/** Path of the image file behind this item (Disk mode keeps a folder + fixed image name). */
fun DiskItem.smbImagePath(): String? {
    val resolved = if (mode.equals("Disk", ignoreCase = true)) {
        imageName ?: path?.let { "$it/$name.img" }
    } else {
        path
    }
    return resolved?.takeIf { it.isNotBlank() }
}

/** Path shared over SMB for this item (folder path or image file path). */
fun DiskItem.smbSharePath(): String? = when {
    mode.equals("Folder", ignoreCase = true) -> path?.takeIf { it.isNotBlank() }
    else -> smbImagePath()
}

/** SMB share type for this item. */
fun DiskItem.smbShareType(): String =
    if (mode.equals("Folder", ignoreCase = true)) SmbShare.TYPE_FOLDER else SmbShare.TYPE_IMAGE

/** ISOs/CD-ROM images default to read-only; folders/disks follow the item's own flag. */
fun DiskItem.smbDefaultReadOnly(): Boolean = when {
    mode.equals("Folder", ignoreCase = true) -> effectiveReadOnly()
    !mode.equals("Disk", ignoreCase = true) || cdrom -> true
    else -> effectiveReadOnly()
}

/** True when [path] is already listed as an image share. */
fun SmbConfig.isImageShared(path: String?): Boolean =
    path != null && shares.any { it.type == SmbShare.TYPE_IMAGE && it.path == path }

/** True when [path] is already listed as a share of [type]. */
fun SmbConfig.isSharePresent(path: String?, type: String): Boolean =
    path != null && shares.any { it.type == type && it.path == path }

/**
 * Adds or removes one disk item from the SMB shares and keeps the server in step:
 * sharing starts the server if it is stopped, un-sharing the last share stops it.
 */
class SmbImageSharing(context: Context, rootManager: RootManager) {
    private val settings = SmbSettingsRepository(context)
    private val manager = SmbManager(context, rootManager)

    val configFlow get() = settings.configFlow

    /** Returns null on success, or an error message to show to the person. */
    suspend fun setShared(item: DiskItem, shared: Boolean): String? {
        val path = item.smbSharePath() ?: return "Error: Path unknown"
        val shareType = item.smbShareType()
        if (shared) settings.ensureCredentials()
        val config = settings.configFlow.first()

        val shares = if (shared) {
            if (config.isSharePresent(path, shareType)) config.shares
            else config.shares + SmbShare(
                name = uniqueName(config, item.name.ifEmpty { File(path).name }),
                path = path,
                type = shareType,
                readOnly = item.smbDefaultReadOnly()
            )
        } else {
            config.shares.filterNot { it.type == shareType && it.path == path }
        }
        settings.setShares(shares)

        val running = manager.isRunning()
        if (running) manager.stop()
        if (shares.isEmpty()) return null

        // Sharing turns the server on (like mounting turns the USB gadget on);
        // un-sharing only restarts it if it was already running.
        if (shared || running) {
            val result = manager.start(config.copy(shares = shares))
            if (result != "Success") {
                // Roll the share back so the switch returns to "off" together with the
                // error, instead of showing "on" for a server that never came up.
                if (shared) {
                    settings.setShares(config.shares)
                    // Other shares were serving before this attempt: bring them back.
                    if (running && config.shares.isNotEmpty()) manager.start(config)
                }
                return result
            }
        }
        return null
    }

    private fun uniqueName(config: SmbConfig, base: String): String {
        val clean = SmbShare.sanitizeName(base).ifEmpty { "share" }
        val taken = config.shares.map { it.name.lowercase() }.toSet()
        if (clean.lowercase() !in taken) return clean
        var i = 2
        while ("$clean-$i".lowercase() in taken) i++
        return "$clean-$i"
    }
}
