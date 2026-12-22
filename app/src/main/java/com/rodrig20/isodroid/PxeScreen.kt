package com.rodrig20.isodroid

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.rodrig20.isodroid.manager.RootManager
import com.rodrig20.isodroid.network.PxeConfig
import com.rodrig20.isodroid.network.PxeKeepAliveService
import com.rodrig20.isodroid.network.PxeServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * PXE server page, laid out to fit one screen without vertical scrolling.
 * Backed by the Rust netboot helper shipped in jniLibs.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PxeScreen(rootManager: RootManager) {
    val context = LocalContext.current
    val server = remember { PxeServer(context, rootManager) }
    val saved = remember { server.loadConfig() }
    val ifaces = remember { server.interfaces() }

    var selectedIface by remember { mutableStateOf(saved.iface.ifBlank { ifaces.firstOrNull()?.name ?: "" }) }
    var mode by remember { mutableStateOf(saved.mode) }
    var httpPort by remember { mutableStateOf(saved.httpPort.toString()) }
    var bootFile by remember { mutableStateOf(saved.bootFile) }
    var script by remember { mutableStateOf(saved.script) }
    var running by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var ifaceMenu by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var files by remember { mutableStateOf(server.bootFiles()) }
    var scriptDialog by remember { mutableStateOf(false) }
    var scriptDraft by remember { mutableStateOf("") }
    var logDialog by remember { mutableStateOf(false) }
    var logText by remember { mutableStateOf("") }
    var diagMode by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    val notifPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* The foreground service still starts; only the shade entry may be hidden. */ }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch(Dispatchers.IO) {
                val name = server.addBootFile(uri)
                files = server.bootFiles()
                status = if (name != null) "${tr("Imported")}: $name" else tr("Import failed")
                if (name != null) bootFile = name
            }
        }
    }

    fun currentConfig(): PxeConfig = saved.copy(
        iface = selectedIface,
        mode = mode,
        httpPort = httpPort.toIntOrNull()?.coerceIn(1, 65535) ?: 8080,
        bootFile = bootFile,
        script = script
    )

    LaunchedEffect(Unit) {
        running = server.isRunning()
        status = server.logTail()
    }

    // Keep the display on while the server runs. With the screen dark the
    // Wi-Fi firmware filters broadcast frames, and the DHCP DISCOVER of a
    // booting PC is exactly such a broadcast - the daemon would then sit
    // in "Ready ..." forever without ever seeing a client.
    DisposableEffect(running) {
        val activity = context as? Activity
        if (running) {
            activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }
    LaunchedEffect(Unit) {
        while (isActive) {
            delay(4000)
            val r = server.isRunning()
            val tail = server.logTail()
            running = r
            status = tail
            // Do not leave the wake/wifi locks held if the daemon died.
            if (!r) PxeKeepAliveService.stop(context)
        }
    }

    if (logDialog) {
        AlertDialog(
            onDismissRequest = { logDialog = false },
            title = { Text(tr(if (diagMode) "Diagnostics" else "Server log")) },
            text = {
                Text(
                    text = logText,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(400.dp)
                        .verticalScroll(rememberScrollState())
                )
            },
            confirmButton = {
                TextButton(onClick = { logDialog = false }) { Text(tr("Done")) }
            },
            dismissButton = {
                TextButton(onClick = {
                    scope.launch(Dispatchers.IO) {
                        logText = if (diagMode) server.diagnostics() else server.logFull()
                    }
                }) { Text(tr("Refresh")) }
            }
        )
    }

    if (scriptDialog) {
        // Full screen: the script is long and the inline box was too small
        // to work with.
        Dialog(
            onDismissRequest = { scriptDialog = false },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Surface(
                modifier = Modifier.fillMaxSize(),
                color = MaterialTheme.colorScheme.background
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .statusBarsPadding()
                        .navigationBarsPadding()
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            tr("iPXE boot script"),
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = { script = scriptDraft; scriptDialog = false }) {
                            Text(tr("Done"))
                        }
                    }
                    OutlinedTextField(
                        value = scriptDraft,
                        onValueChange = { scriptDraft = it },
                        modifier = Modifier.fillMaxSize(),
                        textStyle = MaterialTheme.typography.bodySmall
                    )
                }
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 14.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(
                        if (running) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant
                    )
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = tr(if (running) "PXE running" else "PXE stopped"),
                style = MaterialTheme.typography.labelMedium,
                color = if (running) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (status.isNotBlank()) {
                Spacer(Modifier.width(8.dp))
                Text(
                    text = status.take(160),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    modifier = Modifier.weight(1f)
                )
            } else {
                Spacer(Modifier.weight(1f))
            }
            TextButton(onClick = {
                scope.launch {
                    logText = withContext(Dispatchers.IO) { server.diagnostics() }
                    diagMode = true
                    logDialog = true
                }
            }) { Text(tr("Diagnostics"), style = MaterialTheme.typography.labelSmall) }
            TextButton(onClick = {
                scope.launch {
                    logText = withContext(Dispatchers.IO) { server.logFull() }
                    diagMode = false
                    logDialog = true
                }
            }) { Text(tr("View log"), style = MaterialTheme.typography.labelSmall) }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tr("Network interface"), style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
            Box {
                OutlinedButton(onClick = { ifaceMenu = true }, enabled = !busy) {
                    Text(
                        text = if (selectedIface.isBlank()) tr("All interfaces")
                        else ifaces.firstOrNull { it.name == selectedIface }?.let { "${it.name} · ${it.label}" }
                            ?: tr("No network interface found"),
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1
                    )
                }
                DropdownMenu(expanded = ifaceMenu, onDismissRequest = { ifaceMenu = false }) {
                    DropdownMenuItem(
                        text = { Text("${tr("All interfaces")} · wlan / rndis / rmnet", style = MaterialTheme.typography.bodySmall) },
                        onClick = { selectedIface = ""; ifaceMenu = false }
                    )
                    ifaces.forEach { i ->
                        DropdownMenuItem(
                            text = { Text("${i.name} · ${i.label}", style = MaterialTheme.typography.bodySmall) },
                            onClick = { selectedIface = i.name; ifaceMenu = false }
                        )
                    }
                }
            }
        }

        Text(tr("DHCP mode"), style = MaterialTheme.typography.labelMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = mode == PxeConfig.MODE_PROXY,
                onClick = { mode = PxeConfig.MODE_PROXY },
                label = { Text(tr("ProxyDHCP"), style = MaterialTheme.typography.labelMedium) },
                modifier = Modifier.weight(1f)
            )
            FilterChip(
                selected = mode == PxeConfig.MODE_FULL,
                onClick = { mode = PxeConfig.MODE_FULL },
                label = { Text(tr("Full DHCP"), style = MaterialTheme.typography.labelMedium) },
                modifier = Modifier.weight(1f)
            )
        }
        Text(
            text = tr("The screen stays on while the server runs. If the PC reports PXE-E79 (NBP too big) or PXE-E3A (TFTP too many packets), the boot file does not fit into the option ROM: boot the iPXE loader and let the script fetch the image over HTTP."),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = httpPort,
                onValueChange = { httpPort = it.filter { c -> c.isDigit() }.take(5) },
                label = { Text(tr("HTTP port"), style = MaterialTheme.typography.labelSmall) },
                modifier = Modifier.weight(1f),
                singleLine = true,
                textStyle = MaterialTheme.typography.bodySmall,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
            )
            OutlinedTextField(
                value = bootFile,
                onValueChange = { bootFile = it },
                label = { Text(tr("TFTP boot file"), style = MaterialTheme.typography.labelSmall) },
                placeholder = { Text("auto / ipxe-x86_64.efi", style = MaterialTheme.typography.labelSmall) },
                modifier = Modifier.weight(1.4f),
                singleLine = true,
                textStyle = MaterialTheme.typography.bodySmall
            )
        }
        Text(
            text = tr("Leave blank to pick by client architecture"),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tr("iPXE boot script"), style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
            TextButton(onClick = { script = PxeConfig.DEFAULT_SCRIPT }) {
                Text(tr("Restore default script"), style = MaterialTheme.typography.labelSmall)
            }
            TextButton(onClick = { scriptDraft = script; scriptDialog = true }) {
                Text(tr("Edit script"), style = MaterialTheme.typography.labelSmall)
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tr("Boot files"), style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
            TextButton(onClick = { picker.launch(arrayOf("*/*")) }) {
                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(2.dp))
                Text(tr("Add boot file"), style = MaterialTheme.typography.labelSmall)
            }
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .height(84.dp)
                .verticalScroll(rememberScrollState())
        ) {
            files.forEach { f ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { bootFile = f.name }
                        .padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        f.name,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (f.name == bootFile) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                        maxLines = 1
                    )
                    Text(
                        "${tr(if (f.builtIn) "Built-in" else "Custom")} · ${f.sizeLabel}" +
                            if (f.tooBigForRom) " · ${tr("Too big for an option ROM")}" else "",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (f.tooBigForRom) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (!f.builtIn) {
                        IconButton(
                            onClick = {
                                server.removeBootFile(f.name)
                                files = server.bootFiles()
                                if (bootFile == f.name) bootFile = ""
                            },
                            modifier = Modifier.size(28.dp)
                        ) {
                            Icon(
                                Icons.Default.Close,
                                contentDescription = tr("Remove"),
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }
        }
        Text(
            text = tr("Tap a file to set it as the TFTP boot file"),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = tr("The files are put into the iPXE menu automatically and are booted over HTTP, so a file of any size works."),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = {
                    server.saveConfig(currentConfig())
                    status = tr("Config saved")
                },
                modifier = Modifier.weight(1f),
                enabled = !busy
            ) { Text(tr("Save config"), style = MaterialTheme.typography.labelMedium) }
            Button(
                onClick = {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED
                    ) {
                        notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                    busy = true
                    scope.launch {
                        val cfg = currentConfig()
                        val out = if (running) server.stop() else {
                            server.saveConfig(cfg)
                            server.start(cfg)
                        }
                        val r = server.isRunning()
                        running = r
                        status = out.take(80).ifBlank { server.logTail() }
                        busy = false
                    }
                },
                modifier = Modifier.weight(1f),
                enabled = !busy
            ) { Text(tr(if (running) "Stop PXE" else "Start PXE"), style = MaterialTheme.typography.labelMedium) }
        }
        Spacer(Modifier.height(2.dp))
    }
}
