package com.example.streetpay.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import com.example.streetpay.actions.ActionRunDao
import com.example.streetpay.actions.ActionRunEntity
import com.example.streetpay.auth.AuthorizationDao
import com.example.streetpay.auth.AuthorizationEntity
import com.example.streetpay.contacts.ContactDao
import com.example.streetpay.contacts.ContactEntity
import com.example.streetpay.learnwarn.CommunityPostEntity
import com.example.streetpay.learnwarn.LearnWarnDao
import com.example.streetpay.learnwarn.MyPostEntity
import com.example.streetpay.safety.SafetyAuditDao
import com.example.streetpay.safety.SafetyAuditEntity
import com.example.streetpay.safety.TrusteeAlertDao
import com.example.streetpay.safety.TrusteeAlertEntity
import com.example.streetpay.safety.TrusteeDao
import com.example.streetpay.safety.TrusteeEntity

@Database(
    entities = [
        TransactionEntity::class,
        SyncEventEntity::class,
        ContactEntity::class,
        ActionRunEntity::class,
        AuthorizationEntity::class,
        TrusteeEntity::class,
        TrusteeAlertEntity::class,
        SafetyAuditEntity::class,
        CommunityPostEntity::class,
        MyPostEntity::class
    ],
    version = 7,
    exportSchema = true
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun transactionDao(): TransactionDao
    abstract fun syncEventDao(): SyncEventDao
    abstract fun contactDao(): ContactDao
    abstract fun actionRunDao(): ActionRunDao
    abstract fun authorizationDao(): AuthorizationDao
    abstract fun trusteeDao(): TrusteeDao
    abstract fun trusteeAlertDao(): TrusteeAlertDao
    abstract fun safetyAuditDao(): SafetyAuditDao
    abstract fun learnWarnDao(): LearnWarnDao

    companion object {
        const val NAME = "streetpay_database"

        @Volatile
        private var INSTANCE: AppDatabase? = null

        fun getDatabase(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    NAME
                )
                    // Upgrades keep data. Version 1 was never exported, so it alone may be rebuilt;
                    // a downgrade (older APK over newer data) also rebuilds instead of crashing.
                    .addMigrations(*ALL_MIGRATIONS)
                    .fallbackToDestructiveMigrationFrom(dropAllTables = true, 1)
                    .fallbackToDestructiveMigrationOnDowngrade(dropAllTables = true)
                    .build()
                INSTANCE = instance
                instance
            }
        }
    }
}
