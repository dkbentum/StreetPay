package com.example.streetpay.ui.screens.actions

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.example.streetpay.actions.*
import com.example.streetpay.contacts.ContactEntity
import com.example.streetpay.contacts.ContactKind
import com.example.streetpay.ui.screens.settings.*
import com.example.streetpay.ui.screens.findFragmentActivity
import com.example.streetpay.ussd.UssdRunner
import androidx.compose.ui.platform.LocalContext
import com.example.streetpay.ui.viewmodel.ActionsViewModel
import com.example.streetpay.ui.viewmodel.SafetyViewModel
import com.example.streetpay.safety.AlertChannel
import com.example.streetpay.safety.AlertRules
import com.example.streetpay.safety.AlertStatus
import java.text.SimpleDateFormat
import java.util.*

private fun ActionDefinition.icon(): ImageVector = when (id) {
    CashOutAction.id -> Icons.Default.Payments
    else -> Icons.AutoMirrored.Filled.Send
}

// ======================= Actions home =======================

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ActionsScreen(
    onOpenAction: (String) -> Unit,
    onOpenContacts: () -> Unit,
    onOpenHistory: () -> Unit,
    /** Learn & Warn is shown in Standard and Kiosk mode only (nobody uses the Server phone). */
    showLearnWarn: Boolean = false,
    onOpenLearn: () -> Unit = {},
    onOpenWarn: () -> Unit = {}
) {
    Scaffold(topBar = { TopAppBar(title = { Text("Actions", fontWeight = FontWeight.Bold) }) }) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(bottom = 24.dp)
        ) {
            SettingsSection(title = "Start") {
                ActionRegistry.all.forEachIndexed { i, action ->
                    if (i > 0) SettingsDivider()
                    SettingsNavRow(icon = action.icon(), title = action.title, supporting = action.subtitle) {
                        onOpenAction(action.id)
                    }
                }
            }
            SettingsSection(title = "Records") {
                SettingsNavRow(
                    icon = Icons.Default.Contacts,
                    title = "Recipients & agents",
                    supporting = "People you send to and agents you cash out with",
                    onClick = onOpenContacts
                )
                SettingsDivider()
                SettingsNavRow(icon = Icons.Default.History, title = "History", supporting = "Every action and its result", onClick = onOpenHistory)
            }
            if (showLearnWarn) {
                SettingsSection(title = "Learn & Warn") {
                    SettingsNavRow(
                        icon = Icons.Default.School,
                        title = "Learn",
                        supporting = "How to use TransPay, and scam warnings shared by users",
                        onClick = onOpenLearn
                    )
                    SettingsDivider()
                    SettingsNavRow(
                        icon = Icons.Default.Campaign,
                        title = "Warn",
                        supporting = "Share a scam you experienced, in text or voice",
                        onClick = onOpenWarn
                    )
                }
            }
        }
    }
}

// ======================= Action form =======================

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ActionFormScreen(
    actionId: String,
    viewModel: ActionsViewModel,
    onBack: () -> Unit,
    onStarted: (String) -> Unit
) {
    val action = ActionRegistry.get(actionId)
    if (action == null) {
        Text("This action is not available.", modifier = Modifier.padding(24.dp))
        return
    }
    val contacts by viewModel.contacts(action.contactKind).collectAsState()

    var pickedId by rememberSaveable { mutableStateOf<Long?>(null) }
    var name by rememberSaveable { mutableStateOf("") }
    var phone by rememberSaveable { mutableStateOf("") }
    var network by rememberSaveable { mutableStateOf<String?>(null) }
    val values = remember { mutableStateMapOf<String, String>() }
    var save by rememberSaveable { mutableStateOf(true) }
    var errors by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var pickerOpen by remember { mutableStateOf(false) }
    var submitting by remember { mutableStateOf(false) }

    fun pick(contact: ContactEntity) {
        pickedId = contact.id
        name = contact.name
        phone = contact.phone
        network = contact.network
        contact.agentCode?.let { values[Fields.AGENT_CODE] = it }
        errors = emptyMap()
    }

    if (pickerOpen) {
        ContactPickerDialog(
            title = "Saved ${action.contactLabel.lowercase()}s",
            contacts = contacts,
            onPick = { pick(it); pickerOpen = false },
            onDismiss = { pickerOpen = false }
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(action.title) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") } }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(action.contactLabel, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                if (contacts.isNotEmpty()) {
                    TextButton(onClick = { pickerOpen = true }) {
                        Icon(Icons.Default.Contacts, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Choose saved")
                    }
                }
            }
            FormField(name, "Name", errors[Fields.NAME]) { name = it; pickedId = null }
            FormField(phone, "Phone number", errors[Fields.PHONE], KeyboardType.Phone) {
                phone = it; pickedId = null
                GhanaNetworks.detect(it)?.let { detected -> network = detected } // from the number's prefix
            }
            Column {
                Text("Network", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Validation.NETWORKS.forEach { n ->
                        FilterChip(selected = network == n, onClick = { network = n; pickedId = null }, label = { Text(n) })
                    }
                }
                errors[Fields.NETWORK]?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }

            HorizontalDivider()

            action.fields.forEach { field ->
                FormField(
                    value = values[field.key].orEmpty(),
                    label = field.label,
                    error = errors[field.key],
                    keyboard = if (field.numeric) KeyboardType.Decimal else KeyboardType.Text,
                    supporting = field.hint
                ) { values[field.key] = it.take(field.maxLength) }
            }

            if (pickedId == null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.clickable { save = !save }
                ) {
                    Checkbox(checked = save, onCheckedChange = { save = it })
                    Text("Save ${action.contactLabel.lowercase()} for next time")
                }
            }

            Spacer(Modifier.height(4.dp))
            Button(
                enabled = !submitting,
                onClick = {
                    when (val result = action.validate(ActionInput(name, phone, network, values.toMap()))) {
                        is ValidationResult.Invalid -> errors = result.errors
                        is ValidationResult.Valid -> {
                            errors = emptyMap()
                            submitting = true
                            viewModel.startAction(action, result.action, pickedId, save && pickedId == null, onStarted)
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth().height(52.dp)
            ) { Text("Continue") }
            Text(
                "You'll be asked to approve before anything is sent.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun FormField(
    value: String,
    label: String,
    error: String?,
    keyboard: KeyboardType = KeyboardType.Text,
    supporting: String? = null,
    onChange: (String) -> Unit
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        isError = error != null,
        supportingText = (error ?: supporting)?.let { { Text(it) } },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = keyboard),
        modifier = Modifier.fillMaxWidth()
    )
}

@Composable
private fun ContactPickerDialog(
    title: String,
    contacts: List<ContactEntity>,
    onPick: (ContactEntity) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            LazyColumn {
                items(contacts, key = { it.id }) { c ->
                    SettingsRow(
                        icon = Icons.Default.Person,
                        title = c.name,
                        supporting = "${c.phone} · ${c.network}",
                        onClick = { onPick(c) }
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } }
    )
}

// ======================= Run status =======================

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ActionRunScreen(runId: String, viewModel: ActionsViewModel, safetyViewModel: SafetyViewModel, onDone: () -> Unit) {
    val run by remember(runId) { viewModel.observeRun(runId) }.collectAsState(initial = null)
    val alerts by remember(runId) { safetyViewModel.alertsFor(runId) }.collectAsState(initial = emptyList())
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(run?.let { ActionRegistry.get(it.actionId)?.title } ?: "Action") },
                navigationIcon = { IconButton(onClick = onDone) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") } }
            )
        }
    ) { padding ->
        val r = run
        Column(
            modifier = Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)
        ) {
            if (r == null) {
                Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                return@Column
            }
            val status = r.runStatus
            SettingsSection(title = "Status") {
                SettingsRow(
                    icon = statusIcon(status),
                    title = statusTitle(status),
                    supporting = r.statusReason ?: statusHint(status),
                    supportingMaxLines = if (status == RunStatus.FAILED) 12 else 4
                ) { StatusPill(statusLabel(status), statusTone(status)) }
            }
            if (alerts.isNotEmpty()) {
                val needsHand = alerts.any {
                    it.alertStatus == AlertStatus.FAILED ||
                        (it.alertStatus == AlertStatus.PENDING && it.channel == AlertChannel.SMS_MANUAL.name)
                }
                SettingsSection(title = "Trustees") {
                    SettingsRow(
                        icon = Icons.Default.Groups,
                        title = AlertRules.summary(alerts) ?: "",
                        supporting = alerts.firstNotNullOfOrNull { it.lastError }
                            ?: if (alerts.any { it.alertStatus == AlertStatus.PREPARED }) "Prepared in your SMS app. Delivery can't be confirmed." else null,
                        supportingMaxLines = 3
                    )
                    if (needsHand) {
                        SettingsDivider()
                        SettingsNavRow(
                            icon = Icons.Default.Sms,
                            title = "Send alert from SMS app",
                            supporting = "Opens your SMS app with the message ready",
                            onClick = { safetyViewModel.sendAlertsManually(r.id) }
                        )
                    }
                }
            }
            if (status == RunStatus.RUNNING) {
                val ussd by UssdRunner.state.collectAsState()
                val step = when (val u = ussd) {
                    is UssdRunner.State.Running -> u.step
                    is UssdRunner.State.AwaitingConfirm -> "Check the name MTN shows and confirm"
                    is UssdRunner.State.AwaitingPin -> "Waiting for the PIN"
                    else -> null
                }
                step?.let {
                    SettingsSection(title = "MTN") {
                        SettingsRow(icon = Icons.Default.Sync, title = it, supporting = "Don't touch the phone until it finishes.")
                    }
                }
            }
            RunDetails(r)
            val sendable = status == RunStatus.READY && ActionCoordinator.executor.isConfigured("${r.actionId}:${r.network}")
            val context = LocalContext.current
            var sendError by remember(runId) { mutableStateOf<String?>(null) }
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (sendable) {
                    // Paired with a Server phone: that phone dials MTN on its SIM; this phone confirms the name and gives the PIN.
                    val viaServer = remember(r.id) {
                        com.example.streetpay.data.AppPrefs.appMode(context) == com.example.streetpay.data.AppMode.STANDARD &&
                            RemoteActionClient.canUse(context)
                    }
                    Button(
                        onClick = {
                            sendError = null
                            if (viaServer) RemoteActionClient.send(context, r.id) { sendError = it }
                            else {
                                val activity = context.findFragmentActivity()
                                if (activity == null) sendError = "Couldn't open the fingerprint check."
                                else MtnUssdExecutor.sendNow(activity, r.id) { sendError = it }
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(if (viaServer) Icons.Default.Dns else Icons.Default.Fingerprint, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(if (viaServer) "Send on server phone" else "Send now")
                    }
                    if (viaServer) Text(
                        "The server phone dials MTN. You'll confirm the name and give your PIN here.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    sendError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
                }
                if (!status.isFinal && status != RunStatus.RUNNING && (status != RunStatus.READY || sendable)) {
                    OutlinedButton(onClick = { viewModel.cancelRun(r.id) }, modifier = Modifier.fillMaxWidth()) { Text("Cancel") }
                }
                Button(onClick = onDone, modifier = Modifier.fillMaxWidth()) { Text("Done") }
            }
        }
    }
}

@Composable
private fun RunDetails(r: ActionRunEntity) {
    SettingsSection(title = "Details") {
        SettingsRow(icon = Icons.Default.Person, title = r.name, supporting = "${r.phone} · ${r.network}")
        SettingsDivider()
        SettingsRow(icon = Icons.Default.Payments, title = Validation.formatAmount(r.amountPesewas), supporting = "Amount")
        r.reference?.let { SettingsDivider(); SettingsRow(icon = Icons.Default.Notes, title = it, supporting = "Reference") }
        r.agentCode?.let { SettingsDivider(); SettingsRow(icon = Icons.Default.Badge, title = it, supporting = "Agent ID") }
        SettingsDivider()
        SettingsRow(icon = Icons.Default.Schedule, title = formatDateTime(r.createdAt), supporting = "Started in ${r.mode.lowercase().replaceFirstChar { it.uppercase() }} mode")
    }
}

private fun statusIcon(s: RunStatus) = when (s) {
    RunStatus.SUCCEEDED -> Icons.Default.CheckCircle
    RunStatus.REJECTED, RunStatus.FAILED, RunStatus.EXPIRED, RunStatus.CANCELLED -> Icons.Default.Block
    RunStatus.READY -> Icons.Default.Info
    else -> Icons.Default.HourglassTop
}

private fun statusTitle(s: RunStatus) = when (s) {
    RunStatus.DRAFT -> "Checking"
    RunStatus.AWAITING_AUTHORIZATION -> "Waiting for approval"
    RunStatus.AUTHORIZED -> "Approved"
    RunStatus.READY -> "Approved, not sent yet"
    RunStatus.RUNNING -> "Sending"
    RunStatus.SUCCEEDED -> "Completed"
    RunStatus.FAILED -> "Failed"
    RunStatus.REJECTED -> "Not approved"
    RunStatus.EXPIRED -> "Approval timed out"
    RunStatus.CANCELLED -> "Cancelled"
}

private fun statusHint(s: RunStatus) = when (s) {
    RunStatus.AWAITING_AUTHORIZATION -> "Approve on the confirmation screen. It expires after 90 seconds."
    RunStatus.SUCCEEDED -> "Confirmed by the network."
    RunStatus.EXPIRED -> "Nothing was sent."
    RunStatus.REJECTED, RunStatus.CANCELLED -> "Nothing was sent."
    else -> null
}

fun statusLabel(s: RunStatus) = when (s) {
    RunStatus.AWAITING_AUTHORIZATION -> "Waiting"
    RunStatus.READY -> "Not sent"
    RunStatus.SUCCEEDED -> "Done"
    else -> s.name.lowercase().replaceFirstChar { it.uppercase() }.replace('_', ' ')
}

fun statusTone(s: RunStatus) = when (s) {
    RunStatus.SUCCEEDED -> StatusTone.POSITIVE
    RunStatus.FAILED, RunStatus.REJECTED -> StatusTone.ERROR
    RunStatus.AWAITING_AUTHORIZATION, RunStatus.RUNNING, RunStatus.DRAFT, RunStatus.AUTHORIZED, RunStatus.READY -> StatusTone.WARNING
    RunStatus.EXPIRED, RunStatus.CANCELLED -> StatusTone.NEUTRAL
}

private fun formatDateTime(at: Long) = SimpleDateFormat("d MMM yyyy, h:mm a", Locale.getDefault()).format(Date(at))

// ======================= History =======================

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ActionHistoryScreen(viewModel: ActionsViewModel, safetyViewModel: SafetyViewModel, onBack: () -> Unit, onOpenRun: (String) -> Unit) {
    val runs by viewModel.history.collectAsState()
    val alerts by safetyViewModel.alerts.collectAsState()
    val alertsByRun = remember(alerts) { alerts.groupBy { it.runId } }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("History") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") } }
            )
        }
    ) { padding ->
        if (runs.isEmpty()) {
            EmptyState(Modifier.padding(padding), Icons.Default.History, "No actions yet")
            return@Scaffold
        }
        LazyColumn(modifier = Modifier.padding(padding).fillMaxSize(), contentPadding = PaddingValues(vertical = 8.dp)) {
            items(runs, key = { it.id }) { r ->
                val action = ActionRegistry.get(r.actionId)
                SettingsRow(
                    icon = action?.icon() ?: Icons.Default.History,
                    title = "${action?.title ?: r.actionId} · ${Validation.formatAmount(r.amountPesewas)}",
                    supporting = listOfNotNull(
                        "${r.name} · ${formatDateTime(r.createdAt)}",
                        alertsByRun[r.id]?.let { AlertRules.summary(it) }
                    ).joinToString("\n"),
                    supportingMaxLines = 3,
                    onClick = { onOpenRun(r.id) }
                ) { StatusPill(statusLabel(r.runStatus), statusTone(r.runStatus)) }
            }
        }
    }
}

@Composable
private fun EmptyState(modifier: Modifier, icon: ImageVector, text: String) {
    Column(
        modifier = modifier.fillMaxSize().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(40.dp))
        Spacer(Modifier.height(8.dp))
        Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

// ======================= Contacts =======================

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ContactsScreen(viewModel: ActionsViewModel, onBack: () -> Unit) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val kind = if (tab == 0) ContactKind.RECIPIENT else ContactKind.AGENT
    val contacts by viewModel.contacts(kind).collectAsState()
    var query by rememberSaveable { mutableStateOf("") }
    var editing by remember { mutableStateOf<ContactEntity?>(null) }
    var adding by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<ContactEntity?>(null) }

    if (adding || editing != null) {
        ContactEditDialog(
            kind = kind,
            existing = editing,
            viewModel = viewModel,
            onDone = { adding = false; editing = null },
            onDelete = { deleting = it; editing = null }
        )
    }
    deleting?.let { c ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete ${c.name}?") },
            text = { Text("This only removes the saved details. Past history is kept.") },
            confirmButton = {
                TextButton(
                    onClick = { viewModel.deleteContact(c); deleting = null },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } }
        )
    }

    Scaffold(
        topBar = {
            Column {
                TopAppBar(
                    title = { Text("Recipients & agents") },
                    navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") } }
                )
                TabRow(selectedTabIndex = tab) {
                    Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("Recipients") })
                    Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("Agents") })
                }
            }
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { adding = true },
                icon = { Icon(Icons.Default.PersonAdd, contentDescription = null) },
                text = { Text(if (kind == ContactKind.AGENT) "Add agent" else "Add recipient") }
            )
        }
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("Search name or number") },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                singleLine = true,
                shape = RoundedCornerShape(28.dp),
                modifier = Modifier.fillMaxWidth().padding(16.dp)
            )
            val q = query.trim().lowercase()
            val shown = contacts.filter { q.isEmpty() || it.name.lowercase().contains(q) || it.phone.contains(q.filter(Char::isDigit).ifEmpty { "\u0000" }) }
            if (shown.isEmpty()) {
                EmptyState(Modifier, Icons.Default.Contacts, if (contacts.isEmpty()) "Nothing saved yet" else "No match")
            } else {
                LazyColumn(contentPadding = PaddingValues(bottom = 96.dp)) {
                    items(shown, key = { it.id }) { c ->
                        SettingsRow(
                            icon = if (kind == ContactKind.AGENT) Icons.Default.Storefront else Icons.Default.Person,
                            title = c.name,
                            supporting = listOfNotNull(c.phone, c.network, c.agentCode?.let { "ID $it" }).joinToString(" · "),
                            onClick = { editing = c }
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ContactEditDialog(
    kind: ContactKind,
    existing: ContactEntity?,
    viewModel: ActionsViewModel,
    onDone: () -> Unit,
    onDelete: (ContactEntity) -> Unit
) {
    var name by remember { mutableStateOf(existing?.name.orEmpty()) }
    var phone by remember { mutableStateOf(existing?.phone.orEmpty()) }
    var network by remember { mutableStateOf(existing?.network) }
    var agentCode by remember { mutableStateOf(existing?.agentCode.orEmpty()) }
    var error by remember { mutableStateOf<Pair<String, String>?>(null) }
    val noun = if (kind == ContactKind.AGENT) "agent" else "recipient"

    AlertDialog(
        onDismissRequest = onDone,
        title = { Text(if (existing == null) "Add $noun" else "Edit $noun") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                FormField(name, "Name", error?.takeIf { it.first == "name" }?.second) { name = it }
                FormField(phone, "Phone number", error?.takeIf { it.first == "phone" }?.second, KeyboardType.Phone) { phone = it }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Validation.NETWORKS.forEach { n -> FilterChip(selected = network == n, onClick = { network = n }, label = { Text(n) }) }
                }
                error?.takeIf { it.first == "network" }?.let { Text(it.second, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                if (kind == ContactKind.AGENT) {
                    FormField(agentCode, "Agent ID (optional)", null) { agentCode = it.take(20) }
                }
                if (existing != null) {
                    TextButton(
                        onClick = { onDelete(existing) },
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                    ) { Text("Delete") }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                viewModel.saveContact(existing, kind, name, phone, network, agentCode) { result ->
                    when (result) {
                        ActionsViewModel.SaveResult.Saved -> onDone()
                        is ActionsViewModel.SaveResult.Error -> error = result.field to result.message
                    }
                }
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDone) { Text("Cancel") } }
    )
}
