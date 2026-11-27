package com.example.streetpay.ui.screens.settings

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.example.streetpay.actions.ActionRegistry
import com.example.streetpay.actions.Validation
import com.example.streetpay.safety.AlertChannel
import com.example.streetpay.safety.LimitRules
import com.example.streetpay.safety.OverLimitPolicy
import com.example.streetpay.safety.TrusteeAlerts
import com.example.streetpay.safety.TrusteeEntity
import com.example.streetpay.security.AdminPinStore
import com.example.streetpay.ui.screens.SetPinDialog
import com.example.streetpay.ui.screens.VerifyPinDialog
import com.example.streetpay.ui.viewmodel.SafetyViewModel

private sealed class PendingChange {
    data class Limit(val actionId: String?) : PendingChange() // null = all actions
    object Policy : PendingChange()
}

/**
 * Settings > Limits & trustees. Changing a limit or the policy asks for the admin PIN first
 * (and creates one if none exists yet).
 */
@Composable
fun LimitsAndTrusteesSection(viewModel: SafetyViewModel, onOpenTrustees: () -> Unit) {
    val context = LocalContext.current
    val state by viewModel.settings.collectAsState()
    val trustees by viewModel.trustees.collectAsState()

    var pending by remember { mutableStateOf<PendingChange?>(null) }
    var pinStage by remember { mutableStateOf<String?>(null) } // "verify" | "create"
    var editing by remember { mutableStateOf<PendingChange?>(null) }
    var channelDialog by remember { mutableStateOf(false) }
    var nameDialog by remember { mutableStateOf(false) }

    fun requestChange(change: PendingChange) {
        pending = change
        pinStage = if (AdminPinStore.hasPin(context, AdminPinStore.Kind.ADMIN)) "verify" else "create"
    }

    when (pinStage) {
        "verify" -> VerifyPinDialog(
            title = "Admin PIN",
            message = "Enter the admin PIN to change limits.",
            verify = { AdminPinStore.verify(context, AdminPinStore.Kind.ADMIN, it) },
            onVerified = { pinStage = null; editing = pending },
            onDismiss = { pinStage = null; pending = null }
        )
        "create" -> SetPinDialog(
            title = "Create admin PIN",
            message = "Limits are protected by an admin PIN so they can't be changed without it.",
            onSet = { AdminPinStore.setPin(context, AdminPinStore.Kind.ADMIN, it); pinStage = null; editing = pending },
            onDismiss = { pinStage = null; pending = null }
        )
    }

    when (val e = editing) {
        is PendingChange.Limit -> LimitDialog(
            title = e.actionId?.let { ActionRegistry.get(it)?.title + " limit" } ?: "Limit per action",
            current = if (e.actionId == null) state.limits.generalLimit else state.limits.perAction[e.actionId],
            noneLabel = if (e.actionId == null) "No limit" else "Use the general limit",
            onSave = { value ->
                if (e.actionId == null) viewModel.setGeneralLimit(value) else viewModel.setActionLimit(e.actionId, value)
                editing = null; pending = null
            },
            onDismiss = { editing = null; pending = null }
        )
        PendingChange.Policy -> ChoiceDialog(
            title = "When an action is over the limit",
            options = OverLimitPolicy.entries.map { it to (it.title to it.description) },
            selected = state.limits.policy,
            onSelect = { viewModel.setPolicy(it); editing = null; pending = null },
            onDismiss = { editing = null; pending = null }
        )
        null -> Unit
    }

    if (channelDialog) {
        ChoiceDialog(
            title = "How trustees are alerted",
            options = listOf(
                AlertChannel.SMS_AUTOMATIC to (AlertChannel.SMS_AUTOMATIC.title to "Sent from this phone right away (uses your airtime)"),
                AlertChannel.SMS_MANUAL to (AlertChannel.SMS_MANUAL.title to "Opens your SMS app with the message; you press send")
            ),
            selected = state.channel,
            onSelect = { viewModel.setChannel(it); channelDialog = false },
            onDismiss = { channelDialog = false }
        )
    }
    if (nameDialog) {
        TextDialog(
            title = "Your name for alerts",
            label = "Name trustees will see",
            initial = state.alertName.orEmpty(),
            onSave = { viewModel.setAlertName(it); nameDialog = false },
            onDismiss = { nameDialog = false }
        )
    }

    val smsAllowed = TrusteeAlerts.hasSmsPermission(context)
    SettingsSection(
        title = "Limits & trustees",
        footer = if (state.damaged) "Safety settings couldn't be read, so actions are blocked. Set the limits again."
        else "Trustees are only informed. They can't approve or stop an action."
    ) {
        SettingsNavRow(
            icon = Icons.Default.Shield,
            title = "Limit per action",
            supporting = "Applies to every action",
            value = state.limits.generalLimit?.let(LimitRules::formatGhs) ?: "No limit",
            onClick = { requestChange(PendingChange.Limit(null)) }
        )
        ActionRegistry.all.forEach { action ->
            SettingsDivider()
            SettingsNavRow(
                icon = Icons.Default.Tune,
                title = "${action.title} limit",
                value = state.limits.perAction[action.id]?.let(LimitRules::formatGhs) ?: "General",
                onClick = { requestChange(PendingChange.Limit(action.id)) }
            )
        }
        SettingsDivider()
        SettingsNavRow(
            icon = Icons.Default.Gavel,
            title = "When over the limit",
            supporting = state.limits.policy.description,
            value = state.limits.policy.title,
            onClick = { requestChange(PendingChange.Policy) }
        )
        SettingsDivider()
        SettingsNavRow(
            icon = Icons.Default.Groups,
            title = "Trustees",
            supporting = "Told by SMS when an action is over the limit",
            value = if (trustees.isEmpty()) "None" else trustees.size.toString(),
            onClick = onOpenTrustees
        )
        SettingsDivider()
        SettingsNavRow(
            icon = Icons.Default.Sms,
            title = "Alert method",
            supporting = if (state.channel == AlertChannel.SMS_AUTOMATIC && !smsAllowed)
                "SMS permission not allowed, so alerts are prepared for you to send" else null,
            value = if (state.channel == AlertChannel.SMS_AUTOMATIC) "Automatic" else "Prepare",
            onClick = { channelDialog = true }
        )
        SettingsDivider()
        SettingsNavRow(
            icon = Icons.Default.Badge,
            title = "Your name for alerts",
            value = state.alertName ?: "This phone",
            onClick = { nameDialog = true }
        )
    }
}

@Composable
private fun LimitDialog(title: String, current: Long?, noneLabel: String, onSave: (Long?) -> Unit, onDismiss: () -> Unit) {
    var text by remember { mutableStateOf(current?.let { "%d.%02d".format(it / 100, it % 100) }.orEmpty()) }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                Text("Actions above this amount follow your over-limit rule.", style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it; error = null },
                    label = { Text("Amount (GHS)") },
                    singleLine = true,
                    isError = error != null,
                    supportingText = error?.let { { Text(it) } },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.fillMaxWidth()
                )
                TextButton(onClick = { onSave(null) }) { Text(noneLabel) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val p = Validation.amountToPesewas(text)
                if (p == null) error = "Enter an amount above 0" else onSave(p)
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
private fun <T> ChoiceDialog(
    title: String,
    options: List<Pair<T, Pair<String, String>>>,
    selected: T,
    onSelect: (T) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                options.forEach { (value, labels) ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .selectable(selected = value == selected, role = Role.RadioButton) { onSelect(value) }
                            .padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(selected = value == selected, onClick = null)
                        Spacer(Modifier.width(12.dp))
                        Column {
                            Text(labels.first, style = MaterialTheme.typography.bodyLarge)
                            Text(labels.second, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } }
    )
}

@Composable
private fun TextDialog(title: String, label: String, initial: String, onSave: (String) -> Unit, onDismiss: () -> Unit) {
    var text by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it.take(30) },
                label = { Text(label) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = { TextButton(onClick = { onSave(text) }) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

// ======================= Trustees screen =======================

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TrusteesScreen(viewModel: SafetyViewModel, onBack: () -> Unit) {
    val context = LocalContext.current
    val trustees by viewModel.trustees.collectAsState()
    val state by viewModel.settings.collectAsState()
    var editing by remember { mutableStateOf<TrusteeEntity?>(null) }
    var adding by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf<TrusteeEntity?>(null) }
    var permissionNote by remember { mutableStateOf<String?>(null) }

    val smsPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        permissionNote = if (granted) null else "SMS permission not allowed. Alerts will open your SMS app for you to send."
    }

    if (adding || editing != null) {
        TrusteeDialog(
            existing = editing,
            viewModel = viewModel,
            onSaved = { wasFirst ->
                adding = false; editing = null
                // Ask for SMS permission only when it's first needed.
                if (wasFirst && state.channel == AlertChannel.SMS_AUTOMATIC && !TrusteeAlerts.hasSmsPermission(context)) {
                    smsPermission.launch(Manifest.permission.SEND_SMS)
                }
            },
            onDismiss = { adding = false; editing = null },
            isFirst = trustees.isEmpty()
        )
    }
    removing?.let { t ->
        VerifyPinDialog(
            title = "Remove ${t.name}?",
            message = "They will no longer get alerts. Enter the admin PIN to confirm.",
            verify = { AdminPinStore.verify(context, AdminPinStore.Kind.ADMIN, it) },
            onVerified = { viewModel.removeTrustee(t); removing = null },
            onDismiss = { removing = null }
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Trustees") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") } }
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { adding = true },
                icon = { Icon(Icons.Default.PersonAdd, contentDescription = null) },
                text = { Text("Add trustee") }
            )
        }
    ) { padding ->
        LazyColumn(modifier = Modifier.padding(padding).fillMaxSize(), contentPadding = PaddingValues(bottom = 96.dp)) {
            item {
                Text(
                    "Trustees get a short SMS when an action is over your limit. They are only informed: they can't approve or stop anything.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(16.dp)
                )
                permissionNote?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = 16.dp))
                }
            }
            items(trustees, key = { it.id }) { t ->
                SettingsRow(
                    icon = Icons.Default.Person,
                    title = t.name,
                    supporting = listOfNotNull(t.phone, t.relationship).joinToString(" · "),
                    onClick = { editing = t }
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Switch(checked = t.notifyOnOverLimit, onCheckedChange = { viewModel.setTrusteeNotify(t, it) })
                        IconButton(onClick = { removing = t }) {
                            Icon(Icons.Default.Delete, contentDescription = "Remove", tint = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
            if (trustees.isEmpty()) {
                item {
                    Text("No trustees yet.", color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(16.dp))
                }
            }
        }
    }
}

@Composable
private fun TrusteeDialog(
    existing: TrusteeEntity?,
    viewModel: SafetyViewModel,
    onSaved: (wasFirst: Boolean) -> Unit,
    onDismiss: () -> Unit,
    isFirst: Boolean
) {
    var name by remember { mutableStateOf(existing?.name.orEmpty()) }
    var phone by remember { mutableStateOf(existing?.phone.orEmpty()) }
    var relationship by remember { mutableStateOf(existing?.relationship.orEmpty()) }
    var error by remember { mutableStateOf<Pair<String, String>?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (existing == null) "Add trustee" else "Edit trustee") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true,
                    isError = error?.first == "name", supportingText = error?.takeIf { it.first == "name" }?.let { { Text(it.second) } },
                    modifier = Modifier.fillMaxWidth())
                OutlinedTextField(phone, { phone = it }, label = { Text("Phone number") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                    isError = error?.first == "phone", supportingText = error?.takeIf { it.first == "phone" }?.let { { Text(it.second) } },
                    modifier = Modifier.fillMaxWidth())
                OutlinedTextField(relationship, { relationship = it.take(30) }, label = { Text("Relationship (optional)") },
                    singleLine = true, modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            TextButton(onClick = {
                viewModel.saveTrustee(existing, name, phone, relationship) { r ->
                    when (r) {
                        SafetyViewModel.SaveResult.Saved -> onSaved(isFirst && existing == null)
                        is SafetyViewModel.SaveResult.Error -> error = r.field to r.message
                    }
                }
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}
