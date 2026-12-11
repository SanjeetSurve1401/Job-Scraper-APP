package com.example.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Input
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.automirrored.outlined.Input
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.FolderCopy
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Work
import androidx.compose.material.icons.outlined.BrightnessAuto
import androidx.compose.material.icons.outlined.DarkMode
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.FolderCopy
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.LightMode
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.WorkOutline
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import coil.compose.AsyncImage
import com.example.R
import com.example.domain.model.AuthFlowScreen
import com.example.ui.auth.authStateFlow
import com.example.ui.auth.signOutFromGoogle
import com.example.ui.screens.AuthGateLoadingScreen
import com.example.ui.screens.CvManagerScreen
import com.example.ui.screens.DashboardScreen
import com.example.ui.screens.GoogleSignInScreen
import com.example.ui.screens.JobsScreen
import com.example.ui.screens.ManualImportScreen
import com.example.ui.screens.SettingsScreen
import com.example.ui.screens.VaultScreen
import com.example.ui.theme.JobPulseTheme
import com.example.ui.viewmodel.AuthViewModel
import com.example.ui.viewmodel.JobPulseViewModel
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.auth
import kotlinx.serialization.Serializable

@Serializable data object DashboardRoute
@Serializable data object JobsRoute
@Serializable data object ImportRoute
@Serializable data object VaultRoute
@Serializable data object CvRoute
@Serializable data object SettingsRoute

private data class NavDestinationItem(
    val route: Any,
    val labelRes: Int,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val tag: String
)

private val NAV_ITEMS = listOf(
    NavDestinationItem(ImportRoute, R.string.nav_import, Icons.AutoMirrored.Filled.Input, Icons.AutoMirrored.Outlined.Input, "nav_import"),
    NavDestinationItem(JobsRoute, R.string.nav_jobs, Icons.Filled.Work, Icons.Outlined.WorkOutline, "nav_jobs"),
    NavDestinationItem(DashboardRoute, R.string.nav_dashboard, Icons.Filled.Home, Icons.Outlined.Home, "nav_dashboard"),
    NavDestinationItem(VaultRoute, R.string.nav_vault, Icons.Filled.FolderCopy, Icons.Outlined.FolderCopy, "nav_vault"),
    NavDestinationItem(CvRoute, R.string.nav_cv, Icons.Filled.Description, Icons.Outlined.Description, "nav_cv")
)

data class HeaderAccountIdentity(
    val sessionKey: String,
    val displayName: String,
    val email: String,
    val photoUrl: String? = null,
    val isGoogleAccount: Boolean = false
)

@Composable
fun JobPulseApp(
    viewModel: JobPulseViewModel = hiltViewModel(),
    authViewModel: AuthViewModel = hiltViewModel()
) {
    val settings by viewModel.userSettings.collectAsStateWithLifecycle()
    val authState by authViewModel.uiState.collectAsStateWithLifecycle()
    val firebaseUser by remember { Firebase.auth.authStateFlow() }
        .collectAsStateWithLifecycle(initialValue = Firebase.auth.currentUser)

    JobPulseTheme(darkThemePreference = settings.darkThemePreference) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background,
            contentColor = MaterialTheme.colorScheme.onBackground
        ) {
            val signedInFirebase = firebaseUser
            when {
                signedInFirebase != null -> {
                    val identity = HeaderAccountIdentity(
                        sessionKey = "google_${signedInFirebase.uid}",
                        displayName = signedInFirebase.displayName?.takeIf { it.isNotBlank() }
                            ?: signedInFirebase.email?.substringBefore("@")
                            ?: "Google User",
                        email = signedInFirebase.email.orEmpty(),
                        photoUrl = signedInFirebase.photoUrl?.toString(),
                        isGoogleAccount = true
                    )
                    key(identity.sessionKey) {
                        AuthenticatedJobPulseShell(
                            accountIdentity = identity,
                            firebaseUser = signedInFirebase,
                            viewModel = viewModel
                        )
                    }
                }

                authState.screen is AuthFlowScreen.CheckingSession -> {
                    AuthGateLoadingScreen()
                }

                else -> {
                    GoogleSignInScreen(
                        allowAutoGoogleSignIn = true,
                        statusMessage = authState.errorMessage ?: authState.infoMessage
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AuthenticatedJobPulseShell(
    accountIdentity: HeaderAccountIdentity,
    firebaseUser: FirebaseUser,
    viewModel: JobPulseViewModel
) {
    val settings by viewModel.userSettings.collectAsStateWithLifecycle()
    val snackbarMessage by viewModel.snackbarMessage.collectAsStateWithLifecycle()
    val pendingInitialApiSetup by viewModel.pendingInitialApiSetup.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentDest = backStackEntry?.destination
    var highlightInitialApiSetup by remember(accountIdentity.sessionKey) { mutableStateOf(false) }

    DisposableEffect(firebaseUser.uid) {
        viewModel.startFirestoreSyncForUser(firebaseUser)
        onDispose {
            viewModel.stopFirestoreSync()
        }
    }

    LaunchedEffect(pendingInitialApiSetup) {
        if (pendingInitialApiSetup) {
            highlightInitialApiSetup = true
            navController.navigate(SettingsRoute) {
                launchSingleTop = true
            }
        }
    }

    LaunchedEffect(snackbarMessage) {
        snackbarMessage?.let { msg ->
            snackbarHostState.showSnackbar(msg)
            viewModel.consumeSnackbar()
        }
    }

    fun navigateTo(route: Any) {
        navController.navigate(route) {
            popUpTo(navController.graph.findStartDestination().id) { saveState = true }
            launchSingleTop = true
            restoreState = true
        }
    }

    fun navigateHomeClearingInitialSetup() {
        highlightInitialApiSetup = false
        viewModel.completeInitialApiSetup()
        navController.navigate(DashboardRoute) {
            popUpTo(navController.graph.findStartDestination().id) {
                inclusive = false
            }
            launchSingleTop = true
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useNavigationRail = maxWidth >= 840.dp

        Scaffold(
            contentWindowInsets = WindowInsets.safeDrawing,
            topBar = {
                val isOnSettings = currentDest?.hasRoute(SettingsRoute::class) == true
                CenterAlignedTopAppBar(
                    navigationIcon = {
                        if (isOnSettings) {
                            IconButton(
                                onClick = {
                                    if (highlightInitialApiSetup) {
                                        navigateHomeClearingInitialSetup()
                                    } else {
                                        navController.popBackStack()
                                    }
                                },
                                modifier = Modifier.testTag("settings_back_button")
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                    contentDescription = stringResource(R.string.content_desc_back)
                                )
                            }
                        }
                    },
                    title = {
                        Text(
                            text = if (isOnSettings) {
                                stringResource(R.string.nav_settings)
                            } else {
                                stringResource(R.string.app_name)
                            },
                            style = MaterialTheme.typography.titleLarge
                        )
                    },
                    actions = {
                        HeaderAccountAreaMenu(
                            identity = accountIdentity,
                            darkThemePreference = settings.darkThemePreference,
                            onSelectTheme = viewModel::setDarkThemePreference,
                            onOpenSettings = {
                                if (!isOnSettings) {
                                    navigateTo(SettingsRoute)
                                }
                            },
                            onSignOut = {
                                signOutFromGoogle(
                                    context = context,
                                    scope = coroutineScope,
                                    onBeforeSignOut = { viewModel.prepareForGoogleSignOut() }
                                )
                            }
                        )
                    }
                )
            },
            snackbarHost = { SnackbarHost(snackbarHostState) },
            bottomBar = {
                if (!useNavigationRail) {
                    NavigationBar {
                        NAV_ITEMS.forEach { item ->
                            val selected = currentDest?.hasRoute(item.route::class) == true
                            NavigationBarItem(
                                selected = selected,
                                onClick = { navigateTo(item.route) },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) item.selectedIcon else item.unselectedIcon,
                                        contentDescription = stringResource(item.labelRes)
                                    )
                                },
                                label = {
                                    Text(
                                        text = stringResource(item.labelRes),
                                        style = MaterialTheme.typography.labelSmall,
                                        maxLines = 1
                                    )
                                },
                                modifier = Modifier.testTag(item.tag)
                            )
                        }
                    }
                }
            }
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (useNavigationRail) {
                    NavigationRail(modifier = Modifier.fillMaxHeight()) {
                        NAV_ITEMS.forEach { item ->
                            val selected = currentDest?.hasRoute(item.route::class) == true
                            NavigationRailItem(
                                selected = selected,
                                onClick = { navigateTo(item.route) },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) item.selectedIcon else item.unselectedIcon,
                                        contentDescription = stringResource(item.labelRes)
                                    )
                                },
                                label = { Text(stringResource(item.labelRes)) },
                                modifier = Modifier.testTag(item.tag)
                            )
                        }
                    }
                }

                NavHost(
                    navController = navController,
                    startDestination = DashboardRoute,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                ) {
                    composable<DashboardRoute> {
                        DashboardScreen(
                            viewModel = viewModel,
                            onNavigateToCv = { navigateTo(CvRoute) },
                            onNavigateToSettings = { navigateTo(SettingsRoute) },
                            onNavigateToJobs = { navigateTo(JobsRoute) }
                        )
                    }
                    composable<JobsRoute> {
                        JobsScreen(
                            viewModel = viewModel,
                            onNavigateToVault = { navigateTo(VaultRoute) }
                        )
                    }
                    composable<ImportRoute> {
                        ManualImportScreen(
                            viewModel = viewModel,
                            onNavigateToCv = { navigateTo(CvRoute) },
                            onNavigateToVault = { navigateTo(VaultRoute) },
                            onNavigateToSettings = { navigateTo(SettingsRoute) }
                        )
                    }
                    composable<VaultRoute> {
                        VaultScreen(viewModel = viewModel)
                    }
                    composable<CvRoute> {
                        CvManagerScreen(viewModel = viewModel)
                    }
                    composable<SettingsRoute> {
                        SettingsScreen(
                            viewModel = viewModel,
                            firebaseUser = firebaseUser,
                            focusApiKeySetup = highlightInitialApiSetup,
                            onSkipInitialApiSetup = { navigateHomeClearingInitialSetup() },
                            onApiKeySaved = {
                                if (highlightInitialApiSetup) {
                                    navigateHomeClearingInitialSetup()
                                }
                            }
                        )
                    }
                }
            }
        }
    }
}

/**
 * Single top-right Google account avatar icon opening the account menu ordered:
 * 1. Theme (clicking opens a separate compact fly-out menu with Light / Dark / System)
 * 2. Settings
 * 3. Divider + Google Account Identity at the bottom
 */
@Composable
fun HeaderAccountAreaMenu(
    identity: HeaderAccountIdentity,
    darkThemePreference: String,
    onSelectTheme: (String) -> Unit,
    onOpenSettings: () -> Unit,
    onSignOut: (() -> Unit)? = null
) {
    var menuExpanded by remember { mutableStateOf(false) }
    var themeFlyoutExpanded by remember { mutableStateOf(false) }

    val themeOptions = listOf(
        Triple("LIGHT", "Light", Icons.Outlined.LightMode),
        Triple("DARK", "Dark", Icons.Outlined.DarkMode),
        Triple("SYSTEM", "System", Icons.Outlined.BrightnessAuto)
    )
    val currentThemeLabel = when (darkThemePreference.uppercase()) {
        "LIGHT" -> "Light"
        "DARK" -> "Dark"
        else -> "System"
    }

    Box {
        IconButton(
            onClick = {
                themeFlyoutExpanded = false
                menuExpanded = true
            },
            modifier = Modifier.testTag("header_account_button")
        ) {
            AccountAvatarBadge(identity = identity, modifier = Modifier.size(32.dp))
        }

        // Primary Account Dropdown: Theme -> Settings -> Google Identity at Bottom
        DropdownMenu(
            expanded = menuExpanded,
            onDismissRequest = { menuExpanded = false },
            modifier = Modifier.testTag("header_account_menu")
        ) {
            DropdownMenuItem(
                text = { Text("Theme ($currentThemeLabel)") },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Outlined.Palette,
                        contentDescription = stringResource(R.string.content_desc_theme_switcher),
                        modifier = Modifier.size(20.dp)
                    )
                },
                trailingIcon = {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = "Choose theme",
                        modifier = Modifier.size(18.dp)
                    )
                },
                onClick = {
                    menuExpanded = false
                    themeFlyoutExpanded = true
                },
                modifier = Modifier.testTag("account_menu_theme_button")
            )

            DropdownMenuItem(
                text = { Text(stringResource(R.string.nav_settings)) },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Outlined.Settings,
                        contentDescription = stringResource(R.string.content_desc_settings),
                        modifier = Modifier.size(20.dp)
                    )
                },
                onClick = {
                    menuExpanded = false
                    themeFlyoutExpanded = false
                    onOpenSettings()
                },
                modifier = Modifier.testTag("account_menu_settings_button")
            )

            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

            Column(
                modifier = Modifier
                    .padding(horizontal = 16.dp, vertical = 10.dp)
                    .fillMaxWidth()
                    .testTag("account_menu_identity_footer")
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    AccountAvatarBadge(identity = identity, modifier = Modifier.size(32.dp))
                    Column {
                        Text(
                            text = identity.displayName,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (identity.email.isNotBlank()) {
                            Text(
                                text = identity.email,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            if (onSignOut != null) {
                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                DropdownMenuItem(
                    text = {
                        Text(
                            text = "Sign Out",
                            color = MaterialTheme.colorScheme.error
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.Logout,
                            contentDescription = "Sign out",
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(20.dp)
                        )
                    },
                    onClick = {
                        menuExpanded = false
                        themeFlyoutExpanded = false
                        onSignOut()
                    },
                    modifier = Modifier.testTag("account_menu_sign_out_button")
                )
            }
        }

        // Separate Compact Fly-Out Theme Menu (Light / Dark / System)
        DropdownMenu(
            expanded = themeFlyoutExpanded,
            onDismissRequest = { themeFlyoutExpanded = false },
            modifier = Modifier.testTag("theme_flyout_menu")
        ) {
            themeOptions.forEach { (code, label, optionIcon) ->
                val isSelected = darkThemePreference.equals(code, ignoreCase = true)
                DropdownMenuItem(
                    text = {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = optionIcon,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                    },
                    trailingIcon = {
                        if (isSelected) {
                            Icon(
                                imageVector = Icons.Filled.Check,
                                contentDescription = "Selected",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    },
                    onClick = {
                        onSelectTheme(code)
                        themeFlyoutExpanded = false
                    },
                    modifier = Modifier.testTag("theme_option_${code.lowercase()}")
                )
            }
        }
    }
}

@Composable
private fun AccountAvatarBadge(
    identity: HeaderAccountIdentity,
    modifier: Modifier = Modifier
) {
    val photoUrl = identity.photoUrl
    if (!photoUrl.isNullOrBlank()) {
        AsyncImage(
            model = photoUrl,
            contentDescription = "Signed in as ${identity.displayName}",
            contentScale = ContentScale.Crop,
            modifier = modifier
                .clip(CircleShape)
                .border(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f), CircleShape)
        )
    } else {
        val initial = identity.displayName.trim().firstOrNull()?.uppercaseChar()?.toString()
        if (!initial.isNullOrBlank()) {
            Box(
                modifier = modifier
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primaryContainer)
                    .border(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.4f), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = initial,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onPrimaryContainer
                )
            }
        } else {
            Icon(
                imageVector = Icons.Filled.AccountCircle,
                contentDescription = "Account profile",
                tint = MaterialTheme.colorScheme.primary,
                modifier = modifier
            )
        }
    }
}
