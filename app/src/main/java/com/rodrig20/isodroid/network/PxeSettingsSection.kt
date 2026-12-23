package com.rodrig20.isodroid.network

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.rodrig20.isodroid.PreferenceRow
import com.rodrig20.isodroid.SectionHeader
import com.rodrig20.isodroid.data.DiskItemRepository
import com.rodrig20.isodroid.manager.RootManager
import com.rodrig20.isodroid.tr
import kotlinx.coroutines.launch
import kotlinx.serialization.InternalSerializationApi
import java.io.File

/**
 * Network boot server settings: the phone hands out one image over the local
 * network, other computers boot it from their network boot entry.
 */
@OptIn(InternalSerializationApi::class)
@Composable
fun PxeSettingsSection(
    rootManager: RootManager,
    snackbarHostState: androidx.compose.material3.SnackbarHostState
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val server = remember { PxeServer(context, rootManager) }
    val repository = remember { DiskItemRepository(context) }
    val items by repository.diskItems.collectAsState(initial = emptyList())

    var running by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<PxeServer.Entry?>(null) }
    var showPicker by remember { mutableStateOf(false) }
    var address by remember { mutableStateOf("") }

    // Only real files can be served; a folder is not an image.
    val candidates = items.mapNotNull { item ->
        val path = item.imageName?.takeIf { it.isNotBlank() } ?: item.path
        if (path.isNullOrBlank()) return@mapNotNull null
        if (item.mode.equals("Folder", ignoreCase = true)) return@mapNotNull null
        PxeServer.Entry(item.name.ifBlank { File(path).name }, path)
    }

    LaunchedEffect(Unit) {
        running = server.isRunning()
        address = server.localAddress()
    }

    SectionHeader(tr("Network boot server"))
    PreferenceRow(
        icon = Icons.Default.Wifi,
        title = tr("Image to serve"),
        summary = selected?.let { "${it.name} - ${it.path}" } ?: tr("No image selected"),
        enabled = !busy,
        onClick = { showPicker = true }
    )
    PreferenceRow(
        icon = if (running) Icons.Default.Stop else Icons.Default.PlayArrow,
        title = if (running) tr("Stop network boot") else tr("Start network boot"),
        summary = when {
            running -> tr("Running. Boot from the network on the other computer.")
            address.isBlank() -> tr("The phone has to be on Wi-Fi")
            else -> tr("Serves over the local network")
        },
        enabled = !busy && (running || selected != null),
        onClick = {
            scope.launch {
                busy = true
                val result = if (running) {
                    server.stop()
                } else {
                    val entry = selected
                    if (entry == null) "Error: Pick an image first" else server.start(entry)
                }
                running = result == "Success"
                if (!running) snackbarHostState.showSnackbar(result)
                address = server.localAddress()
                busy = false
            }
        }
    )
    if (running && address.isNotBlank()) {
        PreferenceRow(
            title = tr("Boot URL"),
            summary = server.bootUrl(),
            onClick = {}
        )
    }

    if (showPicker) {
        AlertDialog(
            onDismissRequest = { showPicker = false },
            title = { Text(tr("Image to serve")) },
            text = {
                Column(modifier = Modifier.fillMaxWidth()) {
                    if (candidates.isEmpty()) {
                        Text(tr("Add an ISO or disk image to the list first."))
                    }
                    candidates.forEach { entry ->
                        Text(
                            text = entry.name,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    selected = entry
                                    showPicker = false
                                }
                                .padding(vertical = 12.dp)
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showPicker = false }) { Text(tr("Cancel")) }
            }
        )
    }
}
