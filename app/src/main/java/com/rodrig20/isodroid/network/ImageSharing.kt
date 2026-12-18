@file:OptIn(InternalSerializationApi::class)

package com.rodrig20.isodroid.network

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import android.content.Context
import com.rodrig20.isodroid.manager.RootManager
import com.rodrig20.isodroid.models.DiskItem
import com.rodrig20.isodroid.util.IsoLog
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

    private companion object {
        // Partilhados por todas as instâncias: os pedidos ficam em fila em vez de bloquear a UI.
        val configLock = Mutex()   // rápido: editar a lista de shares
        val serverLock = Mutex()   // lento: (re)iniciar o servidor SMB
        var lastApplied: List<SmbShare>? = null
    }

    /** Returns null on success, or an error message to show to the person. */
    suspend fun setShared(item: DiskItem, shared: Boolean): String? {
        val path = item.smbSharePath() ?: run {
            IsoLog.w("smb share: rejected, item has no path (name=${item.name.ifEmpty { "unnamed" }})")
            return "Error: Path unknown"
        }
        val shareType = item.smbShareType()
        val action = if (shared) "add" else "remove"
        IsoLog.i("smb share: $action type=$shareType name=${item.name}")
        if (shared) settings.ensureCredentials()

        // 1) Rápido: atualiza a lista já, para o switch mudar logo.
        configLock.withLock {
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
            IsoLog.i("smb share: queued $action name=${item.name} total=${shares.size}")
        }

        // 2) Lento: aplica ao servidor, um de cada vez. Lê a lista mais recente,
        //    por isso mudanças feitas enquanto esperava já vão incluídas.
        return serverLock.withLock {
            val config = settings.configFlow.first()
            val running = manager.isRunning()

            if (config.shares.isEmpty()) {
                IsoLog.i("smb apply: no shares left, stopping server (running=$running)")
                if (running) manager.stop()
                lastApplied = null
                return@withLock null
            }
            if (!shared && !running) {
                IsoLog.d("smb apply: skipped, server already stopped")
                return@withLock null
            }
            // Já aplicado por um pedido anterior da fila: não reiniciar outra vez.
            if (running && lastApplied == config.shares) {
                IsoLog.d("smb apply: skipped, config already applied (shares=${config.shares.size})")
                return@withLock null
            }

            // Sem manager.stop() antes: o smb_start.sh já pára a instância anterior.
            IsoLog.i("smb apply: restart shares=${config.shares.size} running=$running")
            val result = manager.start(config)
            if (result == "Success") {
                lastApplied = config.shares
                IsoLog.i("smb apply: applied shares=${config.shares.size}")
                return@withLock null
            }

            lastApplied = null
            IsoLog.w("smb apply: start failed ($result)")
            if (shared) {
                // Desfaz só esta share (sem mexer nas que outros toggles tenham adicionado).
                configLock.withLock {
                    val cur = settings.configFlow.first()
                    settings.setShares(cur.shares.filterNot { it.type == shareType && it.path == path })
                }
                val rest = settings.configFlow.first()
                if (running && rest.shares.isNotEmpty()) {
                    val restored = manager.start(rest)
                    IsoLog.i("smb apply: restored shares=${rest.shares.size} -> $restored")
                    if (restored == "Success") lastApplied = rest.shares
                } else {
                    IsoLog.w("smb apply: rollback left shares=${rest.shares.size} running=$running")
                }
            }
            result
        }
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
