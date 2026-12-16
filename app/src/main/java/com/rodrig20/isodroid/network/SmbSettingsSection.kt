package com.rodrig20.isodroid.network

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Divider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.rodrig20.isodroid.PreferenceRow
import com.rodrig20.isodroid.SectionHeader
import com.rodrig20.isodroid.data.DiskItemRepository
import com.rodrig20.isodroid.manager.RootManager
import com.rodrig20.isodroid.utils.getRealPathFromTreeUri
import kotlinx.coroutines.launch
import kotlinx.serialization.InternalSerializationApi
import java.io.File

/**
 * "Network sharing (SMB)" block for the Settings screen: on/off switch, the list of
 * shares (phone folders and disk images) and the login (guest or user + password).
 * Changes made while the server runs restart it so they apply at once.
 */
@OptIn(InternalSerializationApi::class)
@Composable
fun SmbSettingsSection(
    rootManager: RootManager,
    snackbarHostState: SnackbarHostState
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings = remember { SmbSettingsRepository(context) }
    val manager = remember { SmbManager(context, rootManager) }
    val diskRepository = remember { DiskItemRepository(context) }

    val config by settings.configFlow.collectAsState(initial = SmbConfig())
    val diskItems by diskRepository.diskItems.collectAsState(initial = emptyList())

    var running by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var addresses by remember { mutableStateOf(emptyList<String>()) }

    var showShares by remember { mutableStateOf(false) }
    var showImagePicker by remember { mutableStateOf(false) }
    var showLogin by remember { mutableStateOf(false) }
    var dialogUser by remember { mutableStateOf("") }
    var dialogPass by remember { mutableStateOf("") }

    LaunchedEffect(Unit) {
        running = manager.isRunning()
        addresses = manager.localAddresses()
    }

    /** Starts the server, reports errors, and refreshes the state shown. */
    suspend fun startServer(cfg: SmbConfig) {
        busy = true
        val result = manager.start(cfg)
        running = result == "Success"
        if (!running) snackbarHostState.showSnackbar(result)
        addresses = manager.localAddresses()
        busy = false
    }

    /** Saves new shares and, if the server runs, restarts it with them. */
    fun saveShares(shares: List<SmbShare>) {
        scope.launch {
            settings.setShares(shares)
            if (running) {
                manager.stop()
                if (shares.isEmpty()) running = false else startServer(config.copy(shares = shares))
            }
        }
    }

    /** Unique share name derived from [base]. */
    fun uniqueName(base: String): String {
        val clean = SmbShare.sanitizeName(base).ifEmpty { "share" }
        val taken = config.shares.map { it.name.lowercase() }.toSet()
        if (clean.lowercase() !in taken) return clean
        var i = 2
        while ("$clean-$i".lowercase() in taken) i++
        return "$clean-$i"
    }

    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val picked = uri ?: return@rememberLauncherForActivityResult
        val path = getRealPathFromTreeUri(context, picked)
        if (path == null) {
            scope.launch { snackbarHostState.showSnackbar("Could not resolve that folder") }
        } else {
            val name = uniqueName(File(path).name.ifEmpty { "storage" })
            saveShares(config.shares + SmbShare(name = name, path = path, type = SmbShare.TYPE_FOLDER, readOnly = true))
        }
    }

    val loginSummary = if (config.isGuest) "Guest access, no password" else "User: ${config.username}"
    val hasWritableShare = config.shares.any { !it.readOnly }

    SectionHeader("Network sharing (SMB)")
    PreferenceRow(
        icon = Icons.Default.Share,
        title = "Share over network",
        summary = when {
            busy -> "Applying change..."
            running -> "Running" + if (addresses.isNotEmpty()) " · " + addresses.joinToString(" · ") { "\\\\$it" } else " · no IP found, connect to Wi-Fi or enable tethering"
            config.shares.isEmpty() -> "Add a share first"
            else -> "Stopped · ${config.shares.size} share${if (config.shares.size != 1) "s" else ""}"
        },
        enabled = rootManager.isRooted && !busy && (running || config.shares.isNotEmpty()),
        trailing = {
            Switch(
                checked = running,
                onCheckedChange = { on ->
                    scope.launch {
                        if (on) {
                            startServer(config)
                        } else {
                            busy = true
                            manager.stop()
                            running = false
                            busy = false
                        }
                    }
                },
                enabled = rootManager.isRooted && !busy && (running || config.shares.isNotEmpty()),
                colors = SwitchDefaults.colors(
                    checkedTrackColor = MaterialTheme.colorScheme.primary,
                    checkedThumbColor = MaterialTheme.colorScheme.onPrimary
                )
            )
        }
    )
    Divider()
    PreferenceRow(
        icon = Icons.Default.Folder,
        title = "Shares",
        summary = if (config.shares.isEmpty()) "Folders and disk images to share"
        else config.shares.joinToString(" · ") { it.name },
        onClick = { showShares = true }
    )
    Divider()
    PreferenceRow(
        icon = Icons.Default.Lock,
        title = "Login",
        summary = loginSummary + if (config.isGuest && hasWritableShare) " · anyone on the network can write" else "",
        onClick = {
            dialogUser = config.username
            dialogPass = config.password
            showLogin = true
        }
    )

    // Share list: toggle read-only, remove, or add a folder / image.
    if (showShares) {
        AlertDialog(
            onDismissRequest = { showShares = false },
            title = { Text("Shares") },
            text = {
                Column(
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.verticalScroll(rememberScrollState())
                ) {
                    if (config.shares.isEmpty()) {
                        Text("No shares yet.", style = MaterialTheme.typography.bodyMedium)
                    }
                    config.shares.forEach { share ->
                        val isoImage = share.type == SmbShare.TYPE_IMAGE &&
                            share.path.endsWith(".iso", ignoreCase = true)
                        Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                            Text(share.name, style = MaterialTheme.typography.bodyLarge)
                            Text(
                                (if (share.type == SmbShare.TYPE_IMAGE) "Image · " else "Folder · ") + share.path,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("Read-only", modifier = Modifier.weight(1f))
                                Switch(
                                    checked = share.readOnly || isoImage,
                                    enabled = !isoImage,
                                    onCheckedChange = { ro ->
                                        saveShares(config.shares.map {
                                            if (it.name == share.name) it.copy(readOnly = ro) else it
                                        })
                                    }
                                )
                                IconButton(onClick = {
                                    saveShares(config.shares.filterNot { it.name == share.name })
                                }) {
                                    Icon(Icons.Default.Delete, contentDescription = "Remove share")
                                }
                            }
                        }
                        Divider()
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = { showImagePicker = true }) { Text("Add image") }
                        TextButton(onClick = { pickFolder.launch(null) }) { Text("Add folder") }
                    }
                    Text(
                        "An image can only be shared while it is not mounted over USB. " +
                            "Never write to the same image from both sides.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = { TextButton(onClick = { showShares = false }) { Text("Done") } }
        )
    }

    // Pick one of the images already in the app's list.
    if (showImagePicker) {
        AlertDialog(
            onDismissRequest = { showImagePicker = false },
            title = { Text("Add image") },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    if (diskItems.isEmpty()) Text("No images in the app yet.")
                    diskItems.forEach { item ->
                        val imagePath = if (item.mode.equals("Disk", ignoreCase = true)) {
                            item.imageName ?: item.path?.let { "$it/${item.name}.img" }
                        } else item.path
                        val usable = !item.isActive && !imagePath.isNullOrBlank()
                        // Outlined card so each image reads as a tappable button.
                        val cardShape = RoundedCornerShape(12.dp)
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp)
                                .clip(cardShape)
                                .border(
                                    width = 1.dp,
                                    color = MaterialTheme.colorScheme.outline.copy(alpha = if (usable) 1f else 0.38f),
                                    shape = cardShape
                                )
                        ) {
                        PreferenceRow(
                            title = item.name.ifEmpty { "Image" },
                            summary = if (item.isActive) "In use over USB, eject it first" else imagePath,
                            enabled = usable,
                            onClick = {
                                val path = imagePath ?: return@PreferenceRow
                                val iso = !item.mode.equals("Disk", ignoreCase = true) || item.cdrom
                                // Keep the home list in step: this image is now a network item.
                                scope.launch { diskRepository.updateDiskItem(item.copy(network = true)) }
                                saveShares(
                                    config.shares + SmbShare(
                                        name = uniqueName(item.name.ifEmpty { File(path).nameWithoutExtension }),
                                        path = path,
                                        type = SmbShare.TYPE_IMAGE,
                                        readOnly = iso || item.effectiveReadOnly()
                                    )
                                )
                                showImagePicker = false
                            }
                        )
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showImagePicker = false }) { Text("Close") } }
        )
    }

    // Login: empty password = guest access.
    if (showLogin) {
        AlertDialog(
            onDismissRequest = { showLogin = false },
            title = { Text("Login") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = dialogUser,
                        onValueChange = { dialogUser = it },
                        label = { Text("Username") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = dialogPass,
                        onValueChange = { dialogPass = it },
                        label = { Text("Password") },
                        supportingText = { Text("Leave empty for guest access (no login)") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    showLogin = false
                    scope.launch {
                        settings.setCredentials(dialogUser, dialogPass)
                        if (running) {
                            manager.stop()
                            startServer(
                                config.copy(
                                    username = dialogUser.ifBlank { SmbConfig.DEFAULT_USER },
                                    password = dialogPass
                                )
                            )
                        }
                    }
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { showLogin = false }) { Text("Cancel") } }
        )
    }
}
