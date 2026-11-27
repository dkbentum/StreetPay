package com.example.streetpay.data

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Schema history
 *  v2: original transactions table.
 *  v3: adds suspicious flag + reason, seenAt, updatedAt and origin. Existing rows keep all data;
 *      rows already marked seen get seenAt = their timestamp so they stay consistent.
 *  v4: adds the sync_events change log for Server -> Standard sync. No existing data changes.
 *  v5: adds contacts (saved recipients / trusted agents), action_runs and authorizations.
 *      New tables only; existing data is untouched.
 *  v6: adds trustees, trustee_alerts and safety_audit (limits and trustees). New tables only.
 *  v7: adds community_posts (offline copy of approved warnings) and my_posts (warnings written on
 *      this phone). New tables only.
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

val MIGRATION_4_5 = object : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `contacts` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                "`kind` TEXT NOT NULL, `name` TEXT NOT NULL, `phone` TEXT NOT NULL, `network` TEXT NOT NULL, " +
                "`agentCode` TEXT, `notes` TEXT, `createdAt` INTEGER NOT NULL DEFAULT 0, " +
                "`updatedAt` INTEGER NOT NULL DEFAULT 0, `lastUsedAt` INTEGER)"
        )
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_contacts_kind_phone` ON `contacts` (`kind`, `phone`)")
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `action_runs` (`id` TEXT NOT NULL, `actionId` TEXT NOT NULL, " +
                "`contactId` INTEGER, `name` TEXT NOT NULL, `phone` TEXT NOT NULL, `network` TEXT NOT NULL, " +
                "`amountPesewas` INTEGER NOT NULL, `reference` TEXT, `agentCode` TEXT, `mode` TEXT NOT NULL, " +
                "`status` TEXT NOT NULL, `statusReason` TEXT, `createdAt` INTEGER NOT NULL DEFAULT 0, " +
                "`updatedAt` INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(`id`))"
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `authorizations` (`id` TEXT NOT NULL, `runId` TEXT NOT NULL, " +
                "`checkpoint` TEXT NOT NULL, `nonce` TEXT NOT NULL, `channel` TEXT NOT NULL, " +
                "`decision` TEXT NOT NULL, `createdAt` INTEGER NOT NULL DEFAULT 0, " +
                "`expiresAt` INTEGER NOT NULL DEFAULT 0, `decidedAt` INTEGER, `decidedBy` TEXT, " +
                "`reason` TEXT, PRIMARY KEY(`id`))"
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_authorizations_runId` ON `authorizations` (`runId`)")
    }
}

val MIGRATION_5_6 = object : Migration(5, 6) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `trustees` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                "`name` TEXT NOT NULL, `phone` TEXT NOT NULL, `relationship` TEXT, " +
                "`notifyOnOverLimit` INTEGER NOT NULL DEFAULT 1, `notifyOnBackBoxMatch` INTEGER NOT NULL DEFAULT 1, " +
                "`active` INTEGER NOT NULL DEFAULT 1, `createdAt` INTEGER NOT NULL DEFAULT 0, " +
                "`updatedAt` INTEGER NOT NULL DEFAULT 0)"
        )
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_trustees_phone` ON `trustees` (`phone`)")
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `trustee_alerts` (`id` TEXT NOT NULL, `trusteeId` INTEGER NOT NULL, " +
                "`runId` TEXT, `eventType` TEXT NOT NULL, `phone` TEXT NOT NULL, `message` TEXT NOT NULL, " +
                "`channel` TEXT NOT NULL, `status` TEXT NOT NULL, `attempts` INTEGER NOT NULL DEFAULT 0, " +
                "`lastError` TEXT, `createdAt` INTEGER NOT NULL DEFAULT 0, `updatedAt` INTEGER NOT NULL DEFAULT 0, " +
                "PRIMARY KEY(`id`))"
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_trustee_alerts_runId` ON `trustee_alerts` (`runId`)")
        db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_trustee_alerts_trusteeId_runId_eventType` " +
                "ON `trustee_alerts` (`trusteeId`, `runId`, `eventType`)"
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `safety_audit` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                "`at` INTEGER NOT NULL DEFAULT 0, `change` TEXT NOT NULL, `confirmedBy` TEXT NOT NULL)"
        )
    }
}

val MIGRATION_6_7 = object : Migration(6, 7) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `community_posts` (`id` TEXT NOT NULL, `text` TEXT NOT NULL, " +
                "`firstName` TEXT, `area` TEXT, `hasAudio` INTEGER NOT NULL DEFAULT 0, " +
                "`audioDurationSec` INTEGER NOT NULL DEFAULT 0, `publishedAt` INTEGER NOT NULL DEFAULT 0, " +
                "`cachedAt` INTEGER NOT NULL DEFAULT 0, `reported` INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(`id`))"
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `my_posts` (`id` TEXT NOT NULL, `text` TEXT NOT NULL, " +
                "`firstName` TEXT, `area` TEXT, `audioPath` TEXT, `audioDurationSec` INTEGER NOT NULL DEFAULT 0, " +
                "`sendState` TEXT NOT NULL, `remoteStatus` TEXT, `rejectReason` TEXT, `lastError` TEXT, " +
                "`createdAt` INTEGER NOT NULL DEFAULT 0, `updatedAt` INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(`id`))"
        )
    }
}

val ALL_MIGRATIONS = arrayOf(MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7)
