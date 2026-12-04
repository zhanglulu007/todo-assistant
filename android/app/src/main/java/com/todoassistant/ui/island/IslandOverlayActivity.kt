package com.todoassistant.ui.island

import android.content.ComponentName
import android.content.Intent
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Bundle
import android.service.quicksettings.TileService
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.todoassistant.MainActivity
import com.todoassistant.R
import com.todoassistant.data.ApplicationScope
import com.todoassistant.data.TimerWidgetSnapshot
import com.todoassistant.data.TodoRepository
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.OccurrenceWithTask
import com.todoassistant.domain.TimerEmojiGuesser
import com.todoassistant.reminder.AlarmConstants
import com.todoassistant.reminder.AlarmRingerService
import com.todoassistant.reminder.DailyMaintenanceScheduler
import com.todoassistant.reminder.notify.TimerNotifier
import com.todoassistant.sync.SyncEngine
import com.todoassistant.tile.QuickTimerTileService
import com.todoassistant.ui.common.rememberTodoHaptics
import com.todoassistant.ui.components.TodoFormatting
import com.todoassistant.ui.theme.TodoAssistantTheme
import com.todoassistant.ui.theme.TodoTheme
import com.todoassistant.ui.theme.resolveDarkTheme
import com.todoassistant.ui.theme.tnumTextStyle
import com.todoassistant.widget.WidgetUpdater
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.ZoneId
import javax.inject.Inject
import kotlin.math.abs

/**
 * Scheme A: Top-anchored translucent colorful floating card launched directly from the
 * HyperOS Super Island / Live Update notification (`contentIntent`).
 *
 * Appears right beneath the status bar / punch-hole cutout in ~14ms without jumping into
 * full-screen [MainActivity], preserving the user's current app behind a subtle translucent scrim.
 */
@AndroidEntryPoint
class IslandOverlayActivity : ComponentActivity() {

    @Inject
    lateinit var todoRepository: TodoRepository

    @Inject
    lateinit var preferencesRepository: DevicePreferencesRepository

    @Inject
    lateinit var timerNotifier: TimerNotifier

    @Inject
    lateinit var dailyMaintenanceScheduler: DailyMaintenanceScheduler

    @Inject
    lateinit var widgetUpdater: WidgetUpdater

    @Inject
    lateinit var syncEngine: SyncEngine

    @Inject
    @ApplicationScope
    lateinit var appScope: CoroutineScope

    private val requestedOccIdState = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT),
        )
        requestedOccIdState.value = intent?.getStringExtra(AlarmConstants.EXTRA_OCCURRENCE_ID)?.ifBlank { null }

        setContent {
            val themeMode by preferencesRepository.themeModeFlow.collectAsStateWithLifecycle(
                initialValue = preferencesRepository.cachedThemeMode,
            )
            val isDark = resolveDarkTheme(themeMode)
            val snapshot by todoRepository.observeTimerWidgetSnapshot().collectAsStateWithLifecycle(
                initialValue = null,
            )

            TodoAssistantTheme(
                darkTheme = isDark,
                lightStatusBarIcons = true,
            ) {
                if (snapshot != null) {
                    IslandColorfulCardOverlay(
                        snapshot = snapshot!!,
                        initialOccId = requestedOccIdState.value,
                        isDark = isDark,
                        onDismissFinished = ::finishCleanly,
                        onExtend = { occId, mins ->
                            runTimerAction(
                                toastMsg = "已延长 $mins 分钟",
                                closeAfter = false,
                            ) {
                                AlarmRingerService.dismissOccurrence(applicationContext, occId)
                                todoRepository.extendMinutes(occId, mins)
                            }
                        },
                        onComplete = { occId ->
                            runTimerAction(
                                toastMsg = "已完成计时",
                                closeAfter = true,
                            ) {
                                AlarmRingerService.dismissOccurrence(applicationContext, occId)
                                todoRepository.markDone(occId)
                            }
                        },
                        onCancelTimer = { occId ->
                            runTimerAction(
                                toastMsg = "已取消计时",
                                closeAfter = true,
                            ) {
                                AlarmRingerService.dismissOccurrence(applicationContext, occId)
                                todoRepository.markSkipped(occId)
                            }
                        },
                        onOpenDetail = { occId ->
                            val detailIntent = Intent(
                                Intent.ACTION_VIEW,
                                Uri.parse("todoassistant://occurrence/${Uri.encode(occId)}"),
                                this,
                                MainActivity::class.java,
                            ).apply {
                                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                                putExtra(AlarmConstants.EXTRA_OCCURRENCE_ID, occId)
                            }
                            runCatching { startActivity(detailIntent) }
                            finishCleanly()
                        },
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        requestedOccIdState.value = intent.getStringExtra(AlarmConstants.EXTRA_OCCURRENCE_ID)?.ifBlank { null }
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) {
            finishCleanly()
        }
    }

    private fun finishCleanly() {
        if (!isFinishing) {
            finish()
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        }
    }

    private fun runTimerAction(
        toastMsg: String,
        closeAfter: Boolean,
        block: suspend () -> Any?,
    ) {
        appScope.launch {
            runCatching {
                block()
                timerNotifier.sync()
                dailyMaintenanceScheduler.scheduleNextWidgetBoundary()
                widgetUpdater.updateAllWidgets()
                runCatching {
                    TileService.requestListeningState(
                        applicationContext,
                        ComponentName(applicationContext, QuickTimerTileService::class.java),
                    )
                }
                withContext(Dispatchers.Main) {
                    Toast.makeText(applicationContext, toastMsg, Toast.LENGTH_SHORT).show()
                }
                if (syncEngine.isPaired()) {
                    withTimeoutOrNull(4_000L) {
                        syncEngine.syncNow("island_overlay")
                    }
                }
            }.onFailure {
                withContext(Dispatchers.Main) {
                    Toast.makeText(applicationContext, "操作失败，请打开应用查看", Toast.LENGTH_SHORT).show()
                }
            }
        }
        if (closeAfter) {
            finishCleanly()
        }
    }
}

@Composable
private fun IslandColorfulCardOverlay(
    snapshot: TimerWidgetSnapshot,
    initialOccId: String?,
    isDark: Boolean,
    onDismissFinished: () -> Unit,
    onExtend: (String, Int) -> Unit,
    onComplete: (String) -> Unit,
    onCancelTimer: (String) -> Unit,
    onOpenDetail: (String) -> Unit,
) {
    val colors = TodoTheme.colors
    val haptics = rememberTodoHaptics()
    val scope = rememberCoroutineScope()

    var visible by remember { mutableStateOf(false) }
    var selectedOccId by remember(initialOccId) { mutableStateOf(initialOccId) }
    var dragAccumulatedY by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(Unit) {
        visible = true
    }

    val activeTimers = snapshot.activeTimers
    LaunchedEffect(activeTimers.isEmpty()) {
        if (activeTimers.isEmpty()) {
            visible = false
            delay(130L)
            onDismissFinished()
        }
    }

    val nowMs by produceState(initialValue = System.currentTimeMillis()) {
        while (true) {
            value = System.currentTimeMillis()
            delay(1_000L)
        }
    }

    val activeItem: OccurrenceWithTask? = activeTimers.firstOrNull { it.occurrence.id == selectedOccId }
        ?: activeTimers.firstOrNull()

    fun dismissWithAnimation() {
        scope.launch {
            visible = false
            delay(130L)
            onDismissFinished()
        }
    }

    val scrimAlpha by animateFloatAsState(
        targetValue = if (visible) 0.36f else 0f,
        animationSpec = tween(durationMillis = 160),
        label = "island_scrim",
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = scrimAlpha))
            .clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() },
                onClick = { dismissWithAnimation() },
            ),
        contentAlignment = Alignment.TopCenter,
    ) {
        AnimatedVisibility(
            visible = visible && activeItem != null,
            enter = fadeIn(tween(140)) +
                slideInVertically(
                    animationSpec = spring(
                        dampingRatio = 0.80f,
                        stiffness = Spring.StiffnessMedium,
                    ),
                ) { -it / 2 } +
                scaleIn(
                    animationSpec = spring(
                        dampingRatio = 0.80f,
                        stiffness = Spring.StiffnessMedium,
                    ),
                    initialScale = 0.92f,
                    transformOrigin = TransformOrigin(0.5f, 0f),
                ),
            exit = fadeOut(tween(110)) + slideOutVertically(tween(120)) { -it / 2 },
        ) {
            val item = activeItem ?: return@AnimatedVisibility
            val dueMs = item.occurrence.snoozeUntilMs ?: item.occurrence.scheduledAtMs ?: nowMs
            val isOvertime = dueMs <= nowMs
            val diffMs = abs(dueMs - nowMs)
            val endClock = TodoFormatting.formatEpochTime(dueMs, ZoneId.systemDefault())
            val startedAtMs = snapshot.timerStartedAtMap[item.occurrence.id]
            val nominalTotalMs = ((item.task.timerMinutes ?: 1).coerceAtLeast(1) * 60_000L)
            val spanMs = if (startedAtMs != null && dueMs > startedAtMs) {
                (dueMs - startedAtMs).coerceAtLeast(nominalTotalMs)
            } else {
                nominalTotalMs
            }
            val targetProgress = if (isOvertime) {
                1f
            } else {
                (1f - ((dueMs - nowMs).coerceAtLeast(0L).toFloat() / spanMs.toFloat())).coerceIn(0.03f, 1f)
            }
            val animatedProgress by animateFloatAsState(
                targetValue = targetProgress,
                animationSpec = tween(durationMillis = 320),
                label = "island_progress",
            )

            val cardBg = if (isDark) Color(0xFF1F1F24) else Color(0xFFFFFFFF)
            val cardBorder = if (isOvertime) {
                if (isDark) Color(0x55FF453A) else Color(0x40FF3B30)
            } else {
                if (isDark) Color(0x22FFFFFF) else Color(0x14000000)
            }
            val iconCircleColor = when {
                isOvertime && isDark -> Color(0xFFFF453A)
                isOvertime -> Color(0xFFFF3B30)
                isDark -> Color(0xFF2563EB)
                else -> Color(0xFF2563EB)
            }
            val chronoColor = when {
                isOvertime && isDark -> Color(0xFFFF6961)
                isOvertime -> Color(0xFFD70015)
                isDark -> Color(0xFF60A5FA)
                else -> Color(0xFF0066E6)
            }
            val trackColor = when {
                isOvertime && isDark -> Color(0x38FF453A)
                isOvertime -> Color(0x26FF3B30)
                isDark -> Color(0x3338BDF8)
                else -> Color(0xFFDFEBF9)
            }
            val progressBrush = if (isOvertime) {
                Brush.horizontalGradient(listOf(Color(0xFFFF6961), Color(0xFFFF3B30), Color(0xFFC81E1E)))
            } else {
                Brush.horizontalGradient(listOf(Color(0xFF38BDF8), Color(0xFF007AFF), Color(0xFF4F46E5)))
            }
            val secondaryBtnBg = if (isDark) Color(0x29FFFFFF) else Color(0x121C1C1E)
            val secondaryBtnFg = if (isDark) Color(0xFFF5F5F7) else Color(0xFF1C1C1E)
            val primaryBtnBg = when {
                isOvertime && isDark -> Color(0xFFFF453A)
                isOvertime -> Color(0xFFFF3B30)
                isDark -> Color(0xFF0A84FF)
                else -> Color(0xFF007AFF)
            }

            Surface(
                color = cardBg,
                shape = RoundedCornerShape(28.dp),
                shadowElevation = 14.dp,
                border = BorderStroke(0.75.dp, cardBorder),
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 12.dp, vertical = 6.dp)
                    .pointerInput(Unit) {
                        detectVerticalDragGestures(
                            onDragStart = { dragAccumulatedY = 0f },
                            onVerticalDrag = { _, dragAmount ->
                                dragAccumulatedY += dragAmount
                            },
                            onDragEnd = {
                                if (dragAccumulatedY < -70f) {
                                    dismissWithAnimation()
                                }
                                dragAccumulatedY = 0f
                            },
                        )
                    }
                    .clickable(
                        indication = null,
                        interactionSource = remember { MutableInteractionSource() },
                        onClick = {},
                    ),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 12.dp),
                ) {
                    // Multi-timer switcher when >= 2 timers are active
                    if (activeTimers.size > 1) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(bottom = 12.dp)
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            activeTimers.forEach { candidate ->
                                val isSel = candidate.occurrence.id == item.occurrence.id
                                val emoji = TimerEmojiGuesser.guess(
                                    candidate.task.title,
                                    snapshot.templateMeta[candidate.task.id]?.emoji,
                                )
                                Surface(
                                    onClick = {
                                        haptics.segmentTick()
                                        selectedOccId = candidate.occurrence.id
                                    },
                                    shape = RoundedCornerShape(14.dp),
                                    color = if (isSel) colors.accentContainer else secondaryBtnBg,
                                    border = if (isSel) BorderStroke(1.dp, colors.accent.copy(alpha = 0.5f)) else null,
                                ) {
                                    Text(
                                        text = "$emoji ${candidate.task.title}",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = if (isSel) FontWeight.Bold else FontWeight.Medium,
                                        color = if (isSel) colors.accent else colors.textSecondary,
                                        maxLines = 1,
                                        modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                                    )
                                }
                            }
                        }
                    }

                    // 1. Hero row with unified 05 Glass Stacked Cards app icon
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (isOvertime) {
                            Box(
                                modifier = Modifier
                                    .size(44.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(iconCircleColor),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    painter = painterResource(id = R.drawable.ic_stat_alarm),
                                    contentDescription = null,
                                    tint = Color.White,
                                    modifier = Modifier.size(23.dp),
                                )
                            }
                        } else {
                            Box(
                                modifier = Modifier
                                    .size(44.dp)
                                    .clip(RoundedCornerShape(12.dp)),
                                contentAlignment = Alignment.Center,
                            ) {
                                Image(
                                    painter = painterResource(id = R.drawable.ic_launcher_background),
                                    contentDescription = null,
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .scale(1.42f),
                                )
                                Image(
                                    painter = painterResource(id = R.drawable.ic_launcher_foreground),
                                    contentDescription = null,
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .scale(1.42f),
                                )
                            }
                        }

                        Spacer(modifier = Modifier.width(12.dp))

                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = item.task.title,
                                fontSize = 22.sp,
                                lineHeight = 27.sp,
                                fontWeight = FontWeight.Bold,
                                color = colors.textPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = if (isOvertime) {
                                    "已超时 · 原定 $endClock"
                                } else {
                                    "预计 $endClock 完成"
                                },
                                fontSize = 13.sp,
                                lineHeight = 18.sp,
                                color = if (isOvertime) chronoColor else colors.textSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }

                        Spacer(modifier = Modifier.width(6.dp))

                        Text(
                            text = if (isOvertime) {
                                "+${TodoFormatting.formatCountdown(diffMs)}"
                            } else {
                                TodoFormatting.formatCountdown(diffMs)
                            },
                            style = MaterialTheme.typography.headlineMedium.tnumTextStyle(),
                            fontSize = 31.sp,
                            lineHeight = 35.sp,
                            fontWeight = FontWeight.Bold,
                            color = chronoColor,
                            maxLines = 1,
                        )
                    }

                    Spacer(modifier = Modifier.height(14.dp))

                    // 2. Thicker 11dp silky sky-blue-indigo gradient progress bar
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(11.dp)
                            .clip(RoundedCornerShape(5.5.dp))
                            .background(trackColor),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .fillMaxWidth(animatedProgress)
                                .clip(RoundedCornerShape(5.5.dp))
                                .background(progressBrush),
                        )
                    }

                    Spacer(modifier = Modifier.height(16.dp))

                    // 3. Tall full-width capsule action buttons (+10 分钟 / 完成)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        val extendMins = if (isOvertime) 5 else 10
                        Button(
                            onClick = {
                                haptics.contextClick()
                                onExtend(item.occurrence.id, extendMins)
                            },
                            shape = RoundedCornerShape(24.dp),
                            elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp, 0.dp, 0.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = secondaryBtnBg,
                                contentColor = secondaryBtnFg,
                            ),
                            contentPadding = PaddingValues(vertical = 0.dp),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp),
                        ) {
                            Text(
                                text = "+$extendMins 分钟",
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        }

                        Button(
                            onClick = {
                                haptics.confirm()
                                onComplete(item.occurrence.id)
                            },
                            shape = RoundedCornerShape(24.dp),
                            elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp, 0.dp, 0.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = primaryBtnBg,
                                contentColor = Color.White,
                            ),
                            contentPadding = PaddingValues(vertical = 0.dp),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp),
                        ) {
                            Text(
                                text = "完成",
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    // 4. Clean subtle footer: Cancel / +10m on left, Open detail on right
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        if (isOvertime) {
                            Text(
                                text = "+10 分钟",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = colors.textSecondary,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable {
                                        haptics.contextClick()
                                        onExtend(item.occurrence.id, 10)
                                    }
                                    .padding(horizontal = 6.dp, vertical = 4.dp),
                            )
                        } else {
                            Text(
                                text = "取消计时",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = colors.textTertiary,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable {
                                        haptics.reject()
                                        onCancelTimer(item.occurrence.id)
                                    }
                                    .padding(horizontal = 6.dp, vertical = 4.dp),
                            )
                        }

                        Text(
                            text = "打开详情 ›",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            color = colors.accent,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    haptics.contextClick()
                                    onOpenDetail(item.occurrence.id)
                                }
                                .padding(horizontal = 6.dp, vertical = 4.dp),
                        )
                    }
                }
            }
        }
    }
}
