package com.rodrig20.isodroid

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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.rodrig20.isodroid.manager.RootManager
import com.rodrig20.isodroid.network.PxeConfig
import com.rodrig20.isodroid.network.PxeServer
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private val BOOT_FILES = listOf(
    "ipxe-x86_64.efi" to "1.1 MiB",
    "ipxe-arm64.efi" to "1.1 MiB",
    "undionly.kpxe" to "79 KiB"
)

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
    val scope = rememberCoroutineScope()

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
    LaunchedEffect(Unit) {
        while (isActive) {
            delay(4000)
            val r = server.isRunning()
            val tail = server.logTail()
            running = r
            status = tail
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
                    text = status.take(52),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1
                )
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tr("Network interface"), style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
            Box {
                OutlinedButton(onClick = { ifaceMenu = true }, enabled = !busy) {
                    val i = ifaces.firstOrNull { it.name == selectedIface }
                    Text(
                        text = if (i != null) "${i.name} · ${i.label}" else tr("No network interface found"),
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1
                    )
                }
                DropdownMenu(expanded = ifaceMenu, onDismissRequest = { ifaceMenu = false }) {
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
                placeholder = { Text("autoexec.ipxe", style = MaterialTheme.typography.labelSmall) },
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

        Text(tr("iPXE boot script"), style = MaterialTheme.typography.labelMedium)
        OutlinedTextField(
            value = script,
            onValueChange = { script = it },
            modifier = Modifier.fillMaxWidth().weight(1f),
            textStyle = MaterialTheme.typography.bodySmall,
            minLines = 3
        )

        Text(tr("Boot files"), style = MaterialTheme.typography.labelMedium)
        BOOT_FILES.forEach { (name, size) ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { bootFile = name }
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(name, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                Text(
                    "${tr("Built-in")} · $size",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Text(
            text = tr("Tap a file to set it as the TFTP boot file"),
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
