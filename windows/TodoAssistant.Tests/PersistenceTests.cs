using TodoAssistant.Core.Data;
using TodoAssistant.Core.Settings;
using Xunit;

namespace TodoAssistant.Tests;

public sealed class PersistenceTests : IDisposable
{
    private readonly string _tempDir;

    public PersistenceTests()
    {
        _tempDir = Path.Combine(Path.GetTempPath(), $"TodoAssistantTests_{Guid.NewGuid():N}");
        Directory.CreateDirectory(_tempDir);
    }

    [Fact]
    public void SettingsStore_GeneratesStableDeviceIdOnce()
    {
        var store = new SettingsStore(_tempDir);

        AppSettings first = store.LoadOrCreate();
        Assert.False(string.IsNullOrWhiteSpace(first.DeviceId));
        Assert.True(Guid.TryParse(first.DeviceId, out Guid parsed));
        Assert.Equal(7, parsed.Version);
        Assert.Equal(52817, first.SyncPort);

        AppSettings second = store.LoadOrCreate();
        Assert.Equal(first.DeviceId, second.DeviceId);
        Assert.Equal(first.DeviceName, second.DeviceName);
        Assert.Equal("system", second.ThemeMode);
    }

    [Fact]
    public void SettingsStore_PersistsAndNormalizesThemeMode()
    {
        var store = new SettingsStore(_tempDir);
        AppSettings settings = store.LoadOrCreate();
        Assert.Equal("system", settings.ThemeMode);

        settings.ThemeMode = "dark";
        store.Save(settings);
        Assert.Equal("dark", store.LoadOrCreate().ThemeMode);

        settings.ThemeMode = "LIGHT";
        store.Save(settings);
        Assert.Equal("light", store.LoadOrCreate().ThemeMode);

        settings.ThemeMode = "invalid_value";
        store.Save(settings);
        Assert.Equal("system", store.LoadOrCreate().ThemeMode);
    }

    [Fact]
    public async Task AppDatabase_InitializesWalAndPersistsSpikeEvents()
    {
        string dbPath = Path.Combine(_tempDir, "todoassistant.db");
        var db = new AppDatabase(dbPath);

        await db.InitializeAsync();

        string journalMode = await db.GetJournalModeAsync();
        Assert.Equal("wal", journalMode.ToLowerInvariant());

        SpikeEventRecord inserted = await db.InsertSpikeEventAsync(
            category: "notification",
            action: "sent",
            summary: "发送测试提醒",
            reminderId: "0192f0c4-6f1e-7c3a-9b2d-4a5e6f708192",
            details: "unit test");

        Assert.True(inserted.Id > 0);

        IReadOnlyList<SpikeEventRecord> recent = await db.GetRecentSpikeEventsAsync();
        Assert.Single(recent);
        Assert.Equal("notification", recent[0].Category);
        Assert.Equal("sent", recent[0].Action);
        Assert.Equal("0192f0c4-6f1e-7c3a-9b2d-4a5e6f708192", recent[0].ReminderId);
    }

    public void Dispose()
    {
        Microsoft.Data.Sqlite.SqliteConnection.ClearAllPools();
        try
        {
            if (Directory.Exists(_tempDir))
            {
                Directory.Delete(_tempDir, recursive: true);
            }
        }
        catch (IOException)
        {
            // Ignore transient file lock cleanup in temp dir.
        }
    }
}
