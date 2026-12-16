using System.Collections.Concurrent;
using System.Globalization;
using System.Text;
using Microsoft.Extensions.Logging;

namespace TodoAssistant.App.Services;

/// <summary>
/// E-08: Lightweight rolling file logger writing to &lt;dataDir&gt;/logs/app-YYYYMMDD.log
/// (5 MB per file, max 5 retained files, Information default, runtime-switchable to Debug).
/// </summary>
public sealed class RollingFileLoggerProvider : ILoggerProvider
{
    private const long MaxFileSizeBytes = 5L * 1024 * 1024;
    private const int MaxRetainedFiles = 5;

    private readonly string _logsDirectory;
    private readonly Lock _fileLock = new();
    private readonly ConcurrentDictionary<string, RollingFileLogger> _loggers = new(StringComparer.Ordinal);
    private volatile int _minLevel = (int)LogLevel.Information;
    private volatile bool _disposed;
    private string _lastDateStamp = string.Empty;

    public string LogsDirectory => _logsDirectory;

    public LogLevel MinimumLevel
    {
        get => (LogLevel)_minLevel;
        set => _minLevel = (int)value;
    }

    public bool IsDebugEnabled
    {
        get => MinimumLevel <= LogLevel.Debug;
        set => MinimumLevel = value ? LogLevel.Debug : LogLevel.Information;
    }

    public RollingFileLoggerProvider(string logsDirectory)
    {
        _logsDirectory = logsDirectory;
        try
        {
            Directory.CreateDirectory(_logsDirectory);
            PruneOldFilesUnsafe();
        }
        catch
        {
            // Never crash startup if logs directory cannot be created.
        }
    }

    public ILogger CreateLogger(string categoryName) =>
        _loggers.GetOrAdd(categoryName, name => new RollingFileLogger(this, name));

    internal void WriteLine(LogLevel level, string category, string message, Exception? exception)
    {
        if (_disposed || (int)level < _minLevel || level == LogLevel.None)
        {
            return;
        }

        string shortCat = category.LastIndexOf('.') is int idx && idx >= 0
            ? category[(idx + 1)..]
            : category;
        string levelTag = level switch
        {
            LogLevel.Trace => "TRC",
            LogLevel.Debug => "DBG",
            LogLevel.Information => "INF",
            LogLevel.Warning => "WRN",
            LogLevel.Error => "ERR",
            LogLevel.Critical => "CRT",
            _ => "LOG"
        };

        var sb = new StringBuilder(160);
        sb.Append(DateTimeOffset.Now.ToString("yyyy-MM-dd HH:mm:ss.fff zzz", CultureInfo.InvariantCulture));
        sb.Append(" [").Append(levelTag).Append("] ");
        sb.Append(shortCat).Append(": ").Append(message);
        if (exception is not null)
        {
            sb.AppendLine().Append(exception);
        }

        sb.AppendLine();
        string line = sb.ToString();

        lock (_fileLock)
        {
            if (_disposed)
            {
                return;
            }

            try
            {
                Directory.CreateDirectory(_logsDirectory);
                DateTime nowLocal = DateTime.Now;
                string dateStamp = nowLocal.ToString("yyyyMMdd", CultureInfo.InvariantCulture);
                string path = Path.Combine(_logsDirectory, $"app-{dateStamp}.log");
                bool dateChanged = !string.Equals(_lastDateStamp, dateStamp, StringComparison.Ordinal);

                if (File.Exists(path) && new FileInfo(path).Length >= MaxFileSizeBytes)
                {
                    string rolled = Path.Combine(
                        _logsDirectory,
                        $"app-{dateStamp}-{nowLocal.ToString("HHmmss", CultureInfo.InvariantCulture)}.log");
                    File.Move(path, rolled, overwrite: true);
                    PruneOldFilesUnsafe();
                }

                File.AppendAllText(path, line, Encoding.UTF8);

                if (dateChanged)
                {
                    _lastDateStamp = dateStamp;
                    PruneOldFilesUnsafe();
                }
            }
            catch
            {
                // File logging must never throw back into app logic.
            }
        }
    }

    private void PruneOldFilesUnsafe()
    {
        try
        {
            if (!Directory.Exists(_logsDirectory))
            {
                return;
            }

            List<FileInfo> files = new DirectoryInfo(_logsDirectory)
                .GetFiles("app-*.log")
                .OrderByDescending(f => f.LastWriteTimeUtc)
                .ToList();

            for (int i = MaxRetainedFiles; i < files.Count; i++)
            {
                try
                {
                    files[i].Delete();
                }
                catch
                {
                    // Ignore locked file deletion errors.
                }
            }
        }
        catch
        {
            // Best-effort log pruning.
        }
    }

    public void Dispose()
    {
        _disposed = true;
        _loggers.Clear();
    }

    private sealed class RollingFileLogger(RollingFileLoggerProvider provider, string category) : ILogger
    {
        public IDisposable? BeginScope<TState>(TState state) where TState : notnull => null;

        public bool IsEnabled(LogLevel logLevel) =>
            logLevel != LogLevel.None && logLevel >= provider.MinimumLevel;

        public void Log<TState>(
            LogLevel logLevel,
            EventId eventId,
            TState state,
            Exception? exception,
            Func<TState, Exception?, string> formatter)
        {
            if (!IsEnabled(logLevel))
            {
                return;
            }

            string msg = formatter(state, exception);
            provider.WriteLine(logLevel, category, msg, exception);
        }
    }
}
