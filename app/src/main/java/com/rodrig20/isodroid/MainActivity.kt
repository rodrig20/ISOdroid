package com.rodrig20.isodroid

import android.app.Activity
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Lan
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.RadioButtonChecked
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Sort
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import com.google.accompanist.systemuicontroller.rememberSystemUiController
import com.rodrig20.isodroid.data.DiskItemRepository
import com.rodrig20.isodroid.data.SettingsRepository
import com.rodrig20.isodroid.manager.RootManager
import com.rodrig20.isodroid.models.DiskItem
import com.rodrig20.isodroid.network.SmbConfig
import com.rodrig20.isodroid.network.SmbImageSharing
import com.rodrig20.isodroid.network.SmbManager
import com.rodrig20.isodroid.network.isSharePresent
import com.rodrig20.isodroid.network.smbSharePath
import com.rodrig20.isodroid.network.smbShareType
import com.rodrig20.isodroid.ui.theme.ISOdroidTheme
import com.rodrig20.isodroid.util.IsoLog
import com.rodrig20.isodroid.utils.getDisplayName
import com.rodrig20.isodroid.utils.getRealPathFromTreeUri
import com.rodrig20.isodroid.utils.getRealPathFromURI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.InternalSerializationApi


/**
 * Copies a content URI into app-private storage so the root scripts can read it.
 * Only used after explicit user confirmation when no local path can be resolved.
 */
private suspend fun copyUriToAppStorage(context: Context, uri: Uri, displayName: String?): String? =
    withContext(Dispatchers.IO) {
        try {
            val rawName = displayName?.takeIf { it.isNotBlank() }
                ?: "image_${System.currentTimeMillis()}.iso"
            val safeName = java.io.File(rawName).name
            val dir = java.io.File(context.filesDir, "images").apply { mkdirs() }
            val out = java.io.File(dir, safeName)
            context.contentResolver.openInputStream(uri)?.use { input ->
                out.outputStream().use { output -> input.copyTo(output) }
            } ?: return@withContext null
            out.absolutePath
        } catch (_: Exception) {
            null
        }
    }

// Screen navigation sealed class to handle different screens in the app
sealed class Screen {
    object Home : Screen()
    object Settings : Screen()
}

/**
 * Main activity for the ISOdroid application
 * Handles the initialization of the app and sets the content
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Make content appear under the status bar
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
        } else {
            WindowCompat.setDecorFitsSystemWindows(window, false)
        }

        // Stamp the environment before the first root prompt, so the very first
        // line of any bug report already says which build and kernel produced it.
        logEnvironment(this)

        setContent {
            ISOdroidTheme {
                App()
            }
        }
    }
}

/**
 * Logs the app version and the kernel/ROM details that decide whether the USB
 * gadget works at all. Everything here goes straight into a bug report, so a
 * user only has to send `adb logcat` instead of being asked for each value.
 *
 * Called before the first root prompt, so it must not touch `su`.
 */
private fun logEnvironment(context: Context) {
    val version = runCatching {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(context.packageName, 0).versionName
    }.getOrNull() ?: "unknown"
    IsoLog.i(
        "ISOdroid version=$version sdk=${Build.VERSION.SDK_INT} " +
                "release=${Build.VERSION.RELEASE} model=${Build.MODEL} " +
                "device=${Build.DEVICE} brand=${Build.BRAND}"
    )
    IsoLog.i("firmware=${Build.FINGERPRINT}")
}

/**
 * Main App composable that handles the application lifecycle and navigation
 * Manages app state, root checks, and screen navigation
 */
@OptIn(InternalSerializationApi::class)
@Composable
fun App() {
    // State management for app navigation and state
    var currentScreen by remember { mutableStateOf<Screen>(Screen.Home) }
    val context = LocalContext.current
    val settingsRepository = remember { SettingsRepository(context) }
    val diskItemRepository = remember { DiskItemRepository(context) }
    // Observe maximum devices setting from data store
    val maxDevices by settingsRepository.maxDevicesFlow.collectAsState(initial = 15)
    val rootManager = remember { RootManager(context) }
    // Observe app enabled state from root manager
    val isAppEnabled by rootManager.isAppEnabledFlow.collectAsState()
    var isRooted by remember { mutableStateOf(false) }
    var isLoading by remember { mutableStateOf(true) }
    val coroutineScope = rememberCoroutineScope()

    // System UI controller to manage status bar and navigation bar colors
    val systemUiController = rememberSystemUiController()
    val isDarkTheme = isSystemInDarkTheme()

    // Update status bar and navigation bar colors when theme changes
    LaunchedEffect(isDarkTheme) {
        // Get the current theme background color
        val backgroundColor = if (isDarkTheme) {
            com.rodrig20.isodroid.ui.theme.md_theme_dark_background
        } else {
            com.rodrig20.isodroid.ui.theme.md_theme_light_background
        }

        // Apply status bar color to match background
        systemUiController.setStatusBarColor(
            color = backgroundColor,
            darkIcons = !isDarkTheme // Use dark icons for light theme, light icons for dark theme
        )

        // Apply navigation bar color to match surface
        val surfaceColor = if (isDarkTheme) {
            com.rodrig20.isodroid.ui.theme.md_theme_dark_surface
        } else {
            com.rodrig20.isodroid.ui.theme.md_theme_light_surface
        }

        systemUiController.setNavigationBarColor(
            color = surfaceColor,
            darkIcons = !isDarkTheme // Use dark icons for light theme, light icons for dark theme
        )
    }

    // Initialize app when maxDevices changes
    LaunchedEffect(maxDevices) {
        rootManager.setMaxDevicesProvider { maxDevices }
        rootManager.checkRoot()
        isRooted = rootManager.isRooted
        IsoLog.i("root check: isRooted=${rootManager.isRooted}")
        if (rootManager.isRooted) {
            // Once root is granted, capture what makes a device work or not.
            rootManager.logRootEnvironment()
        }
        rootManager.initializeAppState()
        rootManager.getChargingState() // Initialize charging state
        isLoading = false
    }

    // Handle app loading and root status
    if (isLoading) {
        // Show loading indicator while checking root status
        Box(modifier = Modifier.fillMaxSize())
    } else if (!isRooted) {
        // Show not rooted screen if device is not rooted
        NotRootedScreen()
    } else {
        // Render appropriate screen based on navigation state
        // Shared snackbar state so enable/disable errors surface in the UI instead of failing silently.
        val snackbarHostState = remember { SnackbarHostState() }
        // While a turn on/off script runs, block mount/eject actions.
        var isToggling by remember { mutableStateOf(false) }

        // Enables the gadget and surfaces failures in the UI.
        // showSnackbar suspends until the message is dismissed, and never times out while
        // no SnackbarHost is on screen (e.g. in Settings). It is launched on the side so
        // the isToggling lock is never held hostage by a snackbar.
        fun notify(message: String) {
            coroutineScope.launch { snackbarHostState.showSnackbar(message) }
        }

        suspend fun enableGadget(): Boolean {
            val result = rootManager.turnOnApp()
            if (result.startsWith("Error")) {
                notify(result)
                return false
            }
            // "Success:waiting-host" is not an error: the gadget is bound and the
            // mount can proceed. The person can see whether a cable is plugged.
            if (result.contains("waiting-host")) {
                IsoLog.i("gadget on, waiting for host enumeration")
            }
            return true
        }

        // Gadget follows USB shares: on when any USB item is active, off otherwise.
        suspend fun syncGadgetWithUsbItems() {
            val items = diskItemRepository.diskItems.first()
            val anyUsbActive = items.any { !it.network && it.isActive }
            if (anyUsbActive) {
                if (!rootManager.isAppEnabledFlow.value) {
                    IsoLog.i("auto enabling gadget (active USB item present)")
                    enableGadget()
                }
            } else if (rootManager.isAppEnabledFlow.value) {
                IsoLog.i("auto disabling gadget (no active USB items)")
                val result = rootManager.turnOffApp()
                if (result.startsWith("Error")) {
                    notify(result)
                }
            }
        }

        // Reconcile once on load so a stale gadget state doesn't linger.
        LaunchedEffect(isRooted, isLoading) {
            if (!isLoading && isRooted) {
                syncGadgetWithUsbItems()
            }
        }

        when (currentScreen) {
            is Screen.Home -> HomeScreen(
                isAppEnabled = isAppEnabled,
                snackbarHostState = snackbarHostState,
                isToggling = isToggling,
                onSyncGadget = {
                    if (isToggling) return@HomeScreen
                    isToggling = true
                    coroutineScope.launch {
                        try {
                            syncGadgetWithUsbItems()
                        } finally {
                            isToggling = false
                        }
                    }
                },
                rootManager = rootManager,
                onNavigateToSettings = { currentScreen = Screen.Settings }
            )

            is Screen.Settings -> SettingsScreen(
                onNavigateBack = { currentScreen = Screen.Home },
                rootManager = rootManager,
                isAppEnabled = isAppEnabled
            )
        }
    }
}

/**
 * Screen displayed when the device is not rooted
 * Shows a message indicating that root access is required
 */
@Composable
fun NotRootedScreen() {
    val context = LocalContext.current
    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = tr("Root access is required to use this application."),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface, // Explicitly set color
            modifier = Modifier.padding(16.dp)
        )
        Button(onClick = { (context as? Activity)?.finish() }) {
            Text(tr("Exit"))
        }
    }
}

/**
 * Home screen of the application
 * Displays the list of disk items. USB gadget state is automatic: on when any USB item is active.
 */
@OptIn(ExperimentalMaterial3Api::class, InternalSerializationApi::class, ExperimentalFoundationApi::class)
@Composable
fun HomeScreen(
    isAppEnabled: Boolean, // Kept for preview/compat; USB state is driven by active USB items
    rootManager: RootManager, // Manager for root operations
    onNavigateToSettings: () -> Unit, // Callback for navigating to settings
    snackbarHostState: SnackbarHostState = remember { SnackbarHostState() },
    isToggling: Boolean = false, // A gadget on/off script is running
    // Reconciles gadget state with active USB items.
    onSyncGadget: () -> Unit = {}
) {
    val context = LocalContext.current
    val diskItemRepository = remember { DiskItemRepository(context) }
    // Observe disk items from the repository
    val itemList by diskItemRepository.diskItems.collectAsState(initial = emptyList())
    // Network (SMB) sharing: which images are shared, and a lock while the server applies a change.
    val imageSharing = remember { SmbImageSharing(context, rootManager) }
    val smbConfig by imageSharing.configFlow.collectAsState(initial = SmbConfig())
    val smbManager = remember { SmbManager(context, rootManager) }
    // antes: var smbBusy by remember { mutableStateOf(false) }
    var smbBusyCount by remember { mutableStateOf(0) }
    val smbBusy = smbBusyCount > 0
    var smbRunning by remember { mutableStateOf(false) }
    var smbAddresses by remember { mutableStateOf(emptyList<String>()) }
    val isGadgetEnabled by rootManager.isAppEnabledFlow.collectAsState()
    var showDialog by remember { mutableStateOf(false) }
    // Disk item whose FAT32 creation failed for being too small: offer
    // fallback formats (null = no dialog).
    var formatFallbackItem by remember { mutableStateOf<DiskItem?>(null) }
    // Item awaiting remove confirmation (null = no dialog).
    var itemPendingRemove by remember { mutableStateOf<DiskItem?>(null) }
    // Item with open per-LUN settings (null = no dialog).
    var itemPendingConfig by remember { mutableStateOf<DiskItem?>(null) }
    // Checked inside the dialog: also delete the file from storage.
    var deleteFileToo by remember(itemPendingRemove) { mutableStateOf(false) }
    val coroutineScope = rememberCoroutineScope()

    LaunchedEffect(smbBusy, smbConfig.shares) {
        smbRunning = smbManager.isRunning()
        smbAddresses = if (smbRunning) smbManager.localAddresses() else emptyList()
    }

    val activeUsbCount = itemList.count { !it.network && it.isActive }
    val activeSmbCount = smbConfig.shares.size

    // Two swipeable home pages: the item list and the PXE server page.
    val pagerState = rememberPagerState(pageCount = { 2 })
    // The list order is user-defined and persisted in the DataStore itself.
    var orderDialog by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            // A compact header: the title and the actions share one row,
            // so the pages below get more room for the actual settings.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .height(44.dp)
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "ISOdroid",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f)
                )
                if (pagerState.currentPage == 0) {
                    IconButton(onClick = { orderDialog = true }) {
                        Icon(
                            Icons.Default.Sort,
                            contentDescription = tr("Custom order"),
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
                IconButton(onClick = onNavigateToSettings) {
                    Icon(
                        Icons.Default.Settings,
                        contentDescription = tr("Settings"),
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        floatingActionButton = {
            if (pagerState.currentPage == 0) {
                FloatingActionButton(onClick = { showDialog = true }) {
                    Icon(Icons.Default.Add, contentDescription = tr("Add Item"))
                }
            }
        }
    ) { paddingValues ->
        Column(modifier = Modifier.padding(paddingValues)) {
            TabRow(
                selectedTabIndex = pagerState.currentPage,
                modifier = Modifier.height(38.dp)
            ) {
                Tab(
                    selected = pagerState.currentPage == 0,
                    onClick = { coroutineScope.launch { pagerState.animateScrollToPage(0) } },
                    text = { Text("USB", style = MaterialTheme.typography.labelLarge) }
                )
                Tab(
                    selected = pagerState.currentPage == 1,
                    onClick = { coroutineScope.launch { pagerState.animateScrollToPage(1) } },
                    text = { Text("PXE", style = MaterialTheme.typography.labelLarge) }
                )
            }
            HorizontalPager(state = pagerState, modifier = Modifier.weight(1f)) { page ->
                if (page == 0) {
                    // Without fillMaxSize the list is measured with the height
                    // of its content and the pager centres it, which leaves a
                    // gap above and below.
                    LazyColumn(modifier = Modifier.fillMaxSize()) {
            item {
                val usbColor =
                    if (isGadgetEnabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                val smbColor =
                    if (smbRunning) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                Column(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Default.Usb,
                            contentDescription = null,
                            tint = usbColor,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "USB ${if (isGadgetEnabled) "已启用" else "未启用"} · 已用 $activeUsbCount 个 LUN",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Default.Lan,
                            contentDescription = null,
                            tint = smbColor,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = buildString {
                                append("SMB ${if (smbRunning) "运行中" else "已停止"} · $activeSmbCount 个共享")
                                if (smbRunning) {
                                    append(" · ")
                                    append(if (smbAddresses.isEmpty()) "无 IP" else smbAddresses.joinToString(", ") {
                                        "smb://${
                                            it.substringBefore(
                                                " ("
                                            )
                                        }"
                                    })
                                }
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            item { SectionHeader(tr("Disk images"), topPadding = 8.dp) }
            if (itemList.isEmpty()) {
                item {
                    PreferenceRow(
                        title = tr("No images yet"),
                        summary = tr("Tap + to add an ISO, disk image, or folder"),
                        enabled = false
                    )
                }
            }
            // Display all disk items in the list
            items(items = itemList, key = { it.id }) { item ->
                // Handle mounting/ejecting of the disk item
                val onToggle = { newItemState: Boolean ->
                    coroutineScope.launch {
                        var updatedItem: DiskItem
                        if (newItemState) {
                            // Ensure gadget is on before mounting a USB item.
                            if (!rootManager.isAppEnabledFlow.value) {
                                val enabled = rootManager.turnOnApp()
                                if (enabled.startsWith("Error")) {
                                    snackbarHostState.showSnackbar(enabled)
                                    return@launch
                                }
                                // "Success:waiting-host" is fine: the gadget is bound,
                                // so mount the item and flip the switch. No snackbar:
                                // showSnackbar suspends until dismissed and would keep
                                // the switch from changing state until then.
                                if (enabled.contains("waiting-host")) {
                                    IsoLog.i("gadget on, waiting for host enumeration")
                                }
                            }
                            // Mount the item if the new state is active
                            val result = rootManager.mountItem(
                                item.path ?: "",
                                item.name,
                                item.mode,
                                readOnly = item.readOnly,
                                cdrom = item.cdrom,
                                imagePath = item.imageName
                            )
                            if (result.startsWith("Success:")) {
                                val lunId = result.substring("Success:".length)
                                updatedItem = item.copy(isActive = true, lunId = lunId)
                                diskItemRepository.updateDiskItem(updatedItem)
                                onSyncGadget()
                            } else {
                                snackbarHostState.showSnackbar(
                                    result.ifBlank { tr("Error: Could not mount item") }
                                )
                                onSyncGadget()
                                return@launch
                            }
                        } else {
                            // Eject the item if the new state is inactive
                            updatedItem = if (item.lunId != null) {
                                val lunId = item.lunId
                                val result = rootManager.ejectItem(lunId)
                                if (result.startsWith("Success:")) {
                                    item.copy(isActive = false, lunId = null)
                                } else {
                                    // Host holds the LUN (PREVENT-ALLOW MEDIUM
                                    // REMOVAL): offer a per-LUN force eject that
                                    // leaves the other LUNs serving.
                                    IsoLog.w("eject blocked on lun=$lunId for ${item.name}, offering force")
                                    val action = snackbarHostState.showSnackbar(
                                        message = result.ifBlank { tr("Error: Could not eject item") },
                                        actionLabel = "Force",
                                        duration = SnackbarDuration.Short
                                    )
                                    if (action == SnackbarResult.ActionPerformed) {
                                        val forceResult = rootManager.forceEjectItem(lunId)
                                        if (forceResult.startsWith("Success:")) {
                                            item.copy(isActive = false, lunId = null)
                                        } else {
                                            snackbarHostState.showSnackbar(
                                                forceResult.ifBlank { tr("Error: Force eject failed") }
                                            )
                                            return@launch
                                        }
                                    } else {
                                        return@launch
                                    }
                                }
                            } else {
                                item.copy(isActive = false, lunId = null)
                            }
                            diskItemRepository.updateDiskItem(updatedItem)
                            onSyncGadget()
                        }
                    }
                }
                val sharing = if (item.network) smbConfig.isSharePresent(
                    item.smbSharePath(),
                    item.smbShareType()
                ) else item.isActive
                val typeIcon = when {
                    item.mode.equals("Folder", ignoreCase = true) -> Icons.Default.Folder
                    item.mode.equals("Disk", ignoreCase = true) -> Icons.Default.Storage
                    else -> Icons.Default.Album
                }
                val transportIcon = if (item.network) Icons.Default.Lan else Icons.Default.Usb
                val iconTint =
                    if (sharing) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                val transportLabel = if (item.network) tr("Network (SMB)") else "USB"
                val summaryText = buildList {
                    val displayPath = when {
                        item.mode.equals("Disk", ignoreCase = true) -> item.imageName ?: item.path
                        else -> item.path
                    }
                    displayPath?.let { fullPath ->
                        val fileName = Uri.parse(fullPath).lastPathSegment?.split("/")?.last() ?: fullPath
                        if (fileName.isNotBlank()) add(fileName)
                    }
                    if (!item.network) {
                        item.lunId?.let { add("LUN $it") }
                    }
                }.joinToString(" · ")
                PreferenceRow(
                    title = item.name.ifBlank { item.mode },
                    summary = summaryText.ifBlank { null },
                    leading = {
                        val statusIcon = when {
                            item.cdrom -> Icons.Default.RadioButtonChecked
                            item.effectiveReadOnly() -> Icons.Default.Lock
                            else -> null
                        }
                        val statusLabel = when {
                            item.cdrom -> "CD-ROM"
                            item.effectiveReadOnly() -> "Read-only"
                            else -> null
                        }
                        Box(modifier = Modifier.size(32.dp), contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = typeIcon,
                                contentDescription = item.mode,
                                tint = iconTint,
                                modifier = Modifier
                                    .size(24.dp)
                                    .align(Alignment.TopStart)
                            )
                            Icon(
                                imageVector = transportIcon,
                                contentDescription = transportLabel,
                                tint = iconTint,
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .size(14.dp)
                                    .background(MaterialTheme.colorScheme.surface, CircleShape)
                                    .padding(1.dp)
                            )
                            if (statusIcon != null) {
                                Icon(
                                    imageVector = statusIcon,
                                    contentDescription = statusLabel,
                                    tint = iconTint,
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .offset(y = (-3).dp)
                                        .size(14.dp)
                                        .background(MaterialTheme.colorScheme.surface, CircleShape)
                                        .padding(1.dp)
                                )
                            }
                        }
                    },
                    trailing = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            // Per-LUN settings (display name, read-only, CD-ROM).
                            IconButton(
                                onClick = { itemPendingConfig = item },
                                enabled = !item.isActive && !sharing
                            ) {
                                Icon(Icons.Default.Edit, contentDescription = tr("Edit"))
                            }
                            // Remove opens a confirmation: list only, or list + file
                            // Needs no gadget (list edit, root rm); only blocked
                            IconButton(
                                onClick = { itemPendingRemove = item },
                                enabled = !item.isActive && !sharing
                            ) {
                                Icon(Icons.Default.Delete, contentDescription = tr("Remove"))
                            }
                            // Only says whether the image is being shared or not;
                            // the method (USB or network) is chosen in Edit.
                            Switch(
                                checked = sharing,
                                onCheckedChange = { on ->
                                    if (item.network) {
                                        coroutineScope.launch {
                                            smbBusyCount++
                                            val error = try {
                                                withTimeout(120_000) { imageSharing.setShared(item, on) }
                                            } catch (_: TimeoutCancellationException) {
                                                tr("Error: SMB server did not respond")
                                            } catch (e: CancellationException) {
                                                throw e
                                            } catch (e: Exception) {
                                                "Error: ${e.message ?: "SMB sharing failed"}"
                                            } finally {
                                                smbBusyCount--
                                            }
                                            if (error != null) snackbarHostState.showSnackbar(error)
                                        }
                                    } else {
                                        onToggle(on)
                                    }
                                },
                                // Enabled even with the gadget off: mounting
                                // turns the gadget on automatically.
                                // SMB rows only wait on the SMB lock; the USB gadget lock
                                // must not freeze them (and vice versa).
                                // antes: enabled = if (item.network) !smbBusy else !isToggling && !smbBusy
                                enabled = if (item.network) true else !isToggling
                            )
                        }
                    }
                )
            }
            // Bottom spacer so the + button never covers the last row.
            item {
                Spacer(modifier = Modifier.height(88.dp))
            }
                    }
                } else {
                    PxeScreen(rootManager)
                }
            }
        }

        // User-defined list order: move items up/down; the order is stored in
        // the DataStore file itself, so it survives restarts and reinstalls.
        if (orderDialog) {
            AlertDialog(
                onDismissRequest = { orderDialog = false },
                title = { Text(tr("Custom order")) },
                text = {
                    if (itemList.isEmpty()) {
                        Text(tr("No images yet"), style = MaterialTheme.typography.bodyMedium)
                    } else {
                        LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 400.dp)) {
                            itemsIndexed(itemList) { index, item ->
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = item.name.ifBlank { item.mode },
                                        style = MaterialTheme.typography.bodyMedium,
                                        modifier = Modifier.weight(1f),
                                        maxLines = 1
                                    )
                                    IconButton(
                                        onClick = {
                                            coroutineScope.launch {
                                                diskItemRepository.moveDiskItem(index, index - 1)
                                            }
                                        },
                                        enabled = index > 0
                                    ) {
                                        Icon(Icons.Default.KeyboardArrowUp, contentDescription = tr("Move up"))
                                    }
                                    IconButton(
                                        onClick = {
                                            coroutineScope.launch {
                                                diskItemRepository.moveDiskItem(index, index + 1)
                                            }
                                        },
                                        enabled = index < itemList.lastIndex
                                    ) {
                                        Icon(Icons.Default.KeyboardArrowDown, contentDescription = tr("Move down"))
                                    }
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { orderDialog = false }) { Text(tr("Done")) }
                }
            )
        }

        // Remove confirmation: list only, list + file, or cancel.
        itemPendingRemove?.let { pending ->
            // Disk items store the folder; the image itself is fixed at
            // creation time (display renames never touch the file).
            val isFolder = pending.mode.equals("Folder", ignoreCase = true)
            val targetFile = if (pending.mode.equals("Disk", ignoreCase = true) && pending.path != null) {
                pending.imageName ?: "${pending.path}/${pending.name}.img"
            } else {
                pending.path
            }
            AlertDialog(
                onDismissRequest = { itemPendingRemove = null },
                title = { Text(pending.name.ifBlank { pending.mode }) },
                text = {
                    Column {
                        Text(tr("Remove this item from the list?"))
                        if (!isFolder) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(top = 8.dp)
                            ) {
                                Checkbox(
                                    checked = deleteFileToo,
                                    onCheckedChange = { deleteFileToo = it }
                                )
                                Text(
                                    text = tr("Delete from storage"),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        itemPendingRemove = null
                        coroutineScope.launch {
                            if (!isFolder && deleteFileToo && !targetFile.isNullOrBlank()) {
                                val deleted = rootManager.deleteFile(targetFile)
                                if (!deleted.startsWith("Success")) {
                                    snackbarHostState.showSnackbar(deleted)
                                    return@launch
                                }
                            }
                            diskItemRepository.removeDiskItem(pending)
                        }
                    }) { Text(tr("Remove")) }
                },
                dismissButton = {
                    TextButton(onClick = { itemPendingRemove = null }) { Text(tr("Cancel")) }
                }
            )
        }

        // Per-LUN settings: read-only and CD-ROM flags.
        itemPendingConfig?.let { pending ->
            val live = itemList.find { it.id == pending.id } ?: pending
            val liveShared =
                if (live.network) smbConfig.isSharePresent(live.smbSharePath(), live.smbShareType()) else live.isActive
            val editable = !liveShared
            val roEffective = live.cdrom || live.effectiveReadOnly()
            // Display name draft: applied on Done. Renaming never touches
            // the file; legacy Disk items snapshot their image path first.
            var editedName by remember(pending.id) { mutableStateOf(live.name) }
            AlertDialog(
                onDismissRequest = { itemPendingConfig = null },
                title = { Text(live.name.ifBlank { live.mode }) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = editedName,
                            onValueChange = { editedName = it },
                            label = { Text(tr("Display name")) },
                            supportingText = {
                                Text(tr("Visible name only, the file keeps its name"))
                            },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            enabled = editable
                        )
                        // Actual file on storage (reference only, never editable here).
                        OutlinedTextField(
                            value = if (live.mode.equals("Disk", ignoreCase = true)) {
                                live.imageName
                                    ?: live.path?.let { "$it/${live.name}.img" }.orEmpty()
                            } else {
                                live.path.orEmpty()
                            },
                            onValueChange = {},
                            label = { Text(tr("File")) },
                            modifier = Modifier.fillMaxWidth(),
                            readOnly = true,
                            singleLine = true
                        )
                        // Share method: USB mass storage or network (SMB). Then use the
                        // switch on the list to start sharing.
                        val isFolder = live.mode.equals("Folder", ignoreCase = true)
                        Text(
                            text = tr("Share method"),
                            style = MaterialTheme.typography.bodyLarge
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(
                                selected = !live.network,
                                onClick = {
                                    coroutineScope.launch {
                                        diskItemRepository.updateDiskItem(live.copy(network = false))
                                    }
                                },
                                label = { Text(tr("USB")) },
                                enabled = editable && !isFolder
                            )
                            FilterChip(
                                selected = live.network,
                                onClick = {
                                    coroutineScope.launch {
                                        diskItemRepository.updateDiskItem(live.copy(network = true))
                                    }
                                },
                                label = { Text(tr("Network (SMB)")) },
                                enabled = editable
                            )
                        }
                        if (isFolder) {
                            Text(
                                text = tr("Folders can only be shared over the network (SMB)."),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = tr("Read-only"),
                                    style = MaterialTheme.typography.bodyLarge
                                )
                                Text(
                                    text = if (live.cdrom) tr("Forced by CD-ROM")
                                    else if (live.readOnly == null) "自动（${if (roEffective) "只读" else "可写"}）"
                                    else if (roEffective) tr("Writes blocked")
                                    else tr("Writable"),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = roEffective,
                                onCheckedChange = {
                                    coroutineScope.launch {
                                        diskItemRepository.updateDiskItem(live.copy(readOnly = it))
                                    }
                                },
                                enabled = editable && !live.cdrom
                            )
                        }
                        if (!live.network && !live.mode.equals("Folder", ignoreCase = true)) Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = tr("CD-ROM emulation"),
                                    style = MaterialTheme.typography.bodyLarge
                                )
                                Text(
                                    text = tr("For old BIOS/UEFI boot"),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = live.cdrom,
                                onCheckedChange = {
                                    coroutineScope.launch {
                                        diskItemRepository.updateDiskItem(live.copy(cdrom = it))
                                    }
                                },
                                enabled = editable
                            )
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        itemPendingConfig = null
                        val trimmed = editedName.trim()
                        if (trimmed.isNotEmpty() && trimmed != live.name) {
                            var updated = live.copy(name = trimmed)
                            // Legacy Disk items predate imageName: snapshot the
                            // current image path so the rename can't break mounts.
                            if (updated.mode.equals("Disk", ignoreCase = true) &&
                                updated.imageName == null && updated.path != null
                            ) {
                                updated = updated.copy(imageName = "${updated.path}/${live.name}.img")
                            }
                            val finalItem = updated
                            coroutineScope.launch {
                                diskItemRepository.updateDiskItem(finalItem)
                            }
                        }
                    }) { Text(tr("Done")) }
                }
            )
        }

        // FAT32 fallback: image too small, offer other formats or cancel.
        formatFallbackItem?.let { pending ->
            AlertDialog(
                onDismissRequest = { formatFallbackItem = null },
                title = { Text(tr("Image too small for FAT32")) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("FAT32 需要更大的镜像（至少约 36MB），当前这个 ${pending.diskSizeGB} GB 的磁盘太小。改用其他格式创建吗？")
                        SettingsRepository.DISK_FORMATS.filter { it != "vfat32" }.forEach { format ->
                            OutlinedButton(
                                onClick = {
                                    formatFallbackItem = null
                                    coroutineScope.launch {
                                        val retry = createAndAddDiskItem(
                                            rootManager, diskItemRepository, pending, format
                                        )
                                        if (retry != null) {
                                            snackbarHostState.showSnackbar(retry)
                                        }
                                    }
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(SettingsRepository.diskFormatLabel(format))
                            }
                        }
                    }
                },
                dismissButton = {
                    TextButton(onClick = { formatFallbackItem = null }) { Text(tr("Cancel")) }
                },
                confirmButton = { }
            )
        }

        // Show the add item dialog if needed
        if (showDialog) {
            AddItemDialog(
                rootManager = rootManager,
                onDismiss = { showDialog = false },
                onNotify = { message ->
                    coroutineScope.launch { snackbarHostState.showSnackbar(message) }
                },
                onItemAction = { newItem ->
                    // Add the new item to the repository
                    coroutineScope.launch {
                        val retry = createAndAddDiskItem(
                            rootManager, diskItemRepository, newItem
                        )
                        if (retry != null) {
                            formatFallbackItem = newItem
                        }
                    }
                    showDialog = false
                }
            )
        }
    }
}

/**
 * Creates the disk image for Disk-mode items (fixing the image path so
 * later display renames can't move it) and stores the item.
 * @return the FAT32_TOO_SMALL result when the caller should offer
 * fallback formats, null when the item was stored.
 */
@OptIn(InternalSerializationApi::class)
private suspend fun createAndAddDiskItem(
    rootManager: RootManager,
    diskItemRepository: DiskItemRepository,
    newItem: DiskItem,
    formatOverride: String? = null
): String? {
    if (!newItem.mode.equals("Disk", ignoreCase = true) ||
        newItem.path == null ||
        newItem.diskSizeGB <= 0 ||
        newItem.name.isEmpty()
    ) {
        diskItemRepository.addDiskItem(newItem)
        return null
    }
    // Create disk image if mode is Disk.
    val fixedImage = "${newItem.path}/${newItem.name}.img"
    val diskImagePathResult = rootManager.createDiskImage(
        newItem.path, newItem.name, newItem.diskSizeGB, formatOverride
    )
    if (diskImagePathResult.startsWith("Success:")) {
        val imagePath = diskImagePathResult.substring("Success:".length).trim()
        val diskItemWithImagePath = newItem.copy(
            path = imagePath.ifBlank { newItem.path },
            imageName = fixedImage
        )
        diskItemRepository.addDiskItem(diskItemWithImagePath)
        return null
    }
    if (diskImagePathResult.contains("FAT32_TOO_SMALL")) {
        return diskImagePathResult
    }
    diskItemRepository.addDiskItem(newItem.copy(imageName = fixedImage))
    return null
}

/**
 * Dialog for adding a new disk item
 * Allows users to specify whether it's an ISO or Disk image and provide required information
 */
@OptIn(InternalSerializationApi::class, ExperimentalMaterial3Api::class)
@Composable
fun AddItemDialog(
    rootManager: RootManager, // Manager for root operations
    onDismiss: () -> Unit, // Callback for dismissing the dialog
    onNotify: (String) -> Unit = {}, // Callback for short status messages
    onItemAction: (DiskItem) -> Unit // Callback for when an item is added
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // Current disk image format for the hint below (creation reads it too).
    val settingsRepository = remember { SettingsRepository(context) }
    val diskFormat by settingsRepository.diskFormatFlow.collectAsState(
        initial = SettingsRepository.DISK_FORMAT_DEFAULT
    )
    var selectedMode by remember { mutableStateOf("ISO") } // Selected mode: ISO, Disk or Folder
    var path by remember { mutableStateOf<String?>(null) } // File or folder path
    var name by remember { mutableStateOf("") } // Display name for the item
    var diskSizeGB by remember { mutableStateOf(0.0) } // Size of the disk in GB
    var isPathValid by remember { mutableStateOf(false) } // Whether the path is valid
    var isPathValidationLoading by remember { mutableStateOf(false) } // Whether path validation is in progress
    var isResolving by remember { mutableStateOf(false) } // Reading/copying a picked file
    var resolveNote by remember { mutableStateOf<String?>(null) } // Picker outcome hint
    var pendingCopyUri by remember { mutableStateOf<Uri?>(null) } // Unresolvable URI awaiting copy confirmation
    var pendingCopyName by remember { mutableStateOf<String?>(null) }

    // System file picker: the USB gadget needs a real file path, so the picked content is resolved to a path. If no local path can be resolved, the user is asked before copying into app storage.
    val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val picked = uri ?: return@rememberLauncherForActivityResult
        isResolving = true
        resolveNote = null
        scope.launch(Dispatchers.IO) {
            val resolved = getRealPathFromURI(context, picked)
            val display = getDisplayName(context, picked)
            withContext(Dispatchers.Main) {
                if (resolved != null) {
                    path = resolved
                    if (name.isBlank()) {
                        display?.let { name = it }
                    }
                } else {
                    path = null
                    pendingCopyUri = picked
                    pendingCopyName = display
                    resolveNote = tr("Could not resolve a local file path.")
                }
                isResolving = false
            }
        }
    }

    // System folder picker: used for Disk (image location) and Folder (SMB share).
    // Tree URIs only resolve on the primary volume, otherwise manual input is needed.
    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val picked = uri ?: return@rememberLauncherForActivityResult
        val resolved = getRealPathFromTreeUri(context, picked)
        if (resolved != null) {
            path = resolved
            if (name.isBlank()) {
                name = resolved.substringAfterLast('/').ifBlank { name }
            }
            resolveNote = null
        } else {
            resolveNote = tr("Could not resolve folder, type it manually")
        }
    }

    // Validate the path whenever it changes using RootManager
    LaunchedEffect(path, selectedMode) {
        if (!path.isNullOrBlank()) {
            isPathValidationLoading = true
            isPathValid = try {
                rootManager.validatePath(path, selectedMode)
            } catch (_: Exception) {
                false
            }
            isPathValidationLoading = false
        } else {
            isPathValid = false
        }
    }

    // Enable the add button based on validation criteria
    val isAddButtonEnabled = when (selectedMode) {
        "ISO" -> !path.isNullOrBlank() && name.isNotBlank() && isPathValid && !isResolving
        "Disk" -> !path.isNullOrBlank() && diskSizeGB > 0 && name.isNotBlank() && isPathValid
        "Folder" -> !path.isNullOrBlank() && name.isNotBlank() && isPathValid
        else -> name.isNotBlank()
    }

    pendingCopyUri?.let { uriToCopy ->
        AlertDialog(
            onDismissRequest = {
                pendingCopyUri = null
                pendingCopyName = null
                resolveNote = tr("Copy cancelled. Nothing was copied.")
            },
            title = { Text(tr("Copy file?")) },
            text = {
                Text(
                    tr("A local file path could not be resolved for this selection. ") +
                        tr("ISOdroid needs a real file path. Copy the file into app storage now?")
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val nameForCopy = pendingCopyName
                        pendingCopyUri = null
                        pendingCopyName = null
                        isResolving = true
                        resolveNote = null
                        scope.launch {
                            val copied = copyUriToAppStorage(context, uriToCopy, nameForCopy)
                            path = copied
                            if (copied != null) {
                                if (name.isBlank()) {
                                    nameForCopy?.let { name = it }
                                }
                                resolveNote = tr("Copied into app storage")
                            } else {
                                resolveNote = tr("Could not read this file. Nothing was copied.")
                            }
                            isResolving = false
                        }
                    }
                ) {
                    Text(tr("Copy"))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        pendingCopyUri = null
                        pendingCopyName = null
                        resolveNote = tr("Copy cancelled. Nothing was copied.")
                    }
                ) {
                    Text(tr("Cancel"))
                }
            }
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("Add item")) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // Mode selector chips instead of radio buttons
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = selectedMode == "ISO",
                        onClick = { selectedMode = "ISO" },
                        label = { Text(tr("ISO")) },
                        modifier = Modifier.weight(1f)
                    )
                    FilterChip(
                        selected = selectedMode == "Disk",
                        onClick = { selectedMode = "Disk" },
                        label = { Text(tr("Disk")) },
                        modifier = Modifier.weight(1f)
                    )
                    FilterChip(
                        selected = selectedMode == "Folder",
                        onClick = { selectedMode = "Folder" },
                        label = { Text(tr("Folder")) },
                        modifier = Modifier.weight(1f)
                    )
                }

                // Display name input field
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(tr("Display Name *")) },
                    placeholder = { Text(tr("Enter display name")) },
                    isError = name.isBlank(),
                    supportingText = {
                        if (name.isBlank()) {
                            Text(
                                text = tr("Display name is required"),
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )

                // Show different inputs based on selected mode
                if (selectedMode == "ISO") {
                    Column {
                        // Path input for ISO files
                        OutlinedTextField(
                            value = path ?: "",
                            onValueChange = { path = it },
                            label = { Text(tr("ISO File Path")) },
                            placeholder = { Text(tr("Enter full path to ISO file")) },
                            isError = path.isNullOrBlank() || (!path.isNullOrBlank() && !isPathValid),
                            supportingText = {
                                if (path.isNullOrBlank()) {
                                    Text(
                                        text = tr("ISO file path is required"),
                                        color = MaterialTheme.colorScheme.error
                                    )
                                } else if (isPathValidationLoading) {
                                    Text(
                                        text = tr("Checking path..."),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                } else if (!isPathValid) {
                                    Text(
                                        text = tr("File does not exist"),
                                        color = MaterialTheme.colorScheme.error
                                    )
                                } else {
                                    Text(
                                        text = tr("File exists"),
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        OutlinedButton(
                            onClick = { pickFile.launch(arrayOf("*/*")) },
                            enabled = !isResolving,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(if (isResolving) tr("Reading file...") else tr("Browse files"))
                        }
                    }
                } else if (selectedMode == "Disk") {
                    Column {
                        // Path input for disk folders
                        OutlinedTextField(
                            value = path ?: "",
                            onValueChange = { path = it },
                            label = { Text(tr("Folder Path")) },
                            placeholder = { Text(tr("Enter full path to folder for creating disk image")) },
                            isError = path.isNullOrBlank() || (!path.isNullOrBlank() && !isPathValid),
                            supportingText = {
                                if (path.isNullOrBlank()) {
                                    Text(
                                        text = tr("Folder path is required"),
                                        color = MaterialTheme.colorScheme.error
                                    )
                                } else if (isPathValidationLoading) {
                                    Text(
                                        text = tr("Checking path..."),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                } else if (!isPathValid) {
                                    Text(
                                        text = tr("Folder does not exist"),
                                        color = MaterialTheme.colorScheme.error
                                    )
                                } else {
                                    Text(
                                        text = tr("Folder exists"),
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        OutlinedButton(
                            onClick = { pickFolder.launch(null) },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(tr("Browse folders"))
                        }
                        // Disk size input for disk mode
                        OutlinedTextField(
                            value = if (diskSizeGB > 0) diskSizeGB.toString() else "",
                            onValueChange = {
                                val value = it.toDoubleOrNull()
                                diskSizeGB = value ?: 0.0
                            },
                            label = { Text(tr("Disk Size (GB)")) },
                            placeholder = { Text(tr("Enter disk size in GB")) },
                            isError = diskSizeGB <= 0,
                            supportingText = {
                                if (diskSizeGB <= 0) {
                                    Text(
                                        text = tr("Disk size must be greater than 0"),
                                        color = MaterialTheme.colorScheme.error
                                    )
                                }
                            },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.fillMaxWidth()
                        )
                        Text(
                            text = "格式：${SettingsRepository.diskFormatLabel(diskFormat)}（可在设置中更改）",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else if (selectedMode == "Folder") {
                    Column {
                        OutlinedTextField(
                            value = path ?: "",
                            onValueChange = { path = it },
                            label = { Text(tr("Folder Path")) },
                            placeholder = { Text(tr("Enter full path to the folder to share")) },
                            isError = path.isNullOrBlank() || (!path.isNullOrBlank() && !isPathValid),
                            supportingText = {
                                if (path.isNullOrBlank()) {
                                    Text(
                                        text = tr("Folder path is required"),
                                        color = MaterialTheme.colorScheme.error
                                    )
                                } else if (isPathValidationLoading) {
                                    Text(
                                        text = tr("Checking path..."),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                } else if (!isPathValid) {
                                    Text(
                                        text = tr("Folder does not exist"),
                                        color = MaterialTheme.colorScheme.error
                                    )
                                } else {
                                    Text(
                                        text = tr("Folder exists"),
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        OutlinedButton(
                            onClick = { pickFolder.launch(null) },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(tr("Browse folders"))
                        }
                        Text(
                            text = tr("Folders are shared over the network (SMB) only."),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                // Picker outcome hint (copied into app storage, errors, ...).
                resolveNote?.let { note ->
                    Text(
                        text = note,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val newItem = DiskItem(
                        mode = selectedMode,
                        path = path,
                        name = name,
                        diskSizeGB = diskSizeGB,
                        network = selectedMode == "Folder"
                    )
                    onItemAction(newItem)
                },
                enabled = isAddButtonEnabled
            ) {
                Text(tr("Add"))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(tr("Cancel"))
            }
        }
    )
}

/**
 * Preview function for Compose UI
 * Allows previewing the HomeScreen in Android Studio
 */
@Preview(showBackground = true)
@Composable
fun DefaultPreview() {
    val context = LocalContext.current
    ISOdroidTheme {
        HomeScreen(
            isAppEnabled = true,
            rootManager = RootManager(context),
            onNavigateToSettings = {}
        )
    }
}