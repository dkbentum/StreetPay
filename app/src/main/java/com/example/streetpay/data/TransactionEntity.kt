package com.example.streetpay.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "transactions",
    indices = [Index(value = ["transactionId"], unique = true)]
)
data class TransactionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val transactionId: String,
    val name: String,
    val amount: Double,
    val reference: String?,
    val transactionType: String, // CASH_IN
    val network: String,
    val balance: Double?,
    val smsBody: String,
    val timestamp: Long,
    var isSeen: Boolean = false,

    // ---- Added in schema v3 ----
    /** True when the SMS looks like a payment but did not come from an official MoMo sender. */
    @ColumnInfo(defaultValue = "0") val suspicious: Boolean = false,
    /** Short, user-facing reason for [suspicious]. */
    val suspiciousReason: String? = null,
    /** When the card was marked seen (epoch ms), null while unseen. */
    val seenAt: Long? = null,
    /** Last local change (epoch ms). Used later for Server/Standard sync. */
    @ColumnInfo(defaultValue = "0") val updatedAt: Long = 0,
    /** Where the record came from: LOCAL (this phone's SMS) or a synced source later. */
    @ColumnInfo(defaultValue = "'LOCAL'") val origin: String = ORIGIN_LOCAL
) {
    companion object {
        const val ORIGIN_LOCAL = "LOCAL"
    }
}
