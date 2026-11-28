using System.Runtime.InteropServices;
using Microsoft.Win32;

namespace TodoAssistant.App.Services;

/// <summary>
/// Manages explicit AppUserModelID registration, HKCU COM activator registry keys,
/// and in-process COM class factory registration (INotificationActivationCallback) so
/// native Windows Toast notifications and action buttons work reliably for unpackaged
/// WinUI 3 apps — including under elevated / EnableLUA=0 environments where Windows App SDK
/// AppNotificationManager silently drops notifications or generates >128-char path AUMIDs.
/// </summary>
public sealed class ToastComActivator : IDisposable
{
    public const string AppUserModelId = "TodoAssistant.App";
    public const string ToastActivatedArg = "-ToastActivated";
    public static readonly Guid ActivatorClsid = new("8F2C4E19-7B6A-4D3E-9C15-2A7E6F4B8D01");

    private static readonly Guid IidIUnknown = new("00000000-0000-0000-C000-000000000046");
    private static readonly Guid IidNotificationActivationCallback = new("53E31837-6600-4A81-9395-75CFFE746F94");

    private const uint ClsCtxLocalServer = 0x4;
    private const uint RegClsMultipleUse = 0x1;
    private const int ClassENoAggregation = unchecked((int)0x80040110);

    private uint _registrationCookie;
    private bool _isRegistered;
    private NotificationClassFactory? _factory;

    public bool IsComRegistered => _isRegistered;

    public static void SetProcessAppUserModelId()
    {
        try
        {
            _ = SetCurrentProcessExplicitAppUserModelID(AppUserModelId);
        }
        catch
        {
            // Best effort if invoked on an unsupported host.
        }
    }

    public static void RegisterComRegistry(string displayName, string? iconPath)
    {
        string clsidBrace = ActivatorClsid.ToString("B").ToUpperInvariant();
        string exePath = Environment.ProcessPath
            ?? Path.Combine(AppContext.BaseDirectory, "TodoAssistant.App.exe");

        // Register explicit short AUMID (< 128 chars) under HKCU.
        using (RegistryKey aumidKey = Registry.CurrentUser.CreateSubKey($@"Software\Classes\AppUserModelId\{AppUserModelId}"))
        {
            aumidKey.SetValue("DisplayName", displayName, RegistryValueKind.String);
            aumidKey.SetValue("CustomActivator", clsidBrace, RegistryValueKind.String);
            aumidKey.SetValue("ShowInSettings", 1, RegistryValueKind.DWord);
            if (!string.IsNullOrWhiteSpace(iconPath) && File.Exists(iconPath))
            {
                aumidKey.SetValue("IconUri", iconPath, RegistryValueKind.String);
                aumidKey.SetValue("IconBackgroundColor", "0", RegistryValueKind.String);
            }
        }

        // Register COM LocalServer32 so clicking a toast when the app is closed cold-launches us.
        using (RegistryKey clsidKey = Registry.CurrentUser.CreateSubKey($@"Software\Classes\CLSID\{clsidBrace}\LocalServer32"))
        {
            clsidKey.SetValue(null, $"\"{exePath}\" {ToastActivatedArg}", RegistryValueKind.String);
        }

        CleanupStaleLongAumidKeys();
    }

    public void RegisterClassObject(Action<string, string> onActivated)
    {
        if (_isRegistered)
        {
            return;
        }

        _factory = new NotificationClassFactory(onActivated);
        Guid clsid = ActivatorClsid;

        int hr = CoRegisterClassObject(
            ref clsid,
            _factory,
            ClsCtxLocalServer,
            RegClsMultipleUse,
            out uint cookie);

        if (hr < 0)
        {
            _factory = null;
            Marshal.ThrowExceptionForHR(hr);
        }

        _registrationCookie = cookie;
        _isRegistered = true;
    }

    public void Dispose()
    {
        if (!_isRegistered)
        {
            return;
        }

        _isRegistered = false;
        try
        {
            _ = CoRevokeClassObject(_registrationCookie);
        }
        catch
        {
            // Best effort during shutdown.
        }
        finally
        {
            _registrationCookie = 0;
            _factory = null;
        }
    }

    private static void CleanupStaleLongAumidKeys()
    {
        try
        {
            using RegistryKey? parent = Registry.CurrentUser.OpenSubKey(@"Software\Classes\AppUserModelId", writable: true);
            if (parent is null)
            {
                return;
            }

            foreach (string subKeyName in parent.GetSubKeyNames())
            {
                if (subKeyName.Length > 128 &&
                    subKeyName.Contains("todoassistant.app.exe", StringComparison.OrdinalIgnoreCase))
                {
                    parent.DeleteSubKeyTree(subKeyName, throwOnMissingSubKey: false);
                }
            }
        }
        catch
        {
            // Non-fatal cleanup.
        }
    }

    [ComImport]
    [Guid("53E31837-6600-4A81-9395-75CFFE746F94")]
    [InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface INotificationActivationCallback
    {
        void Activate(
            [MarshalAs(UnmanagedType.LPWStr)] string appUserModelId,
            [MarshalAs(UnmanagedType.LPWStr)] string invokedArgs,
            IntPtr data,
            uint dataCount);
    }

    [ComImport]
    [Guid("00000001-0000-0000-C000-000000000046")]
    [InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IClassFactory
    {
        [PreserveSig]
        int CreateInstance(IntPtr pUnkOuter, ref Guid riid, out IntPtr ppvObject);

        [PreserveSig]
        int LockServer([MarshalAs(UnmanagedType.Bool)] bool fLock);
    }

    [ComVisible(true)]
    private sealed class NotificationActivationCallbackImpl(Action<string, string> onActivated)
        : INotificationActivationCallback
    {
        public void Activate(string appUserModelId, string invokedArgs, IntPtr data, uint dataCount)
        {
            onActivated(appUserModelId ?? string.Empty, invokedArgs ?? string.Empty);
        }
    }

    [ComVisible(true)]
    private sealed class NotificationClassFactory(Action<string, string> onActivated) : IClassFactory
    {
        private readonly NotificationActivationCallbackImpl _callback = new(onActivated);

        public int CreateInstance(IntPtr pUnkOuter, ref Guid riid, out IntPtr ppvObject)
        {
            ppvObject = IntPtr.Zero;
            if (pUnkOuter != IntPtr.Zero)
            {
                return ClassENoAggregation;
            }

            if (riid != IidIUnknown && riid != IidNotificationActivationCallback)
            {
                return unchecked((int)0x80004002); // E_NOINTERFACE
            }

            IntPtr unk = Marshal.GetIUnknownForObject(_callback);
            try
            {
                return Marshal.QueryInterface(unk, in riid, out ppvObject);
            }
            finally
            {
                Marshal.Release(unk);
            }
        }

        public int LockServer(bool fLock) => 0; // S_OK
    }

    [DllImport("shell32.dll", CharSet = CharSet.Unicode)]
    private static extern int SetCurrentProcessExplicitAppUserModelID(string appId);

    [DllImport("ole32.dll")]
    private static extern int CoRegisterClassObject(
        ref Guid rclsid,
        [MarshalAs(UnmanagedType.IUnknown)] object pUnk,
        uint dwClsContext,
        uint flags,
        out uint lpdwRegister);

    [DllImport("ole32.dll")]
    private static extern int CoRevokeClassObject(uint dwRegister);
}
