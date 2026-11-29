package com.example.streetpay.ui.screens

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ExitToApp
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.streetpay.QrGenerator
import com.example.streetpay.R
import com.example.streetpay.data.AppMode
import com.example.streetpay.mode.KioskManager
import com.example.streetpay.security.AdminPinStore
import com.example.streetpay.server.StreetPayServerService
import com.example.streetpay.sms.SmsScanner
import com.example.streetpay.tts.TransactionAnnouncer
import com.example.streetpay.ui.screens.settings.*
import com.example.streetpay.ui.theme.AirtelTigoBlue
import com.example.streetpay.ui.theme.MtnYellow
import com.example.streetpay.ui.theme.TelecelRed
import com.example.streetpay.ui.viewmodel.TransactionViewModel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.*
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    viewModel: TransactionViewModel,
    onBack: () -> Unit,
    onScanPairingCode: () -> Unit = {},
    safetyViewModel: com.example.streetpay.ui.viewmodel.SafetyViewModel? = null,
    onOpenTrustees: () -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val selectedDate by viewModel.selectedDate.collectAsState()
    val selectedNetworks by viewModel.selectedNetworks.collectAsState()
    val appMode by viewModel.appMode.collectAsState()
    val isGestureEnabled by viewModel.isGestureEnabled.collectAsState()
    val isSoundEnabled by viewModel.isSoundEnabled.collectAsState()
    val isWakeUpEnabled by viewModel.isWakeUpEnabled.collectAsState()
    val isShowOverLockScreenEnabled by viewModel.isShowOverLockScreenEnabled.collectAsState()
    val isKeepScreenOnEnabled by viewModel.isKeepScreenOnEnabled.collectAsState()
    val soundName by viewModel.notificationSoundName.collectAsState()
    val serverPort by viewModel.serverPort.collectAsState()
    val serverState by viewModel.serverState.collectAsState()
    val autoAnnounce by viewModel.autoAnnounce.collectAsState()
    val speechRate by viewModel.speechRate.collectAsState()
    val speechLanguage by viewModel.speechLanguage.collectAsState()
    val interruptSpeech by viewModel.interruptSpeech.collectAsState()
    val syncStatus by viewModel.syncStatus.collectAsState()
    val pairingUi by viewModel.pairingUi.collectAsState()
    val pairedDevice by viewModel.pairedDevice.collectAsState()
    val pairedDeviceOnline by viewModel.pairedDeviceOnline.collectAsState()
    var showPairDialog by remember { mutableStateOf(false) }
    var showPasteDialog by remember { mutableStateOf(false) }
    var confirmUnpairServer by remember { mutableStateOf(false) }
    var verifyUnpairDevice by remember { mutableStateOf(false) }
    val ttsStatus by TransactionAnnouncer.status.collectAsState()
    val ttsLanguages by TransactionAnnouncer.languages.collectAsState()
    val ttsFallback by TransactionAnnouncer.languageFallback.collectAsState()
    LaunchedEffect(Unit) { TransactionAnnouncer.warmUp(context) }

    val ringtonePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            @Suppress("DEPRECATION")
            val uri = result.data?.getParcelableExtra<Uri>(RingtoneManager.EXTRA_RINGTONE_PICKED_URI)
            viewModel.setNotificationSound(uri?.toString())
        }
    }

    // ---- Permission / device state, refreshed every time the screen comes back to the front ----
    var permissions by remember { mutableStateOf(readPermissions(context)) }
    var isDeviceOwner by remember { mutableStateOf(KioskManager.isDeviceOwner(context)) }
    var pinRefresh by remember { mutableIntStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                permissions = readPermissions(context)
                isDeviceOwner = KioskManager.isDeviceOwner(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val hasAdminPin = remember(pinRefresh) { AdminPinStore.hasPin(context, AdminPinStore.Kind.ADMIN) }
    val hasDashboardPin = remember(pinRefresh) { AdminPinStore.hasPin(context, AdminPinStore.Kind.DASHBOARD) }

    LaunchedEffect(Unit) {
        viewModel.toastMessage.collectLatest { message ->
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        }
    }

    // ---- Mode change flow: verify admin PIN when leaving Kiosk/Server, set PINs when entering ----
    var pendingMode by remember { mutableStateOf<AppMode?>(null) }
    var adminVerified by remember { mutableStateOf(false) }
    var modeStep by remember { mutableStateOf<ModeStep?>(null) }

    fun continueModeChange() {
        val target = pendingMode ?: return
        val step = nextModeStep(context, current = appMode, target = target, adminVerified = adminVerified)
        if (step == null) {
            viewModel.setAppMode(target)
            pendingMode = null
            adminVerified = false
            modeStep = null
        } else {
            modeStep = step
        }
        pinRefresh++
    }

    fun cancelModeChange() {
        pendingMode = null
        adminVerified = false
        modeStep = null
    }

    fun requestModeChange(target: AppMode) {
        if (target == appMode) return
        pendingMode = target
        adminVerified = false
        continueModeChange()
    }

    when (modeStep) {
        ModeStep.VERIFY_ADMIN -> VerifyPinDialog(
            title = "Admin PIN",
            message = "Enter the admin PIN to leave ${appMode.title}.",
            verify = { AdminPinStore.verify(context, AdminPinStore.Kind.ADMIN, it) },
            onVerified = { adminVerified = true; continueModeChange() },
            onDismiss = { cancelModeChange() }
        )
        ModeStep.SET_ADMIN -> SetPinDialog(
            title = "Create admin PIN",
            message = "This PIN is needed to leave Kiosk or Server mode. Keep it private.",
            onSet = {
                AdminPinStore.setPin(context, AdminPinStore.Kind.ADMIN, it)
                adminVerified = true
                continueModeChange()
            },
            onDismiss = { cancelModeChange() }
        )
        ModeStep.SET_DASHBOARD -> SetPinDialog(
            title = "Create dashboard PIN",
            message = "People type this PIN in the browser to open the web dashboard. Use a different PIN from the admin PIN.",
            onSet = {
                AdminPinStore.setPin(context, AdminPinStore.Kind.DASHBOARD, it)
                continueModeChange()
            },
            onDismiss = { cancelModeChange() }
        )
        null -> Unit
    }

    // ---- PIN maintenance and data dialogs ----
    var pinAction by remember { mutableStateOf<PinAction?>(null) }
    var showPortDialog by remember { mutableStateOf(false) }
    var showQrDialog by remember { mutableStateOf(false) }
    var showLanguageDialog by remember { mutableStateOf(false) }
    var showDatePicker by remember { mutableStateOf(false) }
    var showClearConfirm by remember { mutableStateOf(false) }
    var isClearing by remember { mutableStateOf(false) }

    fun clearAndRescan() {
        isClearing = true
        scope.launch {
            try {
                viewModel.clearAllTransactions()   // suspends until the delete is done
                SmsScanner.scanInbox(context)      // then re-imports from the inbox
                Toast.makeText(context, "Transactions refreshed", Toast.LENGTH_SHORT).show()
            } finally {
                isClearing = false
            }
        }
    }

    when (pinAction) {
        PinAction.VERIFY_FOR_DASHBOARD -> VerifyPinDialog(
            title = "Admin PIN",
            message = "Enter the admin PIN to change the dashboard PIN.",
            verify = { AdminPinStore.verify(context, AdminPinStore.Kind.ADMIN, it) },
            onVerified = { pinAction = PinAction.SET_DASHBOARD },
            onDismiss = { pinAction = null }
        )
        PinAction.SET_DASHBOARD -> SetPinDialog(
            title = "Dashboard PIN",
            message = "Browsers already signed in will be signed out.",
            onSet = {
                AdminPinStore.setPin(context, AdminPinStore.Kind.DASHBOARD, it)
                viewModel.signOutDashboardSessions()
                pinAction = null
                pinRefresh++
                Toast.makeText(context, "Dashboard PIN saved", Toast.LENGTH_SHORT).show()
            },
            onDismiss = { pinAction = null }
        )
        PinAction.VERIFY_FOR_ADMIN -> VerifyPinDialog(
            title = "Current admin PIN",
            message = "Enter the current admin PIN.",
            verify = { AdminPinStore.verify(context, AdminPinStore.Kind.ADMIN, it) },
            onVerified = { pinAction = PinAction.SET_ADMIN },
            onDismiss = { pinAction = null }
        )
        PinAction.SET_ADMIN -> SetPinDialog(
            title = if (hasAdminPin) "New admin PIN" else "Create admin PIN",
            message = "This PIN is needed to leave Kiosk or Server mode.",
            onSet = {
                AdminPinStore.setPin(context, AdminPinStore.Kind.ADMIN, it)
                pinAction = null
                pinRefresh++
                Toast.makeText(context, "Admin PIN saved", Toast.LENGTH_SHORT).show()
            },
            onDismiss = { pinAction = null }
        )
        PinAction.VERIFY_FOR_CLEAR -> VerifyPinDialog(
            title = "Admin PIN",
            message = "Enter the admin PIN to delete transactions.",
            verify = { AdminPinStore.verify(context, AdminPinStore.Kind.ADMIN, it) },
            onVerified = { pinAction = null; clearAndRescan() },
            onDismiss = { pinAction = null }
        )
        null -> Unit
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            icon = { Icon(Icons.Default.DeleteForever, contentDescription = null) },
            title = { Text("Delete all transactions?") },
            text = {
                Text(
                    "Every saved transaction is removed from TransPay, then the SMS inbox is scanned again. " +
                        "Payments whose SMS has been deleted from the inbox cannot be recovered."
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearConfirm = false
                        if (appMode != AppMode.STANDARD && hasAdminPin) {
                            pinAction = PinAction.VERIFY_FOR_CLEAR
                        } else {
                            clearAndRescan()
                        }
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { showClearConfirm = false }) { Text("Cancel") } }
        )
    }

    if (showPortDialog) {
        PortDialog(
            current = serverPort,
            onSave = { port ->
                if (viewModel.setServerPort(port)) {
                    showPortDialog = false
                    Toast.makeText(context, "Port saved", Toast.LENGTH_SHORT).show()
                    true
                } else false
            },
            onDismiss = { showPortDialog = false }
        )
    }

    // ---- Pairing dialogs ----
    if (showPairDialog) {
        PairPhoneDialog(
            newPayload = { viewModel.newPairingPayload() },
            pairedName = pairedDevice?.name,
            onDismiss = { showPairDialog = false; viewModel.cancelPairingCode() },
            onCopy = { copyToClipboard(context, "Pairing code", it) }
        )
    }
    if (showPasteDialog) {
        PastePairingDialog(
            onSubmit = { showPasteDialog = false; viewModel.startPairing(it) },
            onDismiss = { showPasteDialog = false }
        )
    }
    when (val ui = pairingUi) {
        is TransactionViewModel.PairingUi.Working -> AlertDialog(
            onDismissRequest = {},
            icon = { CircularProgressIndicator(modifier = Modifier.size(28.dp)) },
            title = { Text("Waiting for the server phone") },
            text = { Text("On the server phone, allow this phone and enter the admin PIN.") },
            confirmButton = {}
        )
        is TransactionViewModel.PairingUi.Done -> AlertDialog(
            onDismissRequest = { viewModel.dismissPairingResult() },
            icon = { Icon(Icons.Default.CheckCircle, contentDescription = null) },
            title = { Text("Paired") },
            text = { Text("This phone now receives transactions from ${ui.serverName}.") },
            confirmButton = { TextButton(onClick = { viewModel.dismissPairingResult() }) { Text("Done") } }
        )
        is TransactionViewModel.PairingUi.Failed -> AlertDialog(
            onDismissRequest = { viewModel.dismissPairingResult() },
            icon = { Icon(Icons.Default.ErrorOutline, contentDescription = null) },
            title = { Text("Could not pair") },
            text = { Text(ui.message) },
            confirmButton = { TextButton(onClick = { viewModel.dismissPairingResult() }) { Text("OK") } }
        )
        TransactionViewModel.PairingUi.Idle -> Unit
    }
    if (confirmUnpairServer) {
        AlertDialog(
            onDismissRequest = { confirmUnpairServer = false },
            title = { Text("Unpair from server phone?") },
            text = { Text("This phone stops receiving transactions. Transactions already received stay here.") },
            confirmButton = {
                TextButton(
                    onClick = { confirmUnpairServer = false; viewModel.unpairFromServer() },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) { Text("Unpair") }
            },
            dismissButton = { TextButton(onClick = { confirmUnpairServer = false }) { Text("Cancel") } }
        )
    }
    if (verifyUnpairDevice) {
        VerifyPinDialog(
            title = "Unpair ${pairedDevice?.name ?: "phone"}?",
            message = "It will stop receiving transactions. Enter the admin PIN to confirm.",
            verify = { AdminPinStore.verify(context, AdminPinStore.Kind.ADMIN, it) },
            onVerified = { verifyUnpairDevice = false; viewModel.unpairStandardPhone() },
            onDismiss = { verifyUnpairDevice = false }
        )
    }

    if (showLanguageDialog) {
        LanguageDialog(
            languages = ttsLanguages,
            selectedTag = speechLanguage,
            onSelect = { tag ->
                viewModel.setSpeechLanguage(tag)
                showLanguageDialog = false
            },
            onDismiss = { showLanguageDialog = false }
        )
    }

    if (showQrDialog) {
        val url = serverState.url
        val qr = remember(url) { url?.let { runCatching { QrGenerator.generateQrCode(it, 512) }.getOrNull() } }
        AlertDialog(
            onDismissRequest = { showQrDialog = false },
            title = { Text("Scan to open the dashboard") },
            text = {
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                    if (qr != null) {
                        Image(
                            bitmap = qr.asImageBitmap(),
                            contentDescription = "QR code for the dashboard address",
                            modifier = Modifier.size(220.dp).clip(RoundedCornerShape(12.dp))
                        )
                        Spacer(Modifier.height(12.dp))
                    }
                    Text(url ?: "No address yet", style = MaterialTheme.typography.bodyMedium)
                }
            },
            confirmButton = { TextButton(onClick = { showQrDialog = false }) { Text("Done") } }
        )
    }

    if (showDatePicker) {
        val datePickerState = rememberDatePickerState(initialSelectedDateMillis = selectedDate)
        DatePickerDialog(
            onDismissRequest = { showDatePicker = false },
            confirmButton = {
                TextButton(onClick = {
                    datePickerState.selectedDateMillis?.let { viewModel.setDate(it) }
                    showDatePicker = false
                }) { Text("OK") }
            },
            dismissButton = { TextButton(onClick = { showDatePicker = false }) { Text("Cancel") } }
        ) {
            DatePicker(state = datePickerState)
        }
    }

    // ---- Layout ----
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior(rememberTopAppBarState())

    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            LargeTopAppBar(
                title = { Text("Settings") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                scrollBehavior = scrollBehavior,
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer
                )
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(bottom = 32.dp)
        ) {
            HeaderCard(
                versionName = remember { appVersion(context) },
                mode = appMode,
                serverState = serverState,
                isDeviceOwner = isDeviceOwner
            )

            // 1. Operating mode: each mode is a card; the active one expands to show its own settings.
            SectionTitle("Operating mode")
            Column(
                modifier = Modifier.padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                AppMode.entries.forEach { mode ->
                    ModeCard(
                        icon = mode.icon(),
                        title = mode.title,
                        description = mode.description,
                        selected = appMode == mode,
                        onSelect = { requestModeChange(mode) }
                    ) {
                        when (mode) {
                            AppMode.STANDARD -> {
                                SettingsRow(
                                    icon = Icons.Default.PhoneAndroid,
                                    title = "Runs normally on this phone",
                                    supporting = "No screen lock and no web server. Payments show here as they arrive."
                                )
                                SettingsDivider()
                                if (!syncStatus.paired) {
                                    SettingsNavRow(
                                        icon = Icons.Default.QrCodeScanner,
                                        title = "Connect to a server phone",
                                        supporting = "Receive transactions from a phone in Server mode",
                                        onClick = onScanPairingCode
                                    )
                                    SettingsDivider()
                                    SettingsNavRow(
                                        icon = Icons.Default.ContentPaste,
                                        title = "Paste pairing code",
                                        supporting = "If the camera can't scan the code",
                                        onClick = { showPasteDialog = true }
                                    )
                                } else {
                                    val (statusText, tone) = syncStatusText(syncStatus)
                                    SettingsRow(
                                        icon = Icons.Default.Devices,
                                        title = syncStatus.serverName ?: "Server phone",
                                        supporting = statusText
                                    ) {
                                        StatusPill(
                                            text = when (syncStatus.state) {
                                                com.example.streetpay.sync.client.SyncState.CONNECTED -> "Connected"
                                                com.example.streetpay.sync.client.SyncState.CONNECTING -> "Connecting"
                                                com.example.streetpay.sync.client.SyncState.REVOKED -> "Removed"
                                                else -> "Offline"
                                            },
                                            tone = tone
                                        )
                                    }
                                    SettingsDivider()
                                    SettingsRow(
                                        icon = Icons.Default.LinkOff,
                                        title = if (syncStatus.state == com.example.streetpay.sync.client.SyncState.REVOKED) "Remove pairing" else "Unpair",
                                        supporting = "Stop receiving transactions from this server phone",
                                        destructive = true,
                                        onClick = { confirmUnpairServer = true }
                                    )
                                }
                            }

                            AppMode.SERVER -> {
                                val url = serverState.url
                                SettingsRow(
                                    icon = Icons.Default.Dns,
                                    title = "Server status",
                                    supporting = when {
                                        serverState.error != null -> serverState.error
                                        serverState.running -> "Running on port ${serverState.port}"
                                        else -> "Starting..."
                                    }
                                ) {
                                    StatusPill(
                                        text = when {
                                            serverState.error != null -> "Error"
                                            serverState.running -> "Live"
                                            else -> "Starting"
                                        },
                                        tone = when {
                                            serverState.error != null -> StatusTone.ERROR
                                            serverState.running -> StatusTone.POSITIVE
                                            else -> StatusTone.WARNING
                                        }
                                    )
                                }
                                SettingsDivider()
                                WebDevicesRow()
                                SettingsDivider()
                                SettingsRow(
                                    icon = Icons.Default.Link,
                                    title = "Dashboard address",
                                    supporting = url ?: "Connect this phone to Wi-Fi or turn on its hotspot",
                                    supportingMaxLines = 1
                                ) {
                                    Row {
                                        IconButton(enabled = url != null, onClick = { showQrDialog = true }) {
                                            Icon(Icons.Default.QrCode2, contentDescription = "Show QR code")
                                        }
                                        IconButton(
                                            enabled = url != null,
                                            onClick = { url?.let { copyToClipboard(context, "Dashboard address", it) } }
                                        ) {
                                            Icon(Icons.Default.ContentCopy, contentDescription = "Copy address")
                                        }
                                    }
                                }
                                SettingsDivider()
                                SettingsNavRow(
                                    icon = Icons.Default.SettingsEthernet,
                                    title = "Port",
                                    supporting = "Changing it restarts the server",
                                    value = serverPort.toString(),
                                    onClick = { showPortDialog = true }
                                )
                                SettingsDivider()
                                SettingsNavRow(
                                    icon = Icons.Default.Password,
                                    title = "Dashboard PIN",
                                    supporting = if (hasDashboardPin) "Needed to sign in from a browser" else "Not set. Nobody can sign in yet.",
                                    value = if (hasDashboardPin) "Change" else "Set",
                                    onClick = {
                                        pinAction = if (hasDashboardPin && hasAdminPin) PinAction.VERIFY_FOR_DASHBOARD
                                        else PinAction.SET_DASHBOARD
                                    }
                                )
                                SettingsDivider()
                                val device = pairedDevice
                                if (device == null) {
                                    SettingsNavRow(
                                        icon = Icons.Default.QrCode2,
                                        title = "Pair a phone",
                                        supporting = "Send transactions to one phone in Standard mode",
                                        enabled = serverState.running,
                                        onClick = { showPairDialog = true }
                                    )
                                } else {
                                    SettingsRow(
                                        icon = Icons.Default.Devices,
                                        title = device.name,
                                        supporting = when {
                                            pairedDeviceOnline -> "Connected now"
                                            device.lastSeenAt > 0 -> "Offline. Last seen ${formatTime(device.lastSeenAt)}"
                                            else -> "Paired. Not connected yet"
                                        }
                                    ) {
                                        StatusPill(
                                            text = if (pairedDeviceOnline) "Online" else "Offline",
                                            tone = if (pairedDeviceOnline) StatusTone.POSITIVE else StatusTone.NEUTRAL
                                        )
                                    }
                                    SettingsDivider()
                                    SettingsRow(
                                        icon = Icons.Default.LinkOff,
                                        title = "Unpair phone",
                                        supporting = "Needs the admin PIN",
                                        destructive = true,
                                        onClick = { verifyUnpairDevice = true }
                                    )
                                }
                                ModeNote("Open the address on a phone or computer on the same Wi-Fi. Leaving Server mode needs the admin PIN.")
                            }

                            AppMode.KIOSK -> {
                                SettingsRow(
                                    icon = Icons.Default.AdminPanelSettings,
                                    title = "Device owner",
                                    supporting = if (isDeviceOwner) "Full lock: no pinning prompt, status bar disabled"
                                    else "Uses screen pinning, which Android asks you to confirm"
                                ) {
                                    StatusPill(
                                        text = if (isDeviceOwner) "Yes" else "No",
                                        tone = if (isDeviceOwner) StatusTone.POSITIVE else StatusTone.NEUTRAL
                                    )
                                }
                                SettingsDivider()
                                SettingsRow(
                                    icon = Icons.Default.ScreenLockPortrait,
                                    title = "Screen stays on",
                                    supporting = "Always on while Kiosk mode is active"
                                ) {
                                    StatusPill(text = "On", tone = StatusTone.POSITIVE)
                                }
                                SettingsDivider()
                                SettingsRow(
                                    icon = Icons.AutoMirrored.Filled.ExitToApp,
                                    title = "How to exit",
                                    supporting = "Long-press the TransPay title on the main screen, then enter the admin PIN"
                                )
                                if (!isDeviceOwner) {
                                    SettingsDivider()
                                    SettingsExpandableRow(
                                        icon = Icons.Default.Lock,
                                        title = "Set up full kiosk lock",
                                        supporting = "Optional, needs a computer"
                                    ) {
                                        SetupStep(1, "Factory reset the phone, or remove every account in Settings > Accounts.")
                                        SetupStep(2, "Install TransPay, turn on USB debugging and connect the phone to a computer.")
                                        SetupStep(3, "Run this command on the computer:")
                                        CopyableCode(KioskManager.deviceOwnerCommand) {
                                            copyToClipboard(context, "ADB command", KioskManager.deviceOwnerCommand)
                                        }
                                        SetupStep(4, "Come back here. Device owner should show Yes.")
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 4. Alerts & display
            SettingsSection(title = "Alerts & display") {
                SettingsSwitchRow(
                    icon = Icons.Default.NotificationsActive,
                    title = "Sound on new payment",
                    supporting = "Play a sound when a payment arrives",
                    checked = isSoundEnabled,
                    onCheckedChange = { viewModel.toggleSoundEnabled() }
                )
                SettingsDivider()
                SettingsNavRow(
                    icon = Icons.Default.MusicNote,
                    title = "Notification sound",
                    value = soundName,
                    enabled = isSoundEnabled,
                    onClick = {
                        val intent = Intent(RingtoneManager.ACTION_RINGTONE_PICKER).apply {
                            putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_NOTIFICATION)
                            putExtra(RingtoneManager.EXTRA_RINGTONE_TITLE, "Select notification sound")
                            val currentUri = viewModel.notificationSoundUri.value
                            putExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI, currentUri?.let { Uri.parse(it) })
                        }
                        ringtonePickerLauncher.launch(intent)
                    }
                )
                SettingsDivider()
                SettingsSwitchRow(
                    icon = Icons.Default.LightMode,
                    title = "Wake screen on payment",
                    supporting = "Turn the screen on when a payment SMS arrives",
                    checked = isWakeUpEnabled,
                    onCheckedChange = { viewModel.toggleWakeUpEnabled() }
                )
                SettingsDivider()
                SettingsSwitchRow(
                    icon = Icons.Default.Lock,
                    title = "Show over lock screen",
                    supporting = "Show TransPay without unlocking the phone",
                    checked = isShowOverLockScreenEnabled,
                    onCheckedChange = { viewModel.toggleShowOverLockScreenEnabled() }
                )
                // Kiosk forces the screen on; that is shown in the Kiosk card instead.
                if (appMode != AppMode.KIOSK) {
                    SettingsDivider()
                    SettingsSwitchRow(
                        icon = Icons.Default.ScreenLockPortrait,
                        title = "Keep screen on",
                        supporting = "Stop the screen turning off while TransPay is open",
                        checked = isKeepScreenOnEnabled,
                        onCheckedChange = { viewModel.toggleKeepScreenOnEnabled() }
                    )
                }
            }

            // Voice announcements
            val voiceAvailable = ttsStatus != TransactionAnnouncer.Status.UNAVAILABLE
            SettingsSection(
                title = "Voice announcements",
                footer = when {
                    !voiceAvailable -> "Voice is not available on this phone. Install or turn on a text-to-speech engine in Android settings, then come back."
                    ttsFallback != null -> "That language is not installed on this phone, so ${ttsFallback!!.displayName} is used."
                    else -> "Triple-tap any transaction to hear it."
                }
            ) {
                SettingsSwitchRow(
                    icon = Icons.Default.RecordVoiceOver,
                    title = "Announce new payments",
                    supporting = "Read each new payment aloud",
                    checked = autoAnnounce,
                    enabled = voiceAvailable,
                    onCheckedChange = { viewModel.setAutoAnnounce(it) }
                )
                SettingsDivider()
                SettingsSwitchRow(
                    icon = Icons.Default.Campaign,
                    title = "Interrupt for new payments",
                    supporting = "Stop the current announcement when another payment arrives",
                    checked = interruptSpeech,
                    enabled = voiceAvailable && autoAnnounce,
                    onCheckedChange = { viewModel.setInterruptSpeech(it) }
                )
                if (ttsLanguages.isNotEmpty()) {
                    SettingsDivider()
                    SettingsNavRow(
                        icon = Icons.Default.Language,
                        title = "Language",
                        value = speechLanguage?.let { java.util.Locale.forLanguageTag(it).displayName } ?: "Phone default",
                        enabled = voiceAvailable,
                        onClick = { showLanguageDialog = true }
                    )
                }
                SettingsDivider()
                SettingsRow(
                    icon = Icons.Default.Speed,
                    title = "Speed",
                    supporting = speedLabel(speechRate),
                    enabled = voiceAvailable
                )
                Slider(
                    value = speechRate,
                    onValueChange = { viewModel.setSpeechRate((it * 4).roundToInt() / 4f) },
                    valueRange = 0.5f..2.0f,
                    steps = 5,
                    enabled = voiceAvailable,
                    modifier = Modifier.padding(start = 56.dp, end = 16.dp, bottom = 8.dp)
                )
                SettingsDivider()
                SettingsNavRow(
                    icon = Icons.AutoMirrored.Filled.VolumeUp,
                    title = "Test voice",
                    supporting = "Play a sample announcement",
                    enabled = voiceAvailable,
                    onClick = { TransactionAnnouncer.speakTest(context) }
                )
            }

            // 5. Controls
            SettingsSection(title = "Controls") {
                SettingsSwitchRow(
                    icon = Icons.Default.PanTool,
                    title = "Hand gesture control",
                    supporting = "Use the front camera: pinch for next/previous, open palm marks as seen",
                    checked = isGestureEnabled,
                    onCheckedChange = { viewModel.toggleGestureEnabled() }
                )
            }

            // 6. Filters
            SettingsSection(title = "Filters") {
                SettingsNavRow(
                    icon = Icons.Default.CalendarToday,
                    title = "Transaction date",
                    value = SimpleDateFormat("d MMM yyyy", Locale.getDefault()).format(Date(selectedDate)),
                    onClick = { showDatePicker = true }
                )
                SettingsDivider()
                Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Default.CellTower,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.width(16.dp))
                        Column {
                            Text("Networks", style = MaterialTheme.typography.bodyLarge)
                            Text(
                                "At least one must stay selected",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    @OptIn(ExperimentalLayoutApi::class)
                    FlowRow(
                        modifier = Modifier.padding(start = 40.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf("MTN" to MtnYellow, "Telecel" to TelecelRed, "AirtelTigo" to AirtelTigoBlue)
                            .forEach { (network, color) ->
                                val selected = selectedNetworks.contains(network)
                                FilterChip(
                                    selected = selected,
                                    onClick = { viewModel.toggleNetwork(network) },
                                    label = { Text(network) },
                                    leadingIcon = {
                                        Box(Modifier.size(10.dp).background(color, CircleShape))
                                    }
                                )
                            }
                    }
                }
            }

            // 7. Permissions
            SettingsSection(
                title = "Permissions",
                footer = "Tap a permission to open Android settings for TransPay."
            ) {
                PermissionRow(Icons.Default.Sms, "Read SMS", "Import past payment messages", permissions.readSms) {
                    openAppSettings(context)
                }
                SettingsDivider()
                PermissionRow(Icons.Default.MarkChatRead, "Receive SMS", "Catch payments the moment they arrive", permissions.receiveSms) {
                    openAppSettings(context)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    SettingsDivider()
                    PermissionRow(Icons.Default.Notifications, "Notifications", "Payment alerts and server status", permissions.notifications) {
                        openAppSettings(context)
                    }
                }
                SettingsDivider()
                PermissionRow(Icons.Default.PictureInPicture, "Display over other apps", "Needed to wake and show TransPay", permissions.overlay) {
                    context.startActivity(
                        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
                    )
                }
                SettingsDivider()
                PermissionRow(Icons.Default.PhotoCamera, "Camera", "Only used for hand gesture control", permissions.camera) {
                    openAppSettings(context)
                }
            }

            // 8. Security
            if (safetyViewModel != null) {
                LimitsAndTrusteesSection(viewModel = safetyViewModel, onOpenTrustees = onOpenTrustees)
            }

            SettingsSection(title = "Security") {
                SettingsNavRow(
                    icon = Icons.Default.Key,
                    title = "Admin PIN",
                    supporting = if (hasAdminPin) "Protects leaving Kiosk and Server mode" else "Not set yet",
                    value = if (hasAdminPin) "Change" else "Set",
                    onClick = { pinAction = if (hasAdminPin) PinAction.VERIFY_FOR_ADMIN else PinAction.SET_ADMIN }
                )
                SettingsDivider()
                // MoMo PIN for USSD balance checks (owner's choice to store it; encrypted, admin-PIN protected).
                var momoPinOpen by remember { mutableStateOf(false) }
                var momoPinRefresh by remember { mutableIntStateOf(0) }
                val hasMoMoPin = remember(momoPinRefresh) { com.example.streetpay.ussd.MoMoPinVault.hasSaved(context) }
                if (momoPinOpen) MoMoPinFlow { momoPinOpen = false; momoPinRefresh++ }
                SettingsNavRow(
                    icon = Icons.Default.Pin,
                    title = "MoMo PIN",
                    supporting = if (hasMoMoPin) "Saved, locked with your fingerprint. Used only for checks and payments you start"
                    else "Needed to check your balance with MTN",
                    value = if (hasMoMoPin) "Change" else "Set",
                    onClick = { momoPinOpen = true }
                )
                MoMoSimRow()
                SettingsDivider()
                var showUssd by remember { mutableStateOf(com.example.streetpay.data.AppPrefs.showUssdScreens(context)) }
                SettingsSwitchRow(
                    icon = Icons.Default.Visibility,
                    title = "Show MTN screens",
                    supporting = if (showUssd) "MTN's menus are visible while TransPay works (for testing new steps)"
                    else "A TransPay screen covers MTN's menus while TransPay works",
                    checked = showUssd,
                    onCheckedChange = { showUssd = it; com.example.streetpay.data.AppPrefs.setShowUssdScreens(context, it) }
                )
            }

            // 9. Data
            SettingsSection(title = "Data") {
                SettingsRow(
                    icon = Icons.Default.DeleteSweep,
                    title = if (isClearing) "Refreshing transactions..." else "Clear & refresh transactions",
                    supporting = "Delete saved transactions and re-import them from the SMS inbox",
                    destructive = true,
                    enabled = !isClearing,
                    onClick = { showClearConfirm = true }
                ) {
                    if (isClearing) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                    }
                }
            }

            // 10. About
            SettingsSection(title = "About") {
                SettingsRow(
                    icon = Icons.Default.Info,
                    title = "Version",
                    supporting = remember { appVersion(context) }
                )
                SettingsDivider()
                SettingsRow(
                    icon = Icons.Default.Build,
                    title = "Build",
                    supporting = remember { appBuild(context) }
                )
                SettingsDivider()
                // Cloud (Firebase) link check: signs in anonymously and reads one health document.
                val cloud by com.example.streetpay.backend.CloudConnection.state.collectAsState()
                LaunchedEffect(Unit) { com.example.streetpay.backend.CloudConnection.check(context) }
                SettingsRow(
                    icon = Icons.Default.Cloud,
                    title = "Cloud connection",
                    supporting = cloud.message + if (cloud.status != com.example.streetpay.backend.CloudConnection.Status.CHECKING) " · Tap to check again" else "",
                    supportingMaxLines = 3,
                    onClick = { scope.launch { com.example.streetpay.backend.CloudConnection.check(context) } }
                ) {
                    StatusPill(
                        text = when (cloud.status) {
                            com.example.streetpay.backend.CloudConnection.Status.CONNECTED -> "Connected"
                            com.example.streetpay.backend.CloudConnection.Status.CONNECTED_LOCKED -> "Locked"
                            com.example.streetpay.backend.CloudConnection.Status.CHECKING -> "Checking"
                            com.example.streetpay.backend.CloudConnection.Status.NOT_SET_UP -> "Not set up"
                            com.example.streetpay.backend.CloudConnection.Status.ERROR -> "Error"
                            com.example.streetpay.backend.CloudConnection.Status.UNKNOWN -> "—"
                        },
                        tone = when (cloud.status) {
                            com.example.streetpay.backend.CloudConnection.Status.CONNECTED -> StatusTone.POSITIVE
                            com.example.streetpay.backend.CloudConnection.Status.CONNECTED_LOCKED,
                            com.example.streetpay.backend.CloudConnection.Status.CHECKING -> StatusTone.WARNING
                            com.example.streetpay.backend.CloudConnection.Status.ERROR -> StatusTone.ERROR
                            else -> StatusTone.NEUTRAL
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun HeaderCard(
    versionName: String,
    mode: AppMode,
    serverState: StreetPayServerService.State,
    isDeviceOwner: Boolean
) {
    val status = when (mode) {
        AppMode.STANDARD -> "Point-of-sale mode. No lock, no server."
        AppMode.SERVER -> when {
            serverState.error != null -> "Server error"
            serverState.running && serverState.url != null ->
                "Server running · ${serverState.url.removePrefix("http://")}"
            serverState.running -> "Server running · waiting for Wi-Fi"
            else -> "Server starting..."
        }
        AppMode.KIOSK -> "Device owner: ${if (isDeviceOwner) "Yes" else "No"}"
    }
    val tone = when (mode) {
        AppMode.STANDARD -> StatusTone.NEUTRAL
        AppMode.SERVER -> when {
            serverState.error != null -> StatusTone.ERROR
            serverState.running -> StatusTone.POSITIVE
            else -> StatusTone.WARNING
        }
        AppMode.KIOSK -> if (isDeviceOwner) StatusTone.POSITIVE else StatusTone.WARNING
    }

    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.primaryContainer,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        Row(
            modifier = Modifier.padding(20.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Image(
                painter = painterResource(R.drawable.ic_app_logo),
                contentDescription = null,
                modifier = Modifier
                    .size(56.dp)
                    .clip(RoundedCornerShape(16.dp))
            )
            Spacer(Modifier.width(16.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    "TransPay",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onPrimaryContainer
                )
                Text(
                    "Version $versionName",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.75f)
                )
                Spacer(Modifier.height(10.dp))
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f)
                ) {
                    Row(
                        modifier = Modifier.padding(start = 6.dp, end = 12.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            mode.icon(),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(mode.title, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface)
                    }
                }
                Spacer(Modifier.height(8.dp))
                StatusPill(text = status, tone = tone)
            }
        }
    }
}

@Composable
private fun PermissionRow(
    icon: ImageVector,
    title: String,
    supporting: String,
    granted: Boolean,
    onClick: () -> Unit
) {
    SettingsRow(icon = icon, title = title, supporting = supporting, onClick = onClick) {
        PermissionStatus(granted)
    }
}

@Composable
private fun PortDialog(current: Int, onSave: (Int) -> Boolean, onDismiss: () -> Unit) {
    var text by remember { mutableStateOf(current.toString()) }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Default.SettingsEthernet, contentDescription = null) },
        title = { Text("Server port") },
        text = {
            Column {
                Text("Use a number between 1024 and 65535. The default is 8080.", style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it.filter(Char::isDigit).take(5); error = null },
                    label = { Text("Port") },
                    singleLine = true,
                    isError = error != null,
                    supportingText = error?.let { { Text(it) } },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val port = text.toIntOrNull()
                if (port == null || !onSave(port)) error = "Must be between 1024 and 65535"
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

private enum class ModeStep { VERIFY_ADMIN, SET_ADMIN, SET_DASHBOARD }

private enum class PinAction { VERIFY_FOR_DASHBOARD, SET_DASHBOARD, VERIFY_FOR_ADMIN, SET_ADMIN, VERIFY_FOR_CLEAR }

private val LOCKED_MODES = setOf(AppMode.KIOSK, AppMode.SERVER)

/** What still has to happen before switching from [current] to [target]; null means switch now. */
private fun nextModeStep(context: Context, current: AppMode, target: AppMode, adminVerified: Boolean): ModeStep? = when {
    current in LOCKED_MODES && !adminVerified && AdminPinStore.hasPin(context, AdminPinStore.Kind.ADMIN) ->
        ModeStep.VERIFY_ADMIN
    target in LOCKED_MODES && !AdminPinStore.hasPin(context, AdminPinStore.Kind.ADMIN) -> ModeStep.SET_ADMIN
    target == AppMode.SERVER && !AdminPinStore.hasPin(context, AdminPinStore.Kind.DASHBOARD) -> ModeStep.SET_DASHBOARD
    else -> null
}

private fun AppMode.icon(): ImageVector = when (this) {
    AppMode.STANDARD -> Icons.Default.PointOfSale
    AppMode.KIOSK -> Icons.Default.DesktopWindows
    AppMode.SERVER -> Icons.Default.Dns
}

private data class PermissionState(
    val readSms: Boolean,
    val receiveSms: Boolean,
    val notifications: Boolean,
    val overlay: Boolean,
    val camera: Boolean
)

private fun readPermissions(context: Context) = PermissionState(
    readSms = hasPermission(context, Manifest.permission.READ_SMS),
    receiveSms = hasPermission(context, Manifest.permission.RECEIVE_SMS),
    notifications = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        hasPermission(context, Manifest.permission.POST_NOTIFICATIONS)
    } else true,
    overlay = Settings.canDrawOverlays(context),
    camera = hasPermission(context, Manifest.permission.CAMERA)
)

private fun hasPermission(context: Context, permission: String): Boolean =
    ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

private fun openAppSettings(context: Context) {
    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
        data = Uri.fromParts("package", context.packageName, null)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    context.startActivity(intent)
}

private fun copyToClipboard(context: Context, label: String, text: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
    // Android 13+ shows its own "Copied" confirmation.
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
        Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
    }
}

@Suppress("DEPRECATION")
private fun packageInfo(context: Context) =
    runCatching { context.packageManager.getPackageInfo(context.packageName, 0) }.getOrNull()

private fun appVersion(context: Context): String = packageInfo(context)?.versionName ?: "Unknown"

private fun appBuild(context: Context): String {
    val info = packageInfo(context) ?: return "Unknown"
    @Suppress("DEPRECATION")
    val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else info.versionCode.toLong()
    val debuggable = (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
    return "$code · ${if (debuggable) "Debug" else "Release"}"
}

private fun speedLabel(rate: Float): String = when {
    rate < 0.8f -> "Slow (${"%.2f".format(java.util.Locale.US, rate)}x)"
    rate > 1.2f -> "Fast (${"%.2f".format(java.util.Locale.US, rate)}x)"
    else -> "Normal (${"%.2f".format(java.util.Locale.US, rate)}x)"
}

@Composable
private fun LanguageDialog(
    languages: List<java.util.Locale>,
    selectedTag: String?,
    onSelect: (String?) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Voice language") },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                LanguageOption("Phone default", selected = selectedTag == null) { onSelect(null) }
                languages.forEach { locale ->
                    val tag = locale.toLanguageTag()
                    LanguageOption(locale.displayName, selected = selectedTag == tag) { onSelect(tag) }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } }
    )
}

@Composable
private fun LanguageOption(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RadioButton(selected = selected, onClick = null)
        Spacer(Modifier.width(12.dp))
        Text(label, style = MaterialTheme.typography.bodyLarge)
    }
}

private fun formatTime(at: Long): String {
    val sameDay = android.text.format.DateUtils.isToday(at)
    val pattern = if (sameDay) "h:mm a" else "d MMM, h:mm a"
    return java.text.SimpleDateFormat(pattern, java.util.Locale.getDefault()).format(java.util.Date(at))
}

private fun syncStatusText(status: com.example.streetpay.sync.client.StandardSyncManager.Status): Pair<String, StatusTone> {
    val last = if (status.lastSyncAt > 0) " Last synced ${formatTime(status.lastSyncAt)}." else ""
    return when (status.state) {
        com.example.streetpay.sync.client.SyncState.CONNECTED -> "Receiving transactions" to StatusTone.POSITIVE
        com.example.streetpay.sync.client.SyncState.CONNECTING -> "Connecting...$last" to StatusTone.WARNING
        com.example.streetpay.sync.client.SyncState.REVOKED ->
            "The server phone removed this pairing. Remove it here, then pair again." to StatusTone.ERROR
        else -> "Offline. Both phones must be on the same Wi-Fi.$last" to StatusTone.NEUTRAL
    }
}

/** Server phone: QR code + copyable text for pairing, valid for 5 minutes, single use. */
@Composable
private fun PairPhoneDialog(
    newPayload: () -> Pair<com.example.streetpay.sync.PairingPayload, Long>?,
    pairedName: String?,
    onDismiss: () -> Unit,
    onCopy: (String) -> Unit
) {
    var issued by remember { mutableStateOf(newPayload()) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(issued) {
        while (true) {
            now = System.currentTimeMillis()
            kotlinx.coroutines.delay(1_000)
        }
    }
    // Close automatically once a phone has been paired (approved on this phone).
    LaunchedEffect(pairedName) { if (pairedName != null) onDismiss() }

    val current = issued
    val text = current?.first?.encode()
    val secondsLeft = current?.let { ((it.second - now) / 1000).coerceAtLeast(0) } ?: 0
    val qr = remember(text) { text?.let { runCatching { QrGenerator.generateQrCode(it, 640) }.getOrNull() } }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Pair a phone") },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                if (current == null) {
                    Text("This phone needs a Wi-Fi address first. Connect it to Wi-Fi or turn on its hotspot.")
                } else if (secondsLeft == 0L) {
                    Text("The code has expired.")
                    Spacer(Modifier.height(8.dp))
                    Button(onClick = { issued = newPayload() }) { Text("Show a new code") }
                } else {
                    Text(
                        "On the other phone (Standard mode): Settings > Connect to a server phone, then scan.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Spacer(Modifier.height(12.dp))
                    if (qr != null) {
                        Image(
                            bitmap = qr.asImageBitmap(),
                            contentDescription = "Pairing QR code",
                            modifier = Modifier.size(240.dp).clip(RoundedCornerShape(12.dp))
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Valid for ${secondsLeft / 60}:${"%02d".format(secondsLeft % 60)} · one use",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    TextButton(onClick = { text?.let(onCopy) }) {
                        Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Copy code as text")
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } }
    )
}

/** Standard phone: paste the pairing text when scanning isn't possible. */
@Composable
private fun PastePairingDialog(onSubmit: (String) -> Unit, onDismiss: () -> Unit) {
    var text by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Paste pairing code") },
        text = {
            Column {
                Text("On the server phone tap \"Copy code as text\" and send it to this phone.", style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it.trim() },
                    label = { Text("Pairing code") },
                    singleLine = false,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(enabled = text.isNotBlank(), onClick = { onSubmit(text) }) { Text("Pair") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

/** Which SIM dials *170# on dual-SIM phones. Needs READ_PHONE_STATE to list the SIMs. */
@Composable
private fun MoMoSimRow() {
    val context = LocalContext.current
    var refresh by remember { mutableIntStateOf(0) }
    val sims = remember(refresh) { com.example.streetpay.ussd.BalanceCheck.sims(context) }
    val chosenId = remember(refresh) { com.example.streetpay.ussd.BalanceCheck.chosenSimId(context) }
    var open by remember { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        refresh++
        if (granted) open = true
    }
    val hasPermission = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED

    SettingsDivider()
    SettingsNavRow(
        icon = Icons.Default.SimCard,
        title = "MoMo SIM",
        supporting = "SIM used to dial *170# (for phones with two SIMs)",
        value = sims.firstOrNull { it.id == chosenId }?.label ?: "Phone default",
        onClick = { if (hasPermission) open = true else permission.launch(Manifest.permission.READ_PHONE_STATE) }
    )
    if (open) {
        AlertDialog(
            onDismissRequest = { open = false },
            title = { Text("MoMo SIM") },
            text = {
                Column {
                    LanguageOption("Phone default", selected = chosenId == null) {
                        com.example.streetpay.ussd.BalanceCheck.chooseSim(context, null); open = false; refresh++
                    }
                    sims.forEach { sim ->
                        LanguageOption(sim.label, selected = chosenId == sim.id) {
                            com.example.streetpay.ussd.BalanceCheck.chooseSim(context, sim.id); open = false; refresh++
                        }
                    }
                    if (sims.isEmpty()) Text("No SIMs found.", style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { TextButton(onClick = { open = false }) { Text("Close") } }
        )
    }
}
