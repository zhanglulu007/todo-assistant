using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;

namespace TodoAssistant.Core.Diagnostics;

public sealed record LanAddressInfo(
    string InterfaceName,
    string Description,
    string IpAddress,
    string InterfaceType,
    bool IsPreferredLan);

public sealed record HttpRequestLogEntry(
    DateTimeOffset Timestamp,
    string RemoteIp,
    string Method,
    string Path,
    int StatusCode,
    long ElapsedMs)
{
    public string TimestampText => Timestamp.ToLocalTime().ToString("HH:mm:ss.fff");
}

public static class NetworkInfoHelper
{
    private static readonly string[] VirtualKeywords =
    [
        "vmware", "virtual", "vbox", "hyper-v", "vethernet", "vpn", "tun", "tap", "tailscale", "zerotier", "wsl", "loopback"
    ];

    public static IReadOnlyList<LanAddressInfo> GetActiveIpv4Addresses()
    {
        var list = new List<LanAddressInfo>();

        foreach (NetworkInterface ni in NetworkInterface.GetAllNetworkInterfaces())
        {
            if (ni.OperationalStatus != OperationalStatus.Up)
            {
                continue;
            }

            if (ni.NetworkInterfaceType is NetworkInterfaceType.Loopback or NetworkInterfaceType.Tunnel)
            {
                continue;
            }

            IPInterfaceProperties ipProps;
            try
            {
                ipProps = ni.GetIPProperties();
            }
            catch (NetworkInformationException)
            {
                continue;
            }

            bool hasGateway = ipProps.GatewayAddresses.Any(g =>
                g.Address.AddressFamily == AddressFamily.InterNetwork &&
                !IPAddress.Any.Equals(g.Address));

            bool looksVirtual = IsLikelyVirtualAdapter(ni.Name, ni.Description);

            foreach (UnicastIPAddressInformation unicast in ipProps.UnicastAddresses)
            {
                if (unicast.Address.AddressFamily != AddressFamily.InterNetwork)
                {
                    continue;
                }

                if (IPAddress.IsLoopback(unicast.Address))
                {
                    continue;
                }

                byte[] bytes = unicast.Address.GetAddressBytes();
                // Skip APIPA (169.254.x.x)
                if (bytes[0] == 169 && bytes[1] == 254)
                {
                    continue;
                }

                bool isRfc1918 = bytes[0] == 10
                    || (bytes[0] == 172 && bytes[1] >= 16 && bytes[1] <= 31)
                    || (bytes[0] == 192 && bytes[1] == 168);

                bool isPreferredLan = isRfc1918 && hasGateway && !looksVirtual;

                list.Add(new LanAddressInfo(
                    InterfaceName: ni.Name,
                    Description: ni.Description,
                    IpAddress: unicast.Address.ToString(),
                    InterfaceType: ni.NetworkInterfaceType.ToString(),
                    IsPreferredLan: isPreferredLan));
            }
        }

        return list
            .OrderByDescending(x => x.IsPreferredLan)
            .ThenBy(x => x.IpAddress, StringComparer.Ordinal)
            .ToArray();
    }

    /// <summary>
    /// Computes directed IPv4 subnet broadcast addresses for active non-loopback interfaces,
    /// always including 255.255.255.255.
    /// </summary>
    public static IReadOnlyList<IPAddress> GetBroadcastTargets()
    {
        var seen = new HashSet<string>(StringComparer.Ordinal);
        var targets = new List<IPAddress>();

        void AddTarget(IPAddress addr)
        {
            string s = addr.ToString();
            if (seen.Add(s))
            {
                targets.Add(addr);
            }
        }

        AddTarget(IPAddress.Broadcast);

        foreach (NetworkInterface ni in NetworkInterface.GetAllNetworkInterfaces())
        {
            if (ni.OperationalStatus != OperationalStatus.Up)
            {
                continue;
            }

            if (ni.NetworkInterfaceType is NetworkInterfaceType.Loopback or NetworkInterfaceType.Tunnel)
            {
                continue;
            }

            IPInterfaceProperties ipProps;
            try
            {
                ipProps = ni.GetIPProperties();
            }
            catch (NetworkInformationException)
            {
                continue;
            }

            foreach (UnicastIPAddressInformation unicast in ipProps.UnicastAddresses)
            {
                if (unicast.Address.AddressFamily != AddressFamily.InterNetwork ||
                    IPAddress.IsLoopback(unicast.Address) ||
                    unicast.IPv4Mask is null)
                {
                    continue;
                }

                byte[] ipBytes = unicast.Address.GetAddressBytes();
                if (ipBytes[0] == 169 && ipBytes[1] == 254)
                {
                    continue;
                }

                byte[] maskBytes = unicast.IPv4Mask.GetAddressBytes();
                if (maskBytes.Length != 4)
                {
                    continue;
                }

                byte[] broadcastBytes = new byte[4];
                for (int i = 0; i < 4; i++)
                {
                    broadcastBytes[i] = (byte)(ipBytes[i] | ~maskBytes[i]);
                }

                AddTarget(new IPAddress(broadcastBytes));
            }
        }

        return targets;
    }

    private static bool IsLikelyVirtualAdapter(string name, string description)
    {
        foreach (string kw in VirtualKeywords)
        {
            if (name.Contains(kw, StringComparison.OrdinalIgnoreCase) ||
                description.Contains(kw, StringComparison.OrdinalIgnoreCase))
            {
                return true;
            }
        }

        return false;
    }
}
