package com.example.dexai.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        ProviderEntity::class,
        SessionEntity::class,
        MessageEntity::class,
        AuditLogEntity::class,
        McpServerEntity::class
    ],
    version = 1,
    exportSchema = false
)
abstract class DexAIDatabase : RoomDatabase() {
    abstract fun providerDao(): ProviderDao
    abstract fun sessionDao(): SessionDao
    abstract fun messageDao(): MessageDao
    abstract fun auditLogDao(): AuditLogDao
    abstract fun mcpServerDao(): McpServerDao

    companion object {
        @Volatile
        private var INSTANCE: DexAIDatabase? = null

        fun getInstance(context: Context): DexAIDatabase =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    DexAIDatabase::class.java,
                    "dexai_local.db"
                ).build().also { INSTANCE = it }
            }
    }
}
