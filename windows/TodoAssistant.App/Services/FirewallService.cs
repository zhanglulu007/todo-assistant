using System.Diagnostics;
using System.Runtime.InteropServices;

namespace TodoAssistant.App.Services;

public sealed record FirewallStatusSnapshot(
    bool TcpRuleExists,
    bool UdpRuleExists,
    string ActiveProfilesText,
    string SummaryText,
    string ProfileWarningText);

public sealed class FirewallService
{
    public const string TcpRuleName = "TodoAssistant LAN Sync (TCP)";
    public const string UdpRuleName = "TodoAssistant LAN Sync (UDP)";

    // NET_FW_PROFILE2_* bitmask values from HNetCfg.FwPolicy2
    private const int NetFwProfile2Domain = 1;
    private const int NetFwProfile2Private = 2;
    private const int NetFwProfile2Public = 4;

    public FirewallStatusSnapshot CheckStatus()
    {
        try
        {
            Type? fwType = Type.GetTypeFromProgID("HNetCfg.FwPolicy2");
            if (fwType is not null)
            {
                dynamic? policy = Activator.CreateInstance(fwType);
                if (policy is not null)
                {
                    try
                    {
                        bool tcpExists = false;
                        bool tcpAllowsPublic = false;
                        bool udpExists = false;

                        foreach (dynamic rule in policy.Rules)
                        {
                            try
                            {
                                string? name = rule.Name as string;
                                if (string.Equals(name, TcpRuleName, StringComparison.OrdinalIgnoreCase))
                                {
                                    bool enabled = rule.Enabled;
                                    int profiles = rule.Profiles;
                                    if (enabled)
                                    {
                                        tcpExists = true;
                                        tcpAllowsPublic = (profiles & NetFwProfile2Public) != 0;
                                    }
                                }
                                else if (string.Equals(name, UdpRuleName, StringComparison.OrdinalIgnoreCase))
                                {
                                    bool enabled = rule.Enabled;
                                    if (enabled)
                                    {
                                        udpExists = true;
                                    }
                                }
                            }
                            finally
                            {
                                Marshal.FinalReleaseComObject(rule);
                            }
                        }

                        int currentProfiles = policy.CurrentProfileTypes;
                        var profileNames = new List<string>();
                        if ((currentProfiles & NetFwProfile2Domain) != 0) profileNames.Add("Domain");
                        if ((currentProfiles & NetFwProfile2Private) != 0) profileNames.Add("Private");
                        if ((currentProfiles & NetFwProfile2Public) != 0) profileNames.Add("Public");

                        string activeProfilesText = profileNames.Count > 0 ? string.Join(", ", profileNames) : "Unknown";
                        string summary = (tcpExists, udpExists) switch
                        {
                            (true, true) => $"已放行 (TCP 52817 + UDP 52818)，当前活跃网络配置: {activeProfilesText}",
                            (true, false) => $"仅 TCP 52817 已放行，缺少 UDP 52818 规则 ({activeProfilesText})",
                            (false, true) => $"仅 UDP 52818 已放行，缺少 TCP 52817 规则 ({activeProfilesText})",
                            _ => $"未配置入站规则（当前活跃网络配置: {activeProfilesText}）"
                        };

                        string warning = string.Empty;
                        bool hasPublicProfile = (currentProfiles & NetFwProfile2Public) != 0;
                        if (hasPublicProfile && (!tcpExists || !tcpAllowsPublic))
                        {
                            warning = "提示：检测到当前有活跃网卡处于“公用 (Public)”网络配置。默认防火墙规则仅对“专用 (Private)”生效，请将家庭 Wi-Fi/以太网切换为“专用网络”，或为公用网络放行端口。";
                        }

                        return new FirewallStatusSnapshot(tcpExists, udpExists, activeProfilesText, summary, warning);
                    }
                    finally
                    {
                        Marshal.FinalReleaseComObject(policy);
                    }
                }
            }
        }
        catch
        {
            // Fallback to netsh below if COM query fails.
        }

        bool tcpNetsh = CheckRuleViaNetsh(TcpRuleName);
        bool udpNetsh = CheckRuleViaNetsh(UdpRuleName);
        string fallbackSummary = (tcpNetsh, udpNetsh) switch
        {
            (true, true) => "已放行 (TCP 52817 + UDP 52818)",
            (true, false) => "仅 TCP 52817 已放行，缺少 UDP 52818",
            (false, true) => "仅 UDP 52818 已放行，缺少 TCP 52817",
            _ => "未配置入站规则"
        };

        return new FirewallStatusSnapshot(tcpNetsh, udpNetsh, "Unknown", fallbackSummary, string.Empty);
    }

    public string? FindScriptPath()
    {
        string[] candidates =
        [
            Path.Combine(AppContext.BaseDirectory, "tools", "add-firewall-rule.ps1"),
            Path.GetFullPath(Path.Combine(AppContext.BaseDirectory, "..", "..", "..", "..", "tools", "add-firewall-rule.ps1")),
            Path.GetFullPath(Path.Combine(AppContext.BaseDirectory, "..", "..", "..", "..", "..", "tools", "add-firewall-rule.ps1"))
        ];

        return candidates.FirstOrDefault(File.Exists);
    }

    public async Task<(bool Launched, int? ExitCode, string Message)> RunAddFirewallRulesElevatedAsync(
        int tcpPort,
        int udpPort,
        string profile = "Private")
    {
        string? scriptPath = FindScriptPath();
        if (scriptPath is null)
        {
            return (false, null, "找不到 tools/add-firewall-rule.ps1 脚本文件。");
        }

        var psi = new ProcessStartInfo
        {
            FileName = "powershell.exe",
            Arguments = $"-NoProfile -ExecutionPolicy Bypass -File \"{scriptPath}\" -TcpPort {tcpPort} -UdpPort {udpPort} -Profile \"{profile}\"",
            UseShellExecute = true,
            Verb = "runas",
            WindowStyle = ProcessWindowStyle.Normal
        };

        try
        {
            using Process? proc = Process.Start(psi);
            if (proc is null)
            {
                return (false, null, "无法启动提权 PowerShell 进程。");
            }

            await proc.WaitForExitAsync().ConfigureAwait(false);
            return proc.ExitCode == 0
                ? (true, 0, "防火墙规则已成功更新。")
                : (true, proc.ExitCode, $"脚本已退出，退出码: {proc.ExitCode}");
        }
        catch (System.ComponentModel.Win32Exception ex) when (ex.NativeErrorCode == 1223)
        {
            // ERROR_CANCELLED: user declined UAC prompt
            return (false, null, "已取消 UAC 提权操作。");
        }
        catch (Exception ex)
        {
            return (false, null, $"执行防火墙脚本失败: {ex.Message}");
        }
    }

    private static bool CheckRuleViaNetsh(string ruleName)
    {
        try
        {
            var psi = new ProcessStartInfo
            {
                FileName = "netsh.exe",
                Arguments = $"advfirewall firewall show rule name=\"{ruleName}\"",
                UseShellExecute = false,
                RedirectStandardOutput = true,
                RedirectStandardError = true,
                CreateNoWindow = true
            };

            using Process? proc = Process.Start(psi);
            if (proc is null)
            {
                return false;
            }

            proc.WaitForExit(3000);
            return proc.ExitCode == 0;
        }
        catch
        {
            return false;
        }
    }
}
