package com.example.streetpay.sms

import android.content.Context
import com.example.streetpay.data.AppDatabase
import com.example.streetpay.data.TransactionDao
import com.example.streetpay.data.TransactionEntity
import com.example.streetpay.sync.SyncEvents

/**
 * Single path from an SMS to a stored transaction, shared by the live receiver and the inbox
 * scanner so both apply the same sender check, validation and duplicate rules.
 */
object TransactionIngestor {

    /**
     * Pure step: parse, then mark as suspicious when the sender isn't on the allowlist.
     * Returns null for anything that isn't a valid payment message.
     */
    fun classify(
        body: String,
        timestamp: Long,
        address: String,
        allowlist: Collection<String>,
        now: Long = System.currentTimeMillis()
    ): TransactionEntity? {
        val parsed = SmsParser.parse(body, timestamp, address) ?: return null
        return if (SenderPolicy.isOfficial(address, allowlist)) {
            parsed.copy(updatedAt = now)
        } else {
            parsed.copy(suspicious = true, suspiciousReason = SenderPolicy.SUSPICIOUS_REASON, updatedAt = now)
        }
    }

    /**
     * Stores [body] if it's a new payment. Returns the stored row, or null when nothing was added.
     * [quiet] marks bulk imports so a paired Standard phone doesn't announce them.
     */
    suspend fun ingest(
        context: Context,
        body: String,
        timestamp: Long,
        address: String,
        quiet: Boolean = false
    ): TransactionEntity? {
        val tx = classify(body, timestamp, address, SenderPolicy.allowlist(context)) ?: return null
        val db = AppDatabase.getDatabase(context)
        return store(db.transactionDao(), tx)?.also { SyncEvents.recordUpsert(db, it, quiet) }
    }

    /**
     * Duplicate rules:
     *  - same transaction ID already stored: ignored, except that a genuine message replaces an
     *    earlier suspicious one with the same ID (a spoof must not block the real payment);
     *  - same name + amount + exact time but a shorter ID (a truncated copy): keep the longer ID.
     */
    suspend fun store(dao: TransactionDao, tx: TransactionEntity): TransactionEntity? {
        val existing = dao.findByTransactionId(tx.transactionId)
        if (existing != null) {
            if (existing.suspicious && !tx.suspicious) {
                dao.delete(existing)
                return insert(dao, tx)
            }
            return null
        }

        val similar = dao.findSimilar(tx.name, tx.amount, tx.timestamp)
        if (similar != null && similar.suspicious == tx.suspicious) {
            if (tx.transactionId.length > similar.transactionId.length) {
                dao.delete(similar)
                return insert(dao, tx)
            }
            return null
        }

        return insert(dao, tx)
    }

    private suspend fun insert(dao: TransactionDao, tx: TransactionEntity): TransactionEntity? {
        val rowId = dao.insert(tx)
        return if (rowId > 0) tx.copy(id = rowId) else null
    }
}
