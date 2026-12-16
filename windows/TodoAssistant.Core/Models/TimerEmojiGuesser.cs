using System.Text.RegularExpressions;

namespace TodoAssistant.Core.Models;

/// <summary>
/// F-25: Deterministic keyword-to-emoji fallback for timer templates (1:1 port of Android TimerEmojiGuesser.kt).
/// </summary>
public static partial class TimerEmojiGuesser
{
    public const string DefaultEmoji = "⏱";

    public static readonly string[] CandidateEmojis =
    [
        "⏱", "🧺", "🍚", "🍅", "☕", "🍳", "🧘", "💊", "🏃", "📚", "🚿", "🍵"
    ];

    private static readonly (Regex Pattern, string Emoji)[] Rules =
    [
        (new Regex("洗衣|晾衣|烘干|甩干|洗碗", RegexOptions.IgnoreCase | RegexOptions.Compiled), "🧺"),
        (new Regex("番茄|专注|学习|阅读|看书|写作|编程|复习|背诵|工作|pomodoro|focus", RegexOptions.IgnoreCase | RegexOptions.Compiled), "🍅"),
        (new Regex("泡茶|喝茶|沏茶|绿茶|红茶|乌龙|普洱|咖啡|手冲|拿铁|tea|coffee", RegexOptions.IgnoreCase | RegexOptions.Compiled), "☕"),
        (new Regex("煮饭|做饭|煮面|蒸|炖|煲汤|烤|煎|煮蛋|水煮|火锅|焖|cook|boil", RegexOptions.IgnoreCase | RegexOptions.Compiled), "🍚"),
        (new Regex("运动|跑步|健身|瑜伽|拉伸|跳绳|散步|冥想|平板支撑|workout|run", RegexOptions.IgnoreCase | RegexOptions.Compiled), "🏃"),
        (new Regex("面膜|护肤|敷眼|泡脚|洗头|洗澡|护发", RegexOptions.IgnoreCase | RegexOptions.Compiled), "🧴"),
        (new Regex("午睡|小憩|休息|睡觉|打盹|午休|nap|rest", RegexOptions.IgnoreCase | RegexOptions.Compiled), "😴"),
        (new Regex("吃药|喝水|眼药水|滴眼|维生", RegexOptions.IgnoreCase | RegexOptions.Compiled), "💊"),
        (new Regex("会议|汇报|演讲|面试|站会|meeting", RegexOptions.IgnoreCase | RegexOptions.Compiled), "💼")
    ];

    public static string Guess(string? title, string? explicitEmoji = null)
    {
        string trimmedExplicit = explicitEmoji?.Trim() ?? string.Empty;
        if (trimmedExplicit.Length > 0 && !string.Equals(trimmedExplicit, DefaultEmoji, StringComparison.Ordinal))
        {
            return trimmedExplicit;
        }

        string cleaned = title?.Trim() ?? string.Empty;
        if (cleaned.Length == 0)
        {
            return DefaultEmoji;
        }

        foreach ((Regex pattern, string emoji) in Rules)
        {
            if (pattern.IsMatch(cleaned))
            {
                return emoji;
            }
        }

        return DefaultEmoji;
    }
}
