package com.example.streetpay.ui.screens

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Laptop
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import com.example.streetpay.QrGenerator
import com.example.streetpay.cloudlink.CloudLinkHost
import com.example.streetpay.ui.screens.settings.SettingsNavRow
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.*

/** Settings row (Server mode): iPhones, laptops and other browsers linked through the TransPay web app. */
@Composable
fun WebDevicesRow() {
    val devices by CloudLinkHost.devices.collectAsState()
    var open by remember { mutableStateOf(false) }
    SettingsNavRow(
        icon = Icons.Default.Devices,
        title = "Web devices",
        supporting = if (devices.isEmpty()) "Link an iPhone, laptop or any browser to this phone"
        else "${devices.size} linked: " + devices.joinToString { it.name },
        value = if (devices.isEmpty()) "Link" else "Manage",
        onClick = { open = true }
    )
    if (open) WebDevicesDialog { open = false }
}

@Composable
private fun WebDevicesDialog(onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val devices by CloudLinkHost.devices.collectAsState()
    val code by CloudLinkHost.linkCode.collectAsState()
    val request by CloudLinkHost.request.collectAsState()
    val error by CloudLinkHost.error.collectAsState()
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }

    request?.let { req ->
        ApproveDialog(req.name, busy, message,
            onApprove = { pin ->
                busy = true
                scope.launch {
                    message = CloudLinkHost.approve(context, pin)
                    busy = false
                }
            },
            onReject = { message = null; CloudLinkHost.reject(context) })
        return
    }

    AlertDialog(
        onDismissRequest = { CloudLinkHost.cancelLinkCode(); onClose() },
        icon = { Icon(Icons.Default.Laptop, contentDescription = null) },
        title = { Text("Web devices") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                val c = code
                if (c != null) {
                    var left by remember(c) { mutableLongStateOf((c.expiresAt - System.currentTimeMillis()) / 1000) }
                    LaunchedEffect(c) { while (left > 0) { delay(1000); left = (c.expiresAt - System.currentTimeMillis()) / 1000 } ; CloudLinkHost.cancelLinkCode() }
                    val qr = remember(c.url) { runCatching { QrGenerator.generateQrCode(c.url, 640) }.getOrNull() }
                    Text("On the iPhone or laptop, scan this code with the camera (or open the link). Then approve it here.")
                    qr?.let {
                        Image(it.asImageBitmap(), contentDescription = "Link QR code", modifier = Modifier.fillMaxWidth().aspectRatio(1f))
                    }
                    Text(CloudLinkHost.WEB_APP_URL, style = MaterialTheme.typography.bodySmall)
                    Text("Valid for ${left / 60}:%02d. Only show it to people you trust.".format(left % 60),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    Text("Linked browsers see the payments live, mark them seen, and (soon) check the balance and send cash through this phone. They need internet; this phone does too.")
                    if (devices.isEmpty()) Text("No web devices linked yet.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    devices.forEach { d ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(d.name, fontWeight = FontWeight.SemiBold)
                                Text("Linked " + SimpleDateFormat("d MMM yyyy", Locale.getDefault()).format(Date(d.approvedAt)),
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            IconButton(enabled = !busy, onClick = {
                                busy = true
                                scope.launch { message = CloudLinkHost.remove(context, d.uid); busy = false }
                            }) { Icon(Icons.Default.Delete, contentDescription = "Remove ${d.name}") }
                        }
                    }
                }
                (message ?: error)?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            if (code == null) Button(enabled = !busy && devices.size < CloudLinkHost.MAX_DEVICES, onClick = {
                message = null
                CloudLinkHost.newLinkCode(context)
            }) { Text("Link a web device") }
        },
        dismissButton = { TextButton(onClick = { CloudLinkHost.cancelLinkCode(); onClose() }) { Text("Close") } }
    )
}

@Composable
private fun ApproveDialog(name: String, busy: Boolean, message: String?, onApprove: (String) -> Unit, onReject: () -> Unit) {
    var pin by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = {},
        icon = { Icon(Icons.Default.Laptop, contentDescription = null) },
        title = { Text("Allow \"$name\"?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("This device will see all payments on this phone. Enter the admin PIN to allow it.")
                OutlinedTextField(
                    value = pin,
                    onValueChange = { v -> pin = v.filter { it.isDigit() }.take(8) },
                    label = { Text("Admin PIN") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword)
                )
                message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = { Button(enabled = !busy && pin.length >= 4, onClick = { onApprove(pin) }) { Text(if (busy) "Linking…" else "Allow") } },
        dismissButton = { TextButton(enabled = !busy, onClick = onReject) { Text("Don't allow") } }
    )
}
