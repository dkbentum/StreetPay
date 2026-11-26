package com.example.streetpay.ui.screens

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.TrendingUp
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import com.example.streetpay.QrGenerator
import com.example.streetpay.data.AppMode
import com.example.streetpay.security.AdminPinStore
import com.example.streetpay.server.NetworkUtils
import com.example.streetpay.sync.client.SyncState
import com.example.streetpay.server.StreetPayServerService
import com.example.streetpay.ui.viewmodel.TransactionViewModel

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun TransactionListScreen(
    viewModel: TransactionViewModel,
    onNavigateToAnalytics: () -> Unit,
    onNavigateToSettings: () -> Unit
) {
    val context = LocalContext.current
    val transactions by viewModel.transactions.collectAsState()
    val selectedId by viewModel.selectedTransactionId.collectAsState()
    val appMode by viewModel.appMode.collectAsState()
    val serverState by viewModel.serverState.collectAsState()
    val syncStatus by viewModel.syncStatus.collectAsState()

    // Hidden admin entry: long-press the StreetPay title, enter the admin PIN.
    var showPinDialog by remember { mutableStateOf(false) }
    var showAdminMenu by remember { mutableStateOf(false) }
    // In Kiosk mode the Settings button asks for the admin PIN first.
    var showSettingsPin by remember { mutableStateOf(false) }

    if (showSettingsPin) {
        VerifyPinDialog(
            title = "Admin PIN",
            message = "Enter the admin PIN to open Settings.",
            verify = { AdminPinStore.verify(context, AdminPinStore.Kind.ADMIN, it) },
            onVerified = { showSettingsPin = false; onNavigateToSettings() },
            onDismiss = { showSettingsPin = false }
        )
    }

    if (showPinDialog) {
        VerifyPinDialog(
            title = "Admin",
            message = "Enter the admin PIN.",
            verify = { AdminPinStore.verify(context, AdminPinStore.Kind.ADMIN, it) },
            onVerified = { showPinDialog = false; showAdminMenu = true },
            onDismiss = { showPinDialog = false }
        )
    }

    if (showAdminMenu) {
        AlertDialog(
            onDismissRequest = { showAdminMenu = false },
            title = { Text("Admin options") },
            text = { Text("StreetPay is in ${appMode.title}.") },
            confirmButton = {
                TextButton(onClick = {
                    showAdminMenu = false
                    viewModel.setAppMode(AppMode.STANDARD)
                }) { Text("Exit to Standard mode") }
            },
            dismissButton = {
                TextButton(onClick = {
                    showAdminMenu = false
                    onNavigateToSettings()
                }) { Text("Open Settings") }
            }
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    // Long-press the title for the hidden admin menu (exit Kiosk/Server).
                    Text(
                        "StreetPay",
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.combinedClickable(
                            interactionSource = null,
                            indication = null,
                            onClick = {},
                            onLongClick = {
                                if (appMode != AppMode.STANDARD &&
                                    AdminPinStore.hasPin(context, AdminPinStore.Kind.ADMIN)
                                ) {
                                    showPinDialog = true
                                }
                            }
                        )
                    )
                },
                actions = {
                    // Standard mode paired with a Server phone: small connection chip.
                    if (appMode == AppMode.STANDARD && syncStatus.paired) {
                        SyncChip(syncStatus.state)
                        Spacer(Modifier.width(4.dp))
                    }
                    IconButton(onClick = onNavigateToAnalytics) {
                        Icon(Icons.AutoMirrored.Filled.TrendingUp, contentDescription = "Analytics")
                    }
                    IconButton(onClick = {
                        if (appMode == AppMode.KIOSK && AdminPinStore.hasPin(context, AdminPinStore.Kind.ADMIN)) {
                            showSettingsPin = true
                        } else {
                            onNavigateToSettings()
                        }
                    }) {
                        Icon(Icons.Default.Settings, contentDescription = "Settings")
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
        ) {
            if (appMode == AppMode.SERVER) {
                item(key = "server-card") { ServerStatusCard(serverState) }
            }
            items(transactions, key = { it.id }) { transaction ->
                SwipeableTransactionCard(
                    transaction = transaction,
                    isSelected = transaction.transactionId == selectedId,
                    onSetSeen = { tx, seen -> viewModel.setSeen(tx, seen) },
                    onSpeak = { viewModel.speak(it) }
                )
            }
        }
    }
}

@Composable
private fun ServerStatusCard(state: StreetPayServerService.State) {
    val context = LocalContext.current
    // Re-read the Wi-Fi address every few seconds so the card follows network changes.
    var liveUrl by remember { mutableStateOf(state.url) }
    LaunchedEffect(state.running, state.port) {
        while (state.running) {
            liveUrl = NetworkUtils.dashboardUrl(context, state.port)
            delay(5_000)
        }
    }
    val url = if (state.running) liveUrl else null
    val qr = remember(url) { url?.let { runCatching { QrGenerator.generateQrCode(it, 384) }.getOrNull() } }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 6.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val (dot, label) = when {
                        state.error != null -> Color(0xFFD32F2F) to "Server error"
                        state.running -> Color(0xFF2E7D32) to "Server running"
                        else -> Color(0xFF9E9E9E) to "Server starting..."
                    }
                    Surface(shape = CircleShape, color = dot, modifier = Modifier.size(10.dp)) {}
                    Spacer(Modifier.width(8.dp))
                    Text(label, fontWeight = FontWeight.Bold)
                }
                Spacer(Modifier.height(6.dp))
                when {
                    state.error != null -> Text(state.error, style = MaterialTheme.typography.bodySmall)
                    url != null -> {
                        Text("Open on a device on the same Wi-Fi:", style = MaterialTheme.typography.bodySmall)
                        SelectionContainer {
                            Text(url, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
                        }
                        Text("Sign in with the dashboard PIN.", style = MaterialTheme.typography.bodySmall)
                    }
                    else -> Text(
                        "No Wi-Fi address yet. Connect this phone to Wi-Fi or turn on its hotspot.",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
            if (qr != null) {
                Image(
                    bitmap = qr.asImageBitmap(),
                    contentDescription = "QR code for the dashboard address",
                    modifier = Modifier.size(110.dp)
                )
            }
        }
    }
}

@Composable
private fun SyncChip(state: SyncState) {
    val colors = MaterialTheme.colorScheme
    val (label, color) = when (state) {
        SyncState.CONNECTED -> "Synced" to colors.primary
        SyncState.CONNECTING -> "Connecting" to colors.tertiary
        SyncState.REVOKED -> "Unpaired" to colors.error
        else -> "Offline" to colors.outline
    }
    Surface(shape = CircleShape, color = color.copy(alpha = 0.14f)) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(shape = CircleShape, color = color, modifier = Modifier.size(8.dp)) {}
            Spacer(Modifier.width(6.dp))
            Text(label, style = MaterialTheme.typography.labelMedium, color = color)
        }
    }
}
