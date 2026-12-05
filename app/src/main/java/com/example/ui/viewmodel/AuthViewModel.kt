package com.example.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.prefs.AppPreferences
import com.example.data.remote.MongoAuthService
import com.example.data.security.SecureVault
import com.example.domain.model.AiProvider
import com.example.domain.model.AuthFlowScreen
import com.example.domain.model.UserAccount
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class AuthUiState(
    val screen: AuthFlowScreen = AuthFlowScreen.CheckingSession,
    val isBusy: Boolean = false,
    val errorMessage: String? = null,
    val infoMessage: String? = null,
    val isMongoConfigured: Boolean = false
)

@HiltViewModel
class AuthViewModel @Inject constructor(
    private val mongoAuthService: MongoAuthService,
    private val secureVault: SecureVault,
    private val appPreferences: AppPreferences
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        AuthUiState(isMongoConfigured = mongoAuthService.isMongoConfigured())
    )
    val uiState: StateFlow<AuthUiState> = _uiState.asStateFlow()

    val localActiveUser: StateFlow<UserAccount?> = mongoAuthService.observeLocalActiveUser()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = secureVault.userSession.value
        )

    init {
        checkSessionOnLaunch()
    }

    private fun checkSessionOnLaunch() {
        viewModelScope.launch {
            val existing = mongoAuthService.checkExistingUserSession()
            if (existing != null) {
                applyRestoredProviderPreferences(existing)
            }
            _uiState.update {
                it.copy(
                    screen = if (existing != null) {
                        AuthFlowScreen.Authenticated(
                            user = existing,
                            openSettingsForApiKey = !existing.initialApiSetupCompleted && !existing.hasApiKeyHash
                        )
                    } else {
                        AuthFlowScreen.GoogleSignIn
                    },
                    isMongoConfigured = mongoAuthService.isMongoConfigured()
                )
            }
        }
    }

    fun clearMessages() {
        _uiState.update { it.copy(errorMessage = null, infoMessage = null) }
    }

    private suspend fun applyRestoredProviderPreferences(user: UserAccount) {
        val provName = user.preferredProvider ?: return
        val provider = runCatching { AiProvider.valueOf(provName) }.getOrNull() ?: return
        val model = user.preferredModel?.takeIf { it.isNotBlank() } ?: provider.defaultModel
        appPreferences.setProviderAndModel(provider, model)
    }
}

