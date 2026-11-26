package com.example.streetpay.data

import android.content.Context
import com.example.streetpay.sync.SyncEvents
import com.example.streetpay.sync.SyncProtocol
import com.example.streetpay.sync.client.StandardSyncManager

/** User-driven changes to transactions, so sync bookkeeping happens in one place. */
object TransactionRepository {

    suspend fun setSeen(context: Context, tx: TransactionEntity, seen: Boolean) {
        val db = AppDatabase.getDatabase(context)
        val now = System.currentTimeMillis()
        db.transactionDao().setSeen(tx.id, seen, if (seen) now else null, now)
        db.transactionDao().findByTransactionId(tx.transactionId)?.let { SyncEvents.recordUpsert(db, it) }
        // If this is a paired Standard phone, tell the Server phone (queued while offline).
        StandardSyncManager.onLocalSeenChange(context, SyncProtocol.txKey(tx.network, tx.transactionId), seen, now)
    }

    suspend fun clearAll(context: Context) {
        val db = AppDatabase.getDatabase(context)
        db.transactionDao().deleteAll()
        SyncEvents.recordClear(db)
        // A paired Standard phone fetches the Server's transactions again on next connect.
        StandardSyncManager.onLocalClear(context)
    }
}
