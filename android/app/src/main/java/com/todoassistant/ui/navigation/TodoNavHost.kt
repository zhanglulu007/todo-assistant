package com.todoassistant.ui.navigation

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Checklist
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.Today
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.todoassistant.ui.diagnostics.DiagnosticsScreen
import com.todoassistant.ui.screens.AllTasksPlaceholderScreen
import com.todoassistant.ui.screens.SettingsScreen
import com.todoassistant.ui.screens.TimerPlaceholderScreen
import com.todoassistant.ui.screens.TodayPlaceholderScreen

private enum class TopLevelTab(
    val route: String,
    val label: String,
    val icon: ImageVector,
) {
    TODAY("today", "今天", Icons.Rounded.Today),
    ALL("all", "全部", Icons.Rounded.Checklist),
    TIMER("timer", "计时", Icons.Rounded.Timer),
    SETTINGS("settings", "设置", Icons.Rounded.Settings),
}

private const val ROUTE_DIAGNOSTICS = "diagnostics"

@Composable
fun TodoAssistantRoot() {
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route
    val showBottomBar = TopLevelTab.entries.any { it.route == currentRoute }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        bottomBar = {
            if (showBottomBar) {
                NavigationBar {
                    TopLevelTab.entries.forEach { tab ->
                        val selected = currentRoute == tab.route
                        NavigationBarItem(
                            selected = selected,
                            onClick = {
                                if (!selected) {
                                    navController.navigate(tab.route) {
                                        popUpTo(navController.graph.findStartDestination().id) {
                                            saveState = true
                                        }
                                        launchSingleTop = true
                                        restoreState = true
                                    }
                                }
                            },
                            icon = { Icon(tab.icon, contentDescription = tab.label) },
                            label = { Text(tab.label) },
                        )
                    }
                }
            }
        },
    ) { innerPadding ->
        NavHost(
            navController = navController,
            startDestination = TopLevelTab.TODAY.route,
            modifier = Modifier
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding),
        ) {
            composable(TopLevelTab.TODAY.route) {
                TodayPlaceholderScreen()
            }
            composable(TopLevelTab.ALL.route) {
                AllTasksPlaceholderScreen()
            }
            composable(TopLevelTab.TIMER.route) {
                TimerPlaceholderScreen()
            }
            composable(TopLevelTab.SETTINGS.route) {
                SettingsScreen(
                    onOpenDiagnostics = {
                        navController.navigate(ROUTE_DIAGNOSTICS) {
                            launchSingleTop = true
                        }
                    },
                )
            }
            composable(ROUTE_DIAGNOSTICS) {
                DiagnosticsScreen(
                    onBack = { navController.popBackStack() },
                )
            }
        }
    }
}
