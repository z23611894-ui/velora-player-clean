package com.velora.player.audio

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(entities = [AudioTrack::class], version = 1, exportSchema = false)
abstract class VeloraDatabase : RoomDatabase() {
    abstract fun audioDao(): AudioDao

    companion object {
        @Volatile private var instance: VeloraDatabase? = null

        fun get(context: Context): VeloraDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(
                context.applicationContext,
                VeloraDatabase::class.java,
                "velora_library.db"
            ).build().also { instance = it }
        }
    }
}
