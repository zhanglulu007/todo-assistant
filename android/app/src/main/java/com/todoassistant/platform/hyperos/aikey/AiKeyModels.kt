package com.todoassistant.platform.hyperos.aikey

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

val AiKeyJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    isLenient = true
}

@Serializable
enum class AiKeyActionType(val labelZh: String) {
    /** Leave HyperOS 4 native behavior untouched for this gesture slot. */
    SYSTEM_DEFAULT("跟随系统默认"),

    /** Mute HyperOS 4 native behavior (`none`) and perform no action. */
    NONE("无动作"),

    /** Open TodoAssistant AI tab and immediately start voice recording. */
    TODO_VOICE_INPUT("待办助手 · 语音录入"),

    /** Open translucent QuickAdd sheet in task mode. */
    TODO_QUICK_ADD("待办助手 · 快速新建"),

    /** Open translucent QuickAdd sheet in ad-hoc timer mode. */
    TODO_QUICK_TIMER("待办助手 · 临时计时"),

    /** Launch an installed Android app by package name. */
    LAUNCH_APP("打开应用"),

    /** Launch a URI / desktop shortcut / mini-program scheme (e.g. Alipay 胖乖生活). */
    LAUNCH_URI("打开快捷方式 / 小程序"),
}

@Serializable
data class AiKeyAction(
    val type: AiKeyActionType,
    val label: String,
    /** Package name for LAUNCH_APP, or URI string for LAUNCH_URI. */
    val target: String = "",
    /** Optional explicit component `pkg/cls` for LAUNCH_URI or LAUNCH_APP. */
    val component: String = "",
    /** Optional extra hint (e.g. `fromDesktop=true` for Alipay pinned mini-program shortcuts). */
    val fromDesktop: Boolean = false,
    /** Optional exact UI node text to locate & auto-tap after launching (e.g. "扫一扫"). */
    val autoTapText: String = "",
    /** Optional activity class fragment required on top before tapping (e.g. "XRiverActivity"). */
    val autoTapRequiredActivity: String = "",
    /** Optional activity class fragment confirming post-tap destination is already open (e.g. "ToolsCaptureActivity"). */
    val autoTapDoneActivity: String = "",
) {
    val isCustomHandled: Boolean
        get() = type != AiKeyActionType.SYSTEM_DEFAULT && type != AiKeyActionType.NONE

    val mutesSystemSlot: Boolean
        get() = type != AiKeyActionType.SYSTEM_DEFAULT

    val hasAutoTap: Boolean
        get() = autoTapText.isNotBlank()

    fun displaySummary(): String = when (type) {
        AiKeyActionType.SYSTEM_DEFAULT -> "跟随系统默认"
        AiKeyActionType.NONE -> "无动作"
        AiKeyActionType.TODO_VOICE_INPUT -> "待办助手 · 语音录入"
        AiKeyActionType.TODO_QUICK_ADD -> "待办助手 · 快速新建"
        AiKeyActionType.TODO_QUICK_TIMER -> "待办助手 · 临时计时"
        AiKeyActionType.LAUNCH_APP -> label.ifBlank { target.ifBlank { "打开应用" } }
        AiKeyActionType.LAUNCH_URI -> label.ifBlank { target.ifBlank { "快捷方式" } }
    }

    companion object {
        const val PANGGUAI_ALIPAY_APP_ID = "2018072460764274"
        const val PANGGUAI_ALIPAY_URI = "alipays://platformapi/startapp?appId=$PANGGUAI_ALIPAY_APP_ID"

        val SYSTEM_DEFAULT = AiKeyAction(
            type = AiKeyActionType.SYSTEM_DEFAULT,
            label = "跟随系统默认",
        )

        val NONE = AiKeyAction(
            type = AiKeyActionType.NONE,
            label = "无动作",
        )

        val TODO_VOICE_INPUT = AiKeyAction(
            type = AiKeyActionType.TODO_VOICE_INPUT,
            label = "待办助手 · 语音录入",
        )

        val TODO_QUICK_ADD = AiKeyAction(
            type = AiKeyActionType.TODO_QUICK_ADD,
            label = "待办助手 · 快速新建",
        )

        val TODO_QUICK_TIMER = AiKeyAction(
            type = AiKeyActionType.TODO_QUICK_TIMER,
            label = "待办助手 · 临时计时",
        )

        val PANGGUAI_ALIPAY = AiKeyAction(
            type = AiKeyActionType.LAUNCH_URI,
            label = "胖乖生活",
            target = PANGGUAI_ALIPAY_URI,
            fromDesktop = true,
        )

        val PANGGUAI_ALIPAY_SCAN = AiKeyAction(
            type = AiKeyActionType.LAUNCH_URI,
            label = "胖乖生活 · 扫一扫",
            target = PANGGUAI_ALIPAY_URI,
            fromDesktop = true,
            autoTapText = "扫一扫",
            autoTapRequiredActivity = "XRiverActivity",
            autoTapDoneActivity = "ToolsCaptureActivity",
        )
    }
}

@Serializable
enum class AiKeyHapticStyle(
    val labelZh: String,
    val descriptionZh: String,
    /** Prebaked HAL effect ID for single/double click (0=CLICK, 1=DOUBLE_CLICK, 2=TICK, 3=THUD, 4=POP, 5=HEAVY_CLICK). */
    val clickEffectId: Int,
    /** Prebaked HAL effect ID for long-press trigger confirmation. */
    val longPressEffectId: Int,
    /** Prebaked HAL effect ID for hold-to-talk release stop. */
    val releaseEffectId: Int,
) {
    CRISP_CLICK(
        labelZh = "清脆机械",
        descriptionZh = "单击/双击利落轻弹，长按扎实确认（推荐）",
        clickEffectId = 0, // EFFECT_CLICK
        longPressEffectId = 5, // EFFECT_HEAVY_CLICK
        releaseEffectId = 2, // EFFECT_TICK
    ),
    CAMERA_POP(
        labelZh = "快门弹跳",
        descriptionZh = "类似相机快门的干脆弹性触感",
        clickEffectId = 4, // EFFECT_POP
        longPressEffectId = 5, // EFFECT_HEAVY_CLICK
        releaseEffectId = 2, // EFFECT_TICK
    ),
    LIGHT_TICK(
        labelZh = "轻柔刻度",
        descriptionZh = "细腻极轻的刻度反馈，安静不打扰",
        clickEffectId = 2, // EFFECT_TICK
        longPressEffectId = 0, // EFFECT_CLICK
        releaseEffectId = 2, // EFFECT_TICK
    ),
    DOUBLE_TAP(
        labelZh = "清脆双点",
        descriptionZh = "双击触发时“嗒嗒”两下清晰回弹",
        clickEffectId = 1, // EFFECT_DOUBLE_CLICK
        longPressEffectId = 5, // EFFECT_HEAVY_CLICK
        releaseEffectId = 2, // EFFECT_TICK
    ),
    SOLID_THUD(
        labelZh = "沉稳低频",
        descriptionZh = "厚实沉稳的物理按压反馈",
        clickEffectId = 3, // EFFECT_THUD
        longPressEffectId = 5, // EFFECT_HEAVY_CLICK
        releaseEffectId = 0, // EFFECT_CLICK
    ),
}

@Serializable
data class AiKeyConfig(
    val enabled: Boolean = false,
    val singleClickAction: AiKeyAction = AiKeyAction.NONE,
    val doubleClickAction: AiKeyAction = AiKeyAction.PANGGUAI_ALIPAY_SCAN,
    val longPressAction: AiKeyAction = AiKeyAction.TODO_VOICE_INPUT,
    val doubleClickTimeoutMs: Long = DEFAULT_DOUBLE_CLICK_TIMEOUT_MS,
    val longPressTimeoutMs: Long = DEFAULT_LONG_PRESS_TIMEOUT_MS,
    val hapticFeedbackEnabled: Boolean = true,
    val hapticStyle: AiKeyHapticStyle = AiKeyHapticStyle.CRISP_CLICK,
    val voiceFloatingCardEnabled: Boolean = true,
    val allowWhenScreenOff: Boolean = false,
    val holdToStopVoiceEnabled: Boolean = true,
    /** Backed-up HyperOS Settings.System value before app muted `double_click_mi_ai_key`. */
    val savedSystemDoubleClick: String? = null,
    /** Backed-up HyperOS Settings.System value before app muted `long_press_mi_ai_key`. */
    val savedSystemLongPress: String? = null,
) {
    fun normalized(): AiKeyConfig = copy(
        doubleClickTimeoutMs = doubleClickTimeoutMs.coerceIn(180L, 450L),
        longPressTimeoutMs = longPressTimeoutMs.coerceIn(380L, 900L),
    )

    companion object {
        const val DEFAULT_DOUBLE_CLICK_TIMEOUT_MS = 300L
        const val DEFAULT_LONG_PRESS_TIMEOUT_MS = 480L
        const val HOLD_TO_STOP_VOICE_MIN_MS = 1_200L
        const val SAVED_SYSTEM_NULL_SENTINEL = "__NULL__"
    }
}

@Serializable
data class AiKeyDaemonStatus(
    val serviceBound: Boolean = false,
    val listening: Boolean = false,
    val enabled: Boolean = false,
    val devicePath: String? = null,
    val lastGesture: String? = null,
    val lastTriggerAtMs: Long = 0L,
    val systemDoubleClickValue: String? = null,
    val systemLongPressValue: String? = null,
    val error: String? = null,
)

@Serializable
data class PinnedShortcutItem(
    val id: String,
    val packageName: String,
    val label: String,
    val launchUri: String,
    val component: String = "",
    val fromDesktop: Boolean = true,
) {
    fun toAiKeyAction(): AiKeyAction = AiKeyAction(
        type = AiKeyActionType.LAUNCH_URI,
        label = label,
        target = launchUri,
        component = component,
        fromDesktop = fromDesktop,
    )
}

/**
 * Pure JVM parser for `dumpsys shortcut` output to discover pinned desktop shortcuts
 * (such as Alipay mini-programs like 胖乖生活) without needing default-launcher privileges.
 */
object PinnedShortcutParser {
    private val ID_REGEX = Regex("""ShortcutInfo\s*\{id=([^,\s]+)""")
    private val PKG_REGEX = Regex("""packageName=([^\s,]+)""")
    private val SHORT_LABEL_REGEX = Regex("""shortLabel=([^,\n]+?)(?:,\s*resId=|$)""")
    private val LONG_LABEL_REGEX = Regex("""longLabel=([^,\n]+?)(?:,\s*resId=|$)""")
    private val KEY_SCHEME_REGEX = Regex("""KEY_SCHEME=([^,}\]]+)""")
    private val DATA_URI_REGEX = Regex("""dat=([^\s}\]]+)""")
    private val ALIPAY_PKG = "com.eg.android.AlipayGphone"

    fun parse(dumpsysOutput: String): List<PinnedShortcutItem> {
        if (dumpsysOutput.isBlank()) return emptyList()
        val blocks = dumpsysOutput.split("ShortcutInfo {")
        val seen = LinkedHashSet<String>()
        val results = ArrayList<PinnedShortcutItem>()

        for (i in 1 until blocks.size) {
            val block = "ShortcutInfo {" + blocks[i].substringBefore("\n          ShortcutInfo {")
            val headerLine = block.lineSequence().firstOrNull().orEmpty()
            // Only pinned shortcuts (`[Pin...]` flag) represent icons placed on the home screen.
            if (!headerLine.contains("Pin")) continue

            val id = ID_REGEX.find(headerLine)?.groupValues?.getOrNull(1)?.trim().orEmpty()
            if (id.isEmpty()) continue
            val pkg = PKG_REGEX.find(block)?.groupValues?.getOrNull(1)?.trim().orEmpty()
            if (pkg.isEmpty()) continue

            val rawShort = SHORT_LABEL_REGEX.find(block)?.groupValues?.getOrNull(1)?.trim().orEmpty()
            val rawLong = LONG_LABEL_REGEX.find(block)?.groupValues?.getOrNull(1)?.trim().orEmpty()
            val label = rawShort.takeIf { it.isNotBlank() && it != "null" }
                ?: rawLong.takeIf { it.isNotBlank() && it != "null" }
                ?: continue

            val launchUri = resolveLaunchUri(pkg = pkg, id = id, block = block) ?: continue
            val dedupeKey = "$pkg|$id|$launchUri"
            if (!seen.add(dedupeKey)) continue

            results.add(
                PinnedShortcutItem(
                    id = id,
                    packageName = pkg,
                    label = label,
                    launchUri = launchUri,
                    fromDesktop = pkg == ALIPAY_PKG,
                ),
            )
        }
        return results
    }

    private fun resolveLaunchUri(pkg: String, id: String, block: String): String? {
        // 1. Explicit KEY_SCHEME in PersistableBundle (full unredacted URI)
        val keyScheme = KEY_SCHEME_REGEX.find(block)?.groupValues?.getOrNull(1)?.trim()
        if (!keyScheme.isNullOrBlank() && !keyScheme.endsWith("...")) {
            return keyScheme
        }
        // 2. Unredacted dat= URI
        val datUri = DATA_URI_REGEX.find(block)?.groupValues?.getOrNull(1)?.trim()
        if (!datUri.isNullOrBlank() && !datUri.endsWith("...")) {
            return datUri
        }
        // 3. Alipay pinned mini-program shortcut: Android redacts `dat=alipays://platformapi/...`,
        //    while `ShortcutInfo.id` is the exact Alipay mini-program appId (e.g. 2018072460764274).
        if (pkg == ALIPAY_PKG && id.all { it.isDigit() } && id.length >= 8) {
            return "alipays://platformapi/startapp?appId=$id"
        }
        return null
    }
}
