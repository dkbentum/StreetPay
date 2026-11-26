package com.example.streetpay

import java.util.Date

data class Transaction(
    val name: String,
    val amount: String,
    val timestamp: Long,
    val type: TransactionType
)

enum class TransactionType {
    CASH_IN, CASH_OUT
}

object SmsParser {
    fun parse(address: String, body: String, date: Long): Transaction? {
        // Simplified parsing based on provided examples
        // "mobile money" or similar senders
        
        return when {
            body.contains("Payment received for", ignoreCase = true) -> {
                // Example: Payment received for GHS 10.00 from AGYA KWAKU OFORI OPUNI ...
                val amountRegex = """GHS\s*([\d,.]+)""".toRegex()
                val nameRegex = """from\s+([^.]+?)\s+Current""".toRegex()
                
                val amount = amountRegex.find(body)?.groupValues?.get(1) ?: "0.00"
                val name = nameRegex.find(body)?.groupValues?.get(1)?.trim() ?: "Unknown"
                
                Transaction(name, "GHS $amount", date, TransactionType.CASH_IN)
            }
            body.contains("Cash Out made for", ignoreCase = true) -> {
                // Example: Cash Out made for GHS50.00 to E.F UNIQUE ENTERPRISE. ...
                val amountRegex = """GHS\s*([\d,.]+)""".toRegex()
                val nameRegex = """to\s+([^.]+?)\.""".toRegex()
                
                val amount = amountRegex.find(body)?.groupValues?.get(1) ?: "0.00"
                val name = nameRegex.find(body)?.groupValues?.get(1)?.trim() ?: "Unknown"
                
                Transaction(name, "GHS $amount", date, TransactionType.CASH_OUT)
            }
            body.contains("Payment for", ignoreCase = true) && body.contains("to", ignoreCase = true) -> {
                // Example: Payment for GHS40.00 to QwikLoan OVA. ...
                val amountRegex = """GHS\s*([\d,.]+)""".toRegex()
                val nameRegex = """to\s+([^.]+?)\.""".toRegex()

                val amount = amountRegex.find(body)?.groupValues?.get(1) ?: "0.00"
                val name = nameRegex.find(body)?.groupValues?.get(1)?.trim() ?: "Unknown"

                Transaction(name, "GHS $amount", date, TransactionType.CASH_OUT)
            }
            else -> null
        }
    }
}
