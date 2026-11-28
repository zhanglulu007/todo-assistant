using System.Security.Cryptography;
using System.Text;

namespace TodoAssistant.Core.Sync;

public sealed record DigestTaskEntry(string Id, string Hlc, bool Deleted);
public sealed record DigestOccurrenceEntry(string Id, string Hlc, bool Deleted);
public sealed record DigestTagEntry(string Id, string Hlc, bool Deleted);
public sealed record DigestTaskTagEntry(string TaskId, string TagId, string Hlc, bool Deleted);
public sealed record DigestActionLogEntry(string Id);

/// <summary>
/// Pure deterministic LWW comparison and canonical full-dataset SHA-256 digest (spec/protocol.md §4.2 & §4.3).
/// </summary>
public static class SyncMergeEngine
{
    /// <summary>
    /// Returns true if the remote row should overwrite (or insert into) local state under strict HLC LWW.
    /// Returns false (NO-OP) when local exists and localHlc &gt;= remoteHlc.
    /// </summary>
    public static bool ShouldApplyLww(string? localHlc, string remoteHlc)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(remoteHlc);
        if (string.IsNullOrEmpty(localHlc))
        {
            return true;
        }

        return string.CompareOrdinal(remoteHlc, localHlc) > 0;
    }

    /// <summary>
    /// Builds the exact canonical LF-terminated string hashed by ComputeCanonicalDigest (spec/protocol.md §4.3).
    /// </summary>
    public static string BuildCanonicalDigestInput(
        IEnumerable<DigestTaskEntry> tasks,
        IEnumerable<DigestOccurrenceEntry> occurrences,
        IEnumerable<DigestTagEntry> tags,
        IEnumerable<DigestTaskTagEntry> taskTags,
        IEnumerable<DigestActionLogEntry> actionLogs)
    {
        ArgumentNullException.ThrowIfNull(tasks);
        ArgumentNullException.ThrowIfNull(occurrences);
        ArgumentNullException.ThrowIfNull(tags);
        ArgumentNullException.ThrowIfNull(taskTags);
        ArgumentNullException.ThrowIfNull(actionLogs);

        var sb = new StringBuilder();

        foreach (DigestTaskEntry t in tasks.OrderBy(x => x.Id, StringComparer.Ordinal))
        {
            sb.Append("T|")
              .Append(t.Id)
              .Append('|')
              .Append(t.Hlc)
              .Append('|')
              .Append(t.Deleted ? '1' : '0')
              .Append('\n');
        }

        foreach (DigestOccurrenceEntry o in occurrences.OrderBy(x => x.Id, StringComparer.Ordinal))
        {
            sb.Append("O|")
              .Append(o.Id)
              .Append('|')
              .Append(o.Hlc)
              .Append('|')
              .Append(o.Deleted ? '1' : '0')
              .Append('\n');
        }

        foreach (DigestTagEntry g in tags.OrderBy(x => x.Id, StringComparer.Ordinal))
        {
            sb.Append("G|")
              .Append(g.Id)
              .Append('|')
              .Append(g.Hlc)
              .Append('|')
              .Append(g.Deleted ? '1' : '0')
              .Append('\n');
        }

        foreach (DigestTaskTagEntry l in taskTags
            .OrderBy(x => x.TaskId, StringComparer.Ordinal)
            .ThenBy(x => x.TagId, StringComparer.Ordinal))
        {
            sb.Append("L|")
              .Append(l.TaskId)
              .Append('|')
              .Append(l.TagId)
              .Append('|')
              .Append(l.Hlc)
              .Append('|')
              .Append(l.Deleted ? '1' : '0')
              .Append('\n');
        }

        foreach (DigestActionLogEntry a in actionLogs.OrderBy(x => x.Id, StringComparer.Ordinal))
        {
            sb.Append("A|")
              .Append(a.Id)
              .Append('\n');
        }

        return sb.ToString();
    }

    public static string ComputeCanonicalDigest(
        IEnumerable<DigestTaskEntry> tasks,
        IEnumerable<DigestOccurrenceEntry> occurrences,
        IEnumerable<DigestTagEntry> tags,
        IEnumerable<DigestTaskTagEntry> taskTags,
        IEnumerable<DigestActionLogEntry> actionLogs)
    {
        string canonical = BuildCanonicalDigestInput(tasks, occurrences, tags, taskTags, actionLogs);
        byte[] bytes = Encoding.UTF8.GetBytes(canonical);
        Span<byte> hash = stackalloc byte[32];
        SHA256.HashData(bytes, hash);
        return Convert.ToHexStringLower(hash);
    }
}
