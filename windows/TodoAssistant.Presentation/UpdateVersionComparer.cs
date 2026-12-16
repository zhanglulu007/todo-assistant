using System.Text.Json;

namespace TodoAssistant.Presentation;

public sealed record LatestReleaseInfo(
    string TagName,
    string HtmlUrl,
    string Name,
    string Body,
    string? PublishedAt);

/// <summary>
/// F-17: Pure .NET SemVer comparison and GitHub Releases JSON parser for read-only update checks.
/// </summary>
public static class UpdateVersionComparer
{
    public static bool TryParseVersion(
        string? raw,
        out (int Major, int Minor, int Patch) version,
        out bool isPreRelease)
    {
        version = default;
        isPreRelease = false;

        if (string.IsNullOrWhiteSpace(raw))
        {
            return false;
        }

        string s = raw.Trim();
        if (s.StartsWith('v') || s.StartsWith('V'))
        {
            s = s[1..];
        }

        int plusIdx = s.IndexOf('+');
        if (plusIdx >= 0)
        {
            s = s[..plusIdx];
        }

        int dashIdx = s.IndexOf('-');
        if (dashIdx >= 0)
        {
            isPreRelease = true;
            s = s[..dashIdx];
        }

        string[] parts = s.Split('.', StringSplitOptions.RemoveEmptyEntries);
        if (parts.Length < 2 || parts.Length > 4)
        {
            return false;
        }

        if (!int.TryParse(parts[0], out int major) || major < 0 ||
            !int.TryParse(parts[1], out int minor) || minor < 0)
        {
            return false;
        }

        int patch = 0;
        if (parts.Length >= 3 && (!int.TryParse(parts[2], out patch) || patch < 0))
        {
            return false;
        }

        version = (major, minor, patch);
        return true;
    }

    public static bool IsNewerVersion(string? currentVersion, string? latestTag)
    {
        if (!TryParseVersion(currentVersion, out var cur, out bool curPre) ||
            !TryParseVersion(latestTag, out var latest, out bool latestPre))
        {
            return false;
        }

        if (latest.Major != cur.Major) return latest.Major > cur.Major;
        if (latest.Minor != cur.Minor) return latest.Minor > cur.Minor;
        if (latest.Patch != cur.Patch) return latest.Patch > cur.Patch;

        // Same Major.Minor.Patch: stable release is newer than a pre-release build.
        return curPre && !latestPre;
    }

    public static bool TryParseGitHubReleaseJson(string? json, out LatestReleaseInfo? info)
    {
        info = null;
        if (string.IsNullOrWhiteSpace(json))
        {
            return false;
        }

        try
        {
            using JsonDocument doc = JsonDocument.Parse(json);
            JsonElement root = doc.RootElement;
            if (root.ValueKind != JsonValueKind.Object)
            {
                return false;
            }

            if (root.TryGetProperty("draft", out JsonElement draftEl) && draftEl.ValueKind == JsonValueKind.True)
            {
                return false;
            }

            if (root.TryGetProperty("prerelease", out JsonElement preEl) && preEl.ValueKind == JsonValueKind.True)
            {
                return false;
            }

            string? tagName = root.TryGetProperty("tag_name", out JsonElement tagEl) && tagEl.ValueKind == JsonValueKind.String
                ? tagEl.GetString()?.Trim()
                : null;
            string? htmlUrl = root.TryGetProperty("html_url", out JsonElement urlEl) && urlEl.ValueKind == JsonValueKind.String
                ? urlEl.GetString()?.Trim()
                : null;

            if (string.IsNullOrWhiteSpace(tagName) || string.IsNullOrWhiteSpace(htmlUrl))
            {
                return false;
            }

            if (!Uri.TryCreate(htmlUrl, UriKind.Absolute, out Uri? uri) ||
                !string.Equals(uri.Scheme, Uri.UriSchemeHttps, StringComparison.OrdinalIgnoreCase))
            {
                return false;
            }

            string name = root.TryGetProperty("name", out JsonElement nameEl) && nameEl.ValueKind == JsonValueKind.String
                ? (nameEl.GetString()?.Trim() ?? tagName)
                : tagName;
            string body = root.TryGetProperty("body", out JsonElement bodyEl) && bodyEl.ValueKind == JsonValueKind.String
                ? (bodyEl.GetString()?.Trim() ?? string.Empty)
                : string.Empty;
            string? publishedAt = root.TryGetProperty("published_at", out JsonElement pubEl) && pubEl.ValueKind == JsonValueKind.String
                ? pubEl.GetString()?.Trim()
                : null;

            info = new LatestReleaseInfo(tagName, htmlUrl, name, body, publishedAt);
            return true;
        }
        catch
        {
            return false;
        }
    }
}
