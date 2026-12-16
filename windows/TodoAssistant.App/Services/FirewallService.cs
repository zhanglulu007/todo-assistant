using System.Diagnostics;
using System.Globalization;
using System.Runtime.InteropServices;

namespace TodoAssistant.App.Services;

public sealed record FirewallStatusSnapshot(
    bool TcpRuleExists,
    bool UdpRuleExists,
    string ActiveProfilesText,
    string SummaryText,
    string ProfileWarningText);

/// <summary>
/// S-37: Verifies inbound allow Windows Defender Firewall rules matching protocol, port, direction,
/// action, enabled flag, and active network profiles, and elevates tools/add-firewall-rule.ps1 with -Program.
/// </summary>
public sealed class FirewallService
{
    public const string TcpRuleName = "TodoAssistant LAN Sync (TCP)";
    public const string UdpRuleName = "TodoAssistant LAN Sync (UDP)";

    // NET_FW_PROFILE2_* bitmask values from HNetCfg.FwPolicy2
    private const int NetFwProfile2Domain = 1;
    private const int NetFwProfile2Private = 2;
    private const int NetFwProfile2Public = 4;

    // NET_FW_RULE_DIRECTION_IN = 1, NET_FW_ACTION_ALLOW = 1, IP_PROTOCOL_TCP = 6, IP_PROTOCOL_UDP = 17
    private const int DirectionInbound = 1;
    private const int ActionAllow = 1;
    private const int ProtocolTcp = 6;
    private const int ProtocolUdp = 17;

    public FirewallStatusSnapshot CheckStatus(int expectedTcpPort = 52817, int expectedUdpPort = 52818, bool usedFallbackPort = false, int preferredPort = 52817)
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
                        bool tcpAllowsDomain = false;
                        bool tcpAllowsPrivate = false;
                        bool tcpAllowsPublic = false;
                        bool udpExists = false;
                        bool tcpPathMismatch = false;
                        bool udpPathMismatch = false;
                        string? currentExePath = NormalizeProgramPath(Environment.ProcessPath);

                        foreach (dynamic rule in policy.Rules)
                        {
                            try
                            {
                                string? name = rule.Name as string;
                                bool enabled = rule.Enabled;
                                if (!enabled)
                                {
                                    continue;
                                }

                                int direction = rule.Direction;
                                int action = rule.Action;
                                if (direction != DirectionInbound || action != ActionAllow)
                                {
                                    continue;
                                }

                                int protocol = rule.Protocol;
                                string? localPorts = rule.LocalPorts as string;
                                int profiles = rule.Profiles;
                                string? appName = rule.ApplicationName as string;
                                bool appMatches = ProgramPathMatches(appName, currentExePath);

                                if (string.Equals(name, TcpRuleName, StringComparison.OrdinalIgnoreCase) &&
                                    protocol == ProtocolTcp &&
                                    PortListContains(localPorts, expectedTcpPort))
                                {
                                    if (!appMatches)
                                    {
                                        tcpPathMismatch = true;
                                        continue;
                                    }

                                    tcpExists = true;
                                    if ((profiles & NetFwProfile2Domain) != 0)
                                    {
                                        tcpAllowsDomain = true;
                                    }

                                    if ((profiles & NetFwProfile2Private) != 0)
                                    {
                                        tcpAllowsPrivate = true;
                                    }

                                    if ((profiles & NetFwProfile2Public) != 0)
                                    {
                                        tcpAllowsPublic = true;
                                    }
                                }
                                else if (string.Equals(name, UdpRuleName, StringComparison.OrdinalIgnoreCase) &&
                                         protocol == ProtocolUdp &&
                                         PortListContains(localPorts, expectedUdpPort))
                                {
                                    if (!appMatches)
                                    {
                                        udpPathMismatch = true;
                                        continue;
                                    }

                                    udpExists = true;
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
                            (true, true) => $"已放行 (TCP {expectedTcpPort} + UDP {expectedUdpPort})，当前活跃网络配置: {activeProfilesText}",
                            (true, false) => $"仅 TCP {expectedTcpPort} 已放行，缺少 UDP {expectedUdpPort} 入站规则 ({activeProfilesText})",
                            (false, true) => $"仅 UDP {expectedUdpPort} 已放行，缺少 TCP {expectedTcpPort} 入站规则 ({activeProfilesText})",
                            _ => $"未配置入站规则（期望 TCP {expectedTcpPort} / UDP {expectedUdpPort}，当前活跃配置: {activeProfilesText}）"
                        };

                        var warnings = new List<string>();
                        if (usedFallbackPort)
                        {
                            warnings.Add($"同步端口 {preferredPort} 被占用，当前已回退到临时端口 {expectedTcpPort}；若手机端无法连接，请重新配置防火墙或释放端口 {preferredPort}。");
                        }

                        if ((!tcpExists && tcpPathMismatch) || (!udpExists && udpPathMismatch))
                        {
                            warnings.Add("检测到防火墙入站规则绑定的程序路径与当前应用位置不一致，请点击「自动配置防火墙规则」刷新规则。");
                        }

                        bool hasDomainProfile = (currentProfiles & NetFwProfile2Domain) != 0;
                        bool hasPrivateProfile = (currentProfiles & NetFwProfile2Private) != 0;
                        bool hasPublicProfile = (currentProfiles & NetFwProfile2Public) != 0;

                        if (hasDomainProfile && (!tcpExists || !tcpAllowsDomain))
                        {
                            warnings.Add("检测到当前处于“域 (Domain)”网络配置，但防火墙规则未放行域网络；若手机端无法连接，请为域网络放行同步端口。");
                        }

                        if (hasPrivateProfile && tcpExists && !tcpAllowsPrivate)
                        {
                            warnings.Add("检测到当前处于“专用 (Private)”网络配置，但现有防火墙规则未勾选专用网络。");
                        }

                        if (hasPublicProfile && (!tcpExists || !tcpAllowsPublic))
                        {
                            warnings.Add("检测到当前有活跃网卡处于“公用 (Public)”网络配置。默认防火墙规则仅对“专用 (Private)”生效，请将家庭 Wi-Fi/以太网切换为“专用网络”，或为公用网络放行端口。");
                        }

                        return new FirewallStatusSnapshot(tcpExists, udpExists, activeProfilesText, summary, string.Join(" ", warnings));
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

        bool tcpNetsh = CheckRuleViaNetsh(TcpRuleName, expectedTcpPort);
        bool udpNetsh = CheckRuleViaNetsh(UdpRuleName, expectedUdpPort);
        string fallbackSummary = (tcpNetsh, udpNetsh) switch
        {
            (true, true) => $"已放行 (TCP {expectedTcpPort} + UDP {expectedUdpPort})",
            (true, false) => $"仅 TCP {expectedTcpPort} 已放行，缺少 UDP {expectedUdpPort}",
            (false, true) => $"仅 UDP {expectedUdpPort} 已放行，缺少 TCP {expectedTcpPort}",
            _ => "未配置入站规则"
        };

        string fallbackWarn = usedFallbackPort
            ? $"同步端口 {preferredPort} 被占用，当前已回退到临时端口 {expectedTcpPort}。"
            : string.Empty;

        return new FirewallStatusSnapshot(tcpNetsh, udpNetsh, "Unknown", fallbackSummary, fallbackWarn);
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

        string programArg = !string.IsNullOrWhiteSpace(Environment.ProcessPath) && File.Exists(Environment.ProcessPath)
            ? $" -Program \"{Environment.ProcessPath}\""
            : string.Empty;

        var psi = new ProcessStartInfo
        {
            FileName = "powershell.exe",
            Arguments = $"-NoProfile -ExecutionPolicy Bypass -File \"{scriptPath}\" -TcpPort {tcpPort} -UdpPort {udpPort} -Profile \"{profile}\"{programArg}",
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
            return (false, null, "已取消 UAC 提权操作。");
        }
        catch (Exception ex)
        {
            return (false, null, $"执行防火墙脚本失败: {ex.Message}");
        }
    }

    private static string? NormalizeProgramPath(string? rawPath)
    {
        if (string.IsNullOrWhiteSpace(rawPath))
        {
            return null;
        }

        try
        {
            string expanded = Environment.ExpandEnvironmentVariables(rawPath.Trim().Trim('"'));
            return Path.GetFullPath(expanded);
        }
        catch
        {
            return rawPath.Trim().Trim('"');
        }
    }

    private static bool ProgramPathMatches(string? ruleApplicationName, string? currentExePath)
    {
        // Port-only rule (no specific ApplicationName) applies to any executable.
        if (string.IsNullOrWhiteSpace(ruleApplicationName) || string.IsNullOrWhiteSpace(currentExePath))
        {
            return true;
        }

        string? normalizedRule = NormalizeProgramPath(ruleApplicationName);
        return string.Equals(normalizedRule, currentExePath, StringComparison.OrdinalIgnoreCase);
    }

    private static bool PortListContains(string? localPorts, int port)
    {
        if (string.IsNullOrWhiteSpace(localPorts))
        {
            return false;
        }

        string trimmed = localPorts.Trim();
        if (trimmed.Equals("*", StringComparison.Ordinal) ||
            trimmed.Equals("Any", StringComparison.OrdinalIgnoreCase))
        {
            return true;
        }

        string target = port.ToString(CultureInfo.InvariantCulture);
        foreach (string token in trimmed.Split(',', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries))
        {
            if (token.Equals(target, StringComparison.Ordinal))
            {
                return true;
            }

            int dash = token.IndexOf('-');
            if (dash > 0 &&
                int.TryParse(token[..dash], NumberStyles.Integer, CultureInfo.InvariantCulture, out int low) &&
                int.TryParse(token[(dash + 1)..], NumberStyles.Integer, CultureInfo.InvariantCulture, out int high) &&
                port >= low && port <= high)
            {
                return true;
            }
        }

        return false;
    }

    private static bool CheckRuleViaNetsh(string ruleName, int expectedPort)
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

            string output = proc.StandardOutput.ReadToEnd();
            proc.WaitForExit(3000);
            return proc.ExitCode == 0 &&
                   output.Contains(expectedPort.ToString(CultureInfo.InvariantCulture), StringComparison.Ordinal);
        }
        catch
        {
            return false;
        }
    }
}
