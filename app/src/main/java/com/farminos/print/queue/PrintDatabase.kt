package com.farminos.print.queue

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [PrintJobEntity::class],
    version = 1,
    exportSchema = false,
)
abstract class PrintDatabase : RoomDatabase() {
    abstract fun printJobDao(): PrintJobDao

    companion object {
        @Volatile
        private var instance: PrintDatabase? = null

        fun get(context: Context): PrintDatabase =
            instance ?: synchronized(this) {
                instance ?: Room
                    .databaseBuilder(
                        context.applicationContext,
                        PrintDatabase::class.java,
                        "print_queue.db",
                    ).build()
                    .also { instance = it }
            }
    }
}
