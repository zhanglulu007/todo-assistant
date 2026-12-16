using System.Globalization;
using System.Text;
using System.Text.Json;
using Microsoft.Data.Sqlite;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;
using TodoAssistant.Core.Sync;

namespace TodoAssistant.Core.Data;

public sealed partial class TodoRepository
{
    // =========================================================================
    // F-01: Plan Page Queries (Upcoming 14 Days + Completed 30 Days)
    // =========================================================================

    public async Task<UpcomingViewData> GetUpcomingOccurrencesAsync(
        long? nowMs = null,
        int daysAhead = 14,
        CancellationToken cancellationToken = default)
    {
        long now = NowMs(nowMs);
        TimeZoneInfo localTz = TimeZoneInfo.Local;
        DateOnly today = DateOnly.FromDateTime(TimeZoneHelper.UtcMsToZoned(now, localTz).DateTime);
        (long todayStartMs, _) = TimeZoneHelper.GetLocalDayBoundsMs(today, localTz);
        (long horizonEndMs, _) = TimeZoneHelper.GetLocalDayBoundsMs(today.AddDays(Math.Max(1, daysAhead)), localTz);

        return await _database.ExecuteReadAsync(async conn =>
        {
            var rows = new List<(Occurrence Occ, TaskItem Task)>();
            await using (var cmd = conn.CreateCommand())
            {
                cmd.CommandText = """
                    SELECT
                        o.id, o.task_id, o.scheduled_at_ms, o.state, o.snooze_until_ms, o.nag_count,
                        o.fired_lead_indices_json, o.next_fire_at_ms, o.last_fired_at_ms, o.completed_at_ms,
                        o.updated_at_ms, o.hlc, o.deleted, o.local_seq,
                        t.id, t.title, t.notes, t.trigger_type, t.rrule, t.interval_days, t.timer_minutes,
                        t.due_at_ms, t.time_of_day_minutes, t.timezone, t.lead_reminders_json,
                        t.lunar_month, t.lunar_day, t.lunar_is_leap, t.ack_mode, t.nag_policy_json,
                        t.calendar_mode, t.subtasks_json, t.archived, t.created_at_ms, t.updated_at_ms,
                        t.hlc, t.deleted, t.local_seq
                    FROM occurrences o
                    INNER JOIN tasks t ON t.id = o.task_id
                    WHERE o.deleted = 0 AND t.deleted = 0 AND t.archived = 0
                      AND t.trigger_type NOT IN ('inbox', 'timer')
                      AND o.state NOT IN ('done', 'skipped')
                      AND COALESCE(o.snooze_until_ms, o.scheduled_at_ms) < $horizonEnd
                    ORDER BY COALESCE(o.snooze_until_ms, o.scheduled_at_ms) ASC;
                    """;
                cmd.Parameters.AddWithValue("$horizonEnd", horizonEndMs);

                await using var reader = await cmd.ExecuteReaderAsync(cancellationToken).ConfigureAwait(false);
                while (await reader.ReadAsync(cancellationToken).ConfigureAwait(false))
                {
                    rows.Add((ReadOccurrence(reader, 0), ReadTask(reader, 14)));
                }
            }

            Dictionary<string, List<TagItem>> tagsMap = await LoadTagsByTaskIdsAsync(
                conn,
                rows.Select(r => r.Task.Id).Distinct(StringComparer.Ordinal).ToList(),
                cancellationToken).ConfigureAwait(false);

            var overdue = new List<OccurrenceWithTask>();
            var upcoming = new List<OccurrenceWithTask>();
            string localTzId = TimeZoneHelper.GetDefaultIanaTimeZoneId();

            foreach ((Occurrence occ, TaskItem task) in rows)
            {
                List<TagItem> tags = tagsMap.TryGetValue(task.Id, out List<TagItem>? list) ? list : [];
                var item = new OccurrenceWithTask(occ, task, tags);
                AttentionClass cls = AttentionRules.Classify(occ, task, now, localTzId);

                if (cls == AttentionClass.NeedsAttention)
                {
                    overdue.Add(item);
                }
                else if (cls is AttentionClass.TodayPending or AttentionClass.Upcoming)
                {
                    long effectiveMs = occ.SnoozeUntilMs ?? occ.ScheduledAtMs ?? long.MaxValue;
                    if (effectiveMs >= todayStartMs && effectiveMs < horizonEndMs)
                    {
                        upcoming.Add(item);
                    }
                }
            }

            overdue.Sort((a, b) => (a.Occurrence.SnoozeUntilMs ?? a.Occurrence.ScheduledAtMs ?? 0)
                .CompareTo(b.Occurrence.SnoozeUntilMs ?? b.Occurrence.ScheduledAtMs ?? 0));
            upcoming.Sort((a, b) => (a.Occurrence.SnoozeUntilMs ?? a.Occurrence.ScheduledAtMs ?? 0)
                .CompareTo(b.Occurrence.SnoozeUntilMs ?? b.Occurrence.ScheduledAtMs ?? 0));

            return new UpcomingViewData(overdue, upcoming);
        }, cancellationToken).ConfigureAwait(false);
    }

    public async Task<IReadOnlyList<OccurrenceWithTask>> GetCompletedOccurrencesAsync(
        long sinceMs,
        int limit = 50,
        int offset = 0,
        CancellationToken cancellationToken = default)
    {
        return await _database.ExecuteReadAsync(async conn =>
        {
            var rows = new List<(Occurrence Occ, TaskItem Task)>();
            await using (var cmd = conn.CreateCommand())
            {
                cmd.CommandText = """
                    SELECT
                        o.id, o.task_id, o.scheduled_at_ms, o.state, o.snooze_until_ms, o.nag_count,
                        o.fired_lead_indices_json, o.next_fire_at_ms, o.last_fired_at_ms, o.completed_at_ms,
                        o.updated_at_ms, o.hlc, o.deleted, o.local_seq,
                        t.id, t.title, t.notes, t.trigger_type, t.rrule, t.interval_days, t.timer_minutes,
                        t.due_at_ms, t.time_of_day_minutes, t.timezone, t.lead_reminders_json,
                        t.lunar_month, t.lunar_day, t.lunar_is_leap, t.ack_mode, t.nag_policy_json,
                        t.calendar_mode, t.subtasks_json, t.archived, t.created_at_ms, t.updated_at_ms,
                        t.hlc, t.deleted, t.local_seq
                    FROM occurrences o
                    INNER JOIN tasks t ON t.id = o.task_id
                    WHERE o.deleted = 0 AND t.deleted = 0
                      AND o.state IN ('done', 'skipped')
                      AND COALESCE(o.completed_at_ms, o.updated_at_ms) >= $sinceMs
                    ORDER BY COALESCE(o.completed_at_ms, o.updated_at_ms) DESC
                    LIMIT $limit OFFSET $offset;
                    """;
                cmd.Parameters.AddWithValue("$sinceMs", sinceMs);
                cmd.Parameters.AddWithValue("$limit", Math.Max(1, limit));
                cmd.Parameters.AddWithValue("$offset", Math.Max(0, offset));

                await using var reader = await cmd.ExecuteReaderAsync(cancellationToken).ConfigureAwait(false);
                while (await reader.ReadAsync(cancellationToken).ConfigureAwait(false))
                {
                    rows.Add((ReadOccurrence(reader, 0), ReadTask(reader, 14)));
                }
            }

            Dictionary<string, List<TagItem>> tagsMap = await LoadTagsByTaskIdsAsync(
                conn,
                rows.Select(r => r.Task.Id).Distinct(StringComparer.Ordinal).ToList(),
                cancellationToken).ConfigureAwait(false);

            return (IReadOnlyList<OccurrenceWithTask>)rows
                .Select(r => new OccurrenceWithTask(r.Occ, r.Task, tagsMap.TryGetValue(r.Task.Id, out List<TagItem>? list) ? list : []))
                .ToList();
        }, cancellationToken).ConfigureAwait(false);
    }

    // =========================================================================
    // F-08: Global Search (Top 8 grouped by Today / Upcoming / Other / Archived)
    // =========================================================================

    public async Task<IReadOnlyList<GlobalSearchHit>> GlobalSearchAsync(
        string query,
        long? nowMs = null,
        int maxResults = 8,
        CancellationToken cancellationToken = default)
    {
        string trimmed = query?.Trim() ?? string.Empty;
        if (string.IsNullOrEmpty(trimmed))
        {
            return [];
        }

        long now = NowMs(nowMs);
        TimeZoneInfo localTz = TimeZoneInfo.Local;
        DateOnly today = DateOnly.FromDateTime(TimeZoneHelper.UtcMsToZoned(now, localTz).DateTime);
        (long todayStartMs, long todayEndMs) = TimeZoneHelper.GetLocalDayBoundsMs(today, localTz);

        IReadOnlyList<TaskWithTags> matches = await GetTasksAsync(
            searchQuery: trimmed,
            includeArchived: true,
            sortOrder: PlanSortOrder.NextReminder,
            cancellationToken: cancellationToken).ConfigureAwait(false);

        var hits = new List<GlobalSearchHit>(matches.Count);
        foreach (TaskWithTags item in matches)
        {
            GlobalSearchCategory cat;
            if (item.Task.Archived)
            {
                cat = GlobalSearchCategory.Archived;
            }
            else
            {
                long? effMs = item.NextActiveOccurrence?.SnoozeUntilMs ?? item.NextActiveOccurrence?.ScheduledAtMs ?? item.Task.DueAtMs;
                if (effMs.HasValue && effMs.Value < todayEndMs)
                {
                    cat = GlobalSearchCategory.Today;
                }
                else if (effMs.HasValue && effMs.Value >= todayEndMs)
                {
                    cat = GlobalSearchCategory.Upcoming;
                }
                else
                {
                    cat = GlobalSearchCategory.Other;
                }
            }

            string snippet = BuildSearchMatchSnippet(item, trimmed);
            hits.Add(new GlobalSearchHit(item, cat, snippet));
        }

        return hits
            .OrderBy(h => (int)h.Category)
            .ThenBy(h => h.TaskWithTags.NextActiveOccurrence?.SnoozeUntilMs ?? h.TaskWithTags.NextActiveOccurrence?.ScheduledAtMs ?? long.MaxValue)
            .Take(Math.Max(1, maxResults))
            .ToList();
    }

    private static string BuildSearchMatchSnippet(TaskWithTags item, string query)
    {
        if (item.Task.Title.Contains(query, StringComparison.OrdinalIgnoreCase))
        {
            return item.Task.Notes;
        }

        TagItem? matchedTag = item.Tags.FirstOrDefault(t => t.Name.Contains(query, StringComparison.OrdinalIgnoreCase));
        if (matchedTag is not null)
        {
            return $"标签：{matchedTag.Name}";
        }

        SubtaskItem? matchedSub = item.Task.GetSubtasks().FirstOrDefault(s => s.Title.Contains(query, StringComparison.OrdinalIgnoreCase));
        if (matchedSub is not null)
        {
            return $"子任务：{matchedSub.Title}";
        }

        return item.Task.Notes;
    }

    // =========================================================================
    // F-03: Reschedule Occurrence (with optional Once/Deadline Task DueAt update)
    // =========================================================================

    public async Task RescheduleOccurrenceAsync(
        string occurrenceId,
        long targetMs,
        bool alsoUpdateTaskDueTime,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(occurrenceId);
        long now = NowMs(nowMs);

        OccurrenceWithTask? target = await GetOccurrenceWithTaskAsync(occurrenceId, cancellationToken).ConfigureAwait(false);
        if (target is null)
        {
            return;
        }

        if (alsoUpdateTaskDueTime && target.Task.TriggerType is TriggerType.Once or TriggerType.Deadline)
        {
            TaskItem updatedTask = target.Task;
            updatedTask.DueAtMs = targetMs;
            TimeZoneInfo tz = TimeZoneHelper.ResolveTimeZone(updatedTask.Timezone);
            DateTimeOffset zoned = TimeZoneHelper.UtcMsToZoned(targetMs, tz);
            updatedTask.TimeOfDayMinutes = zoned.Hour * 60 + zoned.Minute;
            await UpdateTaskAsync(updatedTask, tagIds: null, nowMs: now, cancellationToken: cancellationToken).ConfigureAwait(false);
            return;
        }

        await SnoozeOccurrenceAsync(occurrenceId, targetMs, nowMs: now, cancellationToken: cancellationToken).ConfigureAwait(false);
    }

    // =========================================================================
    // F-05 / N-15: Tag Management (Usage Counts, Update, Merge, Reassign, Restore)
    // =========================================================================

    public async Task<IReadOnlyList<TagUsageSummary>> GetTagsWithUsageCountsAsync(CancellationToken cancellationToken = default)
    {
        return await _database.ExecuteReadAsync(async conn =>
        {
            var list = new List<TagUsageSummary>();
            await using var cmd = conn.CreateCommand();
            cmd.CommandText = """
                SELECT
                    g.id, g.name, g.color_hex, g.hlc, g.deleted, g.local_seq,
                    COUNT(DISTINCT CASE
                        WHEN tt.deleted = 0 AND t.deleted = 0 AND t.archived = 0 THEN tt.task_id
                        ELSE NULL
                    END) AS usage_count
                FROM tags g
                LEFT JOIN task_tags tt ON tt.tag_id = g.id
                LEFT JOIN tasks t ON t.id = tt.task_id
                WHERE g.deleted = 0
                GROUP BY g.id, g.name, g.color_hex, g.hlc, g.deleted, g.local_seq
                ORDER BY usage_count DESC, g.name COLLATE NOCASE ASC;
                """;

            await using var reader = await cmd.ExecuteReaderAsync(cancellationToken).ConfigureAwait(false);
            while (await reader.ReadAsync(cancellationToken).ConfigureAwait(false))
            {
                TagItem tag = ReadTag(reader, 0);
                int count = reader.IsDBNull(6) ? 0 : reader.GetInt32(6);
                list.Add(new TagUsageSummary(tag, count));
            }

            return (IReadOnlyList<TagUsageSummary>)list;
        }, cancellationToken).ConfigureAwait(false);
    }

    public async Task<TagItem> UpdateTagAsync(
        string tagId,
        string? newName = null,
        string? newColorHex = null,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(tagId);
        long now = NowMs(nowMs);

        TagItem updated = await _database.ExecuteWriteAsync(async (conn, tx) =>
        {
            TagItem? existing = await GetTagByIdInTxAsync(conn, tx, tagId, cancellationToken).ConfigureAwait(false)
                ?? throw new KeyNotFoundException($"Tag '{tagId}' not found.");

            string finalName = newName is null ? existing.Name : newName.Trim();
            if (string.IsNullOrEmpty(finalName))
            {
                throw new ArgumentException("Tag name cannot be empty.", nameof(newName));
            }

            string finalColor = string.IsNullOrWhiteSpace(newColorHex) ? existing.ColorHex : newColorHex.Trim();
            existing.Name = finalName;
            existing.ColorHex = finalColor;
            existing.Hlc = _hlc.Tick(now);
            existing.LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false);

            await using var cmd = conn.CreateCommand();
            cmd.Transaction = tx;
            cmd.CommandText = """
                UPDATE tags
                SET name = $name, color_hex = $color, hlc = $hlc, local_seq = $seq
                WHERE id = $id;
                """;
            cmd.Parameters.AddWithValue("$name", existing.Name);
            cmd.Parameters.AddWithValue("$color", existing.ColorHex);
            cmd.Parameters.AddWithValue("$hlc", existing.Hlc);
            cmd.Parameters.AddWithValue("$seq", existing.LocalSeq);
            cmd.Parameters.AddWithValue("$id", existing.Id);
            await cmd.ExecuteNonQueryAsync(cancellationToken).ConfigureAwait(false);
            return existing;
        }, cancellationToken).ConfigureAwait(false);

        RaiseDataChanged();
        return updated;
    }

    public async Task<int> MergeTagIntoAsync(
        string sourceTagId,
        string targetTagId,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(sourceTagId);
        ArgumentException.ThrowIfNullOrWhiteSpace(targetTagId);
        if (string.Equals(sourceTagId, targetTagId, StringComparison.Ordinal))
        {
            return 0;
        }

        long now = NowMs(nowMs);
        int migrated = await _database.ExecuteWriteAsync(async (conn, tx) =>
        {
            var sourceTasks = new List<string>();
            await using (var sel = conn.CreateCommand())
            {
                sel.Transaction = tx;
                sel.CommandText = "SELECT task_id FROM task_tags WHERE tag_id = $src AND deleted = 0;";
                sel.Parameters.AddWithValue("$src", sourceTagId);
                await using var reader = await sel.ExecuteReaderAsync(cancellationToken).ConfigureAwait(false);
                while (await reader.ReadAsync(cancellationToken).ConfigureAwait(false))
                {
                    sourceTasks.Add(reader.GetString(0));
                }
            }

            foreach (string taskId in sourceTasks)
            {
                // Upsert/revive link on targetTagId with fresh HLC.
                string addHlc = _hlc.Tick(now);
                long addSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false);
                await using (var upsert = conn.CreateCommand())
                {
                    upsert.Transaction = tx;
                    upsert.CommandText = """
                        INSERT INTO task_tags (task_id, tag_id, hlc, deleted, local_seq)
                        VALUES ($taskId, $targetId, $hlc, 0, $seq)
                        ON CONFLICT(task_id, tag_id) DO UPDATE SET
                            deleted = 0,
                            hlc = excluded.hlc,
                            local_seq = excluded.local_seq;
                        """;
                    upsert.Parameters.AddWithValue("$taskId", taskId);
                    upsert.Parameters.AddWithValue("$targetId", targetTagId);
                    upsert.Parameters.AddWithValue("$hlc", addHlc);
                    upsert.Parameters.AddWithValue("$seq", addSeq);
                    await upsert.ExecuteNonQueryAsync(cancellationToken).ConfigureAwait(false);
                }

                // Soft-delete source link.
                string delLinkHlc = _hlc.Tick(now);
                long delLinkSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false);
                await using var delLink = conn.CreateCommand();
                delLink.Transaction = tx;
                delLink.CommandText = """
                    UPDATE task_tags SET deleted = 1, hlc = $hlc, local_seq = $seq
                    WHERE task_id = $taskId AND tag_id = $src;
                    """;
                delLink.Parameters.AddWithValue("$hlc", delLinkHlc);
                delLink.Parameters.AddWithValue("$seq", delLinkSeq);
                delLink.Parameters.AddWithValue("$taskId", taskId);
                delLink.Parameters.AddWithValue("$src", sourceTagId);
                await delLink.ExecuteNonQueryAsync(cancellationToken).ConfigureAwait(false);
            }

            // Soft-delete source tag.
            string tagHlc = _hlc.Tick(now);
            long tagSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false);
            await using var delTag = conn.CreateCommand();
            delTag.Transaction = tx;
            delTag.CommandText = "UPDATE tags SET deleted = 1, hlc = $hlc, local_seq = $seq WHERE id = $src;";
            delTag.Parameters.AddWithValue("$hlc", tagHlc);
            delTag.Parameters.AddWithValue("$seq", tagSeq);
            delTag.Parameters.AddWithValue("$src", sourceTagId);
            await delTag.ExecuteNonQueryAsync(cancellationToken).ConfigureAwait(false);

            return sourceTasks.Count;
        }, cancellationToken).ConfigureAwait(false);

        RaiseDataChanged();
        return migrated;
    }

    public async Task<int> ReassignTagColorsAsync(
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        long now = NowMs(nowMs);
        int updatedCount = await _database.ExecuteWriteAsync(async (conn, tx) =>
        {
            var tags = new List<TagItem>();
            await using (var sel = conn.CreateCommand())
            {
                sel.Transaction = tx;
                sel.CommandText = "SELECT id, name, color_hex, hlc, deleted, local_seq FROM tags WHERE deleted = 0 ORDER BY name COLLATE NOCASE ASC;";
                await using var reader = await sel.ExecuteReaderAsync(cancellationToken).ConfigureAwait(false);
                while (await reader.ReadAsync(cancellationToken).ConfigureAwait(false))
                {
                    tags.Add(ReadTag(reader));
                }
            }

            int changed = 0;
            for (int i = 0; i < tags.Count; i++)
            {
                string nextColor = TagPalette.Colors[i % TagPalette.Colors.Length];
                if (string.Equals(tags[i].ColorHex, nextColor, StringComparison.OrdinalIgnoreCase))
                {
                    continue;
                }

                string hlc = _hlc.Tick(now);
                long seq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false);
                await using var upd = conn.CreateCommand();
                upd.Transaction = tx;
                upd.CommandText = "UPDATE tags SET color_hex = $color, hlc = $hlc, local_seq = $seq WHERE id = $id;";
                upd.Parameters.AddWithValue("$color", nextColor);
                upd.Parameters.AddWithValue("$hlc", hlc);
                upd.Parameters.AddWithValue("$seq", seq);
                upd.Parameters.AddWithValue("$id", tags[i].Id);
                await upd.ExecuteNonQueryAsync(cancellationToken).ConfigureAwait(false);
                changed++;
            }

            return changed;
        }, cancellationToken).ConfigureAwait(false);

        if (updatedCount > 0)
        {
            RaiseDataChanged();
        }

        return updatedCount;
    }

    public async Task<IReadOnlyList<string>> GetTaskIdsForTagAsync(string tagId, CancellationToken cancellationToken = default)
    {
        return await _database.ExecuteReadAsync(async conn =>
        {
            var ids = new List<string>();
            await using var cmd = conn.CreateCommand();
            cmd.CommandText = "SELECT task_id FROM task_tags WHERE tag_id = $tagId AND deleted = 0;";
            cmd.Parameters.AddWithValue("$tagId", tagId);
            await using var reader = await cmd.ExecuteReaderAsync(cancellationToken).ConfigureAwait(false);
            while (await reader.ReadAsync(cancellationToken).ConfigureAwait(false))
            {
                ids.Add(reader.GetString(0));
            }

            return (IReadOnlyList<string>)ids;
        }, cancellationToken).ConfigureAwait(false);
    }

    public async Task RestoreDeletedTagAsync(
        string tagId,
        IReadOnlyList<string> taskIds,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(tagId);
        long now = NowMs(nowMs);

        await _database.ExecuteWriteAsync(async (conn, tx) =>
        {
            string tagHlc = _hlc.Tick(now);
            long tagSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false);
            await using (var cmd = conn.CreateCommand())
            {
                cmd.Transaction = tx;
                cmd.CommandText = "UPDATE tags SET deleted = 0, hlc = $hlc, local_seq = $seq WHERE id = $id;";
                cmd.Parameters.AddWithValue("$hlc", tagHlc);
                cmd.Parameters.AddWithValue("$seq", tagSeq);
                cmd.Parameters.AddWithValue("$id", tagId);
                await cmd.ExecuteNonQueryAsync(cancellationToken).ConfigureAwait(false);
            }

            foreach (string taskId in taskIds.Distinct(StringComparer.Ordinal))
            {
                string linkHlc = _hlc.Tick(now);
                long linkSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false);
                await using var upd = conn.CreateCommand();
                upd.Transaction = tx;
                upd.CommandText = """
                    INSERT INTO task_tags (task_id, tag_id, hlc, deleted, local_seq)
                    VALUES ($taskId, $tagId, $hlc, 0, $seq)
                    ON CONFLICT(task_id, tag_id) DO UPDATE SET deleted = 0, hlc = excluded.hlc, local_seq = excluded.local_seq;
                    """;
                upd.Parameters.AddWithValue("$taskId", taskId);
                upd.Parameters.AddWithValue("$tagId", tagId);
                upd.Parameters.AddWithValue("$hlc", linkHlc);
                upd.Parameters.AddWithValue("$seq", linkSeq);
                await upd.ExecuteNonQueryAsync(cancellationToken).ConfigureAwait(false);
            }
        }, cancellationToken).ConfigureAwait(false);

        RaiseDataChanged();
    }

    // =========================================================================
    // F-25: Timer Template Local Metadata (emoji + sort_order) & Duplication
    // =========================================================================

    public async Task<IReadOnlyList<TimerTemplateWithMeta>> GetTimerTemplatesWithMetaAsync(CancellationToken cancellationToken = default)
    {
        IReadOnlyList<TaskWithTags> templates = await GetTimerTemplatesAsync(cancellationToken).ConfigureAwait(false);
        if (templates.Count == 0)
        {
            return [];
        }

        Dictionary<string, TimerTemplateMeta> metaMap = await _database.ExecuteReadAsync(async conn =>
        {
            var dict = new Dictionary<string, TimerTemplateMeta>(StringComparer.Ordinal);
            await using var cmd = conn.CreateCommand();
            cmd.CommandText = "SELECT task_id, emoji, sort_order FROM timer_template_meta;";
            await using var reader = await cmd.ExecuteReaderAsync(cancellationToken).ConfigureAwait(false);
            while (await reader.ReadAsync(cancellationToken).ConfigureAwait(false))
            {
                string id = reader.GetString(0);
                string? emoji = reader.IsDBNull(1) ? null : reader.GetString(1);
                int sort = reader.IsDBNull(2) ? 0 : reader.GetInt32(2);
                dict[id] = new TimerTemplateMeta(id, emoji, sort);
            }

            return dict;
        }, cancellationToken).ConfigureAwait(false);

        var result = new List<TimerTemplateWithMeta>(templates.Count);
        int fallbackOrder = 10_000;
        foreach (TaskWithTags t in templates)
        {
            if (metaMap.TryGetValue(t.Task.Id, out TimerTemplateMeta? m))
            {
                string effective = TimerEmojiGuesser.Guess(t.Task.Title, m.Emoji);
                result.Add(new TimerTemplateWithMeta(t, effective, m.Emoji, m.SortOrder));
            }
            else
            {
                string effective = TimerEmojiGuesser.Guess(t.Task.Title);
                result.Add(new TimerTemplateWithMeta(t, effective, null, fallbackOrder++));
            }
        }

        result.Sort((a, b) =>
        {
            int cmp = a.SortOrder.CompareTo(b.SortOrder);
            if (cmp != 0) return cmp;
            return StringComparer.CurrentCultureIgnoreCase.Compare(a.Template.Task.Title, b.Template.Task.Title);
        });

        return result;
    }

    public async Task SetTimerTemplateMetaAsync(
        string taskId,
        string? emoji,
        int? sortOrder = null,
        CancellationToken cancellationToken = default)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(taskId);
        await _database.ExecuteWriteAsync(async (conn, tx) =>
        {
            int effectiveSort;
            if (sortOrder.HasValue)
            {
                effectiveSort = sortOrder.Value;
            }
            else
            {
                await using var q = conn.CreateCommand();
                q.Transaction = tx;
                q.CommandText = "SELECT sort_order FROM timer_template_meta WHERE task_id = $id LIMIT 1;";
                q.Parameters.AddWithValue("$id", taskId);
                object? existing = await q.ExecuteScalarAsync(cancellationToken).ConfigureAwait(false);
                if (existing is not null && existing is not DBNull)
                {
                    effectiveSort = Convert.ToInt32(existing, CultureInfo.InvariantCulture);
                }
                else
                {
                    await using var maxCmd = conn.CreateCommand();
                    maxCmd.Transaction = tx;
                    maxCmd.CommandText = "SELECT COALESCE(MAX(sort_order), -1) + 1 FROM timer_template_meta;";
                    object? next = await maxCmd.ExecuteScalarAsync(cancellationToken).ConfigureAwait(false);
                    effectiveSort = next is null || next is DBNull ? 0 : Convert.ToInt32(next, CultureInfo.InvariantCulture);
                }
            }

            await using var cmd = conn.CreateCommand();
            cmd.Transaction = tx;
            cmd.CommandText = """
                INSERT INTO timer_template_meta (task_id, emoji, sort_order)
                VALUES ($id, $emoji, $sort)
                ON CONFLICT(task_id) DO UPDATE SET
                    emoji = excluded.emoji,
                    sort_order = excluded.sort_order;
                """;
            cmd.Parameters.AddWithValue("$id", taskId);
            cmd.Parameters.AddWithValue("$emoji", string.IsNullOrWhiteSpace(emoji) ? DBNull.Value : emoji.Trim());
            cmd.Parameters.AddWithValue("$sort", effectiveSort);
            await cmd.ExecuteNonQueryAsync(cancellationToken).ConfigureAwait(false);
        }, cancellationToken).ConfigureAwait(false);
    }

    public async Task ReorderTimerTemplatesAsync(
        IReadOnlyList<string> orderedTaskIds,
        CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(orderedTaskIds);
        await _database.ExecuteWriteAsync(async (conn, tx) =>
        {
            for (int i = 0; i < orderedTaskIds.Count; i++)
            {
                string id = orderedTaskIds[i];
                await using var cmd = conn.CreateCommand();
                cmd.Transaction = tx;
                cmd.CommandText = """
                    INSERT INTO timer_template_meta (task_id, emoji, sort_order)
                    VALUES ($id, NULL, $sort)
                    ON CONFLICT(task_id) DO UPDATE SET sort_order = excluded.sort_order;
                    """;
                cmd.Parameters.AddWithValue("$id", id);
                cmd.Parameters.AddWithValue("$sort", i);
                await cmd.ExecuteNonQueryAsync(cancellationToken).ConfigureAwait(false);
            }
        }, cancellationToken).ConfigureAwait(false);
    }

    public async Task<TaskItem?> DuplicateTimerTemplateAsync(
        string sourceTaskId,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        TaskItem? source = await GetTaskByIdAsync(sourceTaskId, includeDeleted: false, cancellationToken: cancellationToken).ConfigureAwait(false);
        if (source is null || source.TriggerType != TriggerType.Timer)
        {
            return null;
        }

        IReadOnlyList<TimerTemplateWithMeta> allBefore = await GetTimerTemplatesWithMetaAsync(cancellationToken).ConfigureAwait(false);
        TimerTemplateWithMeta? sourceMeta = allBefore.FirstOrDefault(m => string.Equals(m.Template.Task.Id, sourceTaskId, StringComparison.Ordinal));

        var copy = new TaskItem
        {
            Title = $"{source.Title}（副本）",
            Notes = source.Notes,
            TriggerType = TriggerType.Timer,
            TimerMinutes = source.TimerMinutes ?? 25,
            Timezone = source.Timezone,
            AckMode = source.AckMode,
            NagPolicyJson = source.NagPolicyJson,
            CalendarMode = CalendarMode.Off
        };

        TaskItem created = await CreateTaskAsync(copy, nowMs: nowMs, cancellationToken: cancellationToken).ConfigureAwait(false);

        // Place right after the source template and preserve explicit emoji.
        var newOrder = new List<string>();
        bool inserted = false;
        foreach (TimerTemplateWithMeta item in allBefore)
        {
            newOrder.Add(item.Template.Task.Id);
            if (string.Equals(item.Template.Task.Id, sourceTaskId, StringComparison.Ordinal))
            {
                newOrder.Add(created.Id);
                inserted = true;
            }
        }

        if (!inserted)
        {
            newOrder.Add(created.Id);
        }

        await SetTimerTemplateMetaAsync(created.Id, sourceMeta?.ExplicitEmoji, cancellationToken: cancellationToken).ConfigureAwait(false);
        await ReorderTimerTemplatesAsync(newOrder, cancellationToken).ConfigureAwait(false);
        return created;
    }

    // =========================================================================
    // F-04: Single-Transaction Batch Mutation API (Single DataChanged + WS broadcast)
    // =========================================================================

    public async Task<IReadOnlyList<string>> BatchCompleteTasksAsync(
        IReadOnlyList<string> taskIds,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        List<string> distinctIds = taskIds.Where(id => !string.IsNullOrWhiteSpace(id)).Distinct(StringComparer.Ordinal).ToList();
        if (distinctIds.Count == 0)
        {
            return [];
        }

        long now = NowMs(nowMs);
        List<string> completedOccIds = await _database.ExecuteWriteAsync(async (conn, tx) =>
        {
            Dictionary<string, Occurrence> nextMap = await LoadNextActiveOccurrenceByTaskIdsAsync(conn, distinctIds, cancellationToken).ConfigureAwait(false);
            var doneIds = new List<string>();

            foreach (string taskId in distinctIds)
            {
                if (!nextMap.TryGetValue(taskId, out Occurrence? occ))
                {
                    continue;
                }

                TaskItem? task = await GetTaskByIdInTxAsync(conn, tx, taskId, includeDeleted: false, cancellationToken).ConfigureAwait(false);
                if (task is null || task.Deleted || task.Archived || task.TriggerType == TriggerType.Timer)
                {
                    continue;
                }

                OccurrenceTransitionResult transition = ReminderStateMachine.OnDone(occ, now);
                if (transition.LogAction is null)
                {
                    continue;
                }

                Occurrence updated = transition.Updated;
                updated.Hlc = _hlc.Tick(now);
                updated.LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false);
                await UpdateOccurrenceRowAsync(conn, tx, updated, cancellationToken).ConfigureAwait(false);
                await InsertActionLogInTxAsync(conn, tx, updated.Id, task.Id, transition.LogAction.Value, now, null, cancellationToken).ConfigureAwait(false);

                if (task.TriggerType == TriggerType.Interval && !task.Deleted && !task.Archived)
                {
                    await ScheduleNextIntervalOccurrenceInTxAsync(conn, tx, task, now, cancellationToken).ConfigureAwait(false);
                }

                doneIds.Add(updated.Id);
            }

            return doneIds;
        }, cancellationToken).ConfigureAwait(false);

        if (completedOccIds.Count > 0)
        {
            RaiseDataChanged(new DataChangedEventArgs(
                isRemoteMerge: false,
                originDeviceId: _hlc.DeviceId,
                cancelledOccurrenceIds: completedOccIds));
        }

        return completedOccIds;
    }

    public async Task<IReadOnlyList<BatchSnoozeSnapshot>> BatchSnoozeTasksAsync(
        IReadOnlyList<string> taskIds,
        long snoozeUntilMs,
        int? snoozeMinutes = null,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        List<string> distinctIds = taskIds.Where(id => !string.IsNullOrWhiteSpace(id)).Distinct(StringComparer.Ordinal).ToList();
        if (distinctIds.Count == 0)
        {
            return [];
        }

        long now = NowMs(nowMs);
        List<BatchSnoozeSnapshot> snapshots = await _database.ExecuteWriteAsync(async (conn, tx) =>
        {
            Dictionary<string, Occurrence> nextMap = await LoadNextActiveOccurrenceByTaskIdsAsync(conn, distinctIds, cancellationToken).ConfigureAwait(false);
            var list = new List<BatchSnoozeSnapshot>();

            foreach (string taskId in distinctIds)
            {
                if (!nextMap.TryGetValue(taskId, out Occurrence? occ))
                {
                    continue;
                }

                TaskItem? task = await GetTaskByIdInTxAsync(conn, tx, taskId, includeDeleted: false, cancellationToken).ConfigureAwait(false);
                if (task is null || task.Deleted || task.Archived || task.TriggerType is TriggerType.Inbox or TriggerType.Timer)
                {
                    continue;
                }

                if (occ.State is OccurrenceState.Done or OccurrenceState.Skipped)
                {
                    continue;
                }

                OccurrenceTransitionResult transition = ReminderStateMachine.OnSnooze(occ, task, snoozeUntilMs, now);
                if (transition.LogAction is null)
                {
                    continue;
                }

                list.Add(new BatchSnoozeSnapshot(occ.Id, occ.State, occ.SnoozeUntilMs, occ.NextFireAtMs, occ.NagCount));

                Occurrence updated = transition.Updated;
                updated.Hlc = _hlc.Tick(now);
                updated.LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false);
                await UpdateOccurrenceRowAsync(conn, tx, updated, cancellationToken).ConfigureAwait(false);

                string payload = JsonSerializer.Serialize(
                    new ActionLogPayload(SnoozeMinutes: snoozeMinutes, SnoozeUntilMs: snoozeUntilMs),
                    DomainJsonContext.Default.ActionLogPayload);
                await InsertActionLogInTxAsync(conn, tx, updated.Id, task.Id, ActionLogType.Snooze, now, payload, cancellationToken).ConfigureAwait(false);
            }

            return list;
        }, cancellationToken).ConfigureAwait(false);

        if (snapshots.Count > 0)
        {
            RaiseDataChanged(new DataChangedEventArgs(
                isRemoteMerge: false,
                originDeviceId: _hlc.DeviceId,
                cancelledOccurrenceIds: snapshots.Select(s => s.OccurrenceId).ToList()));
        }

        return snapshots;
    }

    public async Task BatchRestoreSnoozeAsync(
        IReadOnlyList<BatchSnoozeSnapshot> snapshots,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        if (snapshots.Count == 0) return;
        long now = NowMs(nowMs);

        await _database.ExecuteWriteAsync(async (conn, tx) =>
        {
            foreach (BatchSnoozeSnapshot s in snapshots)
            {
                Occurrence? occ = await GetOccurrenceByIdInTxAsync(conn, tx, s.OccurrenceId, cancellationToken).ConfigureAwait(false);
                if (occ is null) continue;

                occ.State = s.PrevState;
                occ.SnoozeUntilMs = s.PrevSnoozeUntilMs;
                occ.NextFireAtMs = s.PrevNextFireAtMs;
                occ.NagCount = s.PrevNagCount;
                occ.UpdatedAtMs = now;
                occ.Hlc = _hlc.Tick(now);
                occ.LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false);
                await UpdateOccurrenceRowAsync(conn, tx, occ, cancellationToken).ConfigureAwait(false);
            }
        }, cancellationToken).ConfigureAwait(false);

        RaiseDataChanged(new DataChangedEventArgs(
            isRemoteMerge: false,
            originDeviceId: _hlc.DeviceId,
            cancelledOccurrenceIds: snapshots.Select(s => s.OccurrenceId).ToList()));
    }

    public async Task<IReadOnlyList<string>> BatchAssignTagAsync(
        IReadOnlyList<string> taskIds,
        string tagId,
        bool add,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(tagId);
        List<string> distinctIds = taskIds.Where(id => !string.IsNullOrWhiteSpace(id)).Distinct(StringComparer.Ordinal).ToList();
        if (distinctIds.Count == 0) return [];

        long now = NowMs(nowMs);
        List<string> changedTaskIds = await _database.ExecuteWriteAsync(async (conn, tx) =>
        {
            var affected = new List<string>();
            foreach (string taskId in distinctIds)
            {
                bool currentlyHas = false;
                await using (var chk = conn.CreateCommand())
                {
                    chk.Transaction = tx;
                    chk.CommandText = "SELECT deleted FROM task_tags WHERE task_id = $taskId AND tag_id = $tagId LIMIT 1;";
                    chk.Parameters.AddWithValue("$taskId", taskId);
                    chk.Parameters.AddWithValue("$tagId", tagId);
                    object? scalar = await chk.ExecuteScalarAsync(cancellationToken).ConfigureAwait(false);
                    if (scalar is not null && scalar is not DBNull)
                    {
                        currentlyHas = Convert.ToInt32(scalar, CultureInfo.InvariantCulture) == 0;
                    }
                }

                if (add && !currentlyHas)
                {
                    string hlc = _hlc.Tick(now);
                    long seq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false);
                    await using var upsert = conn.CreateCommand();
                    upsert.Transaction = tx;
                    upsert.CommandText = """
                        INSERT INTO task_tags (task_id, tag_id, hlc, deleted, local_seq)
                        VALUES ($taskId, $tagId, $hlc, 0, $seq)
                        ON CONFLICT(task_id, tag_id) DO UPDATE SET deleted = 0, hlc = excluded.hlc, local_seq = excluded.local_seq;
                        """;
                    upsert.Parameters.AddWithValue("$taskId", taskId);
                    upsert.Parameters.AddWithValue("$tagId", tagId);
                    upsert.Parameters.AddWithValue("$hlc", hlc);
                    upsert.Parameters.AddWithValue("$seq", seq);
                    await upsert.ExecuteNonQueryAsync(cancellationToken).ConfigureAwait(false);
                    affected.Add(taskId);
                }
                else if (!add && currentlyHas)
                {
                    string hlc = _hlc.Tick(now);
                    long seq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false);
                    await using var del = conn.CreateCommand();
                    del.Transaction = tx;
                    del.CommandText = "UPDATE task_tags SET deleted = 1, hlc = $hlc, local_seq = $seq WHERE task_id = $taskId AND tag_id = $tagId;";
                    del.Parameters.AddWithValue("$hlc", hlc);
                    del.Parameters.AddWithValue("$seq", seq);
                    del.Parameters.AddWithValue("$taskId", taskId);
                    del.Parameters.AddWithValue("$tagId", tagId);
                    await del.ExecuteNonQueryAsync(cancellationToken).ConfigureAwait(false);
                    affected.Add(taskId);
                }
            }

            return affected;
        }, cancellationToken).ConfigureAwait(false);

        if (changedTaskIds.Count > 0)
        {
            RaiseDataChanged();
        }

        return changedTaskIds;
    }

    public async Task<IReadOnlyList<(string TaskId, bool PrevArchived)>> BatchSetArchivedAsync(
        IReadOnlyList<string> taskIds,
        bool archived,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        List<string> distinctIds = taskIds.Where(id => !string.IsNullOrWhiteSpace(id)).Distinct(StringComparer.Ordinal).ToList();
        if (distinctIds.Count == 0) return [];

        long now = NowMs(nowMs);
        var cancelledOccIds = new List<string>();
        List<(string TaskId, bool PrevArchived)> changed = await _database.ExecuteWriteAsync(async (conn, tx) =>
        {
            var list = new List<(string, bool)>();
            foreach (string taskId in distinctIds)
            {
                TaskItem? task = await GetTaskByIdInTxAsync(conn, tx, taskId, includeDeleted: false, cancellationToken).ConfigureAwait(false);
                if (task is null || task.Deleted || task.Archived == archived)
                {
                    continue;
                }

                list.Add((task.Id, task.Archived));
                task.Archived = archived;
                task.UpdatedAtMs = now;
                task.Hlc = _hlc.Tick(now);
                task.LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false);
                await UpdateTaskRowAsync(conn, tx, task, cancellationToken).ConfigureAwait(false);

                if (archived)
                {
                    List<string> cleared = await ClearFutureFiresForTaskInTxAsync(conn, tx, task.Id, now, cancellationToken).ConfigureAwait(false);
                    cancelledOccIds.AddRange(cleared);
                }
                else
                {
                    await RestoreOccurrencesOnUnarchiveInTxAsync(conn, tx, task, now, cancellationToken).ConfigureAwait(false);
                    await EnsureInitialOccurrencesInTxAsync(conn, tx, task, now, cancellationToken).ConfigureAwait(false);
                }
            }

            return list;
        }, cancellationToken).ConfigureAwait(false);

        if (changed.Count > 0)
        {
            RaiseDataChanged(new DataChangedEventArgs(
                isRemoteMerge: false,
                originDeviceId: _hlc.DeviceId,
                cancelledOccurrenceIds: cancelledOccIds));
        }

        return changed;
    }

    public async Task<IReadOnlyList<BatchDeletedTaskSnapshot>> BatchSoftDeleteTasksAsync(
        IReadOnlyList<string> taskIds,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        List<string> distinctIds = taskIds.Where(id => !string.IsNullOrWhiteSpace(id)).Distinct(StringComparer.Ordinal).ToList();
        if (distinctIds.Count == 0) return [];

        long now = NowMs(nowMs);
        var cancelledOccIds = new List<string>();
        List<BatchDeletedTaskSnapshot> deleted = await _database.ExecuteWriteAsync(async (conn, tx) =>
        {
            Dictionary<string, List<TagItem>> tagsMap = await LoadTagsByTaskIdsAsync(conn, distinctIds, cancellationToken).ConfigureAwait(false);
            var list = new List<BatchDeletedTaskSnapshot>();

            foreach (string taskId in distinctIds)
            {
                TaskItem? task = await GetTaskByIdInTxAsync(conn, tx, taskId, includeDeleted: false, cancellationToken).ConfigureAwait(false);
                if (task is null || task.Deleted)
                {
                    continue;
                }

                List<string> tagIds = tagsMap.TryGetValue(taskId, out List<TagItem>? tList)
                    ? tList.Select(t => t.Id).ToList()
                    : [];
                list.Add(new BatchDeletedTaskSnapshot(taskId, tagIds));

                task.Deleted = true;
                task.UpdatedAtMs = now;
                task.Hlc = _hlc.Tick(now);
                task.LocalSeq = await AppDatabase.NextLocalSeqAsync(conn, tx, cancellationToken).ConfigureAwait(false);
                await UpdateTaskRowAsync(conn, tx, task, cancellationToken).ConfigureAwait(false);

                var occIds = new List<string>();
                await using (var selOcc = conn.CreateCommand())
                {
                    selOcc.Transaction = tx;
                    selOcc.CommandText = "SELECT id FROM occurrences WHERE task_id = $taskId AND deleted = 0;";
                    selOcc.Parameters.AddWithValue("$taskId", taskId);
                    await using var r = await selOcc.ExecuteReaderAsync(cancellationToken).ConfigureAwait(false);
                    while (await r.ReadAsync(cancellationToken).ConfigureAwait(false))
                    {
                        occIds.Add(r.GetString(0));
                    }
                }

                foreach (string occId in occIds)
                {
                    await SoftDeleteOccurrenceInTxAsync(conn, tx, occId, now, cancellationToken).ConfigureAwait(false);
                    cancelledOccIds.Add(occId);
                }

                await ReconcileTaskTagsInTxAsync(conn, tx, taskId, [], now, cancellationToken).ConfigureAwait(false);
            }

            return list;
        }, cancellationToken).ConfigureAwait(false);

        if (deleted.Count > 0)
        {
            RaiseDataChanged(new DataChangedEventArgs(
                isRemoteMerge: false,
                originDeviceId: _hlc.DeviceId,
                cancelledOccurrenceIds: cancelledOccIds));
        }

        return deleted;
    }

    public async Task BatchRestoreDeletedTasksAsync(
        IReadOnlyList<BatchDeletedTaskSnapshot> snapshots,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        if (snapshots.Count == 0) return;
        foreach (BatchDeletedTaskSnapshot s in snapshots)
        {
            await RestoreDeletedTaskAsync(s.TaskId, s.TagIds, nowMs, cancellationToken).ConfigureAwait(false);
        }
    }

    // =========================================================================
    // F-14: Local Backup / Import (100% Interoperable with Android LocalBackupBundle) & CSV Export
    // =========================================================================

    public async Task<string> ExportFullBackupJsonAsync(
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        long now = NowMs(nowMs);
        (_, _, SyncChangeset changeset) = await ExportChangesSinceAsync(
            sinceSeq: 0,
            full: true,
            cancellationToken: cancellationToken).ConfigureAwait(false);

        var bundle = new LocalBackupBundle
        {
            Version = 1,
            ExportedAtMs = now,
            Changeset = changeset
        };

        return JsonSerializer.Serialize(bundle, BackupJsonContext.Default.LocalBackupBundle);
    }

    public async Task<MergeRemoteResult> ImportBackupJsonAsync(
        string rawJson,
        long? nowMs = null,
        CancellationToken cancellationToken = default)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(rawJson);

        LocalBackupBundle? bundle;
        try
        {
            bundle = JsonSerializer.Deserialize(rawJson, SyncJsonContext.Default.LocalBackupBundle);
        }
        catch (JsonException ex)
        {
            throw new InvalidDataException("备份文件 JSON 格式无效，无法解析。", ex);
        }

        if (bundle is null || bundle.Version != 1 || bundle.Changeset is null)
        {
            throw new InvalidDataException("不支持的备份文件版本或缺少有效的 changeset 数据。");
        }

        return await MergeRemoteChangesAsync(
            bundle.Changeset,
            originDeviceId: "local-backup",
            nowMs: nowMs,
            cancellationToken: cancellationToken).ConfigureAwait(false);
    }

    public async Task<string> ExportTasksCsvAsync(CancellationToken cancellationToken = default)
    {
        IReadOnlyList<TaskWithTags> all = await GetTasksAsync(
            includeArchived: true,
            sortOrder: PlanSortOrder.NextReminder,
            cancellationToken: cancellationToken).ConfigureAwait(false);

        var sb = new StringBuilder();
        sb.AppendLine("标题,类型,确认模式,下次提醒,标签,子任务进度,已归档,备注,创建时间");

        foreach (TaskWithTags item in all)
        {
            TaskItem t = item.Task;
            string nextTime = (item.NextActiveOccurrence?.SnoozeUntilMs ?? item.NextActiveOccurrence?.ScheduledAtMs ?? t.DueAtMs) is long ms
                ? DateTimeOffset.FromUnixTimeMilliseconds(ms).ToLocalTime().ToString("yyyy-MM-dd HH:mm", CultureInfo.InvariantCulture)
                : string.Empty;
            string tagsText = string.Join(" / ", item.Tags.Select(g => g.Name));
            IReadOnlyList<SubtaskItem> subs = t.GetSubtasks();
            string subText = subs.Count > 0 ? $"{subs.Count(s => s.Done)}/{subs.Count}" : string.Empty;
            string createdText = DateTimeOffset.FromUnixTimeMilliseconds(t.CreatedAtMs).ToLocalTime().ToString("yyyy-MM-dd HH:mm", CultureInfo.InvariantCulture);

            sb.Append(CsvEscape(t.Title)).Append(',')
              .Append(CsvEscape(t.TriggerType.ToDisplayName())).Append(',')
              .Append(CsvEscape(t.AckMode.ToDisplayName())).Append(',')
              .Append(CsvEscape(nextTime)).Append(',')
              .Append(CsvEscape(tagsText)).Append(',')
              .Append(CsvEscape(subText)).Append(',')
              .Append(t.Archived ? "是" : "否").Append(',')
              .Append(CsvEscape(t.Notes)).Append(',')
              .AppendLine(CsvEscape(createdText));
        }

        return sb.ToString();
    }

    private static string CsvEscape(string? value)
    {
        if (string.IsNullOrEmpty(value)) return string.Empty;
        string s = value.Replace("\r\n", " ").Replace('\n', ' ');
        if (s.IndexOfAny([',', '"', '\r', '\n']) >= 0)
        {
            return $"\"{s.Replace("\"", "\"\"", StringComparison.Ordinal)}\"";
        }

        return s;
    }

    private static async Task<TagItem?> GetTagByIdInTxAsync(
        SqliteConnection conn,
        SqliteTransaction tx,
        string tagId,
        CancellationToken ct)
    {
        await using var cmd = conn.CreateCommand();
        cmd.Transaction = tx;
        cmd.CommandText = "SELECT id, name, color_hex, hlc, deleted, local_seq FROM tags WHERE id = $id LIMIT 1;";
        cmd.Parameters.AddWithValue("$id", tagId);
        await using var reader = await cmd.ExecuteReaderAsync(ct).ConfigureAwait(false);
        return await reader.ReadAsync(ct).ConfigureAwait(false) ? ReadTag(reader) : null;
    }
}
