namespace TodoAssistant.Presentation;

/// <summary>
/// I-24 / F-31: Pure .NET representation and parser for Win32 global hotkeys (e.g. "Alt+Shift+Space", "Ctrl+Alt+Q").
/// Ensures at least one modifier key is present and formats consistently across UI surfaces.
/// </summary>
public sealed record HotkeySpec(
    bool Ctrl,
    bool Alt,
    bool Shift,
    bool Win,
    uint VirtualKeyCode,
    string KeyName)
{
    public const uint ModAlt = 0x0001;
    public const uint ModControl = 0x0002;
    public const uint ModShift = 0x0004;
    public const uint ModWin = 0x0008;
    public const uint ModNoRepeat = 0x4000;

    public static HotkeySpec Default { get; } = new(false, true, true, false, 0x20, "Space");

    public uint Win32Modifiers =>
        (Ctrl ? ModControl : 0u) |
        (Alt ? ModAlt : 0u) |
        (Shift ? ModShift : 0u) |
        (Win ? ModWin : 0u) |
        ModNoRepeat;

    public bool HasAnyModifier => Ctrl || Alt || Shift || Win;

    public string ToCanonicalString()
    {
        var parts = new List<string>(5);
        if (Ctrl) parts.Add("Ctrl");
        if (Alt) parts.Add("Alt");
        if (Shift) parts.Add("Shift");
        if (Win) parts.Add("Win");
        parts.Add(KeyName);
        return string.Join("+", parts);
    }

    public string ToDisplayString()
    {
        var parts = new List<string>(5);
        if (Ctrl) parts.Add("Ctrl");
        if (Alt) parts.Add("Alt");
        if (Shift) parts.Add("Shift");
        if (Win) parts.Add("Win");
        parts.Add(KeyName);
        return string.Join(" + ", parts);
    }

    public static bool TryParse(string? raw, out HotkeySpec spec)
    {
        spec = Default;
        if (string.IsNullOrWhiteSpace(raw))
        {
            return false;
        }

        string[] tokens = raw.Split('+', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries);
        if (tokens.Length < 2)
        {
            return false;
        }

        bool ctrl = false, alt = false, shift = false, win = false;
        uint vk = 0;
        string? keyName = null;

        foreach (string token in tokens)
        {
            string upper = token.ToUpperInvariant();
            switch (upper)
            {
                case "CTRL":
                case "CONTROL":
                    ctrl = true;
                    break;
                case "ALT":
                case "MENU":
                    alt = true;
                    break;
                case "SHIFT":
                    shift = true;
                    break;
                case "WIN":
                case "WINDOWS":
                    win = true;
                    break;
                default:
                    if (vk != 0 || !TryMapKeyNameToVk(upper, out vk, out keyName))
                    {
                        return false;
                    }
                    break;
            }
        }

        if (!(ctrl || alt || shift || win) || vk == 0 || string.IsNullOrEmpty(keyName))
        {
            return false;
        }

        spec = new HotkeySpec(ctrl, alt, shift, win, vk, keyName);
        return true;
    }

    public static bool TryFromVirtualKey(bool ctrl, bool alt, bool shift, bool win, uint vk, out HotkeySpec spec)
    {
        spec = Default;
        if (!(ctrl || alt || shift || win))
        {
            return false;
        }

        if (!TryMapVkToKeyName(vk, out string keyName))
        {
            return false;
        }

        spec = new HotkeySpec(ctrl, alt, shift, win, vk, keyName);
        return true;
    }

    private static bool TryMapKeyNameToVk(string upper, out uint vk, out string canonicalName)
    {
        vk = 0;
        canonicalName = string.Empty;

        if (upper.Length == 1)
        {
            char ch = upper[0];
            if (ch is >= 'A' and <= 'Z')
            {
                vk = ch;
                canonicalName = upper;
                return true;
            }

            if (ch is >= '0' and <= '9')
            {
                vk = ch;
                canonicalName = upper;
                return true;
            }
        }

        if (upper.StartsWith('F') && int.TryParse(upper[1..], out int fNum) && fNum is >= 1 and <= 12)
        {
            vk = (uint)(0x70 + (fNum - 1));
            canonicalName = $"F{fNum}";
            return true;
        }

        switch (upper)
        {
            case "SPACE":
                vk = 0x20;
                canonicalName = "Space";
                return true;
            case "ENTER":
            case "RETURN":
                vk = 0x0D;
                canonicalName = "Enter";
                return true;
            case "TAB":
                vk = 0x09;
                canonicalName = "Tab";
                return true;
            case "INSERT":
                vk = 0x2D;
                canonicalName = "Insert";
                return true;
            case "HOME":
                vk = 0x24;
                canonicalName = "Home";
                return true;
            case "END":
                vk = 0x23;
                canonicalName = "End";
                return true;
            case "OEM3":
            case "`":
            case "GRAVE":
                vk = 0xC0;
                canonicalName = "`";
                return true;
            default:
                return false;
        }
    }

    private static bool TryMapVkToKeyName(uint vk, out string canonicalName)
    {
        canonicalName = string.Empty;
        if (vk is >= 'A' and <= 'Z')
        {
            canonicalName = ((char)vk).ToString();
            return true;
        }

        if (vk is >= '0' and <= '9')
        {
            canonicalName = ((char)vk).ToString();
            return true;
        }

        if (vk is >= 0x70 and <= 0x7B)
        {
            canonicalName = $"F{vk - 0x70 + 1}";
            return true;
        }

        switch (vk)
        {
            case 0x20:
                canonicalName = "Space";
                return true;
            case 0x2D:
                canonicalName = "Insert";
                return true;
            case 0x24:
                canonicalName = "Home";
                return true;
            case 0x23:
                canonicalName = "End";
                return true;
            case 0xC0:
                canonicalName = "`";
                return true;
            default:
                return false;
        }
    }
}
