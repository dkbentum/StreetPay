package com.example.streetpay.ui.screens

import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import com.example.streetpay.SecurePinStore
import com.example.streetpay.ussd.MoMoPinVault

fun Context.findFragmentActivity(): FragmentActivity? {
    var c: Context? = this
    while (c is ContextWrapper) {
        if (c is FragmentActivity) return c
        c = c.baseContext
    }
    return null
}

/**
 * Save / change / remove the MoMo PIN used for balance checks. Saving and removing need the
 * phone's fingerprint (or screen lock); the PIN is never shown again.
 */
@Composable
fun MoMoPinFlow(onDone: (saved: Boolean) -> Unit) {
    val context = LocalContext.current
    val activity = remember { context.findFragmentActivity() }
    val status = remember { MoMoPinVault.status(context) }
    var error by remember { mutableStateOf<String?>(null) }
    var pin by remember { mutableStateOf("") }
    var again by remember { mutableStateOf("") }

    if (status == MoMoPinVault.Status.NO_LOCK_SET_UP || activity == null) {
        AlertDialog(
            onDismissRequest = { onDone(false) },
            title = { Text("Fingerprint needed") },
            text = { Text("To save your MoMo PIN safely, first set up a fingerprint (or a screen lock) in the phone's Settings > Security.") },
            confirmButton = { TextButton(onClick = { onDone(false) }) { Text("OK") } }
        )
        return
    }

    val hasSaved = MoMoPinVault.hasSaved(context)
    AlertDialog(
        onDismissRequest = { onDone(false) },
        title = { Text(if (hasSaved) "Change MoMo PIN" else "Save MoMo PIN") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    if (status == MoMoPinVault.Status.NEEDS_RESAVE)
                        "Your fingerprints changed, so the old saved PIN was locked away. Save it again."
                    else "TransPay types this PIN into the MTN menu only during a balance check you start. " +
                        "It's locked with your fingerprint and never shown, synced or backed up.",
                    style = MaterialTheme.typography.bodyMedium
                )
                PinBox(pin, "MoMo PIN") { pin = it; error = null }
                PinBox(again, "Repeat MoMo PIN") { again = it; error = null }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                if (hasSaved) {
                    TextButton(
                        onClick = {
                            MoMoPinVault.unlock(activity, "Remove MoMo PIN", "Confirm it's you") { p, _ ->
                                p?.fill('0')
                                if (p != null || status == MoMoPinVault.Status.NEEDS_RESAVE) { MoMoPinVault.remove(context); onDone(false) }
                            }
                        },
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                    ) { Text("Remove saved PIN") }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                when {
                    !SecurePinStore.isValidFormat(pin) -> error = "Use the 4 to 6 digits of your MoMo PIN"
                    pin != again -> error = "The two PINs don't match"
                    else -> {
                        val chars = pin.toCharArray()
                        pin = ""; again = ""
                        MoMoPinVault.save(activity, chars) { ok, message ->
                            if (ok) onDone(true) else error = message ?: "Not saved."
                        }
                    }
                }
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = { onDone(false) }) { Text("Cancel") } }
    )
}

@Composable
internal fun PinBox(value: String, label: String, onChange: (String) -> Unit) {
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
