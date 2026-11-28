package com.example.streetpay.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.example.streetpay.SecurePinStore
import com.example.streetpay.security.AdminPinStore

/**
 * Set / change / remove the MoMo PIN used for USSD checks. Always behind the admin PIN (created
 * first if there isn't one). The saved PIN is never shown again.
 */
@Composable
fun MoMoPinFlow(onDone: (saved: Boolean) -> Unit) {
    val context = LocalContext.current
    val hasAdmin = remember { AdminPinStore.hasPin(context, AdminPinStore.Kind.ADMIN) }
    var stage by remember { mutableStateOf(if (hasAdmin) "verify" else "createAdmin") }

    when (stage) {
        "createAdmin" -> SetPinDialog(
            title = "Create admin PIN",
            message = "The MoMo PIN is protected by an admin PIN. Create one first (different from your MoMo PIN).",
            onSet = { AdminPinStore.setPin(context, AdminPinStore.Kind.ADMIN, it); stage = "enter" },
            onDismiss = { onDone(false) }
        )
        "verify" -> VerifyPinDialog(
            title = "Admin PIN",
            message = "Enter the admin PIN to change the saved MoMo PIN.",
            verify = { AdminPinStore.verify(context, AdminPinStore.Kind.ADMIN, it) },
            onVerified = { stage = "enter" },
            onDismiss = { onDone(false) }
        )
        "enter" -> MoMoPinEntryDialog(
            hasSaved = remember { SecurePinStore.getPin(context) != null },
            onSave = { SecurePinStore.savePin(context, it); onDone(true) },
            onRemove = { SecurePinStore.clearPin(context); onDone(false) },
            onDismiss = { onDone(false) }
        )
    }
}

@Composable
private fun MoMoPinEntryDialog(hasSaved: Boolean, onSave: (String) -> Unit, onRemove: () -> Unit, onDismiss: () -> Unit) {
    var pin by remember { mutableStateOf("") }
    var again by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (hasSaved) "Change MoMo PIN" else "Save MoMo PIN") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "TransPay types this PIN into the MTN menu only during a balance check you start. " +
                        "It's stored encrypted on this phone and never shown, synced or sent anywhere else.",
                    style = MaterialTheme.typography.bodyMedium
                )
                PinBox(pin, "MoMo PIN") { pin = it; error = null }
                PinBox(again, "Repeat MoMo PIN") { again = it; error = null }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                if (hasSaved) {
                    TextButton(onClick = onRemove, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                        Text("Remove saved PIN")
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                when {
                    !SecurePinStore.isValidFormat(pin) -> error = "Use the 4 to 6 digits of your MoMo PIN"
                    pin != again -> error = "The two PINs don't match"
                    else -> onSave(pin)
                }
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
private fun PinBox(value: String, label: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = { v -> onChange(v.filter { it.isDigit() }.take(6)) },
        label = { Text(label) },
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
        modifier = Modifier.fillMaxWidth()
    )
}
