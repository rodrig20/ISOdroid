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

/** ISOs and CD-ROM images are always shared read-only; otherwise follow the item's own flag. */
fun DiskItem.smbDefaultReadOnly(): Boolean =
    !mode.equals("Disk", ignoreCase = true) || cdrom || effectiveReadOnly()

/** True when [path] is already listed as an image share. */
fun SmbConfig.isImageShared(path: String?): Boolean =
    path != null && shares.any { it.type == SmbShare.TYPE_IMAGE && it.path == path }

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
        val path = item.smbImagePath() ?: return "Error: Image path unknown"
        val config = settings.configFlow.first()

        val shares = if (shared) {
            if (config.isImageShared(path)) config.shares
            else config.shares + SmbShare(
                name = uniqueName(config, item.name.ifEmpty { File(path).nameWithoutExtension }),
                path = path,
                type = SmbShare.TYPE_IMAGE,
                readOnly = item.smbDefaultReadOnly()
            )
        } else {
            config.shares.filterNot { it.type == SmbShare.TYPE_IMAGE && it.path == path }
        }
        settings.setShares(shares)

        val running = manager.isRunning()
        if (running) manager.stop()
        if (shares.isEmpty()) return null

        // Sharing turns the server on (like mounting turns the USB gadget on);
        // un-sharing only restarts it if it was already running.
        if (shared || running) {
            val result = manager.start(config.copy(shares = shares))
            if (result != "Success") return result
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
