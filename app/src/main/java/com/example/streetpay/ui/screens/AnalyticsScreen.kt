package com.example.streetpay.ui.screens

import android.Manifest
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.streetpay.ui.viewmodel.TransactionViewModel
import com.example.streetpay.ussd.BalanceCheck
import com.example.streetpay.ussd.UssdRunner
import java.text.SimpleDateFormat
import java.util.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AnalyticsScreen(
    viewModel: TransactionViewModel,
    onBack: (() -> Unit)?
) {
    val context = LocalContext.current
    val allTransactions by viewModel.transactions.collectAsState()
    // Suspicious messages (not from an official MoMo sender) never count as income.
    val transactions = allTransactions.filter { !it.suspicious }

    val smsBalanceTx = transactions.sortedByDescending { it.timestamp }.find { it.balance != null }
    val ussdSaved by BalanceCheck.saved.collectAsState()
    val runState by UssdRunner.state.collectAsState()
    val lastError by BalanceCheck.lastError.collectAsState()
    val running = runState is UssdRunner.State.Running && (runState as UssdRunner.State.Running).procedureId.startsWith("check_balance")
    LaunchedEffect(Unit) { BalanceCheck.load(context) }

    // Newest of: balance from today's payment SMS, or the last USSD check.
    val fromUssd = ussdSaved?.takeIf { s -> smsBalanceTx == null || s.at >= smsBalanceTx.timestamp }
    val balanceText = when {
        fromUssd != null -> "GHS %.2f".format(Locale.US, fromUssd.currentPesewas / 100.0)
        smsBalanceTx?.balance != null -> "GHS %.2f".format(Locale.US, smsBalanceTx.balance)
        else -> "N/A"
    }
    val balanceNote = when {
        fromUssd != null -> "Checked ${time(fromUssd.at)}" +
            (fromUssd.availablePesewas?.let { " · Available GHS %.2f".format(Locale.US, it / 100.0) } ?: "")
        smsBalanceTx != null -> "From payment SMS at ${time(smsBalanceTx.timestamp)}"
        else -> "Tap refresh to check with MTN"
    }

    // ---- first-run setup: PIN, call permission, accessibility ----
    var setup by remember { mutableStateOf<BalanceCheck.Blocker?>(null) }
    fun tryStart() {
        when (val b = BalanceCheck.blocker(context)) {
            null -> BalanceCheck.start(context)
            BalanceCheck.Blocker.ALREADY_RUNNING -> Unit
            else -> setup = b
        }
    }
    val callPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        setup = null
        if (granted) tryStart()
    }
    // Coming back from Accessibility settings: continue if it was switched on.
    var waitingForService by remember { mutableStateOf(false) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_RESUME && waitingForService) {
                waitingForService = false
                if (UssdRunner.isServiceEnabled(context)) tryStart()
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    when (setup) {
        BalanceCheck.Blocker.NO_PIN -> MoMoPinFlow { saved -> setup = null; if (saved) tryStart() }
        BalanceCheck.Blocker.NO_CALL_PERMISSION -> AlertDialog(
            onDismissRequest = { setup = null },
            title = { Text("Allow calls") },
            text = { Text("To check your balance, TransPay dials *170# for you. Android will ask you to allow this once.") },
            confirmButton = { TextButton(onClick = { callPermission.launch(Manifest.permission.CALL_PHONE) }) { Text("Continue") } },
            dismissButton = { TextButton(onClick = { setup = null }) { Text("Not now") } }
        )
        BalanceCheck.Blocker.SERVICE_OFF -> AlertDialog(
            onDismissRequest = { setup = null },
            title = { Text("Turn on TransPay USSD") },
            text = {
                Text(
                    "To read the MTN menu, Android needs you to switch on \"TransPay USSD\" in Accessibility. " +
                        "It only acts during a check you start. On the next screen: tap Installed apps (or Downloaded apps) " +
                        "> TransPay USSD > switch it on > Allow. Then come back here."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    setup = null
                    waitingForService = true
                    context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }) { Text("Open settings") }
            },
            dismissButton = { TextButton(onClick = { setup = null }) { Text("Not now") } }
        )
        else -> Unit
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Today's Analytics", fontWeight = FontWeight.Bold) },
                navigationIcon = {
                    if (onBack != null) IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .padding(16.dp)
        ) {
            BalanceCard(
                value = balanceText,
                note = if (running) "Checking with MTN..." else balanceNote,
                error = if (running) null else lastError?.let { "Couldn't check balance: $it" },
                running = running,
                onRefresh = { tryStart() }
            )
            val totalIn = transactions.sumOf { it.amount }
            val count = transactions.size
            val average = if (count > 0) totalIn / count else 0.0
            AnalyticsCard("Total Cash In", "GHS ${String.format(Locale.US, "%.2f", totalIn)}")
            AnalyticsCard("Transaction Count", count.toString())
            AnalyticsCard("Average Value", "GHS ${String.format(Locale.US, "%.2f", average)}")
        }
    }
}

private fun time(at: Long) = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date(at))

@Composable
private fun BalanceCard(value: String, note: String, error: String?, running: Boolean, onRefresh: () -> Unit) {
    val spin = rememberInfiniteTransition(label = "spin")
    val angle by spin.animateFloat(
        initialValue = 0f, targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(900, easing = LinearEasing), RepeatMode.Restart),
        label = "angle"
    )
    Card(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Row(modifier = Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(text = "Current Balance", fontSize = 14.sp, color = MaterialTheme.colorScheme.secondary)
                Text(text = value, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                Text(text = note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            }
            IconButton(onClick = onRefresh, enabled = !running) {
                Icon(
                    Icons.Default.Refresh,
                    contentDescription = "Check balance",
                    modifier = if (running) Modifier.rotate(angle) else Modifier
                )
            }
        }
    }
}

@Composable
fun AnalyticsCard(label: String, value: String) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(text = label, fontSize = 14.sp, color = MaterialTheme.colorScheme.secondary)
            Text(text = value, fontSize = 24.sp, fontWeight = FontWeight.Bold)
        }
    }
}
