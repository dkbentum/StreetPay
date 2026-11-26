package com.example.streetpay.ui.screens

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import com.example.streetpay.security.AdminPinStore
import com.example.streetpay.ui.viewmodel.TransactionViewModel

/**
 * Shown on the Server phone (on any screen) when another phone asks to pair.
 * Allowing needs the admin PIN; closing or declining refuses the request.
 */
@Composable
fun PairingApprovalDialog(viewModel: TransactionViewModel) {
    val context = LocalContext.current
    val pending by viewModel.pendingPairing.collectAsState()
    val request = pending ?: return
    var askPin by remember(request) { mutableStateOf(false) }

    if (!askPin) {
        AlertDialog(
            onDismissRequest = { viewModel.answerPairingRequest(false) },
            icon = { Icon(Icons.Default.Devices, contentDescription = null) },
            title = { Text("Allow ${request.deviceName}?") },
            text = { Text("It will receive every transaction this phone records, including names and amounts.") },
            confirmButton = { TextButton(onClick = { askPin = true }) { Text("Allow") } },
            dismissButton = { TextButton(onClick = { viewModel.answerPairingRequest(false) }) { Text("Decline") } }
        )
    } else {
        VerifyPinDialog(
            title = "Admin PIN",
            message = "Enter the admin PIN to allow ${request.deviceName}.",
            verify = { AdminPinStore.verify(context, AdminPinStore.Kind.ADMIN, it) },
            onVerified = { viewModel.answerPairingRequest(true) },
            onDismiss = { viewModel.answerPairingRequest(false) }
        )
    }
}
