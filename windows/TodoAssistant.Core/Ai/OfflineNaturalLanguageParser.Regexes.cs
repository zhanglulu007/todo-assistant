using System.Globalization;
using System.Text.Json;
using System.Text.RegularExpressions;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;

namespace TodoAssistant.Core.Ai;

public static partial class OfflineNaturalLanguageParser
{

    // =========================================================================
    // Compiled Source-Generated Regexes
    // =========================================================================

    [GeneratedRegex(@"\s+")]
    private static partial Regex MultiWhitespaceRegex();

    [GeneratedRegex(@"(?:[，,;；]\s*(?:然后|顺便|并且|还有)?|(?:\s*(?:然后|顺便|并且|还有)\s*))")]
    private static partial Regex ClauseSeparatorRegex();

    [GeneratedRegex(@"(?:强提醒|闹钟提醒|闹钟|全屏提醒|全屏|响铃提醒|响铃|需要确认|必须确认|要确认|需确认|重复提醒|一直提醒|确认型|只通知|仅通知|通知一次)")]
    private static partial Regex AckModifierRegex();

    [GeneratedRegex(@"(?:强提醒|闹钟提醒|闹钟|全屏提醒|全屏|响铃提醒|响铃)")]
    private static partial Regex AlarmAckRegex();

    [GeneratedRegex(@"(?:需要确认|必须确认|要确认|需确认|重复提醒|一直提醒|确认型)")]
    private static partial Regex ConfirmAckRegex();

    [GeneratedRegex(@"(?:只通知|仅通知|通知一次)")]
    private static partial Regex NotifyAckRegex();

    [GeneratedRegex(@"提前(?<body>[^，,;；。！!？?]+?)提醒")]
    private static partial Regex LeadReminderPhraseRegex();

    [GeneratedRegex(@"^[\s，,;；、和与并要需的]+$")]
    private static partial Regex ModifierConnectorTrimRegex();

    [GeneratedRegex(@"(?:今天有什么|今日待办|有哪些待办|有什么待办|查看.*(?:待办|任务|提醒|逾期|错过|计时)|^(?:帮我|请)?(?:搜索|找一下|查一下)\s*.+)")]
    private static partial Regex QueryIntentRegex();

    [GeneratedRegex(@"^(?:帮我|请)?(?:搜索|找一下|查一下)\s*(?<kw>.+)$")]
    private static partial Regex SearchQueryRegex();

    [GeneratedRegex(@"^(?:请|帮我)?(?:删除|删掉|移除)\s*")]
    private static partial Regex DeleteIntentRegex();

    [GeneratedRegex(@"^(?:请|帮我)?(?<verb>已经完成(?!后)|已完成(?!后)|完成了|完成(?!后)|做完了|做完|搞定了|搞定|跳过)\s*")]
    private static partial Regex CompleteSkipIntentRegex();

    [GeneratedRegex(@"(?:推迟到|推迟|推到|延后到|延后|顺延到|顺延|改到)")]
    private static partial Regex SnoozeKeywordRegex();

    [GeneratedRegex(@"(?:开始计时|倒计时|开始.+?计时)")]
    private static partial Regex StartTimerExplicitRegex();

    [GeneratedRegex(@"(?:帮我|请)?(?:开始|启动)?(?:倒计时|计时|定时)")]
    private static partial Regex TimerKeywordStripRegex();

    [GeneratedRegex(@"(?:每个?|法定)工作日")]
    private static partial Regex WorkdayRegex();

    [GeneratedRegex(@"农历(?<leap>闰)?(?<month>正|冬|腊|十一|十二|[一二三四五六七八九十]|\d{1,2})月(?<day>初[一二三四五六七八九十]|十[一二三四五六七八九]?|二十[一二三四五六七八九]?|廿[一二三四五六七八九]|三十|\d{1,2})[号日]?")]
    private static partial Regex LunarRegex();

    [GeneratedRegex(@"完成后\s*每?隔?\s*(?<days>\d+|[一二两三四五六七八九十]+)\s*天")]
    private static partial Regex IntervalRegex();

    [GeneratedRegex(@"每(?:周|星期|礼拜)(?<days>[一二三四五六日天、,，和与]+)")]
    private static partial Regex WeeklyRegex();

    [GeneratedRegex(@"每[天日]")]
    private static partial Regex DailyRegex();

    [GeneratedRegex(@"每月最后一天")]
    private static partial Regex MonthlyLastDayRegex();

    [GeneratedRegex(@"每月(?<day>\d{1,2})[号日]?")]
    private static partial Regex MonthlyDayRegex();

    [GeneratedRegex(@"每年(?<month>\d{1,2})月(?<day>\d{1,2})[号日]?")]
    private static partial Regex YearlyDateRegex();

    [GeneratedRegex(@"截止(?:日期|时间)?")]
    private static partial Regex DeadlineKeywordRegex();

    [GeneratedRegex(@"(?<qty>\d+|半|[一二两三四五六七八九十]+)\s*(?<unit>分钟|分|个小时|小时|天)后")]
    private static partial Regex RelativeOffsetRegex();

    [GeneratedRegex(@"(?<qty>\d+|半|[一二两三四五六七八九十]+)\s*(?<unit>分钟|分|个小时|小时|天)")]
    private static partial Regex DurationRegex();

    [GeneratedRegex(@"(?:(?<year>\d{4})年)?(?<month>\d{1,2})月(?<day>\d{1,2})[号日]")]
    private static partial Regex ExplicitDateRegex();

    [GeneratedRegex(@"(?:大后天|后天|明天早上|明天晚上|明早|明晚|明天|今天晚上|今晚|今天|今日)")]
    private static partial Regex RelativeDayRegex();

    [GeneratedRegex(@"(?<prefix>[这本下])?(?:周|星期|礼拜)(?<day>[一二三四五六日天])")]
    private static partial Regex RelativeWeekdayRegex();

    [GeneratedRegex(@"(?<period>凌晨|半夜|清晨|早晨|早上|上午|中午|下午|午后|傍晚|晚上|晚间|夜里|夜间)?\s*(?<hour>\d{1,2})[:：](?<min>\d{2})")]
    private static partial Regex ColonTimeRegex();

    [GeneratedRegex(@"(?<period>凌晨|半夜|清晨|早晨|早上|上午|中午|下午|午后|傍晚|晚上|晚间|夜里|夜间)?\s*(?<hour>\d{1,2}|[一二两三四五六七八九十]{1,3})[点时](?:(?<half>半)|(?<quarter>一刻|三刻)|(?:(?<min>[零〇]?\d{1,2}|[零〇一二三四五六七八九十]{1,3})分?))?")]
    private static partial Regex ChineseClockTimeRegex();

    [GeneratedRegex(@"^(?:提醒我|帮我|记得|请|添加待办|新建待办|加个待办|建一个待办|提醒|的)")]
    private static partial Regex LeadingTitleFillerRegex();

    [GeneratedRegex(@"^(?:请|帮我)?[把将]")]
    private static partial Regex LeadingBaRegex();

    [GeneratedRegex(@"^(?:今天晚上|今晚|今天|今日|明天早上|明早|明天晚上|明晚|明天|后天|刚才|这个|那个)\s*")]
    private static partial Regex SnoozeLeadingTimeModifierRegex();

    [GeneratedRegex(@"^(?:这个|那个|一条|待办|任务|提醒)\s*")]
    private static partial Regex LeadingObjectPrefixRegex();

    [GeneratedRegex(@"(?:的?(?:待办|任务|提醒))$")]
    private static partial Regex SearchSuffixStripRegex();
}
