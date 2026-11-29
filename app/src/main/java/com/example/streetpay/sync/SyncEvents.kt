package com.example.streetpay.sync

import com.example.streetpay.data.AppDatabase
import com.example.streetpay.data.SyncEventEntity
import com.example.streetpay.data.TransactionEntity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Writes the change log the Server phone replays to its paired Standard phone, and wakes any
 * live sync connection when something new is written.
 */
object SyncEvents {
    private val _changes = MutableStateFlow(0L)
    val changes: StateFlow<Long> = _changes.asStateFlow()

    /** [quiet]: part of a bulk import (startup scan / refresh); the other phone won't announce it. */
    suspend fun recordUpsert(db: AppDatabase, tx: TransactionEntity, quiet: Boolean = false) {
        if (tx.origin != TransactionEntity.ORIGIN_LOCAL) return // only this phone's own records are served
        val payload = SyncProtocol.txToJson(tx).apply { if (quiet) put("quiet", true) }
        db.syncEventDao().insert(
            SyncEventEntity(
                type = SyncEventEntity.TYPE_UPSERT,
                txKey = SyncProtocol.txKey(tx.network, tx.transactionId),
                payload = payload.toString(),
                createdAt = System.currentTimeMillis()
            )
        )
        _changes.value++
        com.example.streetpay.cloudlink.CloudLinkHost.onLocalChange(tx) // linked web devices (no-op if none)
    }

    suspend fun recordClear(db: AppDatabase) {
        db.syncEventDao().insert(
            SyncEventEntity(
                type = SyncEventEntity.TYPE_CLEAR,
                txKey = "",
                payload = "{}",
                createdAt = System.currentTimeMillis()
            )
        )
        _changes.value++
    }
}
