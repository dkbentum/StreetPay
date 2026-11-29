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
import com.example.streetpay.ussd.MtnProcedures
import com.example.streetpay.ussd.BalanceView
import com.example.streetpay.ussd.RemoteBalanceClient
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

    // Backup proof: the newest balance from any genuine payment SMS, and the last check with MTN.
    val lastSmsTx by viewModel.lastSmsBalance.collectAsState()
    val ussdSaved by BalanceCheck.saved.collectAsState()
    val runState by UssdRunner.state.collectAsState()
    val remoteRunning by RemoteBalanceClient.running.collectAsState()
    val lastError by BalanceCheck.lastError.collectAsState()
    val running = remoteRunning || (runState as? UssdRunner.State.Running)?.procedureId == MtnProcedures.checkBalance.id || runState is UssdRunner.State.AwaitingPin
    LaunchedEffect(Unit) { BalanceCheck.load(context) }

    val smsReading = lastSmsTx?.balance?.let { BalanceView.Reading(BalanceView.pesewas(it), lastSmsTx!!.timestamp) }
    val ussdReading = ussdSaved?.let { BalanceView.Reading(it.currentPesewas, it.at) }
    val view = BalanceView.compute(smsReading, ussdReading)

    // ---- first-run setup: PIN, call permission, accessibility ----
    var setup by remember { mutableStateOf<BalanceCheck.Blocker?>(null) }
    val activity = remember { context.findFragmentActivity() }
    fun tryStart() {
        when (val b = BalanceCheck.blocker(context)) {
            null -> activity?.let { BalanceCheck.start(it) }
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
        BalanceCheck.Blocker.NO_PIN, BalanceCheck.Blocker.PIN_NEEDS_RESAVE, BalanceCheck.Blocker.NO_LOCK ->
            MoMoPinFlow { saved -> setup = null; if (saved) tryStart() }
        BalanceCheck.Blocker.SERVER_USE_PAIRED_PHONE -> AlertDialog(
            onDismissRequest = { setup = null },
            title = { Text("Start from the paired phone") },
            text = { Text("This is the server phone. Start the balance check from the paired phone: it gives the PIN with its fingerprint. Or save a MoMo PIN on this phone in Settings > Security.") },
            confirmButton = { TextButton(onClick = { setup = null }) { Text("OK") } }
        )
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
                value = view.mainPesewas?.let(::ghs) ?: "N/A",
                source = when {
                    running -> if (BalanceCheck.usesServer(context)) "Checking on the server phone..." else "Checking with MTN..."
                    view.mainSource == "USSD check" -> "From the USSD check"
                    view.mainSource == "last SMS" -> "From the last payment SMS"
                    else -> "Tap refresh to check with MTN"
                },
                smsLine = smsReading?.let { "From last SMS: ${ghs(it.pesewas)} \u00b7 ${dateTime(it.at)}" } ?: "From last SMS: none yet",
                ussdLine = ussdSaved?.let { s ->
                    "Checked via USSD: ${ghs(s.currentPesewas)}" +
                        (s.availablePesewas?.let { " (available ${ghs(it)})" } ?: "") +
                        " \u00b7 ${dateTime(s.at)}" + if (s.viaServer) " \u00b7 server phone" else ""
                } ?: "Checked via USSD: not yet",
                mismatch = if (running) null else view.mismatchNote,
                error = if (running) null else lastError?.let { "Couldn't check balance: $it" },
                running = running,
                onRefresh = { tryStart() }
            )
            val cashIn = transactions.filter { it.transactionType != com.example.streetpay.data.TransactionEntity.CASH_OUT }
            val totalIn = cashIn.sumOf { it.amount }
            val totalOut = transactions.filter { it.transactionType == com.example.streetpay.data.TransactionEntity.CASH_OUT }.sumOf { it.amount }
            val count = cashIn.size
            val average = if (count > 0) totalIn / count else 0.0
            AnalyticsCard("Total Cash In", "GHS ${String.format(Locale.US, "%.2f", totalIn)}")
            AnalyticsCard("Total Cash Out", "GHS -${String.format(Locale.US, "%.2f", totalOut)}")
            AnalyticsCard("Transaction Count", count.toString())
            AnalyticsCard("Average Value", "GHS ${String.format(Locale.US, "%.2f", average)}")
        }
    }
}

private fun ghs(pesewas: Long) = "GHS %d.%02d".format(pesewas / 100, pesewas % 100)

private fun dateTime(at: Long): String {
    val today = android.text.format.DateUtils.isToday(at)
    return SimpleDateFormat(if (today) "'today' h:mm a" else "d MMM, h:mm a", Locale.getDefault()).format(Date(at))
}

@Composable
private fun BalanceCard(
    value: String,
    source: String,
    smsLine: String,
    ussdLine: String,
    mismatch: String?,
    error: String?,
    running: Boolean,
    onRefresh: () -> Unit
) {
    val spin = rememberInfiniteTransition(label = "spin")
    val angle by spin.animateFloat(
        initialValue = 0f, targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(900, easing = LinearEasing), RepeatMode.Restart),
        label = "angle"
    )
    Card(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(text = "Current Balance", fontSize = 14.sp, color = MaterialTheme.colorScheme.secondary)
                    Text(text = value, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                    Text(text = source, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                IconButton(onClick = onRefresh, enabled = !running) {
                    Icon(
                        Icons.Default.Refresh,
                        contentDescription = "Check balance",
                        modifier = if (running) Modifier.rotate(angle) else Modifier
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            HorizontalDivider()
            Spacer(Modifier.height(8.dp))
            Text(smsLine, style = MaterialTheme.typography.bodyMedium)
            Text(ussdLine, style = MaterialTheme.typography.bodyMedium)
            mismatch?.let {
                Spacer(Modifier.height(6.dp))
                Text(it, style = MaterialTheme.typography.bodySmall, color = androidx.compose.ui.graphics.Color(0xFFB26A00))
            }
            error?.let {
                Spacer(Modifier.height(6.dp))
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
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
