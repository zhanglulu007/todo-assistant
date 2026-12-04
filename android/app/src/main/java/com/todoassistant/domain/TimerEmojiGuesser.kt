package com.todoassistant.domain

/**
 * T-C2 / W2-07 / S2-07: Deterministic keyword-to-emoji fallback for timer templates
 * when the user has not explicitly picked a custom emoji (or left the default `⏱`).
 */
object TimerEmojiGuesser {
    const val DEFAULT_EMOJI = "⏱"

    private val RULES: List<Pair<Regex, String>> = listOf(
        Regex("洗衣|晾衣|烘干|甩干|洗碗", RegexOption.IGNORE_CASE) to "🧺",
        Regex("番茄|专注|学习|阅读|看书|写作|编程|复习|背诵|工作|pomodoro|focus", RegexOption.IGNORE_CASE) to "🍅",
        Regex("泡茶|喝茶|沏茶|绿茶|红茶|乌龙|普洱|咖啡|手冲|拿铁|tea|coffee", RegexOption.IGNORE_CASE) to "☕",
        Regex("煮饭|做饭|煮面|蒸|炖|煲汤|烤|煎|煮蛋|水煮|火锅|焖|cook|boil", RegexOption.IGNORE_CASE) to "🍚",
        Regex("运动|跑步|健身|瑜伽|拉伸|跳绳|散步|冥想|平板支撑|workout|run", RegexOption.IGNORE_CASE) to "🏃",
        Regex("面膜|护肤|敷眼|泡脚|洗头|洗澡|护发", RegexOption.IGNORE_CASE) to "🧴",
        Regex("午睡|小憩|休息|睡觉|打盹|午休|nap|rest", RegexOption.IGNORE_CASE) to "😴",
        Regex("吃药|喝水|眼药水|滴眼|维生", RegexOption.IGNORE_CASE) to "💊",
        Regex("会议|汇报|演讲|面试|站会|meeting", RegexOption.IGNORE_CASE) to "💼",
    )

    fun guess(title: String, explicitEmoji: String? = null): String {
        val explicit = explicitEmoji?.trim().orEmpty()
        if (explicit.isNotEmpty() && explicit != DEFAULT_EMOJI) {
            return explicit
        }
        val cleaned = title.trim()
        if (cleaned.isEmpty()) return DEFAULT_EMOJI
        for ((pattern, emoji) in RULES) {
            if (pattern.containsMatchIn(cleaned)) {
                return emoji
            }
        }
        return DEFAULT_EMOJI
    }
}
