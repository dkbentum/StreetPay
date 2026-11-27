package com.example.streetpay.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.streetpay.ui.viewmodel.TransactionViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AnalyticsScreen(
    viewModel: TransactionViewModel,
    onBack: (() -> Unit)?
) {
    val allTransactions by viewModel.transactions.collectAsState()
    // Suspicious messages (not from an official MoMo sender) never count as income.
    val transactions = allTransactions.filter { !it.suspicious }
    
    val currentBalance = transactions.sortedByDescending { it.timestamp }
        .find { it.balance != null }?.balance
    
    val totalIn = transactions.sumOf { it.amount }
    val count = transactions.size
    val average = if (count > 0) totalIn / count else 0.0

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
            AnalyticsCard(
                label = "Current Balance", 
                value = if (currentBalance != null) "GHS ${String.format("%.2f", currentBalance)}" else "N/A"
            )
            AnalyticsCard("Total Cash In", "GHS ${String.format("%.2f", totalIn)}")
            AnalyticsCard("Transaction Count", count.toString())
            AnalyticsCard("Average Value", "GHS ${String.format("%.2f", average)}")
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
