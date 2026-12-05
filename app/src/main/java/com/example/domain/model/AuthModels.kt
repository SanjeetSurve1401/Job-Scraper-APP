package com.example.domain.model

data class UserAccount(
    val id: String = "",
    val firstName: String = "",
    val lastName: String = "",
    val userName: String = "",
    val emailId: String = "",
    val isVerified: Boolean = false,
    val hasApiKeyHash: Boolean = false,
    val initialApiSetupCompleted: Boolean = false,
    val preferredProvider: String? = null,
    val preferredModel: String? = null,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
    val isMongoBacked: Boolean = false
)

sealed interface AuthFlowScreen {
    data object CheckingSession : AuthFlowScreen
    data object GoogleSignIn : AuthFlowScreen
    data class Authenticated(
        val user: UserAccount,
        val openSettingsForApiKey: Boolean = false
    ) : AuthFlowScreen
}

