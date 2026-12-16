using System.Globalization;
using System.Text;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Settings;

namespace TodoAssistant.App.Services;

/// <summary>
/// F-14: Coordinates daily automatic SQLite snapshots (VACUUM INTO, retaining 7 days),
/// Android-interoperable JSON full backup export/import, CSV task export, and snapshot listing.
/// </summary>
public sealed class BackupAndSnapshotService : IDisposable
{
    private const int DefaultSnapshotRetention = 7;

    private readonly AppDatabase _database;
    private readonly TodoRepository _repository;
    private readonly AppSettings _settings;
    private readonly SettingsStore _settingsStore;
    private readonly DiagnosticsState _diagnostics;
    private readonly Lock _lock = new();

    private Timer? _dailyTimer;
    private bool _disposed;

    public BackupAndSnapshotService(
        AppDatabase database,
        TodoRepository repository,
        AppSettings settings,
        SettingsStore settingsStore,
        DiagnosticsState diagnostics)
    {
        _database = database;
        _repository = repository;
        _settings = settings;
        _settingsStore = settingsStore;
        _diagnostics = diagnostics;
    }

    public void StartDailySchedule()
    {
        if (_disposed || Program.IsIsolatedDataDir)
        {
            return;
        }

        // First check 45s after launch so cold startup stays fast, then reschedule to next 03:00 local time.
        lock (_lock)
        {
            _dailyTimer?.Dispose();
            _dailyTimer = new Timer(_ =>
            {
                _ = Task.Run(async () =>
                {
                    await EnsureTodaySnapshotIfNeededAsync().ConfigureAwait(false);
                    ScheduleNextThreeAmRun();
                });
            }, null, TimeSpan.FromSeconds(45), Timeout.InfiniteTimeSpan);
        }
    }

    private void ScheduleNextThreeAmRun()
    {
        lock (_lock)
        {
            if (_disposed) return;

            DateTime now = DateTime.Now;
            DateTime next = now.Date.AddHours(3);
            if (next <= now.AddMinutes(1))
            {
                next = next.AddDays(1);
            }

            TimeSpan delay = next - now;
            _dailyTimer?.Dispose();
            _dailyTimer = new Timer(_ =>
            {
                _ = Task.Run(async () =>
                {
                    await EnsureTodaySnapshotIfNeededAsync().ConfigureAwait(false);
                    ScheduleNextThreeAmRun();
                });
            }, null, delay, Timeout.InfiniteTimeSpan);
        }
    }

    private async Task EnsureTodaySnapshotIfNeededAsync()
    {
        if (_disposed || Program.IsIsolatedDataDir || _database.IsReadOnlyFallback)
        {
            return;
        }

        DateOnly today = DateOnly.FromDateTime(DateTime.Now);
        string todayIso = today.ToString("yyyy-MM-dd", CultureInfo.InvariantCulture);
        if (string.Equals(_settings.LastDailyBackupDateIso, todayIso, StringComparison.Ordinal))
        {
            return;
        }

        try
        {
            await CreateSnapshotNowAsync(isAutomatic: true).ConfigureAwait(false);
        }
        catch
        {
            // Non-fatal daily automatic snapshot failure.
        }
    }

    public async Task<DatabaseSnapshotInfo> CreateSnapshotNowAsync(
        bool isAutomatic = false,
        CancellationToken ct = default)
    {
        DateOnly today = DateOnly.FromDateTime(DateTime.Now);
        string? snapshotPath = await _database
            .CreateDailySnapshotAsync(today, DefaultSnapshotRetention, ct)
            .ConfigureAwait(false);
        if (string.IsNullOrWhiteSpace(snapshotPath) || !File.Exists(snapshotPath))
        {
            throw new IOException("未能创建数据库快照文件。");
        }

        var fi = new FileInfo(snapshotPath);
        var info = new DatabaseSnapshotInfo(
            FilePath: fi.FullName,
            FileName: fi.Name,
            CreatedUtc: new DateTimeOffset(fi.LastWriteTimeUtc, TimeSpan.Zero),
            SizeBytes: fi.Length);

        string todayIso = today.ToString("yyyy-MM-dd", CultureInfo.InvariantCulture);
        if (!Program.IsIsolatedDataDir &&
            !string.Equals(_settings.LastDailyBackupDateIso, todayIso, StringComparison.Ordinal))
        {
            _settings.LastDailyBackupDateIso = todayIso;
            try { _settingsStore.Save(_settings); } catch { }
        }

        try
        {
            SpikeEventRecord rec = await _database.InsertSpikeEventAsync(
                category: "backup",
                action: isAutomatic ? "daily_snapshot_auto" : "daily_snapshot_manual",
                summary: $"已创建数据库快照：{info.FileName}（{FormatFileSize(info.SizeBytes)}）",
                cancellationToken: ct).ConfigureAwait(false);
            _diagnostics.AddSpikeEvent(rec);
        }
        catch
        {
            // Secondary logging is best effort.
        }

        return info;
    }

    public IReadOnlyList<DatabaseSnapshotInfo> ListSnapshots() =>
        _database.ListDatabaseSnapshots();

    public async Task ExportJsonBackupAsync(string targetPath, CancellationToken ct = default)
    {
        string json = await _repository.ExportFullBackupJsonAsync(nowMs: null, cancellationToken: ct).ConfigureAwait(false);
        string tempPath = targetPath + ".tmp";
        await File.WriteAllTextAsync(tempPath, json, new UTF8Encoding(encoderShouldEmitUTF8Identifier: false), ct)
            .ConfigureAwait(false);
        File.Move(tempPath, targetPath, overwrite: true);
    }

    public async Task<(int AppliedCount, long ExportedAtMs)> ImportJsonBackupAsync(
        string sourcePath,
        CancellationToken ct = default)
    {
        string json = await File.ReadAllTextAsync(sourcePath, Encoding.UTF8, ct).ConfigureAwait(false);
        long exportedAtMs = 0;
        try
        {
            using var doc = System.Text.Json.JsonDocument.Parse(json);
            if (doc.RootElement.TryGetProperty("exportedAtMs", out var el) && el.TryGetInt64(out long ts))
            {
                exportedAtMs = ts;
            }
        }
        catch
        {
            // Let ImportBackupJsonAsync surface the definitive validation error.
        }

        MergeRemoteResult merge = await _repository.ImportBackupJsonAsync(json, nowMs: null, cancellationToken: ct).ConfigureAwait(false);

        try
        {
            SpikeEventRecord rec = await _database.InsertSpikeEventAsync(
                category: "backup",
                action: "json_backup_imported",
                summary: $"已导入 JSON 备份（合并 {merge.AppliedCount} 条记录）",
                cancellationToken: ct).ConfigureAwait(false);
            _diagnostics.AddSpikeEvent(rec);
        }
        catch { }

        return (merge.AppliedCount, exportedAtMs);
    }

    public async Task ExportCsvAsync(string targetPath, CancellationToken ct = default)
    {
        string csv = await _repository.ExportTasksCsvAsync(ct).ConfigureAwait(false);
        string tempPath = targetPath + ".tmp";
        // UTF-8 with BOM ensures Excel opens Chinese headers and titles without garbled encoding.
        await File.WriteAllTextAsync(tempPath, csv, new UTF8Encoding(encoderShouldEmitUTF8Identifier: true), ct)
            .ConfigureAwait(false);
        File.Move(tempPath, targetPath, overwrite: true);
    }

    public async Task ExportIcsAsync(string targetPath, int daysAhead = 60, CancellationToken ct = default)
    {
        string ics = await _repository.ExportUpcomingIcsAsync(daysAhead: daysAhead, nowMs: null, cancellationToken: ct).ConfigureAwait(false);
        string tempPath = targetPath + ".tmp";
        await File.WriteAllTextAsync(tempPath, ics, new UTF8Encoding(encoderShouldEmitUTF8Identifier: false), ct)
            .ConfigureAwait(false);
        File.Move(tempPath, targetPath, overwrite: true);
    }

    public static string FormatFileSize(long bytes)
    {
        if (bytes < 1024) return $"{bytes} B";
        if (bytes < 1024 * 1024) return $"{bytes / 1024.0:F1} KB";
        return $"{bytes / (1024.0 * 1024.0):F2} MB";
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        lock (_lock)
        {
            _dailyTimer?.Dispose();
            _dailyTimer = null;
        }
    }
}
