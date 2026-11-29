package com.example.streetpay.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.streetpay.data.TransactionEntity
import com.example.streetpay.ui.theme.*
import java.text.SimpleDateFormat
import java.util.*

/** Colours for one card state, derived from the current theme so dark mode works. */
private data class CardColors(
    val container: Color,
    val content: Color,
    val muted: Color,
    val amount: Color,
    val border: Color
)

@Composable
private fun cardColors(transaction: TransactionEntity, isSelected: Boolean): CardColors {
    val scheme = MaterialTheme.colorScheme
    val dark = scheme.surface.luminance() < 0.5f
    val cashOut = transaction.transactionType == TransactionEntity.CASH_OUT
    val typeColor = if (cashOut) CashOutRed else CashInGreen

    // Seen stays a neutral grey in both themes; unseen is a light tint of the brand green.
    val seenGrey = if (dark) Color(0xFF3A3A3A) else Color(0xFFE0E0E0)
    val unseen = if (cashOut) {
        if (dark) Color(0xFF4A2A30) else CashOutPink // light red / pink for money going out
    } else lerp(scheme.surface, scheme.primaryContainer, if (dark) 0.55f else 0.35f)

    return when {
        transaction.suspicious -> CardColors(
            container = scheme.errorContainer.copy(alpha = if (transaction.isSeen) 0.35f else 0.6f),
            content = scheme.onSurface,
            muted = scheme.onSurfaceVariant,
            amount = scheme.error,
            border = if (isSelected) scheme.primary else scheme.error
        )
        transaction.isSeen -> CardColors(
            container = seenGrey,
            content = scheme.onSurface.copy(alpha = 0.75f),
            muted = scheme.onSurfaceVariant,
            amount = scheme.onSurfaceVariant,
            border = if (isSelected) scheme.primary else scheme.outline
        )
        else -> CardColors(
            container = unseen,
            content = scheme.onSurface,
            muted = scheme.onSurfaceVariant,
            amount = typeColor,
            border = if (isSelected) scheme.primary else typeColor
        )
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun TransactionCard(
    transaction: TransactionEntity,
    isSelected: Boolean,
    onLongPress: () -> Unit,
    onTap: () -> Unit = {}
) {
    val networkColor = when (transaction.network) {
        "MTN" -> MtnYellow
        "Telecel" -> TelecelRed
        "AirtelTigo" -> AirtelTigoBlue
        else -> Color.Gray
    }
    val colors = cardColors(transaction, isSelected)

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp, horizontal = 8.dp)
            .combinedClickable(onClick = onTap, onLongClick = onLongPress),
        colors = CardDefaults.cardColors(containerColor = colors.container),
        border = BorderStroke(if (isSelected) 3.dp else 1.dp, colors.border),
        elevation = CardDefaults.cardElevation(defaultElevation = if (isSelected) 8.dp else 2.dp)
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            // Line 0: network indicator bar, plus the warning label for suspicious messages
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .width(40.dp)
                        .height(8.dp)
                        .background(color = networkColor, shape = RoundedCornerShape(2.dp))
                )
                if (transaction.suspicious) {
                    Spacer(Modifier.width(8.dp))
                    Surface(color = MaterialTheme.colorScheme.error, shape = RoundedCornerShape(6.dp)) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Default.Warning,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onError,
                                modifier = Modifier.size(14.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(
                                "Suspicious",
                                color = MaterialTheme.colorScheme.onError,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            // Line 1: full name
            Text(
                text = transaction.name,
                fontWeight = FontWeight.Bold,
                fontSize = 18.sp,
                color = colors.content,
                modifier = Modifier.fillMaxWidth()
            )

            if (transaction.suspicious) {
                Text(
                    text = transaction.suspiciousReason ?: "Not from an official MoMo sender",
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.error,
                    fontWeight = FontWeight.Medium
                )
            }

            Spacer(modifier = Modifier.height(4.dp))

            // Line 2: amount (right aligned)
            Text(
                text = (if (transaction.transactionType == TransactionEntity.CASH_OUT) "GHS -" else "GHS ") +
                    String.format(Locale.US, "%.2f", transaction.amount),
                fontWeight = FontWeight.ExtraBold,
                fontSize = 22.sp,
                color = colors.amount,
                modifier = Modifier.fillMaxWidth(),
                textAlign = TextAlign.End
            )

            Spacer(modifier = Modifier.height(8.dp))

            // Line 3: ID, reference and time
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(text = "ID: ${transaction.transactionId}", fontSize = 12.sp, color = colors.muted)

                if (!transaction.reference.isNullOrBlank()) {
                    Text(
                        text = " ${transaction.reference}",
                        fontSize = 12.sp,
                        color = colors.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 4.dp).weight(1f, fill = false)
                    )
                }

                Text(
                    text = SimpleDateFormat("hh:mm a", Locale.getDefault()).format(Date(transaction.timestamp)),
                    fontSize = 12.sp,
                    color = colors.muted
                )
            }
        }
    }
}
