package com.example.data.local

import androidx.room.Database
import androidx.room.RoomDatabase

@Database(
    entities = [
        JobEntity::class,
        CvProfileEntity::class,
        TokenLedgerEntity::class,
        ActiveUserEntity::class
    ],
    version = 5,
    exportSchema = false
)
abstract class JobPulseDatabase : RoomDatabase() {
    abstract fun jobDao(): JobDao
    abstract fun cvProfileDao(): CvProfileDao
    abstract fun tokenLedgerDao(): TokenLedgerDao
    abstract fun activeUserDao(): ActiveUserDao
}
