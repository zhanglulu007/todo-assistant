namespace TodoAssistant.Tests;

internal static class TestVectorPaths
{
    public static string GetVectorFilePath(string fileName)
    {
        string? repoRoot = FindRepoRoot(AppContext.BaseDirectory)
            ?? FindRepoRoot(Directory.GetCurrentDirectory());

        if (repoRoot is null)
        {
            throw new DirectoryNotFoundException(
                $"Could not locate repository root containing 'spec/vectors/{fileName}' from '{AppContext.BaseDirectory}'.");
        }

        string path = Path.Combine(repoRoot, "spec", "vectors", fileName);
        if (!File.Exists(path))
        {
            throw new FileNotFoundException($"Vector file not found: {path}", path);
        }

        return path;
    }

    public static long ParseIsoToUtcMs(string iso) =>
        DateTimeOffset.Parse(iso, System.Globalization.CultureInfo.InvariantCulture).ToUnixTimeMilliseconds();

    public static long? ParseNullableIsoToUtcMs(string? iso) =>
        string.IsNullOrWhiteSpace(iso) ? null : ParseIsoToUtcMs(iso);

    private static string? FindRepoRoot(string startDir)
    {
        var dir = new DirectoryInfo(startDir);
        while (dir is not null)
        {
            if (Directory.Exists(Path.Combine(dir.FullName, "spec", "vectors")))
            {
                return dir.FullName;
            }

            dir = dir.Parent;
        }

        return null;
    }
}
