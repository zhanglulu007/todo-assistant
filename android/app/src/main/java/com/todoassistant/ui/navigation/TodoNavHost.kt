package com.todoassistant.ui.navigation

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.todoassistant.domain.TriggerType
import com.todoassistant.ui.ai.AiAssistantScreen
import com.todoassistant.ui.all.AllTasksScreen
import com.todoassistant.ui.diagnostics.DiagnosticsScreen
import com.todoassistant.ui.editor.TaskEditorScreen
import com.todoassistant.ui.screens.SettingsScreen
import com.todoassistant.ui.sync.PairingScreen
import com.todoassistant.ui.timer.TimerScreen
import com.todoassistant.ui.today.TodayScreen

private enum class TopLevelTab(
    val route: String,
    val label: String,
    val icon: ImageVector,
) {
    TODAY("today", "今天", Icons.Rounded.Today),
    ALL("all", "全部", Icons.Rounded.Checklist),
    TIMER("timer", "计时", Icons.Rounded.Timer),
    AI("ai", "助手", Icons.Rounded.AutoAwesome),
    SETTINGS("settings", "设置", Icons.Rounded.Settings),
}

private const val ROUTE_DIAGNOSTICS = "diagnostics"
private const val ROUTE_PAIRING = "pairing"
private const val ROUTE_TASK_EDITOR = "task_editor?taskId={taskId}&defaultType={defaultType}"

private fun taskEditorRoute(taskId: String? = null, defaultType: TriggerType? = null): String {
    val parts = ArrayList<String>()
    if (!taskId.isNullOrBlank()) parts.add("taskId=$taskId")
    if (defaultType != null) parts.add("defaultType=${defaultType.wireName}")
    return if (parts.isEmpty()) "task_editor" else "task_editor?${parts.joinToString("&")}"
}

@Composable
fun TodoAssistantRoot(
    requestedTab: String? = null,
    onConsumeRequestedTab: () -> Unit = {},
) {
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route
    val showBottomBar = TopLevelTab.entries.any { it.route == currentRoute }

    LaunchedEffect(requestedTab) {
        val target = TopLevelTab.entries.firstOrNull { it.route == requestedTab }
        if (target != null) {
            navController.navigate(target.route) {
                popUpTo(navController.graph.findStartDestination().id) {
                    saveState = true
                }
                launchSingleTop = true
                restoreState = true
            }
            onConsumeRequestedTab()
        }
    }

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
                TodayScreen(
                    onCreateTask = {
                        navController.navigate(taskEditorRoute())
                    },
                    onEditTask = { taskId ->
                        navController.navigate(taskEditorRoute(taskId = taskId))
                    },
                    onOpenPairing = {
                        navController.navigate(ROUTE_PAIRING) {
                            launchSingleTop = true
                        }
                    },
                )
            }
            composable(TopLevelTab.ALL.route) {
                AllTasksScreen(
                    onCreateTask = { defaultType ->
                        navController.navigate(taskEditorRoute(defaultType = defaultType))
                    },
                    onEditTask = { taskId ->
                        navController.navigate(taskEditorRoute(taskId = taskId))
                    },
                )
            }
            composable(TopLevelTab.TIMER.route) {
                TimerScreen(
                    onCreateTimerTemplate = {
                        navController.navigate(taskEditorRoute(defaultType = TriggerType.TIMER))
                    },
                    onEditTemplate = { taskId ->
                        navController.navigate(taskEditorRoute(taskId = taskId))
                    },
                )
            }
            composable(TopLevelTab.AI.route) {
                AiAssistantScreen(
                    onOpenSettings = {
                        navController.navigate(TopLevelTab.SETTINGS.route) {
                            popUpTo(navController.graph.findStartDestination().id) {
                                saveState = true
                            }
                            launchSingleTop = true
                            restoreState = true
                        }
                    },
                )
            }
            composable(TopLevelTab.SETTINGS.route) {
                SettingsScreen(
                    onOpenDiagnostics = {
                        navController.navigate(ROUTE_DIAGNOSTICS) {
                            launchSingleTop = true
                        }
                    },
                    onOpenPairing = {
                        navController.navigate(ROUTE_PAIRING) {
                            launchSingleTop = true
                        }
                    },
                )
            }
            composable(ROUTE_PAIRING) {
                PairingScreen(
                    onBack = { navController.popBackStack() },
                )
            }
            composable(ROUTE_DIAGNOSTICS) {
                DiagnosticsScreen(
                    onBack = { navController.popBackStack() },
                )
            }
            composable(
                route = ROUTE_TASK_EDITOR,
                arguments = listOf(
                    navArgument("taskId") {
                        type = NavType.StringType
                        nullable = true
                        defaultValue = null
                    },
                    navArgument("defaultType") {
                        type = NavType.StringType
                        nullable = true
                        defaultValue = null
                    },
                ),
            ) {
                TaskEditorScreen(
                    onBack = { navController.popBackStack() },
                )
            }
        }
    }
}
