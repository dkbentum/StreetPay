package com.example.streetpay.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Fingerprint
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.example.streetpay.SecurePinStore
import com.example.streetpay.actions.RemoteActionClient
import com.example.streetpay.ussd.MoMoPinVault
import com.example.streetpay.ussd.MtnProcedures
import com.example.streetpay.ussd.RemoteBalanceClient
import kotlinx.coroutines.delay

/**
 * Paired Standard phone: the Server phone reached the MTN PIN screen of a balance check or a
 * payment this phone started. Approve with the fingerprint (saved PIN) or type the PIN; Reject
 * cancels it. Also shows MTN's recipient name for a payment, to confirm before the PIN.
 */
@Composable
fun RemotePinDialog() {
    val balancePin by RemoteBalanceClient.pinRequest.collectAsState()
    val paymentPin by RemoteActionClient.pinRequest.collectAsState()
    val confirm by RemoteActionClient.confirm.collectAsState()
    val context = LocalContext.current

    confirm?.let { RemoteConfirmDialog(it); return }
    paymentPin?.let { r ->
        PinPrompt(r, "Approve payment", "${r.serverName} is sending the payment you started and needs your MoMo PIN.", feeMustBeZero = false) {
            RemoteActionClient.answerPin(context, r, it)
        }
        return
    }
    balancePin?.let { r ->
        PinPrompt(r, "Approve balance check", "${r.serverName} is checking your MoMo balance and needs the PIN.", feeMustBeZero = true) {
            RemoteBalanceClient.answer(context, r, it)
        }
    }
}

@Composable
private fun PinPrompt(
    r: RemoteBalanceClient.PinRequest,
    title: String,
    message: String,
    feeMustBeZero: Boolean,
    answer: (CharArray?) -> Unit
) {
    val context = LocalContext.current
    val activity = remember { context.findFragmentActivity() }
    val saved = remember(r.requestId) { MoMoPinVault.status(context) == MoMoPinVault.Status.READY }
    var typed by remember(r.requestId) { mutableStateOf("") }
    var now by remember(r.requestId) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(r.requestId) {
        while (System.currentTimeMillis() < r.expiresAt) { now = System.currentTimeMillis(); delay(500) }
        answer(null)
    }

    AlertDialog(
        onDismissRequest = {},
        icon = { Icon(Icons.Default.Fingerprint, contentDescription = null) },
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(message)
                Text("Fee: GHS %d.%02d".format(r.feePesewas / 100, r.feePesewas % 100), style = MaterialTheme.typography.titleMedium)
                if (feeMustBeZero && r.feePesewas != 0L) Text("A balance check should be free, so this can't be approved.", color = MaterialTheme.colorScheme.error)
                if (!saved) PinBox(typed, "MoMo PIN") { typed = it }
                Text("Expires in ${((r.expiresAt - now) / 1000).coerceAtLeast(0)} s", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = {
            Button(
                enabled = (!feeMustBeZero || r.feePesewas == 0L) && (saved || SecurePinStore.isValidFormat(typed)),
                onClick = {
                    if (saved && activity != null) {
                        MoMoPinVault.unlock(activity, title, "On ${r.serverName}") { pin, _ ->
                            if (pin != null) answer(pin)
                        }
                    } else {
                        val chars = typed.toCharArray()
                        typed = ""
                        answer(chars)
                    }
                }
            ) { Text(if (saved) "Use fingerprint" else "Send PIN") }
        },
        dismissButton = { TextButton(onClick = { answer(null) }) { Text("Reject") } }
    )
}

@Composable
private fun RemoteConfirmDialog(r: RemoteActionClient.ConfirmRequest) {
    var now by remember(r.requestId) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(r.requestId) {
        while (System.currentTimeMillis() < r.expiresAt) { now = System.currentTimeMillis(); delay(500) }
        RemoteActionClient.answerConfirm(r, false)
    }
    fun money(key: String) = r.data[key]?.toLongOrNull()?.let { "GHS %d.%02d".format(it / 100, it % 100) }

    AlertDialog(
        onDismissRequest = {},
        icon = { Icon(Icons.Default.Person, contentDescription = null) },
        title = { Text("Is this the right person?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                Text("MTN says the number belongs to", style = MaterialTheme.typography.bodyMedium)
                Text(
                    r.data[MtnProcedures.KEY_CONFIRM_NAME] ?: "Unknown name",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    listOfNotNull(
                        money(MtnProcedures.KEY_CONFIRM_AMOUNT),
                        money(MtnProcedures.KEY_FEE)?.let { "fee $it" },
                        money(MtnProcedures.KEY_TOTAL)?.let { "total $it" }
                    ).joinToString("  ·  "),
                    style = MaterialTheme.typography.titleMedium,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
                r.data[MtnProcedures.KEY_SUMMARY_TEXT]?.let {
                    Text("MTN: $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text("Only send if the name is correct. Expires in ${((r.expiresAt - now) / 1000).coerceAtLeast(0)} s",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = { Button(onClick = { RemoteActionClient.answerConfirm(r, true) }) { Text("Yes, send") } },
        dismissButton = { TextButton(onClick = { RemoteActionClient.answerConfirm(r, false) }) { Text("Cancel") } }
    )
}
