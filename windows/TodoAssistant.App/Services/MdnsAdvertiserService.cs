using System.Net;
using System.Net.NetworkInformation;
using System.Runtime.InteropServices;
using Makaretu.Dns;
using Microsoft.Extensions.Logging;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Diagnostics;
using TodoAssistant.Core.Protocol;

namespace TodoAssistant.App.Services;

/// <summary>
/// Advertises _todoassist._tcp.local. via mDNS / DNS-SD.
/// Attempts native Win32 DnsServiceRegister first; automatically falls back to
/// Makaretu.Dns.Multicast.New if native registration fails.
/// </summary>
public sealed class MdnsAdvertiserService : IAsyncDisposable
{
    private readonly DiagnosticsState _diagnostics;
    private readonly AppDatabase _database;
    private readonly ILogger<MdnsAdvertiserService> _logger;
    private readonly Lock _sync = new();

    // Native Win32 state (kept rooted until deregistration completes)
    private IntPtr _nativeInstancePtr;
    private NativeMdnsInterop.DnsServiceRegisterRequest _nativeRequest;
    private NativeMdnsInterop.DnsServiceCancel _nativeCancel;
    private NativeMdnsInterop.DnsServiceRegisterCompleteCallback? _registerCallback;
    private NativeMdnsInterop.DnsServiceRegisterCompleteCallback? _deregisterCallback;
    private TaskCompletionSource<uint>? _registerTcs;
    private TaskCompletionSource<uint>? _deregisterTcs;
    private bool _nativeActive;

    // Makaretu fallback state
    private MulticastService? _multicastService;
    private ServiceDiscovery? _serviceDiscovery;
    private ServiceProfile? _serviceProfile;
    private bool _makaretuActive;
    private bool _networkSubscribed;
    private Timer? _networkDebounceTimer;
    private string? _makaretuInstanceName;
    private string? _makaretuDeviceId;
    private string? _makaretuDeviceName;
    private int _makaretuPort;
    private HashSet<string> _makaretuAdvertisedIps = new(StringComparer.OrdinalIgnoreCase);

    public string BackendName { get; private set; } = "未启动";
    public bool IsRegistered { get; private set; }

    public MdnsAdvertiserService(
        DiagnosticsState diagnostics,
        AppDatabase database,
        ILogger<MdnsAdvertiserService> logger)
    {
        _diagnostics = diagnostics;
        _database = database;
        _logger = logger;
    }

    public async Task StartAdvertisingAsync(
        string deviceId,
        string deviceName,
        int port,
        bool forceFallback = false,
        CancellationToken cancellationToken = default)
    {
        await StopAdvertisingAsync().ConfigureAwait(false);

        string sanitizedInstance = SanitizeInstanceName(deviceName);
        string serviceFullName = $"{sanitizedInstance}.{ProtocolConstants.MdnsServiceType}.local";

        _diagnostics.RunOnUi(() =>
        {
            _diagnostics.MdnsServiceFullName = serviceFullName;
            _diagnostics.MdnsStatusText = "正在注册 mDNS 服务...";
        });

        string? nativeFailureReason = null;

        if (!forceFallback)
        {
            var (ok, reason) = await TryStartNativeWin32Async(sanitizedInstance, deviceId, deviceName, port, cancellationToken)
                .ConfigureAwait(false);
            if (ok)
            {
                BackendName = "Win32 DnsServiceRegister";
                IsRegistered = true;
                UpdateDiagnostics(true, BackendName, $"已广播 {serviceFullName} (端口 {port})");
                await RecordEventAsync("mdns_registered", $"mDNS 广播成功 ({BackendName})", $"{serviceFullName} port={port} id={deviceId}")
                    .ConfigureAwait(false);
                return;
            }

            nativeFailureReason = reason;
            _logger.LogWarning("Native Win32 DnsServiceRegister failed: {Reason}. Falling back to Makaretu.Dns.Multicast.", reason);
        }

        // Fallback: Makaretu.Dns.Multicast.New
        try
        {
            StartMakaretuFallback(sanitizedInstance, deviceId, deviceName, port);
            BackendName = "Makaretu.Dns.Multicast";
            IsRegistered = true;
            string detail = nativeFailureReason is null
                ? $"已广播 {serviceFullName} (端口 {port})"
                : $"已回退广播 {serviceFullName} (端口 {port})；Win32 原因: {nativeFailureReason}";
            UpdateDiagnostics(true, BackendName, detail);
            await RecordEventAsync("mdns_registered_fallback", $"mDNS 回退广播成功 ({BackendName})", detail)
                .ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            BackendName = "失败";
            IsRegistered = false;
            string errorMsg = $"Win32 失败 ({nativeFailureReason ?? "跳过"})；Makaretu 失败 ({ex.Message})";
            _logger.LogError(ex, "Both native mDNS and Makaretu fallback failed.");
            UpdateDiagnostics(false, BackendName, errorMsg);
            await RecordEventAsync("mdns_failed", "mDNS 广播失败", errorMsg).ConfigureAwait(false);
        }
    }

    private async Task<(bool Success, string? Error)> TryStartNativeWin32Async(
        string instanceName,
        string deviceId,
        string deviceName,
        int port,
        CancellationToken cancellationToken)
    {
        GCHandle callbackPin = default;
        bool deferFreeUntilCallback = false;
        try
        {
            string serviceName = $"{instanceName}.{ProtocolConstants.MdnsServiceType}.local";
            string hostName = $"{Dns.GetHostName()}.local";
            string[] keys = ["id", "v", "name"];
            string[] values = [deviceId, ProtocolConstants.ProtocolVersion.ToString(), deviceName];

            IntPtr instancePtr = NativeMdnsInterop.DnsServiceConstructInstance(
                serviceName,
                hostName,
                IntPtr.Zero,
                IntPtr.Zero,
                checked((ushort)port),
                0,
                0,
                (uint)keys.Length,
                keys,
                values);

            if (instancePtr == IntPtr.Zero)
            {
                return (false, "DnsServiceConstructInstance 返回空指针");
            }

            var tcs = new TaskCompletionSource<uint>(TaskCreationOptions.RunContinuationsAsynchronously);
            int callbackInvoked = 0;
            IntPtr capturedInstancePtr = instancePtr;

            NativeMdnsInterop.DnsServiceRegisterCompleteCallback callback = (status, _, callbackInstance) =>
            {
                if (callbackInstance != IntPtr.Zero)
                {
                    // Per Win32 docs, callback owns the returned pInstance copy and must free it.
                    NativeMdnsInterop.DnsServiceFreeInstance(callbackInstance);
                }

                Interlocked.Exchange(ref callbackInvoked, 1);
                tcs.TrySetResult(status);

                // S-11: If the registration timed out earlier, safely release the deferred instance & pinned handle now that native callback completed.
                lock (_sync)
                {
                    if (deferFreeUntilCallback)
                    {
                        if (capturedInstancePtr != IntPtr.Zero)
                        {
                            NativeMdnsInterop.DnsServiceFreeInstance(capturedInstancePtr);
                            capturedInstancePtr = IntPtr.Zero;
                        }

                        if (callbackPin.IsAllocated)
                        {
                            callbackPin.Free();
                        }
                    }
                }
            };

            callbackPin = GCHandle.Alloc(callback);

            lock (_sync)
            {
                _nativeInstancePtr = instancePtr;
                _registerCallback = callback;
                _registerTcs = tcs;
                _nativeCancel = default;
                _nativeRequest = new NativeMdnsInterop.DnsServiceRegisterRequest
                {
                    Version = NativeMdnsInterop.DnsQueryRequestVersion1,
                    InterfaceIndex = 0,
                    pServiceInstance = instancePtr,
                    pRegisterCompletionCallback = Marshal.GetFunctionPointerForDelegate(callback),
                    pQueryContext = IntPtr.Zero,
                    hCredentials = IntPtr.Zero,
                    UnicastEnabled = false
                };
            }

            uint rc = NativeMdnsInterop.DnsServiceRegister(ref _nativeRequest, ref _nativeCancel);
            if (rc != NativeMdnsInterop.DnsRequestPending && rc != NativeMdnsInterop.ErrorSuccess)
            {
                if (callbackPin.IsAllocated)
                {
                    callbackPin.Free();
                }

                CleanupNativeInstanceOnly();
                return (false, $"DnsServiceRegister 返回错误码 {rc}");
            }

            uint callbackStatus = NativeMdnsInterop.ErrorSuccess;
            if (rc == NativeMdnsInterop.DnsRequestPending)
            {
                using var timeoutCts = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
                timeoutCts.CancelAfter(TimeSpan.FromSeconds(5));

                try
                {
                    callbackStatus = await tcs.Task.WaitAsync(timeoutCts.Token).ConfigureAwait(false);
                }
                catch (OperationCanceledException)
                {
                    // S-11: Cancel pending native registration and wait up to 2s for callback drain.
                    try
                    {
                        _ = NativeMdnsInterop.DnsServiceRegisterCancel(ref _nativeCancel);
                        await tcs.Task.WaitAsync(TimeSpan.FromSeconds(2)).ConfigureAwait(false);
                    }
                    catch
                    {
                        // Callback still pending.
                    }

                    lock (_sync)
                    {
                        if (Volatile.Read(ref callbackInvoked) == 1)
                        {
                            if (callbackPin.IsAllocated)
                            {
                                callbackPin.Free();
                            }

                            CleanupNativeInstanceOnly();
                        }
                        else
                        {
                            // Leave callback pinned and instance pointer intact until late callback arrives (or process exit)
                            // so native dnsapi worker thread can never jump to freed delegate/memory.
                            deferFreeUntilCallback = true;
                            _nativeInstancePtr = IntPtr.Zero;
                            _registerCallback = null;
                            _registerTcs = null;
                        }
                    }

                    return (false, "DnsServiceRegister 回调超时 (5s)");
                }
            }

            if (callbackPin.IsAllocated)
            {
                callbackPin.Free();
            }

            if (callbackStatus != NativeMdnsInterop.ErrorSuccess)
            {
                CleanupNativeInstanceOnly();
                return (false, $"DnsServiceRegister 回调失败，状态码 {callbackStatus}");
            }

            lock (_sync)
            {
                _nativeActive = true;
            }

            return (true, null);
        }
        catch (Exception ex)
        {
            if (callbackPin.IsAllocated && !deferFreeUntilCallback)
            {
                callbackPin.Free();
            }

            CleanupNativeInstanceOnly();
            return (false, ex.Message);
        }
    }

    private void StartMakaretuFallback(string instanceName, string deviceId, string deviceName, int port)
    {
        IPAddress[] preferredAddresses = ResolvePreferredLanAddresses();
        ServiceProfile profile = BuildMakaretuProfile(instanceName, deviceId, deviceName, port, preferredAddresses);

        var mdns = new MulticastService();
        var sd = new ServiceDiscovery(mdns);

        mdns.Start();
        sd.Advertise(profile);
        sd.Announce(profile);

        bool shouldSubscribe;
        lock (_sync)
        {
            _multicastService = mdns;
            _serviceDiscovery = sd;
            _serviceProfile = profile;
            _makaretuInstanceName = instanceName;
            _makaretuDeviceId = deviceId;
            _makaretuDeviceName = deviceName;
            _makaretuPort = port;
            _makaretuAdvertisedIps = preferredAddresses.Select(a => a.ToString()).ToHashSet(StringComparer.OrdinalIgnoreCase);
            _makaretuActive = true;
            shouldSubscribe = !_networkSubscribed;
            _networkSubscribed = true;
        }

        if (shouldSubscribe)
        {
            NetworkChange.NetworkAddressChanged += OnNetworkAddressChanged;
        }
    }

    private static IPAddress[] ResolvePreferredLanAddresses()
    {
        IReadOnlyList<LanAddressInfo> lanIps = NetworkInfoHelper.GetActiveIpv4Addresses();
        IPAddress[] preferredAddresses = lanIps
            .Where(x => x.IsPreferredLan)
            .Select(x => IPAddress.Parse(x.IpAddress))
            .ToArray();

        if (preferredAddresses.Length == 0)
        {
            preferredAddresses = lanIps
                .Select(x => IPAddress.Parse(x.IpAddress))
                .ToArray();
        }

        return preferredAddresses;
    }

    private static ServiceProfile BuildMakaretuProfile(
        string instanceName,
        string deviceId,
        string deviceName,
        int port,
        IPAddress[] addresses)
    {
        var profile = addresses.Length > 0
            ? new ServiceProfile(instanceName, ProtocolConstants.MdnsServiceType, checked((ushort)port), addresses)
            : new ServiceProfile(instanceName, ProtocolConstants.MdnsServiceType, checked((ushort)port));

        profile.AddProperty("id", deviceId);
        profile.AddProperty("v", ProtocolConstants.ProtocolVersion.ToString());
        profile.AddProperty("name", deviceName);
        return profile;
    }

    private void OnNetworkAddressChanged(object? sender, EventArgs e)
    {
        lock (_sync)
        {
            if (!_makaretuActive)
            {
                return;
            }

            _networkDebounceTimer?.Dispose();
            _networkDebounceTimer = new Timer(
                _ => RefreshMakaretuAddressesAfterNetworkChange(),
                null,
                dueTime: TimeSpan.FromMilliseconds(1500),
                period: Timeout.InfiniteTimeSpan);
        }
    }

    private void RefreshMakaretuAddressesAfterNetworkChange()
    {
        try
        {
            IPAddress[] nextAddresses = ResolvePreferredLanAddresses();
            if (nextAddresses.Length == 0)
            {
                return;
            }

            HashSet<string> nextSet = nextAddresses.Select(a => a.ToString()).ToHashSet(StringComparer.OrdinalIgnoreCase);
            ServiceDiscovery? sd;
            ServiceProfile? oldProfile;
            string? instanceName;
            string? deviceId;
            string? deviceName;
            int port;

            lock (_sync)
            {
                if (!_makaretuActive || _serviceDiscovery is null || _makaretuInstanceName is null ||
                    _makaretuDeviceId is null || _makaretuDeviceName is null)
                {
                    return;
                }

                if (_makaretuAdvertisedIps.SetEquals(nextSet))
                {
                    return;
                }

                sd = _serviceDiscovery;
                oldProfile = _serviceProfile;
                instanceName = _makaretuInstanceName;
                deviceId = _makaretuDeviceId;
                deviceName = _makaretuDeviceName;
                port = _makaretuPort;
            }

            ServiceProfile updatedProfile = BuildMakaretuProfile(instanceName, deviceId, deviceName, port, nextAddresses);
            if (oldProfile is not null)
            {
                try { sd.Unadvertise(oldProfile); } catch { }
            }

            sd.Advertise(updatedProfile);
            sd.Announce(updatedProfile);

            lock (_sync)
            {
                if (_makaretuActive && ReferenceEquals(_serviceDiscovery, sd))
                {
                    _serviceProfile = updatedProfile;
                    _makaretuAdvertisedIps = nextSet;
                }
            }

            string ipList = string.Join(", ", nextSet.OrderBy(x => x, StringComparer.Ordinal));
            _logger.LogInformation("Refreshed Makaretu mDNS addresses after network change: {Ips}", ipList);
            _ = RecordEventAsync("mdns_network_refreshed", "网络切换后已刷新 mDNS 广播地址", ipList);
        }
        catch (Exception ex)
        {
            _logger.LogDebug(ex, "Failed to refresh Makaretu mDNS profile after network address change.");
        }
    }

    public async Task StopAdvertisingAsync()
    {
        bool stopNative;
        lock (_sync)
        {
            stopNative = _nativeActive;
            _nativeActive = false;
        }

        if (stopNative && _nativeInstancePtr != IntPtr.Zero)
        {
            try
            {
                var deregTcs = new TaskCompletionSource<uint>(TaskCreationOptions.RunContinuationsAsynchronously);
                int deregDone = 0;
                GCHandle deregPin = default;
                IntPtr capturedPtr = _nativeInstancePtr;
                bool deferDeregFree = false;

                NativeMdnsInterop.DnsServiceRegisterCompleteCallback deregCallback = (status, _, callbackInstance) =>
                {
                    if (callbackInstance != IntPtr.Zero)
                    {
                        NativeMdnsInterop.DnsServiceFreeInstance(callbackInstance);
                    }

                    Interlocked.Exchange(ref deregDone, 1);
                    deregTcs.TrySetResult(status);

                    lock (_sync)
                    {
                        if (deferDeregFree)
                        {
                            if (capturedPtr != IntPtr.Zero)
                            {
                                NativeMdnsInterop.DnsServiceFreeInstance(capturedPtr);
                                capturedPtr = IntPtr.Zero;
                            }

                            if (deregPin.IsAllocated)
                            {
                                deregPin.Free();
                            }
                        }
                    }
                };

                deregPin = GCHandle.Alloc(deregCallback);
                _deregisterCallback = deregCallback;
                _deregisterTcs = deregTcs;

                var deregRequest = _nativeRequest;
                deregRequest.pRegisterCompletionCallback = Marshal.GetFunctionPointerForDelegate(deregCallback);

                uint rc = NativeMdnsInterop.DnsServiceDeRegister(ref deregRequest, IntPtr.Zero);
                if (rc == NativeMdnsInterop.DnsRequestPending)
                {
                    try
                    {
                        await deregTcs.Task.WaitAsync(TimeSpan.FromSeconds(2)).ConfigureAwait(false);
                    }
                    catch (TimeoutException)
                    {
                        // Leave callback pinned safely until late completion or process exit.
                    }
                }

                lock (_sync)
                {
                    if (rc != NativeMdnsInterop.DnsRequestPending || Volatile.Read(ref deregDone) == 1)
                    {
                        if (deregPin.IsAllocated)
                        {
                            deregPin.Free();
                        }

                        CleanupNativeInstanceOnly();
                    }
                    else
                    {
                        deferDeregFree = true;
                        _nativeInstancePtr = IntPtr.Zero;
                        _deregisterCallback = null;
                        _deregisterTcs = null;
                    }
                }
            }
            catch (Exception ex)
            {
                _logger.LogDebug(ex, "Error during native mDNS deregistration.");
                CleanupNativeInstanceOnly();
            }
        }

        ServiceDiscovery? sd;
        ServiceProfile? profile;
        MulticastService? mdns;
        Timer? debounceTimer;
        bool shouldUnsubscribe;

        lock (_sync)
        {
            debounceTimer = _networkDebounceTimer;
            _networkDebounceTimer = null;
            shouldUnsubscribe = _networkSubscribed;
            _networkSubscribed = false;

            if (!_makaretuActive)
            {
                sd = null;
                profile = null;
                mdns = null;
            }
            else
            {
                _makaretuActive = false;
                sd = _serviceDiscovery;
                profile = _serviceProfile;
                mdns = _multicastService;
                _serviceDiscovery = null;
                _serviceProfile = null;
                _multicastService = null;
                _makaretuAdvertisedIps.Clear();
            }
        }

        if (shouldUnsubscribe)
        {
            NetworkChange.NetworkAddressChanged -= OnNetworkAddressChanged;
        }

        debounceTimer?.Dispose();

        try
        {
            if (sd is not null && profile is not null)
            {
                sd.Unadvertise(profile);
            }

            sd?.Dispose();
            mdns?.Stop();
            mdns?.Dispose();
        }
        catch (Exception ex)
        {
            _logger.LogDebug(ex, "Error stopping Makaretu mDNS.");
        }

        IsRegistered = false;
    }

    private void CleanupNativeInstanceOnly()
    {
        IntPtr ptr;
        lock (_sync)
        {
            ptr = _nativeInstancePtr;
            _nativeInstancePtr = IntPtr.Zero;
            _registerCallback = null;
            _deregisterCallback = null;
            _registerTcs = null;
            _deregisterTcs = null;
        }

        if (ptr != IntPtr.Zero)
        {
            NativeMdnsInterop.DnsServiceFreeInstance(ptr);
        }
    }

    private void UpdateDiagnostics(bool registered, string backend, string status)
    {
        _diagnostics.RunOnUi(() =>
        {
            _diagnostics.MdnsRegistered = registered;
            _diagnostics.MdnsBackend = backend;
            _diagnostics.MdnsStatusText = status;
        });
    }

    private async Task RecordEventAsync(string action, string summary, string? details)
    {
        try
        {
            SpikeEventRecord record = await _database.InsertSpikeEventAsync(
                category: "mdns",
                action: action,
                summary: summary,
                details: details).ConfigureAwait(false);
            _diagnostics.AddSpikeEvent(record);
        }
        catch
        {
            // Ignore logging error.
        }
    }

    private static string SanitizeInstanceName(string raw)
    {
        string trimmed = string.IsNullOrWhiteSpace(raw) ? "TodoAssistantPC" : raw.Trim();
        // DNS-SD instance labels cannot contain unescaped dots reliably across implementations.
        return trimmed.Replace('.', '-');
    }

    public async ValueTask DisposeAsync()
    {
        await StopAdvertisingAsync().ConfigureAwait(false);
    }
}
