package com.todoassistant.platform.hyperos

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.graphics.drawable.Icon
import android.os.Bundle
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.presentation.PresentationModel
import com.todoassistant.reminder.notify.NotificationIconCache
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

enum class HyperIslandScene(val businessKey: String) {
    TIMER_RUNNING("todo_timer"),
    TIMER_OVERTIME("todo_timer_overtime"),
    ALARM_RINGING("todo_alarm"),
    UPCOMING_SOON("todo_upcoming"),
}

data class HyperIslandActionSpec(
    val label: String,
    val isPrimary: Boolean,
    val pendingIntent: PendingIntent,
    val iconRes: Int,
    val authRequired: Boolean = false,
)

/**
 * Phase 2 / HyperOS 4 `param_v2` Focus Notification & Super Island builder — '05 琉璃叠卡' edition (< 3KB).
 *
 * Verified directly against Xiaomi 15 HyperOS 4 `MIUISystemUIPlugin` (`TemplateFactoryV3.chooseModule`):
 * - Timers (`chrono != null && progress != null`):
 *   - `area_a`: `chatInfo` (44dp '05 琉璃叠卡' squircle icon with `"appIconPkg": "none"` to suppress duplicate
 *     corner badge + bold task title + blue/red live `HyperChronometer`).
 *   - `area_c`: right-side circular `actions` (`type=0`: frosted `+10m` clock & solid blue/red `✓` Done).
 *   - `area_d`: full-width sleek '05 琉璃叠卡' gradient `progressInfo` (`progressBarInfo2`, no thumb icon).
 * - Non-progress scenes (`ALARM_RINGING`, `UPCOMING_SOON`):
 *   - `area_a`: `highlightInfo` / `baseInfo`, `area_c`: top-right `picInfo`, `area_d`: full-width twin `textButton` pills.
 * - `param_island`: vivid '05 琉璃叠卡' icon + single-line short title + live monospace `sameWidthDigitInfo`.
 */
object HyperIslandParamBuilder {

    const val EXTRA_FOCUS_PARAM = "miui.focus.param"
    const val EXTRA_FOCUS_PICS = "miui.focus.pics"
    const val EXTRA_FOCUS_ACTIONS = "miui.focus.actions"
    const val PIC_KEY_TIMER = "miui.focus.pic_timer"
    const val PIC_KEY_ALARM = "miui.focus.pic_alarm"
    const val PIC_KEY_REMINDER = "miui.focus.pic_reminder"
    const val PIC_KEY_HERO = "miui.focus.pic_hero"
    const val PIC_KEY_ACT1 = "miui.focus.pic_act1"
    const val PIC_KEY_ACT1_DARK = "miui.focus.pic_act1_dark"
    const val PIC_KEY_ACT2 = "miui.focus.pic_act2"
    const val PIC_KEY_ACT2_DARK = "miui.focus.pic_act2_dark"
    const val ACTION_KEY_1 = "miui.focus.action_1"
    const val ACTION_KEY_2 = "miui.focus.action_2"
    const val MAX_JSON_BYTES = 3072

    private const val COLOR_BLUE_LIGHT = "#007AFF"
    private const val COLOR_BLUE_DARK = "#0A84FF"
    private const val COLOR_CHRONO_BLUE_LIGHT = "#0066E6"
    private const val COLOR_CHRONO_BLUE_DARK = "#60A5FA"
    private const val COLOR_ISLAND_BLUE_HIGHLIGHT = "#60A5FA"
    private const val COLOR_ISLAND_BLUE_RING = "#38BDF8"
    private const val COLOR_SKY_START = "#38BDF8"
    private const val COLOR_INDIGO_LIGHT = "#4F46E5"
    private const val COLOR_INDIGO_DARK = "#6366F1"
    private const val COLOR_RED_LIGHT = "#FF3B30"
    private const val COLOR_RED_DARK = "#FF453A"
    private const val COLOR_CHRONO_RED_LIGHT = "#D70015"
    private const val COLOR_ISLAND_RED_HIGHLIGHT = "#FF6961"
    private const val COLOR_RED_START = "#FF6961"
    private const val COLOR_RED_END_LIGHT = "#C81E1E"
    private const val COLOR_RED_END_DARK = "#E11D48"
    private const val COLOR_UNREACH = "#33FFFFFF"
    private const val COLOR_SECONDARY_BG_LIGHT = "#EFEFF4"
    private const val COLOR_SECONDARY_BG_DARK = "#2C2C2E"
    private const val COLOR_TEXT_PRIMARY_LIGHT = "#1C1C1E"
    private const val COLOR_TEXT_PRIMARY_DARK = "#F5F5F7"
    private const val COLOR_TEXT_SUB_LIGHT = "#6B7280"
    private const val COLOR_TEXT_SUB_DARK = "#AEAEB2"

    fun resolveIslandProperty(
        scene: HyperIslandScene,
        privacyMode: String = DevicePreferencesRepository.LOCKSCREEN_PRIVACY_PUBLIC,
    ): Int {
        val normalized = DevicePreferencesRepository.normalizeLockscreenPrivacy(privacyMode)
        return when {
            normalized == DevicePreferencesRepository.LOCKSCREEN_PRIVACY_SECRET -> 1
            scene == HyperIslandScene.ALARM_RINGING || scene == HyperIslandScene.TIMER_OVERTIME -> 2
            else -> 1
        }
    }

    fun buildParamJson(
        model: PresentationModel,
        scene: HyperIslandScene,
        enableFloat: Boolean = scene == HyperIslandScene.ALARM_RINGING || scene == HyperIslandScene.TIMER_OVERTIME,
        contentOverride: String? = null,
        nowMs: Long = System.currentTimeMillis(),
        timerTotalMs: Long? = null,
        privacyMode: String = DevicePreferencesRepository.LOCKSCREEN_PRIVACY_PUBLIC,
        actionLabels: List<Pair<String, Boolean>>? = null,
        showNotificationInShade: Boolean = true,
    ): String {
        val resolved = resolveDisplayFields(model, scene, contentOverride, privacyMode)
        val chrono = model.chronometer
        val isDanger = resolved.isDanger
        val primaryColorLight = if (isDanger) COLOR_RED_LIGHT else COLOR_BLUE_LIGHT
        val primaryColorDark = if (isDanger) COLOR_RED_DARK else COLOR_BLUE_DARK
        val chronoLight = if (isDanger) COLOR_CHRONO_RED_LIGHT else COLOR_CHRONO_BLUE_LIGHT
        val chronoDark = if (isDanger) COLOR_ISLAND_RED_HIGHLIGHT else COLOR_CHRONO_BLUE_DARK
        val progressStart = if (isDanger) COLOR_RED_START else COLOR_SKY_START
        val progressEndLight = if (isDanger) COLOR_RED_END_LIGHT else COLOR_INDIGO_LIGHT
        val progressEndDark = if (isDanger) COLOR_RED_END_DARK else COLOR_INDIGO_DARK
        val subColorLight = if (isDanger) COLOR_CHRONO_RED_LIGHT else COLOR_TEXT_SUB_LIGHT
        val subColorDark = if (isDanger) COLOR_ISLAND_RED_HIGHLIGHT else COLOR_TEXT_SUB_DARK
        val progressPct = model.progress?.let { (it.coerceIn(0f, 1f) * 100f).toInt() }

        val resolvedButtons: List<Pair<String, Boolean>> = (actionLabels
            ?: orderSecondaryThenPrimary(model.actions.map { it.label to it.isPrimary }))
            .take(2)

        val useProgressChat = chrono != null && progressPct != null

        val root = buildJsonObject {
            putJsonObject("param_v2") {
                put("protocol", 1)
                put("business", scene.businessKey)
                put("scene", "template_v2")
                put("updatable", true)
                put("ticker", resolved.ticker)
                put("tickerPic", resolved.picKey)
                put("aodTitle", resolved.shortTitle)
                put("aodPic", resolved.picKey)
                put("enableFloat", enableFloat)
                put("islandFirstFloat", enableFloat)
                put("isShowNotification", showNotificationInShade)
                put("showSmallIcon", true)

                if (useProgressChat) {
                    // '05 琉璃叠卡' unified timer layout:
                    // area_a = chatInfo (44dp 05 Glass icon without duplicate corner badge + bold title + live blue/red countdown)
                    // area_c = circular action buttons (+10m clock & Done check)
                    // area_d = full-width sleek 05 Glass gradient progressInfo (progressBarInfo2, no stretched thumb)
                    putJsonObject("chatInfo") {
                        put("title", resolved.shortTitle)
                        put("colorTitle", COLOR_TEXT_PRIMARY_LIGHT)
                        put("colorTitleDark", COLOR_TEXT_PRIMARY_DARK)
                        put("content", "")
                        put("colorContent", chronoLight)
                        put("colorContentDark", chronoDark)
                        put("picProfile", PIC_KEY_HERO)
                        put("picProfileDark", PIC_KEY_HERO)
                        put("appIconPkg", "none")
                        putJsonObject("timerInfo") {
                            put("timerType", if (chrono.countDown) -1 else 1)
                            put("timerWhen", chrono.baseEpochMs)
                            put("timerSystemCurrent", nowMs)
                            if (timerTotalMs != null && timerTotalMs > 0L) {
                                put("timerTotal", timerTotalMs)
                            }
                        }
                    }

                    if (resolvedButtons.isNotEmpty()) {
                        put(
                            "actions",
                            buildJsonArray {
                                resolvedButtons.forEachIndexed { idx, (label, isPrimary) ->
                                    val actionKey = if (idx == 0) ACTION_KEY_1 else ACTION_KEY_2
                                    val iconKey = if (idx == 0) PIC_KEY_ACT1 else PIC_KEY_ACT2
                                    val iconKeyDark = if (idx == 0) PIC_KEY_ACT1_DARK else PIC_KEY_ACT2_DARK
                                    add(
                                        buildJsonObject {
                                            put("type", 0)
                                            put("action", actionKey)
                                            put("actionTitle", label.take(12))
                                            put("actionIcon", iconKey)
                                            put("actionIconDark", iconKeyDark)
                                            put("actionBgColor", if (isPrimary) primaryColorLight else COLOR_SECONDARY_BG_LIGHT)
                                            put("actionBgColorDark", if (isPrimary) primaryColorDark else COLOR_SECONDARY_BG_DARK)
                                            put("clickWithCollapse", true)
                                        },
                                    )
                                }
                            },
                        )
                    }

                    putJsonObject("progressInfo") {
                        put("progress", if (isDanger) 100 else progressPct.coerceAtLeast(3))
                        put("colorProgress", progressStart)
                        put("colorProgressDark", progressStart)
                        put("colorProgressEnd", progressEndLight)
                        put("colorProgressEndDark", progressEndDark)
                        put("isAutoProgress", false)
                    }
                } else {
                    // Non-progress scenes (Alarm / Upcoming):
                    // area_a = highlightInfo / baseInfo, area_c = top-right 05 Glass picInfo, area_d = twin capsule textButton
                    if (chrono != null) {
                        putJsonObject("highlightInfo") {
                            put("type", 1)
                            put("title", "")
                            put("colorTitle", chronoLight)
                            put("colorTitleDark", chronoDark)
                            put("content", resolved.shortTitle)
                            put("colorContent", COLOR_TEXT_PRIMARY_LIGHT)
                            put("colorContentDark", COLOR_TEXT_PRIMARY_DARK)
                            put("subContent", resolved.shortSub)
                            put("colorSubContent", subColorLight)
                            put("colorSubContentDark", subColorDark)
                            putJsonObject("timerInfo") {
                                put("timerType", if (chrono.countDown) -1 else 1)
                                put("timerWhen", chrono.baseEpochMs)
                                put("timerSystemCurrent", nowMs)
                                if (timerTotalMs != null && timerTotalMs > 0L) {
                                    put("timerTotal", timerTotalMs)
                                }
                            }
                        }
                    } else {
                        putJsonObject("baseInfo") {
                            put("type", 1)
                            put("title", resolved.shortTitle)
                            put("content", resolved.shortSub)
                            put("subTitle", resolved.subBadge)
                            put("colorTitle", COLOR_TEXT_PRIMARY_LIGHT)
                            put("colorTitleDark", COLOR_TEXT_PRIMARY_DARK)
                            put("colorContent", subColorLight)
                            put("colorContentDark", subColorDark)
                        }
                    }

                    putJsonObject("picInfo") {
                        put("type", 1)
                        put("pic", PIC_KEY_HERO)
                        put("picDark", PIC_KEY_HERO)
                    }

                    if (resolvedButtons.isNotEmpty()) {
                        put(
                            "textButton",
                            buildJsonArray {
                                resolvedButtons.forEachIndexed { idx, (label, isPrimary) ->
                                    val actionKey = if (idx == 0) ACTION_KEY_1 else ACTION_KEY_2
                                    add(
                                        buildJsonObject {
                                            put("type", 0)
                                            put("action", actionKey)
                                            put("actionTitle", label.take(12))
                                            put("actionBgColor", if (isPrimary) primaryColorLight else COLOR_SECONDARY_BG_LIGHT)
                                            put("actionBgColorDark", if (isPrimary) primaryColorDark else COLOR_SECONDARY_BG_DARK)
                                            put("actionTitleColor", if (isPrimary) "#FFFFFF" else COLOR_TEXT_PRIMARY_LIGHT)
                                            put("actionTitleColorDark", if (isPrimary) "#FFFFFF" else COLOR_TEXT_PRIMARY_DARK)
                                            put("clickWithCollapse", true)
                                        },
                                    )
                                }
                            },
                        )
                    }
                }

                putParamIslandObject(
                    resolved = resolved,
                    model = model,
                    nowMs = nowMs,
                    timerTotalMs = timerTotalMs,
                )
            }
        }
        return root.toString()
    }

    fun attachIfSupported(
        context: Context,
        extras: Bundle,
        model: PresentationModel,
        scene: HyperIslandScene,
        userEnabled: Boolean,
        enableFloat: Boolean = scene == HyperIslandScene.ALARM_RINGING || scene == HyperIslandScene.TIMER_OVERTIME,
        contentOverride: String? = null,
        nowMs: Long = System.currentTimeMillis(),
        timerTotalMs: Long? = null,
        privacyMode: String = DevicePreferencesRepository.LOCKSCREEN_PRIVACY_PUBLIC,
        actions: List<HyperIslandActionSpec> = emptyList(),
        bypassCapabilityCheck: Boolean = false,
        showNotificationInShade: Boolean = true,
    ): Boolean {
        if (!userEnabled) return false
        if (!bypassCapabilityCheck) {
            val cap = HyperIslandSupport.inspect(context)
            if (!cap.isAvailable) return false
        }

        val orderedActions = orderSecondaryThenPrimarySpecs(actions).take(2)
        val json = buildParamJson(
            model = model,
            scene = scene,
            enableFloat = enableFloat,
            contentOverride = contentOverride,
            nowMs = nowMs,
            timerTotalMs = timerTotalMs,
            privacyMode = privacyMode,
            actionLabels = if (orderedActions.isNotEmpty()) {
                orderedActions.map { it.label to it.isPrimary }
            } else {
                emptyList()
            },
            showNotificationInShade = showNotificationInShade,
        )
        if (json.toByteArray(Charsets.UTF_8).size > MAX_JSON_BYTES) return false

        val picKey = picKeyFor(scene)
        val isDanger = scene == HyperIslandScene.ALARM_RINGING || scene == HyperIslandScene.TIMER_OVERTIME
        extras.putString(EXTRA_FOCUS_PARAM, json)
        extras.putBundle(
            EXTRA_FOCUS_PICS,
            Bundle().apply {
                putParcelable(picKey, islandBadgeIconFor(context, scene))
                putParcelable(PIC_KEY_HERO, heroCardIconFor(context, scene))
                orderedActions.forEachIndexed { idx, spec ->
                    val kLight = if (idx == 0) PIC_KEY_ACT1 else PIC_KEY_ACT2
                    val kDark = if (idx == 0) PIC_KEY_ACT1_DARK else PIC_KEY_ACT2_DARK
                    putParcelable(
                        kLight,
                        NotificationIconCache.focusActionCircleIcon(context, spec.isPrimary, isDanger, isDark = false),
                    )
                    putParcelable(
                        kDark,
                        NotificationIconCache.focusActionCircleIcon(context, spec.isPrimary, isDanger, isDark = true),
                    )
                }
            },
        )
        if (orderedActions.isNotEmpty()) {
            val actionsBundle = Bundle()
            orderedActions.forEachIndexed { idx, spec ->
                val actionKey = if (idx == 0) ACTION_KEY_1 else ACTION_KEY_2
                val actionIcon = NotificationIconCache.focusActionCircleIcon(
                    context = context,
                    isPrimary = spec.isPrimary,
                    isDanger = isDanger,
                    isDark = false,
                )
                val notifAction = Notification.Action.Builder(
                    actionIcon,
                    spec.label,
                    spec.pendingIntent,
                )
                    .setAuthenticationRequired(spec.authRequired)
                    .build()
                actionsBundle.putParcelable(actionKey, notifAction)
            }
            extras.putBundle(EXTRA_FOCUS_ACTIONS, actionsBundle)
        }
        return true
    }

    private data class ResolvedFocusDisplay(
        val picKey: String,
        val isDanger: Boolean,
        val ticker: String,
        val shortTitle: String,
        val shortSub: String,
        val subBadge: String,
        val islandProperty: Int,
    )

    private fun resolveDisplayFields(
        model: PresentationModel,
        scene: HyperIslandScene,
        contentOverride: String?,
        privacyMode: String,
    ): ResolvedFocusDisplay {
        val picKey = picKeyFor(scene)
        val normalizedPrivacy = DevicePreferencesRepository.normalizeLockscreenPrivacy(privacyMode)
        val redactSensitive = normalizedPrivacy != DevicePreferencesRepository.LOCKSCREEN_PRIVACY_PUBLIC

        // N2-05: Avoid stale static countdown string in running HyperIsland content
        val rawContent = contentOverride ?: if (scene == HyperIslandScene.TIMER_RUNNING && model.subtitle.contains("·")) {
            model.subtitle.substringAfter("·").trim()
        } else {
            model.subtitle
        }

        val effectiveTitle = if (redactSensitive) {
            when (scene) {
                HyperIslandScene.TIMER_RUNNING -> "计时进行中"
                HyperIslandScene.TIMER_OVERTIME -> "计时已到点"
                HyperIslandScene.ALARM_RINGING -> "强提醒"
                HyperIslandScene.UPCOMING_SOON -> "待办提醒"
            }
        } else {
            model.title
        }
        val effectiveContent = if (redactSensitive) {
            when (scene) {
                HyperIslandScene.TIMER_RUNNING -> "倒计时进行中"
                HyperIslandScene.TIMER_OVERTIME -> "已超时 · 解锁查看"
                HyperIslandScene.ALARM_RINGING -> "强提醒到点 · 解锁查看"
                HyperIslandScene.UPCOMING_SOON -> "解锁查看详情"
            }
        } else {
            rawContent
        }

        val subBadge = when (scene) {
            HyperIslandScene.TIMER_RUNNING -> "倒计时"
            HyperIslandScene.TIMER_OVERTIME -> "已超时"
            HyperIslandScene.ALARM_RINGING -> "强提醒"
            HyperIslandScene.UPCOMING_SOON -> "提醒"
        }

        return ResolvedFocusDisplay(
            picKey = picKey,
            isDanger = scene == HyperIslandScene.ALARM_RINGING || scene == HyperIslandScene.TIMER_OVERTIME,
            ticker = "$effectiveTitle $effectiveContent".trim().take(48),
            shortTitle = effectiveTitle.take(24),
            shortSub = effectiveContent.take(36),
            subBadge = subBadge,
            islandProperty = resolveIslandProperty(scene, normalizedPrivacy),
        )
    }

    private fun JsonObjectBuilder.putParamIslandObject(
        resolved: ResolvedFocusDisplay,
        model: PresentationModel,
        nowMs: Long,
        timerTotalMs: Long?,
    ) {
        val chrono = model.chronometer
        val isDanger = resolved.isDanger
        val islandHighlight = if (isDanger) COLOR_ISLAND_RED_HIGHLIGHT else COLOR_ISLAND_BLUE_HIGHLIGHT
        val ringReach = if (isDanger) COLOR_RED_DARK else COLOR_ISLAND_BLUE_RING
        val progressPct = model.progress?.let { (it.coerceIn(0f, 1f) * 100f).toInt() }

        putJsonObject("param_island") {
            put("islandProperty", resolved.islandProperty)
            put("highlightColor", islandHighlight)
            put("appContentDescription", resolved.shortTitle)

            // Secondary compact capsule (`smallIslandArea`)
            putJsonObject("smallIslandArea") {
                if (progressPct != null) {
                    putJsonObject("combinePicInfo") {
                        putJsonObject("picInfo") {
                            put("type", 1)
                            put("pic", resolved.picKey)
                        }
                        putJsonObject("progressInfo") {
                            put("progress", if (isDanger) 100 else progressPct.coerceAtLeast(3))
                            put("colorReach", ringReach)
                            put("colorUnReach", COLOR_UNREACH)
                        }
                    }
                } else {
                    putJsonObject("picInfo") {
                        put("type", 1)
                        put("pic", resolved.picKey)
                    }
                }
            }

            // Primary punch-hole pill (`bigIslandArea`): crisp 05 Glass icon + single-line title | highlighted live timer
            putJsonObject("bigIslandArea") {
                putJsonObject("imageTextInfoLeft") {
                    put("type", 1)
                    putJsonObject("picInfo") {
                        put("type", 1)
                        put("pic", resolved.picKey)
                    }
                    putJsonObject("textInfo") {
                        put("title", resolved.shortTitle.take(8))
                        put("narrowFont", true)
                    }
                }
                if (chrono != null) {
                    putJsonObject("sameWidthDigitInfo") {
                        put("showHighlightColor", true)
                        putJsonObject("timerInfo") {
                            put("timerType", if (chrono.countDown) -1 else 1)
                            put("timerWhen", chrono.baseEpochMs)
                            put("timerSystemCurrent", nowMs)
                            if (timerTotalMs != null && timerTotalMs > 0L) {
                                put("timerTotal", timerTotalMs)
                            }
                        }
                    }
                } else {
                    putJsonObject("textInfo") {
                        put("title", resolved.subBadge)
                        put("showHighlightColor", isDanger)
                    }
                }
            }
        }
    }

    private fun orderSecondaryThenPrimary(items: List<Pair<String, Boolean>>): List<Pair<String, Boolean>> {
        val secondary = items.firstOrNull { !it.second }
        val primary = items.firstOrNull { it.second }
        return listOfNotNull(secondary, primary).ifEmpty { items.take(2) }
    }

    private fun orderSecondaryThenPrimarySpecs(items: List<HyperIslandActionSpec>): List<HyperIslandActionSpec> {
        val secondary = items.firstOrNull { !it.isPrimary }
        val primary = items.firstOrNull { it.isPrimary }
        return listOfNotNull(secondary, primary).ifEmpty { items.take(2) }
    }

    private fun picKeyFor(scene: HyperIslandScene): String = when (scene) {
        HyperIslandScene.TIMER_RUNNING -> PIC_KEY_TIMER
        HyperIslandScene.TIMER_OVERTIME, HyperIslandScene.ALARM_RINGING -> PIC_KEY_ALARM
        HyperIslandScene.UPCOMING_SOON -> PIC_KEY_REMINDER
    }

    private fun islandBadgeIconFor(context: Context, scene: HyperIslandScene): Icon = when (scene) {
        HyperIslandScene.TIMER_RUNNING -> NotificationIconCache.glassIslandBadgeIcon(context)
        HyperIslandScene.TIMER_OVERTIME, HyperIslandScene.ALARM_RINGING ->
            NotificationIconCache.redAlarmSquircleIcon(context)
        HyperIslandScene.UPCOMING_SOON -> NotificationIconCache.blueReminderSquircleIcon(context)
    }

    private fun heroCardIconFor(context: Context, scene: HyperIslandScene): Icon = when (scene) {
        HyperIslandScene.TIMER_RUNNING -> Icon.createWithBitmap(NotificationIconCache.glassAppSquircleBitmap(context))
        HyperIslandScene.TIMER_OVERTIME, HyperIslandScene.ALARM_RINGING ->
            Icon.createWithBitmap(NotificationIconCache.redAlarmSquircleBitmap(context))
        HyperIslandScene.UPCOMING_SOON -> Icon.createWithBitmap(NotificationIconCache.blueReminderSquircleBitmap(context))
    }
}
