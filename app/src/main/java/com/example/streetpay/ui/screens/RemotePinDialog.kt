package com.example.streetpay.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Fingerprint
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.example.streetpay.SecurePinStore
import com.example.streetpay.ussd.MoMoPinVault
import com.example.streetpay.ussd.RemoteBalanceClient
import kotlinx.coroutines.delay

/**
 * Paired Standard phone: the Server phone reached the MTN PIN screen of a balance check this
 * phone started. Approve with the fingerprint (saved PIN) or type the PIN; Reject cancels it.
 */
@Composable
fun RemotePinDialog() {
    val context = LocalContext.current
    val request by RemoteBalanceClient.pinRequest.collectAsState()
    val r = request ?: return
    val activity = remember { context.findFragmentActivity() }
    val saved = remember(r.requestId) { MoMoPinVault.status(context) == MoMoPinVault.Status.READY }
    var typed by remember(r.requestId) { mutableStateOf("") }
    var now by remember(r.requestId) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(r.requestId) {
        while (System.currentTimeMillis() < r.expiresAt) { now = System.currentTimeMillis(); delay(500) }
        RemoteBalanceClient.answer(context, r, null)
    }

    AlertDialog(
        onDismissRequest = {},
        icon = { Icon(Icons.Default.Fingerprint, contentDescription = null) },
        title = { Text("Approve balance check") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("${r.serverName} is checking your MoMo balance and needs the PIN.")
                Text("Fee: GHS %d.%02d".format(r.feePesewas / 100, r.feePesewas % 100), style = MaterialTheme.typography.titleMedium)
                if (!saved) PinBox(typed, "MoMo PIN") { typed = it }
                Text("Expires in ${((r.expiresAt - now) / 1000).coerceAtLeast(0)} s", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = {
            Button(
                enabled = r.feePesewas == 0L && (saved || SecurePinStore.isValidFormat(typed)),
                onClick = {
                    if (saved && activity != null) {
                        MoMoPinVault.unlock(activity, "Approve balance check", "On ${r.serverName}") { pin, _ ->
                            if (pin != null) RemoteBalanceClient.answer(context, r, pin)
                        }
                    } else {
                        val chars = typed.toCharArray()
                        typed = ""
                        RemoteBalanceClient.answer(context, r, chars)
                    }
                }
            ) { Text(if (saved) "Use fingerprint" else "Send PIN") }
        },
        dismissButton = {
            TextButton(onClick = { RemoteBalanceClient.answer(context, r, null) }) { Text("Reject") }
        }
    )
}
