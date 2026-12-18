package com.rodrig20.isodroid.network

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHostState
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.rodrig20.isodroid.PreferenceRow
import com.rodrig20.isodroid.SectionHeader
import com.rodrig20.isodroid.manager.RootManager
import kotlinx.coroutines.launch

/**
 * SMB login settings. Share management is handled from the main list.
 */
@Composable
fun SmbSettingsSection(
    rootManager: RootManager,
    snackbarHostState: SnackbarHostState
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings = remember { SmbSettingsRepository(context) }
    val manager = remember { SmbManager(context, rootManager) }

    val config by settings.configFlow.collectAsState(initial = SmbConfig())

    var running by remember { mutableStateOf(false) }
    var showLogin by remember { mutableStateOf(false) }
    var dialogUser by remember { mutableStateOf("") }
    var dialogPass by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        settings.ensureCredentials()
        running = manager.isRunning()
    }

    suspend fun startServer(cfg: SmbConfig) {
        val result = manager.start(cfg)
        running = result == "Success"
        if (!running) snackbarHostState.showSnackbar(result)
    }

    val loginSummary = if (config.isGuest) {
        "Guest access (user \"Guest\"). Windows 10/11 usually refuses it"
    } else {
        "User: ${config.username} · Password: ${config.password}"
    }
    val hasWritableShare = config.shares.any { !it.readOnly }

    SectionHeader("Network sharing (SMB)")
    PreferenceRow(
        icon = Icons.Default.Lock,
        title = "Login",
        summary = loginSummary + if (config.isGuest && hasWritableShare) " · anyone on the network can write" else "",
        onClick = {
            dialogUser = config.username
            dialogPass = config.password
            showPassword = false
            showLogin = true
        }
    )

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
                        supportingText = {
                            Text("Windows needs a password. Empty = guest, which Windows usually blocks")
                        },
                        visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(onClick = { showPassword = !showPassword }) {
                                Icon(
                                    imageVector = if (showPassword) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                    contentDescription = if (showPassword) "Hide password" else "Show password"
                                )
                            }
                        },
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
