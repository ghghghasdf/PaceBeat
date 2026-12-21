package com.pacebeat.app.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [PlaylistEntity::class, TrackEntity::class, PlaylistTrackCrossRef::class],
    version = 2,
    exportSchema = false
)
abstract class PaceBeatDatabase : RoomDatabase() {
    abstract fun dao(): PaceBeatDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE tracks ADD COLUMN disableVariableTempo INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE tracks ADD COLUMN analysisVersion INTEGER NOT NULL DEFAULT 0")
            }
        }

        @Volatile private var instance: PaceBeatDatabase? = null

        fun getInstance(context: Context): PaceBeatDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(
                context.applicationContext, PaceBeatDatabase::class.java, "pacebeat.db"
            ).addMigrations(MIGRATION_1_2).build().also { instance = it }
        }
    }
}
