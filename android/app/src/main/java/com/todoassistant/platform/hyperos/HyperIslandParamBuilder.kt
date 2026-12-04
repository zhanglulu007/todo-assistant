package com.todoassistant.platform.hyperos

import android.content.Context
import android.graphics.drawable.Icon
import android.os.Bundle
import com.todoassistant.R
import com.todoassistant.domain.presentation.PresentationModel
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

/**
 * T-B4 / 01 §6.3–6.4: Pure builder generating HyperOS Focus Notification `param_v2` JSON (< 3KB)
 * strictly from [PresentationModel]. Attaches `miui.focus.param` and `miui.focus.pics` to the
 * existing notification extras only when enabled & authorized, silently degrading otherwise.
 */
object HyperIslandParamBuilder {

    const val EXTRA_FOCUS_PARAM = "miui.focus.param"
    const val EXTRA_FOCUS_PICS = "miui.focus.pics"
    const val PIC_KEY_TIMER = "miui.focus.pic_timer"
    const val PIC_KEY_ALARM = "miui.focus.pic_alarm"
    const val PIC_KEY_REMINDER = "miui.focus.pic_reminder"
    const val MAX_JSON_BYTES = 3072

    fun buildParamJson(
        model: PresentationModel,
        scene: HyperIslandScene,
        enableFloat: Boolean = scene == HyperIslandScene.ALARM_RINGING || scene == HyperIslandScene.TIMER_OVERTIME,
        contentOverride: String? = null,
    ): String {
        val picKey = picKeyFor(scene)
        // N2-05: Avoid stale static countdown string in running HyperIsland JSON content
        val cleanContent = contentOverride ?: if (scene == HyperIslandScene.TIMER_RUNNING && model.subtitle.contains("·")) {
            model.subtitle.substringAfter("·").trim()
        } else {
            model.subtitle
        }
        val ticker = "${model.title} $cleanContent".trim().take(48)
        val shortTitle = model.title.take(24)
        val shortSub = cleanContent.take(36)
        val chrono = model.chronometer

        val root = buildJsonObject {
            putJsonObject("param_v2") {
                put("protocol", 1)
                put("business", scene.businessKey)
                put("updatable", true)
                put("ticker", ticker)
                put("enableFloat", enableFloat)
                putJsonObject("param_island") {
                    put("islandProperty", if (scene == HyperIslandScene.ALARM_RINGING) 2 else 1)
                    putJsonObject("smallIslandArea") {
                        putJsonObject("picInfo") {
                            put("type", 1)
                            put("pic", picKey)
                        }
                        if (chrono != null) {
                            putJsonObject("sameWidthDigitInfo") {
                                putJsonObject("timerInfo") {
                                    put("timerType", if (chrono.countDown) -1 else 1)
                                    put("timerWhen", chrono.baseEpochMs)
                                }
                            }
                        } else {
                            putJsonObject("combinePicInfo") {
                                put("title", shortTitle.take(10))
                            }
                        }
                    }
                    putJsonObject("bigIslandArea") {
                        putJsonObject("imageTextInfoLeft") {
                            put("type", 1)
                            putJsonObject("picInfo") {
                                put("type", 1)
                                put("pic", picKey)
                            }
                            put("title", shortTitle)
                            put("content", shortSub)
                        }
                        if (chrono != null) {
                            putJsonObject("sameWidthDigitInfo") {
                                putJsonObject("timerInfo") {
                                    put("timerType", if (chrono.countDown) -1 else 1)
                                    put("timerWhen", chrono.baseEpochMs)
                                }
                            }
                        }
                        model.progress?.let { p ->
                            putJsonObject("progressInfo") {
                                put("progress", (p.coerceIn(0f, 1f) * 100f).toInt())
                                put("colorReach", if (scene == HyperIslandScene.TIMER_OVERTIME) "#FFFF3B30" else "#FF007AFF")
                            }
                        }
                        if (model.actions.isNotEmpty()) {
                            put(
                                "actions",
                                buildJsonArray {
                                    model.actions.take(2).forEachIndexed { idx, act ->
                                        add(
                                            buildJsonObject {
                                                put("index", idx)
                                                put("title", act.label)
                                                put("primary", act.isPrimary)
                                            },
                                        )
                                    }
                                },
                            )
                        }
                    }
                }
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
    ): Boolean {
        if (!userEnabled) return false
        val cap = HyperIslandSupport.inspect(context)
        if (!cap.isAvailable) return false

        val json = buildParamJson(
            model = model,
            scene = scene,
            enableFloat = enableFloat,
            contentOverride = contentOverride,
        )
        if (json.toByteArray(Charsets.UTF_8).size > MAX_JSON_BYTES) return false

        val picKey = picKeyFor(scene)
        val iconRes = iconResFor(scene)
        extras.putString(EXTRA_FOCUS_PARAM, json)
        extras.putBundle(
            EXTRA_FOCUS_PICS,
            Bundle().apply {
                putParcelable(picKey, Icon.createWithResource(context, iconRes))
            },
        )
        return true
    }

    private fun picKeyFor(scene: HyperIslandScene): String = when (scene) {
        HyperIslandScene.TIMER_RUNNING -> PIC_KEY_TIMER
        HyperIslandScene.TIMER_OVERTIME, HyperIslandScene.ALARM_RINGING -> PIC_KEY_ALARM
        HyperIslandScene.UPCOMING_SOON -> PIC_KEY_REMINDER
    }

    private fun iconResFor(scene: HyperIslandScene): Int = when (scene) {
        HyperIslandScene.TIMER_RUNNING -> R.drawable.ic_stat_glass_check
        HyperIslandScene.TIMER_OVERTIME, HyperIslandScene.ALARM_RINGING -> R.drawable.ic_stat_alarm
        HyperIslandScene.UPCOMING_SOON -> R.drawable.ic_stat_reminder
    }
}
