package com.example.di

import android.content.Context
import androidx.room.Room
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.work.WorkManager
import com.example.data.local.ActiveUserDao
import com.example.data.local.CvProfileDao
import com.example.data.local.JobDao
import com.example.data.local.JobPulseDatabase
import com.example.data.local.TokenLedgerDao
import com.example.R
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FirebaseFirestore
import com.example.data.remote.MongoCommandExecutor
import com.example.data.remote.MongoWireConnection
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object AppModule {

    private fun createActiveUserSessionTable(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `active_user_session` (
                `slot_id` INTEGER NOT NULL,
                `user_id` TEXT NOT NULL,
                `user_name` TEXT NOT NULL,
                `email_id` TEXT NOT NULL,
                `is_verified` INTEGER NOT NULL,
                `has_api_key_hash` INTEGER NOT NULL,
                `created_at` INTEGER NOT NULL,
                `updated_at` INTEGER NOT NULL,
                `is_mongo_backed` INTEGER NOT NULL,
                PRIMARY KEY(`slot_id`)
            )
            """.trimIndent()
        )
    }

    private val MIGRATION_1_5 = object : Migration(1, 5) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("DROP TABLE IF EXISTS `users`")
            db.execSQL("DROP TABLE IF EXISTS `otp_sessions`")
            db.execSQL("DROP TABLE IF EXISTS `active_user_session`")
            createActiveUserSessionTable(db)
        }
    }

    private val MIGRATION_2_5 = object : Migration(2, 5) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("DROP TABLE IF EXISTS `users`")
            db.execSQL("DROP TABLE IF EXISTS `otp_sessions`")
            db.execSQL("DROP TABLE IF EXISTS `active_user_session`")
            createActiveUserSessionTable(db)
        }
    }

    private val MIGRATION_3_5 = object : Migration(3, 5) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("DROP TABLE IF EXISTS `active_user_session`")
            createActiveUserSessionTable(db)
        }
    }

    private val MIGRATION_4_5 = object : Migration(4, 5) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `active_user_session_new` (
                    `slot_id` INTEGER NOT NULL,
                    `user_id` TEXT NOT NULL,
                    `user_name` TEXT NOT NULL,
                    `email_id` TEXT NOT NULL,
                    `is_verified` INTEGER NOT NULL,
                    `has_api_key_hash` INTEGER NOT NULL,
                    `created_at` INTEGER NOT NULL,
                    `updated_at` INTEGER NOT NULL,
                    `is_mongo_backed` INTEGER NOT NULL,
                    PRIMARY KEY(`slot_id`)
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                INSERT INTO `active_user_session_new` (
                    `slot_id`, `user_id`, `user_name`, `email_id`,
                    `is_verified`, `has_api_key_hash`, `created_at`, `updated_at`, `is_mongo_backed`
                )
                SELECT `slot_id`, `user_id`, `user_name`, `email_id`,
                    `is_verified`, `has_api_key_hash`, `created_at`, `updated_at`, `is_mongo_backed`
                FROM `active_user_session`
                """.trimIndent()
            )
            db.execSQL("DROP TABLE `active_user_session`")
            db.execSQL("ALTER TABLE `active_user_session_new` RENAME TO `active_user_session`")
        }
    }

    @Provides
    @Singleton
    fun provideDatabase(@ApplicationContext context: Context): JobPulseDatabase {
        return Room.databaseBuilder(
            context,
            JobPulseDatabase::class.java,
            "jobpulse_offline_db"
        )
            .addMigrations(MIGRATION_1_5, MIGRATION_2_5, MIGRATION_3_5, MIGRATION_4_5)
            .fallbackToDestructiveMigration(true)
            .build()
    }

    @Provides
    fun provideJobDao(db: JobPulseDatabase): JobDao = db.jobDao()

    @Provides
    fun provideCvProfileDao(db: JobPulseDatabase): CvProfileDao = db.cvProfileDao()

    @Provides
    fun provideTokenLedgerDao(db: JobPulseDatabase): TokenLedgerDao = db.tokenLedgerDao()

    @Provides
    fun provideActiveUserDao(db: JobPulseDatabase): ActiveUserDao = db.activeUserDao()

    @Provides
    @Singleton
    fun provideFirebaseAuth(): FirebaseAuth = Firebase.auth

    @Provides
    @Singleton
    fun provideFirebaseFirestore(@ApplicationContext context: Context): FirebaseFirestore {
        val dbId = context.applicationContext.getString(R.string.firestore_database_id)
        return FirebaseFirestore.getInstance(dbId)
    }

    @Provides
    @Singleton
    fun provideOkHttpClient(): OkHttpClient {
        return OkHttpClient.Builder()
            .connectTimeout(25, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    @Provides
    @Singleton
    fun provideMongoCommandExecutor(okHttpClient: OkHttpClient): MongoCommandExecutor {
        return MongoWireConnection(okHttpClient)
    }

    @Provides
    @Singleton
    fun provideWorkManager(@ApplicationContext context: Context): WorkManager {
        return WorkManager.getInstance(context)
    }
}
