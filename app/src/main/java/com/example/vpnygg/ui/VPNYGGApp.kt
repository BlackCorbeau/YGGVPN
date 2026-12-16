package com.example.vpnygg.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.example.vpnygg.data.AppMode
import com.example.vpnygg.ui.screens.DiagnosticsScreen
import com.example.vpnygg.ui.screens.ModeScreen
import com.example.vpnygg.ui.screens.PermissionsScreen
import com.example.vpnygg.ui.screens.ProfileDetailScreen
import com.example.vpnygg.ui.screens.ProfilesScreen
import com.example.vpnygg.ui.screens.ProxiesScreen
import com.example.vpnygg.ui.screens.RoutesScreen
import com.example.vpnygg.ui.screens.SettingsScreen
import com.example.vpnygg.ui.screens.YggdrasilScreen

private data class NavItem(val route: String, val label: String, val icon: ImageVector)

private val navItems = listOf(
    NavItem(Routes.CLASH, "Только Clash", Icons.Filled.VpnKey),
    NavItem(Routes.YGG, "Только Ygg", Icons.Filled.Public),
    NavItem(Routes.COMBINED, "Совместный", Icons.Filled.Hub),
    NavItem(Routes.SETTINGS, "Настройки", Icons.Filled.Settings),
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VPNYGGApp(viewModel: AppViewModel = viewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val busy by viewModel.busy.collectAsStateWithLifecycle()
    val navController = rememberNavController()
    val snackbarHostState = remember { SnackbarHostState() }
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route
    val isSecondary = currentRoute in setOf(
        Routes.PROFILES,
        Routes.ROUTES,
        Routes.DIAGNOSTICS,
        Routes.YGG_PEERS,
        Routes.PROXIES,
        Routes.PERMISSIONS,
    ) || currentRoute?.startsWith("profile/") == true

    LaunchedEffect(viewModel) {
        viewModel.messages.collect { message -> snackbarHostState.showSnackbar(message) }
    }

    // First install: open the access checklist before the mode screens.
    LaunchedEffect(viewModel) {
        if (!viewModel.state.value.settings.onboardingComplete) {
            navController.navigate(Routes.PERMISSIONS) { launchSingleTop = true }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(screenTitle(currentRoute)) },
                navigationIcon = {
                    if (isSecondary) {
                        IconButton(onClick = { navController.popBackStack() }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Назад")
                        }
                    }
                },
            )
        },
        bottomBar = {
            NavigationBar {
                navItems.forEach { item ->
                    val selected = currentRoute == item.route ||
                        (item.route == Routes.SETTINGS && isSecondary)
                    NavigationBarItem(
                        selected = selected,
                        onClick = { navController.navigateSingleTop(item.route) },
                        icon = { Icon(item.icon, contentDescription = item.label) },
                        label = { Text(item.label, style = MaterialTheme.typography.labelSmall, maxLines = 1) },
                    )
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { innerPadding ->
        NavHost(
            navController = navController,
            startDestination = Routes.CLASH,
            modifier = Modifier.padding(innerPadding),
        ) {
            composable(Routes.CLASH) {
                ModeScreen(AppMode.CLASH, viewModel, state, busy, onNavigate = { navController.navigateSub(it) })
            }
            composable(Routes.YGG) {
                ModeScreen(AppMode.YGGDRASIL, viewModel, state, busy, onNavigate = { navController.navigateSub(it) })
            }
            composable(Routes.COMBINED) {
                ModeScreen(AppMode.CLASH_VIA_YGG, viewModel, state, busy, onNavigate = { navController.navigateSub(it) })
            }
            composable(Routes.SETTINGS) {
                SettingsScreen(viewModel, state, busy, onNavigate = { navController.navigateSub(it) })
            }
            composable(Routes.PROFILES) {
                ProfilesScreen(viewModel = viewModel, state = state, onNavigate = { navController.navigateSub(it) })
            }
            composable(Routes.YGG_PEERS) {
                YggdrasilScreen(viewModel = viewModel, state = state, busy = busy)
            }
            composable(Routes.PROFILE_DETAIL) { entry ->
                ProfileDetailScreen(
                    viewModel = viewModel,
                    state = state,
                    profileId = entry.arguments?.getString("profileId").orEmpty(),
                    onNavigate = { navController.navigateSub(it) },
                )
            }
            composable(Routes.ROUTES) {
                RoutesScreen(viewModel = viewModel, state = state)
            }
            composable(Routes.PROXIES) {
                ProxiesScreen(viewModel = viewModel)
            }
            composable(Routes.DIAGNOSTICS) {
                DiagnosticsScreen(viewModel = viewModel, state = state, busy = busy)
            }
            composable(Routes.PERMISSIONS) {
                PermissionsScreen(
                    viewModel = viewModel,
                    onDone = {
                        navController.navigate(Routes.CLASH) {
                            popUpTo(Routes.PERMISSIONS) { inclusive = true }
                            launchSingleTop = true
                        }
                    },
                )
            }
        }
    }
}

private fun NavHostController.navigateSingleTop(route: String) {
    navigate(route) {
        popUpTo(graph.findStartDestination().id) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
}

private fun NavHostController.navigateSub(route: String) {
    navigate(route) { launchSingleTop = true }
}

private fun screenTitle(route: String?): String = when {
    route == null -> "VPNYGG"
    route.startsWith("profile/") -> "Профиль подписки"
    route == Routes.CLASH -> "Только Clash"
    route == Routes.YGG -> "Только Yggdrasil"
    route == Routes.COMBINED -> "Совместный режим"
    route == Routes.SETTINGS -> "Настройки"
    route == Routes.PROFILES -> "Подписки Clash"
    route == Routes.YGG_PEERS -> "Yggdrasil: пиры и ключ"
    route == Routes.ROUTES -> "Маршруты"
    route == Routes.PROXIES -> "Прокси"
    route == Routes.DIAGNOSTICS -> "Диагностика"
    route == Routes.PERMISSIONS -> "Разрешения и энергопотребление"
    else -> "VPNYGG"
}
