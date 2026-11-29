package com.todoassistant.ui.navigation

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.FactCheck
import androidx.compose.material.icons.automirrored.outlined.FactCheck
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.Today
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material.icons.outlined.Today
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.todoassistant.data.TodoRepository
import com.todoassistant.domain.TriggerType
import com.todoassistant.ui.ai.AiAssistantScreen
import com.todoassistant.ui.all.AllTasksScreen
import com.todoassistant.ui.components.TodoMotion
import com.todoassistant.ui.diagnostics.DiagnosticsScreen
import com.todoassistant.ui.editor.TaskEditorScreen
import com.todoassistant.ui.screens.SettingsScreen
import com.todoassistant.ui.sync.PairingScreen
import com.todoassistant.ui.theme.TodoTheme
import com.todoassistant.ui.timer.TimerScreen
import com.todoassistant.ui.today.TodayScreen
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import java.time.LocalDate
import java.time.ZoneId
import javax.inject.Inject

data class NavBadgeState(
    val overdueCount: Int = 0,
    val activeTimerCount: Int = 0,
)

@HiltViewModel
class NavBadgeViewModel @Inject constructor(
    private val todoRepository: TodoRepository,
) : ViewModel() {

    private val currentDateFlow = MutableStateFlow(LocalDate.now())

    val badgeState: StateFlow<NavBadgeState> = currentDateFlow.flatMapLatest { date ->
        val (startMs, endMs) = TodoRepository.localDayBoundsMs(date, ZoneId.systemDefault())
        combine(
            todoRepository.observeTodaySnapshot(startMs, endMs),
            todoRepository.observeActiveTimers(),
        ) { snapshot, activeTimers ->
            NavBadgeState(
                overdueCount = snapshot.overdueOrMissed.size,
                activeTimerCount = activeTimers.size,
            )
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = NavBadgeState(),
    )

    fun refreshDate() {
        val today = LocalDate.now()
        if (currentDateFlow.value != today) {
            currentDateFlow.value = today
        }
    }
}

private enum class TopLevelTab(
    val route: String,
    val label: String,
    val unselectedIcon: ImageVector,
    val selectedIcon: ImageVector,
) {
    TODAY("today", "今日", Icons.Outlined.Today, Icons.Filled.Today),
    ALL("all", "全部", Icons.AutoMirrored.Outlined.FactCheck, Icons.AutoMirrored.Filled.FactCheck),
    TIMER("timer", "计时", Icons.Outlined.Timer, Icons.Filled.Timer),
    AI("ai", "助手", Icons.Outlined.AutoAwesome, Icons.Filled.AutoAwesome),
    SETTINGS("settings", "设置", Icons.Outlined.Settings, Icons.Filled.Settings),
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
    badgeViewModel: NavBadgeViewModel = hiltViewModel(),
) {
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route
    val showBottomBar = TopLevelTab.entries.any { it.route == currentRoute }
    val badgeState by badgeViewModel.badgeState.collectAsStateWithLifecycle()
    val colors = TodoTheme.colors

    val scrollToTopTicks = remember {
        mutableStateMapOf(
            TopLevelTab.TODAY.route to 0,
            TopLevelTab.ALL.route to 0,
            TopLevelTab.TIMER.route to 0,
            TopLevelTab.AI.route to 0,
            TopLevelTab.SETTINGS.route to 0,
        )
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        badgeViewModel.refreshDate()
    }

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
        containerColor = colors.canvas,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        bottomBar = {
            AnimatedVisibility(
                visible = showBottomBar,
                enter = slideInVertically(
                    animationSpec = TodoMotion.NavSlideTween,
                    initialOffsetY = { it },
                ) + fadeIn(TodoMotion.NavFadeTween),
                exit = slideOutVertically(
                    animationSpec = TodoMotion.NavSlideTween,
                    targetOffsetY = { it },
                ) + fadeOut(TodoMotion.NavFadeTween),
            ) {
                Surface(
                    color = colors.elevatedSurface.copy(alpha = 0.96f),
                    tonalElevation = 0.dp,
                    shadowElevation = 0.dp,
                ) {
                    Column {
                        HorizontalDivider(thickness = 0.5.dp, color = colors.hairline)
                        NavigationBar(
                            containerColor = Color.Transparent,
                            tonalElevation = 0.dp,
                        ) {
                            TopLevelTab.entries.forEach { tab ->
                                val selected = currentRoute == tab.route
                                val badgeCount = when (tab) {
                                    TopLevelTab.TODAY -> badgeState.overdueCount
                                    TopLevelTab.TIMER -> badgeState.activeTimerCount
                                    else -> 0
                                }
                                val badgeColor = when (tab) {
                                    TopLevelTab.TODAY -> colors.danger
                                    TopLevelTab.TIMER -> colors.warning
                                    else -> colors.accent
                                }

                                NavigationBarItem(
                                    selected = selected,
                                    onClick = {
                                        if (selected) {
                                            scrollToTopTicks[tab.route] = (scrollToTopTicks[tab.route] ?: 0) + 1
                                        } else {
                                            navController.navigate(tab.route) {
                                                popUpTo(navController.graph.findStartDestination().id) {
                                                    saveState = true
                                                }
                                                launchSingleTop = true
                                                restoreState = true
                                            }
                                        }
                                    },
                                    icon = {
                                        if (badgeCount > 0) {
                                            BadgedBox(
                                                badge = {
                                                    Badge(
                                                        containerColor = badgeColor,
                                                        contentColor = Color.White,
                                                    ) {
                                                        Text(
                                                            text = if (badgeCount > 99) "99+" else badgeCount.toString(),
                                                            style = MaterialTheme.typography.labelSmall,
                                                        )
                                                    }
                                                },
                                            ) {
                                                Icon(
                                                    imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                                    contentDescription = tab.label,
                                                )
                                            }
                                        } else {
                                            Icon(
                                                imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                                contentDescription = tab.label,
                                            )
                                        }
                                    },
                                    label = {
                                        Text(
                                            text = tab.label,
                                            style = MaterialTheme.typography.labelSmall.copy(
                                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                            ),
                                        )
                                    },
                                    colors = NavigationBarItemDefaults.colors(
                                        selectedIconColor = colors.accent,
                                        selectedTextColor = colors.accent,
                                        indicatorColor = colors.accentContainer.copy(alpha = 0.7f),
                                        unselectedIconColor = colors.textTertiary,
                                        unselectedTextColor = colors.textTertiary,
                                    ),
                                )
                            }
                        }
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
            enterTransition = { fadeIn(TodoMotion.NavFadeTween) },
            exitTransition = { fadeOut(TodoMotion.NavFadeTween) },
            popEnterTransition = { fadeIn(TodoMotion.NavFadeTween) },
            popExitTransition = { fadeOut(TodoMotion.NavFadeTween) },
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
                    scrollToTopTrigger = scrollToTopTicks[TopLevelTab.TODAY.route] ?: 0,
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
                    scrollToTopTrigger = scrollToTopTicks[TopLevelTab.ALL.route] ?: 0,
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
                    scrollToTopTrigger = scrollToTopTicks[TopLevelTab.TIMER.route] ?: 0,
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
                    onEditTask = { taskId ->
                        navController.navigate(taskEditorRoute(taskId = taskId))
                    },
                    scrollToTopTrigger = scrollToTopTicks[TopLevelTab.AI.route] ?: 0,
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
                    scrollToTopTrigger = scrollToTopTicks[TopLevelTab.SETTINGS.route] ?: 0,
                )
            }
            composable(
                route = ROUTE_PAIRING,
                enterTransition = {
                    slideInHorizontally(TodoMotion.NavSlideTween) { it } + fadeIn(TodoMotion.NavFadeTween)
                },
                exitTransition = {
                    slideOutHorizontally(TodoMotion.NavSlideTween) { -it / 4 } + fadeOut(TodoMotion.NavFadeTween)
                },
                popEnterTransition = {
                    slideInHorizontally(TodoMotion.NavSlideTween) { -it / 4 } + fadeIn(TodoMotion.NavFadeTween)
                },
                popExitTransition = {
                    slideOutHorizontally(TodoMotion.NavSlideTween) { it } + fadeOut(TodoMotion.NavFadeTween)
                },
            ) {
                PairingScreen(
                    onBack = { navController.popBackStack() },
                )
            }
            composable(
                route = ROUTE_DIAGNOSTICS,
                enterTransition = {
                    slideInHorizontally(TodoMotion.NavSlideTween) { it } + fadeIn(TodoMotion.NavFadeTween)
                },
                exitTransition = {
                    slideOutHorizontally(TodoMotion.NavSlideTween) { -it / 4 } + fadeOut(TodoMotion.NavFadeTween)
                },
                popEnterTransition = {
                    slideInHorizontally(TodoMotion.NavSlideTween) { -it / 4 } + fadeIn(TodoMotion.NavFadeTween)
                },
                popExitTransition = {
                    slideOutHorizontally(TodoMotion.NavSlideTween) { it } + fadeOut(TodoMotion.NavFadeTween)
                },
            ) {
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
                enterTransition = {
                    slideInHorizontally(TodoMotion.NavSlideTween) { it } + fadeIn(TodoMotion.NavFadeTween)
                },
                exitTransition = {
                    slideOutHorizontally(TodoMotion.NavSlideTween) { -it / 4 } + fadeOut(TodoMotion.NavFadeTween)
                },
                popEnterTransition = {
                    slideInHorizontally(TodoMotion.NavSlideTween) { -it / 4 } + fadeIn(TodoMotion.NavFadeTween)
                },
                popExitTransition = {
                    slideOutHorizontally(TodoMotion.NavSlideTween) { it } + fadeOut(TodoMotion.NavFadeTween)
                },
            ) {
                TaskEditorScreen(
                    onBack = { navController.popBackStack() },
                )
            }
        }
    }
}
