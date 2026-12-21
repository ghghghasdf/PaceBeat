package com.pacebeat.app.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [PlaylistEntity::class, TrackEntity::class, PlaylistTrackCrossRef::class],
    version = 1,
    exportSchema = false
)
abstract class PaceBeatDatabase : RoomDatabase() {
    abstract fun dao(): PaceBeatDao

    companion object {
        @Volatile private var instance: PaceBeatDatabase? = null

        fun getInstance(context: Context): PaceBeatDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(
                context.applicationContext, PaceBeatDatabase::class.java, "pacebeat.db"
            ).build().also { instance = it }
        }
    }
}
