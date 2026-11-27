package com.example.streetpay.ui.screens.actions

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.example.streetpay.auth.AuthorizationManager
import com.example.streetpay.auth.AuthorizationManager.Requirement
import com.example.streetpay.security.AdminPinStore
import com.example.streetpay.ui.screens.VerifyPinDialog
import kotlinx.coroutines.delay

/**
 * Full-screen confirmation for an action, shown on top of any screen:
 *  - Standard: Approve (with the phone's screen lock when it has one).
 *  - Kiosk, or an over-limit action: admin PIN.
 *  - Request from the Server phone (on the paired Standard phone): screen lock, or admin PIN;
 *    for over-limit actions, the Server phone's admin PIN (checked by the Server phone).
 * Closing, Reject, or letting the time run out never approves.
 */
@Composable
fun AuthorizationDialog() {
    val context = LocalContext.current
    val prompt by AuthorizationManager.prompt.collectAsState()
    val p = prompt ?: return

    var now by remember(p.requestId) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(p.requestId) {
        while (true) {
            now = System.currentTimeMillis()
            if (now >= p.expiresAt) {
                AuthorizationManager.dismissExpired(p)
                break
            }
            delay(500)
        }
    }
    val secondsLeft = ((p.expiresAt - now) / 1000).coerceAtLeast(0)

    var askPin by remember(p.requestId) { mutableStateOf(false) }
    var acknowledged by remember(p.requestId) { mutableStateOf(false) }
    var serverPin by remember(p.requestId) { mutableStateOf("") }
    val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
    val hasScreenLock = keyguard.isDeviceSecure
    val hasAdminPin = remember(p.requestId) { AdminPinStore.hasPin(context, AdminPinStore.Kind.ADMIN) }

    val credentialLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            AuthorizationManager.answerLocal(context, p, approved = true, by = "screen lock")
        }
    }

    fun approve() {
        when (p.requirement) {
            Requirement.ADMIN_PIN -> askPin = true
            Requirement.APPROVE_OR_SCREEN_LOCK ->
                if (hasScreenLock) launchCredential(keyguard, p.summary.actionTitle)?.let(credentialLauncher::launch)
                    ?: AuthorizationManager.answerLocal(context, p, true, "this phone")
                else AuthorizationManager.answerLocal(context, p, approved = true, by = "this phone")
            Requirement.SCREEN_LOCK_OR_ADMIN_PIN ->
                if (hasScreenLock) launchCredential(keyguard, p.summary.actionTitle)?.let(credentialLauncher::launch)
                else if (hasAdminPin) askPin = true
            // The server phone checks this PIN itself; a wrong one is treated as a rejection there.
            Requirement.SERVER_ADMIN_PIN ->
                AuthorizationManager.answerLocal(context, p, approved = true, by = "server admin PIN", serverPin = serverPin)
        }
    }

    val canApprove = when (p.requirement) {
        Requirement.SCREEN_LOCK_OR_ADMIN_PIN -> hasScreenLock || hasAdminPin
        Requirement.SERVER_ADMIN_PIN -> AdminPinStore.isValidFormat(serverPin)
        else -> true
    } && (!p.requireAcknowledgement || acknowledged)

    if (askPin) {
        VerifyPinDialog(
            title = "Admin PIN",
            message = "Enter the admin PIN to approve.",
            verify = { AdminPinStore.verify(context, AdminPinStore.Kind.ADMIN, it) },
            onVerified = { askPin = false; AuthorizationManager.answerLocal(context, p, approved = true, by = "admin PIN") },
            onDismiss = { askPin = false }
        )
        return
    }

    AlertDialog(
        onDismissRequest = {},
        properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false, usePlatformDefaultWidth = false),
        modifier = Modifier.fillMaxWidth().padding(16.dp),
        icon = { Icon(Icons.Default.VerifiedUser, contentDescription = null) },
        title = { Text(if (p.remote) "Approve on this phone?" else "Approve ${p.summary.actionTitle}?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                p.warning?.let { warning ->
                    Surface(color = MaterialTheme.colorScheme.errorContainer, shape = RoundedCornerShape(12.dp)) {
                        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                            Spacer(Modifier.width(8.dp))
                            Text(warning, color = MaterialTheme.colorScheme.onErrorContainer, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
                if (p.remote) Text("Your server phone wants to:", style = MaterialTheme.typography.bodyMedium)
                Text(p.summary.actionTitle, style = MaterialTheme.typography.titleMedium)
                Text(p.summary.amountText, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                Text("${p.summary.name}\n${p.summary.phone} · ${p.summary.network}", style = MaterialTheme.typography.bodyLarge)
                p.summary.extra?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                if (p.requirement == Requirement.SERVER_ADMIN_PIN) {
                    OutlinedTextField(
                        value = serverPin,
                        onValueChange = { v -> serverPin = v.filter { it.isDigit() }.take(AdminPinStore.MAX_PIN_LENGTH) },
                        label = { Text("Server phone's admin PIN") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                if (p.requireAcknowledgement) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { acknowledged = !acknowledged }) {
                        Checkbox(checked = acknowledged, onCheckedChange = { acknowledged = it })
                        Text("I understand this is above my limit")
                    }
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    "Check the name and number. Expires in $secondsLeft s.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (p.requirement == Requirement.SCREEN_LOCK_OR_ADMIN_PIN && !hasScreenLock && !hasAdminPin) {
                    Text(
                        "To approve requests from the server phone, set a screen lock or an admin PIN on this phone.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        },
        confirmButton = {
            Button(enabled = canApprove, onClick = { approve() }) {
                Text(if (p.requirement == Requirement.ADMIN_PIN) "Approve with PIN" else "Approve")
            }
        },
        dismissButton = {
            TextButton(
                onClick = { AuthorizationManager.answerLocal(context, p, approved = false, by = "this phone") },
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
            ) { Text("Reject") }
        }
    )
}

@Suppress("DEPRECATION")
private fun launchCredential(keyguard: KeyguardManager, title: String) =
    keyguard.createConfirmDeviceCredentialIntent("Approve $title", "Confirm it's you to approve this action")
