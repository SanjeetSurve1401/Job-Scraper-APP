package com.example.data.local

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import com.example.domain.model.UserAccount
import kotlinx.coroutines.flow.Flow

/**
 * Local Room entity tracking the currently active signed-in user on this device.
 * Never stores plaintext passwords or raw API keys (only verified account metadata).
 * On app launch, if this table has no active verified row, navigation forces the Login screen.
 */
@Entity(tableName = "active_user_session")
data class ActiveUserEntity(
    @PrimaryKey
    @ColumnInfo(name = "slot_id")
    val slotId: Int = SINGLETON_SLOT_ID,
    @ColumnInfo(name = "user_id")
    val userId: String,
    @ColumnInfo(name = "user_name")
    val userName: String,
    @ColumnInfo(name = "email_id")
    val emailId: String,
    @ColumnInfo(name = "is_verified")
    val isVerified: Boolean,
    @ColumnInfo(name = "has_api_key_hash")
    val hasApiKeyHash: Boolean,
    @ColumnInfo(name = "created_at")
    val createdAt: Long,
    @ColumnInfo(name = "updated_at")
    val updatedAt: Long,
    @ColumnInfo(name = "is_mongo_backed")
    val isMongoBacked: Boolean
) {
    fun toDomain(): UserAccount = UserAccount(
        id = userId,
        userName = userName,
        emailId = emailId,
        isVerified = isVerified,
        hasApiKeyHash = hasApiKeyHash,
        createdAt = createdAt,
        updatedAt = updatedAt,
        isMongoBacked = isMongoBacked
    )

    companion object {
        const val SINGLETON_SLOT_ID = 1

        fun fromDomain(account: UserAccount): ActiveUserEntity = ActiveUserEntity(
            slotId = SINGLETON_SLOT_ID,
            userId = account.id,
            userName = account.userName,
            emailId = account.emailId,
            isVerified = account.isVerified,
            hasApiKeyHash = account.hasApiKeyHash,
            createdAt = account.createdAt,
            updatedAt = account.updatedAt,
            isMongoBacked = account.isMongoBacked
        )
    }
}

@Dao
interface ActiveUserDao {
    @Query("SELECT * FROM active_user_session WHERE slot_id = 1 AND is_verified = 1 LIMIT 1")
    fun observeActiveUser(): Flow<ActiveUserEntity?>

    @Query("SELECT * FROM active_user_session WHERE slot_id = 1 AND is_verified = 1 LIMIT 1")
    suspend fun getActiveUser(): ActiveUserEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertActiveUser(user: ActiveUserEntity)

    @Query("DELETE FROM active_user_session")
    suspend fun clearActiveUser()
}
