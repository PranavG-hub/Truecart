package com.example.truecart.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(entities = [ObservedBill::class], version = 4, exportSchema = false)
abstract class TrueCartDatabase : RoomDatabase() {
    abstract fun observedBillDao(): ObservedBillDao

    companion object {
        @Volatile
        private var INSTANCE: TrueCartDatabase? = null

        fun getDatabase(context: Context): TrueCartDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    TrueCartDatabase::class.java,
                    "truecart_database"
                )
                .fallbackToDestructiveMigration(true)
                .build()
                INSTANCE = instance
                instance
            }
        }
    }
}
