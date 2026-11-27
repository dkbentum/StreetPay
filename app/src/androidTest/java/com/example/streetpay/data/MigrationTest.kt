package com.example.streetpay.data

import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Checks that upgrading the database keeps existing transactions.
 * Needs a device or emulator: ./gradlew :app:connectedDebugAndroidTest
 */
@RunWith(AndroidJUnit4::class)
class MigrationTest {

    private val dbName = "migration-test"

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java
    )

    @Test
    fun migrate2To3_keepsRowsAndFillsDefaults() {
        helper.createDatabase(dbName, 2).apply {
            execSQL(
                """
                INSERT INTO transactions
                  (transactionId, name, amount, reference, transactionType, network, balance, smsBody, timestamp, isSeen)
                VALUES
                  ('83782557326', 'MARTIN AFFUL', 1.0, 'A', 'CASH_IN', 'MTN', 180.53, 'body one', 1000, 1),
                  ('83724298138', 'PRISCILLA', 101.0, NULL, 'CASH_IN', 'MTN', NULL, 'body two', 2000, 0)
                """.trimIndent()
            )
            close()
        }

        val db = helper.runMigrationsAndValidate(dbName, 3, true, MIGRATION_2_3)

        db.query("SELECT transactionId, suspicious, suspiciousReason, seenAt, updatedAt, origin, isSeen FROM transactions ORDER BY timestamp").use { c ->
            assertEquals(2, c.count)

            c.moveToFirst()
            assertEquals("83782557326", c.getString(0))
            assertEquals(0, c.getInt(1))
            assertNull(c.getString(2))
            assertEquals(1000L, c.getLong(3)) // seen rows get seenAt = timestamp
            assertEquals(0L, c.getLong(4))
            assertEquals("LOCAL", c.getString(5))
            assertEquals(1, c.getInt(6))

            c.moveToNext()
            assertEquals("83724298138", c.getString(0))
            assertEquals(true, c.isNull(3)) // unseen rows have no seenAt
        }
        db.close()
    }

    @Test
    fun migrate3To4_addsSyncEventsAndKeepsTransactions() {
        helper.createDatabase(dbName, 3).apply {
            execSQL(
                "INSERT INTO transactions (transactionId, name, amount, reference, transactionType, network, balance, " +
                    "smsBody, timestamp, isSeen, suspicious, suspiciousReason, seenAt, updatedAt, origin) " +
                    "VALUES ('T1', 'KOFI', 5.0, NULL, 'CASH_IN', 'MTN', NULL, 'b', 10, 0, 1, 'Not from an official MoMo sender', NULL, 10, 'LOCAL')"
            )
            close()
        }
        val db = helper.runMigrationsAndValidate(dbName, 4, true, MIGRATION_3_4)
        db.query("SELECT suspicious, suspiciousReason FROM transactions WHERE transactionId = 'T1'").use { c ->
            c.moveToFirst()
            assertEquals(1, c.getInt(0))
            assertEquals("Not from an official MoMo sender", c.getString(1))
        }
        db.execSQL("INSERT INTO sync_events (type, txKey, payload, createdAt) VALUES ('UPSERT', 'MTN:T1', '{}', 1)")
        db.query("SELECT seq FROM sync_events").use { c ->
            c.moveToFirst()
            assertEquals(1L, c.getLong(0))
        }
        db.close()
    }

    @Test
    fun migrate4To5_addsActionTablesWithUniqueContactPhone() {
        helper.createDatabase(dbName, 4).close()
        val db = helper.runMigrationsAndValidate(dbName, 5, true, MIGRATION_4_5)
        db.execSQL("INSERT INTO contacts (kind, name, phone, network) VALUES ('RECIPIENT', 'Kofi', '0241234567', 'MTN')")
        db.execSQL("INSERT INTO contacts (kind, name, phone, network) VALUES ('AGENT', 'Kofi Shop', '0241234567', 'MTN')")
        val duplicate = runCatching {
            db.execSQL("INSERT INTO contacts (kind, name, phone, network) VALUES ('RECIPIENT', 'Again', '0241234567', 'MTN')")
        }
        assertEquals(true, duplicate.isFailure) // same phone twice in one list is refused
        db.close()
    }

    @Test
    fun migrate5To6_addsTrusteeTables() {
        helper.createDatabase(dbName, 5).close()
        val db = helper.runMigrationsAndValidate(dbName, 6, true, MIGRATION_5_6)
        db.execSQL("INSERT INTO trustees (name, phone) VALUES ('Ama', '0241234567')")
        db.execSQL("INSERT INTO trustee_alerts (id, trusteeId, runId, eventType, phone, message, channel, status) " +
            "VALUES ('a1', 1, 'r1', 'OVER_LIMIT', '0241234567', 'm', 'SMS_AUTOMATIC', 'PENDING')")
        val duplicate = runCatching {
            db.execSQL("INSERT INTO trustee_alerts (id, trusteeId, runId, eventType, phone, message, channel, status) " +
                "VALUES ('a2', 1, 'r1', 'OVER_LIMIT', '0241234567', 'm', 'SMS_AUTOMATIC', 'PENDING')")
        }
        assertEquals(true, duplicate.isFailure) // one alert per trustee, run and event
        db.close()
    }

    @Test
    fun migrate6To7_addsLearnWarnTables() {
        helper.createDatabase(dbName, 6).close()
        val db = helper.runMigrationsAndValidate(dbName, 7, true, MIGRATION_6_7)
        db.execSQL("INSERT INTO my_posts (id, text, sendState) VALUES ('p1', 'hello', 'QUEUED')")
        db.query("SELECT sendState FROM my_posts WHERE id = 'p1'").use { c ->
            c.moveToFirst()
            assertEquals("QUEUED", c.getString(0))
        }
        db.close()
    }

    @Test
    fun migrate2To7_fullChain() {
        helper.createDatabase(dbName, 2).close()
        helper.runMigrationsAndValidate(dbName, 7, true, *ALL_MIGRATIONS).close()
    }

    @Test
    fun openLatestWithAllMigrations() {
        helper.createDatabase(dbName, 2).close()
        Room.databaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext,
            AppDatabase::class.java,
            dbName
        ).addMigrations(*ALL_MIGRATIONS).build().apply {
            openHelper.writableDatabase.close()
        }
    }
}
