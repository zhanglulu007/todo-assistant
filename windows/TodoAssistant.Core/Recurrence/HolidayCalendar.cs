using System.Globalization;
using System.Reflection;
using System.Text.Json;
using Lunar.Util;
using TodoAssistant.Core.Models;

namespace TodoAssistant.Core.Recurrence;

/// <summary>
/// Chinese statutory workday calendar implementing spec/recurrence.md §2.7.
/// Priority: bundled spec/holidays_cn.json (rest/work) -> 6tail HolidayUtil (uncovered years) -> Mon-Fri default.
/// </summary>
public sealed class HolidayCalendar
{
    private const string EmbeddedResourceName = "TodoAssistant.Core.Data.holidays_cn.json";

    private static readonly Lazy<HolidayCalendar> s_default = new(LoadEmbedded);

    private readonly HashSet<int> _coveredYears;
    private readonly HashSet<string> _restDates;
    private readonly HashSet<string> _workDates;

    public static HolidayCalendar Default => s_default.Value;

    public IReadOnlyCollection<int> CoveredYears => _coveredYears;

    private HolidayCalendar(
        HashSet<int> coveredYears,
        HashSet<string> restDates,
        HashSet<string> workDates)
    {
        _coveredYears = coveredYears;
        _restDates = restDates;
        _workDates = workDates;
    }

    public static HolidayCalendar LoadEmbedded()
    {
        Assembly asm = typeof(HolidayCalendar).Assembly;
        using Stream? stream = asm.GetManifestResourceStream(EmbeddedResourceName);
        if (stream is null)
        {
            throw new InvalidOperationException(
                $"Embedded holiday resource '{EmbeddedResourceName}' was not found.");
        }

        using var reader = new StreamReader(stream);
        string json = reader.ReadToEnd();
        return FromJson(json);
    }

    public static HolidayCalendar FromJson(string json)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(json);
        HolidaysJsonDocument? doc = JsonSerializer.Deserialize(json, DomainJsonContext.Default.HolidaysJsonDocument)
            ?? throw new FormatException("Failed to deserialize holidays_cn.json.");

        var years = new HashSet<int>(doc.Years ?? []);
        var rest = new HashSet<string>(doc.Rest ?? [], StringComparer.Ordinal);
        var work = new HashSet<string>(doc.Work ?? [], StringComparer.Ordinal);
        return new HolidayCalendar(years, rest, work);
    }

    public bool IsWorkday(DateOnly date)
    {
        string key = date.ToString("yyyy-MM-dd", CultureInfo.InvariantCulture);

        // 1. Bundled JSON takes top priority.
        if (_restDates.Contains(key))
        {
            return false;
        }

        if (_workDates.Contains(key))
        {
            return true;
        }

        // 2. Fallback to 6tail HolidayUtil only for years NOT covered by bundled JSON.
        if (!_coveredYears.Contains(date.Year))
        {
            Lunar.Holiday? holiday = HolidayUtil.GetHoliday(date.Year, date.Month, date.Day);
            if (holiday is not null)
            {
                return holiday.Work;
            }
        }

        // 3. Default weekday rule: Mon-Fri workday, Sat-Sun rest.
        return date.DayOfWeek is >= DayOfWeek.Monday and <= DayOfWeek.Friday;
    }

    public IReadOnlyList<(DateOnly Date, bool IsWorkday, string Label)> GetUpcomingSpecialDays(
        DateOnly startDate,
        int days = 14)
    {
        var results = new List<(DateOnly Date, bool IsWorkday, string Label)>();
        int count = Math.Clamp(days, 1, 90);
        for (int i = 0; i < count; i++)
        {
            DateOnly d = startDate.AddDays(i);
            string key = d.ToString("yyyy-MM-dd", CultureInfo.InvariantCulture);

            if (_restDates.Contains(key))
            {
                results.Add((d, false, "法定节假日/放假"));
                continue;
            }

            if (_workDates.Contains(key))
            {
                results.Add((d, true, "法定调休补班（工作日）"));
                continue;
            }

            if (!_coveredYears.Contains(d.Year))
            {
                Lunar.Holiday? holiday = HolidayUtil.GetHoliday(d.Year, d.Month, d.Day);
                if (holiday is not null)
                {
                    string name = string.IsNullOrWhiteSpace(holiday.Name)
                        ? (holiday.Work ? "调休补班" : "节假日")
                        : holiday.Name;
                    results.Add((d, holiday.Work, holiday.Work ? $"{name}调休补班（工作日）" : $"{name}放假"));
                }
            }
        }

        return results;
    }

    public string FormatLunarAndDayTag(DateOnly date)
    {
        try
        {
            var solar = new Lunar.Solar(date.Year, date.Month, date.Day);
            Lunar.Lunar lunar = solar.Lunar;
            string lunarText = $"农历{lunar.MonthInChinese}月{lunar.DayInChinese}";

            string key = date.ToString("yyyy-MM-dd", CultureInfo.InvariantCulture);
            if (_restDates.Contains(key))
            {
                return $"{lunarText} · 法定节假日";
            }

            if (_workDates.Contains(key))
            {
                return $"{lunarText} · 调休工作日";
            }

            if (!_coveredYears.Contains(date.Year))
            {
                Lunar.Holiday? holiday = HolidayUtil.GetHoliday(date.Year, date.Month, date.Day);
                if (holiday is not null)
                {
                    string tag = holiday.Work ? "调休工作日" : "法定节假日";
                    return $"{lunarText} · {tag}";
                }
            }

            return lunarText;
        }
        catch
        {
            return string.Empty;
        }
    }
}
