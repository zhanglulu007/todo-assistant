using System.Globalization;
using System.Text;

namespace TodoAssistant.Core.Export;

public sealed record IcsCalendarEntry(
    string Uid,
    string Title,
    string Description,
    long StartUtcMs,
    int DurationMinutes,
    IReadOnlyList<string> Categories,
    bool IsCompleted,
    IReadOnlyList<int>? LeadReminderMinutes = null);

/// <summary>
/// F-16: RFC 5545 iCalendar (.ics) generator for read-only calendar export and localhost subscription.
/// </summary>
public static class IcsCalendarExporter
{
    public static string BuildCalendar(
        IReadOnlyList<IcsCalendarEntry> entries,
        long generatedAtMs,
        string calendarName = "待办助手")
    {
        var sb = new StringBuilder(capacity: Math.Max(512, entries.Count * 280));
        string dtStamp = FormatUtcTimestamp(generatedAtMs);

        AppendFoldedLine(sb, "BEGIN:VCALENDAR");
        AppendFoldedLine(sb, "VERSION:2.0");
        AppendFoldedLine(sb, "PRODID:-//TodoAssistant//Windows Desktop//CN");
        AppendFoldedLine(sb, "CALSCALE:GREGORIAN");
        AppendFoldedLine(sb, "METHOD:PUBLISH");
        AppendFoldedLine(sb, $"X-WR-CALNAME:{EscapeText(calendarName)}");

        foreach (IcsCalendarEntry entry in entries.OrderBy(e => e.StartUtcMs).ThenBy(e => e.Uid, StringComparer.Ordinal))
        {
            long durationMs = Math.Max(5, entry.DurationMinutes) * 60_000L;
            AppendFoldedLine(sb, "BEGIN:VEVENT");
            AppendFoldedLine(sb, $"UID:{EscapeText(entry.Uid)}@todoassistant.local");
            AppendFoldedLine(sb, $"DTSTAMP:{dtStamp}");
            AppendFoldedLine(sb, $"DTSTART:{FormatUtcTimestamp(entry.StartUtcMs)}");
            AppendFoldedLine(sb, $"DTEND:{FormatUtcTimestamp(entry.StartUtcMs + durationMs)}");
            AppendFoldedLine(sb, $"SUMMARY:{EscapeText(entry.Title)}");

            if (!string.IsNullOrWhiteSpace(entry.Description))
            {
                AppendFoldedLine(sb, $"DESCRIPTION:{EscapeText(entry.Description)}");
            }

            if (entry.Categories.Count > 0)
            {
                string cats = string.Join(",", entry.Categories.Select(EscapeText));
                AppendFoldedLine(sb, $"CATEGORIES:{cats}");
            }

            // P1-4: Per RFC 5545 §3.8.1.11, VEVENT STATUS only permits TENTATIVE / CONFIRMED / CANCELLED (not COMPLETED).
            AppendFoldedLine(sb, "STATUS:CONFIRMED");
            if (entry.IsCompleted)
            {
                AppendFoldedLine(sb, "X-TODOASSIST-COMPLETED:TRUE");
            }

            if (!entry.IsCompleted)
            {
                // Due-time alarm
                AppendFoldedLine(sb, "BEGIN:VALARM");
                AppendFoldedLine(sb, "ACTION:DISPLAY");
                AppendFoldedLine(sb, $"DESCRIPTION:{EscapeText(entry.Title)}");
                AppendFoldedLine(sb, "TRIGGER:PT0S");
                AppendFoldedLine(sb, "END:VALARM");

                if (entry.LeadReminderMinutes is { Count: > 0 })
                {
                    foreach (int leadMin in entry.LeadReminderMinutes.Where(m => m > 0).Distinct().OrderDescending())
                    {
                        AppendFoldedLine(sb, "BEGIN:VALARM");
                        AppendFoldedLine(sb, "ACTION:DISPLAY");
                        AppendFoldedLine(sb, $"DESCRIPTION:{EscapeText($"提前提醒：{entry.Title}")}");
                        AppendFoldedLine(sb, $"TRIGGER:-PT{leadMin}M");
                        AppendFoldedLine(sb, "END:VALARM");
                    }
                }
            }

            AppendFoldedLine(sb, "END:VEVENT");
        }

        AppendFoldedLine(sb, "END:VCALENDAR");
        return sb.ToString();
    }

    public static string FormatUtcTimestamp(long epochMs) =>
        DateTimeOffset.FromUnixTimeMilliseconds(epochMs).UtcDateTime
            .ToString("yyyyMMdd'T'HHmmss'Z'", CultureInfo.InvariantCulture);

    public static string EscapeText(string? raw)
    {
        if (string.IsNullOrEmpty(raw))
        {
            return string.Empty;
        }

        return raw
            .Replace("\\", "\\\\", StringComparison.Ordinal)
            .Replace("\r\n", "\\n", StringComparison.Ordinal)
            .Replace("\r", "\\n", StringComparison.Ordinal)
            .Replace("\n", "\\n", StringComparison.Ordinal)
            .Replace(";", "\\;", StringComparison.Ordinal)
            .Replace(",", "\\,", StringComparison.Ordinal);
    }

    /// <summary>
    /// Folds lines at 75 UTF-8 octets per RFC 5545 §3.1 without splitting multi-byte UTF-8 characters.
    /// </summary>
    private static void AppendFoldedLine(StringBuilder sb, string line)
    {
        const int MaxOctets = 75;
        int currentOctets = 0;

        foreach (Rune rune in line.EnumerateRunes())
        {
            int runeOctets = rune.Utf8SequenceLength;
            if (currentOctets + runeOctets > MaxOctets && currentOctets > 0)
            {
                sb.Append("\r\n ");
                currentOctets = 1; // leading space octet
            }

            sb.Append(rune.ToString());
            currentOctets += runeOctets;
        }

        sb.Append("\r\n");
    }
}
