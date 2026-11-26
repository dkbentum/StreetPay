package com.example.streetpay.data

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Schema history
 *  v2: original transactions table.
 *  v3: adds suspicious flag + reason, seenAt, updatedAt and origin. Existing rows keep all data;
 *      rows already marked seen get seenAt = their timestamp so they stay consistent.
 *  v4: adds the sync_events change log for Server -> Standard sync. No existing data changes.
 */
val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE transactions ADD COLUMN suspicious INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE transactions ADD COLUMN suspiciousReason TEXT")
        db.execSQL("ALTER TABLE transactions ADD COLUMN seenAt INTEGER")
        db.execSQL("ALTER TABLE transactions ADD COLUMN updatedAt INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE transactions ADD COLUMN origin TEXT NOT NULL DEFAULT 'LOCAL'")
        db.execSQL("UPDATE transactions SET seenAt = timestamp WHERE isSeen = 1")
    }
}

val MIGRATION_3_4 = object : Migration(3, 4) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS sync_events (" +
                "seq INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                "type TEXT NOT NULL, " +
                "txKey TEXT NOT NULL, " +
                "payload TEXT NOT NULL, " +
                "createdAt INTEGER NOT NULL DEFAULT 0)"
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS index_sync_events_txKey ON sync_events (txKey)")
    }
}

val ALL_MIGRATIONS = arrayOf(MIGRATION_2_3, MIGRATION_3_4)
