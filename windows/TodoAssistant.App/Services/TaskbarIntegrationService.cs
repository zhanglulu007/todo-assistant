using System.Drawing;
using System.Drawing.Drawing2D;
using System.Drawing.Text;
using System.Runtime.InteropServices;
using TodoAssistant.Core.Models;

namespace TodoAssistant.App.Services;

/// <summary>
/// F-21: Native Win32 taskbar integration for unpackaged WinUI 3:
/// 1) Writes PKEY_AppUserModel_ID / RelaunchCommand / RelaunchDisplayNameResource / RelaunchIconResource via SHGetPropertyStoreForWindow;
/// 2) Publishes Jump List via ICustomDestinationList (速记 / 新建待办 / top timer templates);
/// 3) Draws &amp; applies taskbar button overlay badge icon via ITaskbarList3.SetOverlayIcon (re-applied on TaskbarButtonCreated).
/// </summary>
public sealed class TaskbarIntegrationService : IDisposable
{
    private readonly DiagnosticsState _diagnostics;
    private IntPtr _hwnd;
    private ITaskbarList3? _taskbarList;
    private int _lastOverdueCount;
    private int _lastActiveTimerCount;
    private bool _disposed;

    public TaskbarIntegrationService(DiagnosticsState diagnostics)
    {
        _diagnostics = diagnostics;
    }

    public void AttachWindow(IntPtr hwnd)
    {
        if (hwnd == IntPtr.Zero || Program.IsIsolatedDataDir)
        {
            return;
        }

        RunOnSta(() =>
        {
            if (_disposed) return;
            _hwnd = hwnd;
            ApplyWindowRelaunchProperties(hwnd);
            EnsureTaskbarList();
            ReapplyOverlayBadgeUnsafe();
        });
    }

    public void OnTaskbarButtonCreated()
    {
        if (_disposed || _hwnd == IntPtr.Zero || Program.IsIsolatedDataDir) return;
        RunOnSta(() =>
        {
            if (_disposed || _hwnd == IntPtr.Zero) return;
            EnsureTaskbarList();
            ReapplyOverlayBadgeUnsafe();
        });
    }

    public void UpdateOverlayBadge(int overdueCount, int activeTimerCount)
    {
        int clampedOverdue = Math.Max(0, overdueCount);
        int clampedTimers = Math.Max(0, activeTimerCount);
        RunOnSta(() =>
        {
            if (_disposed) return;
            _lastOverdueCount = clampedOverdue;
            _lastActiveTimerCount = clampedTimers;
            ReapplyOverlayBadgeUnsafe();
        });
    }

    public void ReapplyOverlayBadge()
    {
        if (_disposed || _hwnd == IntPtr.Zero || Program.IsIsolatedDataDir)
        {
            return;
        }

        RunOnSta(ReapplyOverlayBadgeUnsafe);
    }

    private void ReapplyOverlayBadgeUnsafe()
    {
        if (_disposed || _hwnd == IntPtr.Zero || Program.IsIsolatedDataDir)
        {
            return;
        }

        EnsureTaskbarList();
        if (_taskbarList is null) return;

        try
        {
            if (_lastOverdueCount <= 0 && _lastActiveTimerCount <= 0)
            {
                _taskbarList.SetOverlayIcon(_hwnd, IntPtr.Zero, string.Empty);
                return;
            }

            IntPtr hIcon = CreateOverlayBadgeHIcon(_lastOverdueCount, _lastActiveTimerCount);
            if (hIcon == IntPtr.Zero) return;

            try
            {
                string desc = _lastOverdueCount > 0
                    ? $"需要处理 {_lastOverdueCount} 项待办"
                    : $"进行中计时 {_lastActiveTimerCount} 项";
                _taskbarList.SetOverlayIcon(_hwnd, hIcon, desc);
            }
            finally
            {
                DestroyIcon(hIcon);
            }
        }
        catch
        {
            // Non-fatal on headless/Explorer-restarting states.
        }
    }

    public void UpdateJumpList(IReadOnlyList<TaskItem> timerTemplates)
    {
        if (_disposed || Program.IsIsolatedDataDir)
        {
            return;
        }

        List<TaskItem> snapshot = timerTemplates.Where(t => !t.Archived && !t.Deleted).Take(4).ToList();
        RunOnSta(() => UpdateJumpListUnsafe(snapshot));
    }

    private void RunOnSta(Action action)
    {
        if (_diagnostics.HasThreadAccess)
        {
            action();
        }
        else
        {
            _diagnostics.RunOnUi(action);
        }
    }

    private void UpdateJumpListUnsafe(IReadOnlyList<TaskItem> activeTemplates)
    {
        if (_disposed || Program.IsIsolatedDataDir)
        {
            return;
        }

        string? exePath = Environment.ProcessPath;
        if (string.IsNullOrWhiteSpace(exePath) || !File.Exists(exePath))
        {
            return;
        }

        string icoPath = Path.Combine(AppContext.BaseDirectory, "Assets", "app.ico");
        string iconLocation = File.Exists(icoPath) ? icoPath : exePath;

        ICustomDestinationList? destList = null;
        IObjectCollection? collection = null;
        object? removedObjects = null;
        try
        {
            Type? destType = Type.GetTypeFromCLSID(ClsidDestinationList);
            Type? collType = Type.GetTypeFromCLSID(ClsidEnumerableObjectCollection);
            if (destType is null || collType is null) return;

            destList = (ICustomDestinationList?)Activator.CreateInstance(destType);
            collection = (IObjectCollection?)Activator.CreateInstance(collType);
            if (destList is null || collection is null) return;

            destList.SetAppID(ToastComActivator.AppUserModelId);
            Guid riidObjectArray = typeof(IObjectArray).GUID;
            destList.BeginList(out _, ref riidObjectArray, out removedObjects);

            AddShellLink(collection, exePath, "--action=quickadd", "速记", "打开速记浮窗添加待办", iconLocation);
            AddShellLink(collection, exePath, "--action=new", "新建待办", "打开新建待办编辑器", iconLocation);

            foreach (TaskItem tmpl in activeTemplates)
            {
                int mins = Math.Max(1, tmpl.TimerMinutes ?? 1);
                AddShellLink(
                    collection,
                    exePath,
                    $"--action=timer:{tmpl.Id}",
                    $"开始计时：{tmpl.Title}（{mins} 分钟）",
                    $"一键启动「{tmpl.Title}」倒计时",
                    iconLocation);
            }

            destList.AddUserTasks((IObjectArray)collection);
            destList.CommitList();
        }
        catch
        {
            // Jump List is best-effort for unpackaged apps (R7 fallback).
        }
        finally
        {
            if (removedObjects is not null && Marshal.IsComObject(removedObjects)) Marshal.FinalReleaseComObject(removedObjects);
            if (collection is not null) Marshal.FinalReleaseComObject(collection);
            if (destList is not null) Marshal.FinalReleaseComObject(destList);
        }
    }

    private void EnsureTaskbarList()
    {
        if (_taskbarList is not null) return;
        try
        {
            Type? t = Type.GetTypeFromCLSID(ClsidTaskbarList);
            if (t is null) return;
            var inst = (ITaskbarList3?)Activator.CreateInstance(t);
            inst?.HrInit();
            _taskbarList = inst;
        }
        catch
        {
            _taskbarList = null;
        }
    }

    private static void ApplyWindowRelaunchProperties(IntPtr hwnd)
    {
        string? exePath = Environment.ProcessPath;
        if (string.IsNullOrWhiteSpace(exePath)) return;

        string icoPath = Path.Combine(AppContext.BaseDirectory, "Assets", "app.ico");
        string iconResource = File.Exists(icoPath) ? $"{icoPath},0" : $"{exePath},0";

        IPropertyStore? store = null;
        try
        {
            Guid iidPropStore = typeof(IPropertyStore).GUID;
            int hr = SHGetPropertyStoreForWindow(hwnd, ref iidPropStore, out store);
            if (hr != 0 || store is null) return;

            SetStringProp(store, PkeyAppUserModelId, ToastComActivator.AppUserModelId);
            SetStringProp(store, PkeyRelaunchCommand, $"\"{exePath}\"");
            SetStringProp(store, PkeyRelaunchDisplayName, "待办助手");
            SetStringProp(store, PkeyRelaunchIconResource, iconResource);
            store.Commit();
        }
        catch
        {
            // Non-fatal.
        }
        finally
        {
            if (store is not null) Marshal.FinalReleaseComObject(store);
        }
    }

    private static void AddShellLink(
        IObjectCollection collection,
        string exePath,
        string arguments,
        string title,
        string description,
        string iconPath)
    {
        Type? linkType = Type.GetTypeFromCLSID(ClsidShellLink);
        if (linkType is null) return;

        var link = (IShellLinkW?)Activator.CreateInstance(linkType);
        if (link is null) return;

        try
        {
            link.SetPath(exePath);
            link.SetArguments(arguments);
            link.SetDescription(description);
            link.SetIconLocation(iconPath, 0);

            if (link is IPropertyStore ps)
            {
                SetStringProp(ps, PkeyTitle, title);
                ps.Commit();
            }

            collection.AddObject(link);
        }
        finally
        {
            Marshal.FinalReleaseComObject(link);
        }
    }

    private static void SetStringProp(IPropertyStore store, PropertyKey key, string value)
    {
        PropVariant pv = PropVariant.FromString(value);
        try
        {
            store.SetValue(ref key, ref pv);
        }
        finally
        {
            PropVariantClear(ref pv);
        }
    }

    private static IntPtr CreateOverlayBadgeHIcon(int overdueCount, int activeTimerCount)
    {
        using var bmp = new Bitmap(16, 16);
        using (Graphics g = Graphics.FromImage(bmp))
        {
            g.SmoothingMode = SmoothingMode.AntiAlias;
            g.TextRenderingHint = TextRenderingHint.AntiAliasGridFit;
            g.Clear(Color.Transparent);

            bool isOverdue = overdueCount > 0;
            Color fill = isOverdue ? Color.FromArgb(255, 255, 59, 48) : Color.FromArgb(255, 255, 149, 0);
            using var bgBrush = new SolidBrush(fill);
            using var borderPen = new Pen(Color.FromArgb(230, 255, 255, 255), 1.2f);
            g.FillEllipse(bgBrush, 1, 1, 14, 14);
            g.DrawEllipse(borderPen, 1, 1, 14, 14);

            string text = isOverdue
                ? (overdueCount > 9 ? "9+" : overdueCount.ToString())
                : (activeTimerCount > 9 ? "9+" : activeTimerCount.ToString());

            using var font = new Font("Segoe UI", text.Length > 1 ? 6.5f : 8f, FontStyle.Bold, GraphicsUnit.Point);
            using var textBrush = new SolidBrush(Color.White);
            using var sf = new StringFormat { Alignment = StringAlignment.Center, LineAlignment = StringAlignment.Center };
            g.DrawString(text, font, textBrush, new RectangleF(0, 0.5f, 16, 15.5f), sf);
        }

        return bmp.GetHicon();
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        if (_taskbarList is not null)
        {
            try
            {
                if (_hwnd != IntPtr.Zero)
                {
                    _taskbarList.SetOverlayIcon(_hwnd, IntPtr.Zero, string.Empty);
                }

                Marshal.FinalReleaseComObject(_taskbarList);
            }
            catch { }

            _taskbarList = null;
        }
    }

    // =========================================================================
    // Win32 Shell COM Interop Definitions
    // =========================================================================

    private static readonly Guid ClsidTaskbarList = new("56FDF344-FD6D-11D0-958A-006097C9A090");
    private static readonly Guid ClsidDestinationList = new("77F10CF0-3DB5-4966-B520-B7C54FD35ED6");
    private static readonly Guid ClsidEnumerableObjectCollection = new("2D3468C1-36A7-43B6-AC24-D3F02FD9607A");
    private static readonly Guid ClsidShellLink = new("00021401-0000-0000-C000-000000000046");

    private static readonly PropertyKey PkeyAppUserModelId = new(new Guid("9F4C2855-9F79-4B39-A8D0-E1D42DE1D5F3"), 5);
    private static readonly PropertyKey PkeyRelaunchCommand = new(new Guid("9F4C2855-9F79-4B39-A8D0-E1D42DE1D5F3"), 2);
    private static readonly PropertyKey PkeyRelaunchIconResource = new(new Guid("9F4C2855-9F79-4B39-A8D0-E1D42DE1D5F3"), 3);
    private static readonly PropertyKey PkeyRelaunchDisplayName = new(new Guid("9F4C2855-9F79-4B39-A8D0-E1D42DE1D5F3"), 4);
    private static readonly PropertyKey PkeyTitle = new(new Guid("F29F85E0-4FF9-1068-AB91-08002B27B3D9"), 2);

    [StructLayout(LayoutKind.Sequential, Pack = 4)]
    private struct PropertyKey(Guid fmtid, uint pid)
    {
        public Guid fmtid = fmtid;
        public uint pid = pid;
    }

    // P0-2: Win32 PROPVARIANT is 24 bytes on x64 (16 bytes on x86); include FieldOffset(16)
    // so PropVariantClear never zeroes 8 bytes past the struct on the managed stack.
    [StructLayout(LayoutKind.Explicit)]
    private struct PropVariant
    {
        [FieldOffset(0)] public ushort vt;
        [FieldOffset(8)] public IntPtr ptr;
        [FieldOffset(16)] public IntPtr ptr2;

        public static PropVariant FromString(string value) => new()
        {
            vt = 31, // VT_LPWSTR
            ptr = Marshal.StringToCoTaskMemUni(value),
            ptr2 = IntPtr.Zero
        };
    }

    [ComImport, Guid("886D8EEB-8CF2-4446-8D02-CDBA1DBDCF99"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IPropertyStore
    {
        void GetCount(out uint cProps);
        void GetAt(uint iProp, out PropertyKey pkey);
        void GetValue(ref PropertyKey key, out PropVariant pv);
        void SetValue(ref PropertyKey key, ref PropVariant pv);
        void Commit();
    }

    [ComImport, Guid("92CA9DCD-5622-4BBA-A805-5E9F541BD8C9"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IObjectArray
    {
        void GetCount(out uint cObjects);
        void GetAt(uint iIndex, ref Guid riid, [MarshalAs(UnmanagedType.Interface)] out object ppvObject);
    }

    [ComImport, Guid("5632B1A4-E38A-400A-928A-D4CD63230295"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IObjectCollection
    {
        void GetCount(out uint cObjects);
        void GetAt(uint iIndex, ref Guid riid, [MarshalAs(UnmanagedType.Interface)] out object ppvObject);
        void AddObject([MarshalAs(UnmanagedType.Interface)] object pvObject);
        void AddFromArray(IObjectArray poaSource);
        void RemoveObject(uint uiIndex);
        void Clear();
    }

    [ComImport, Guid("6332DEBF-87B5-4670-90C0-5E57B408A49E"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface ICustomDestinationList
    {
        void SetAppID([MarshalAs(UnmanagedType.LPWStr)] string pszAppID);
        void BeginList(out uint cMaxSlots, ref Guid riid, [MarshalAs(UnmanagedType.Interface)] out object ppvObject);
        void AppendCategory([MarshalAs(UnmanagedType.LPWStr)] string pszCategory, IObjectArray poa);
        void AppendKnownCategory(int category);
        void AddUserTasks(IObjectArray poa);
        void CommitList();
        void GetRemovedDestinations(ref Guid riid, [MarshalAs(UnmanagedType.Interface)] out object ppvObject);
        void DeleteList([MarshalAs(UnmanagedType.LPWStr)] string pszAppID);
        void AbortList();
    }

    [ComImport, Guid("000214F9-0000-0000-C000-000000000046"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IShellLinkW
    {
        void GetPath([Out, MarshalAs(UnmanagedType.LPWStr)] System.Text.StringBuilder pszFile, int cchMaxPath, IntPtr pfd, uint fFlags);
        void GetIDList(out IntPtr ppidl);
        void SetIDList(IntPtr pidl);
        void GetDescription([Out, MarshalAs(UnmanagedType.LPWStr)] System.Text.StringBuilder pszName, int cchMaxName);
        void SetDescription([MarshalAs(UnmanagedType.LPWStr)] string pszName);
        void GetWorkingDirectory([Out, MarshalAs(UnmanagedType.LPWStr)] System.Text.StringBuilder pszDir, int cchMaxPath);
        void SetWorkingDirectory([MarshalAs(UnmanagedType.LPWStr)] string pszDir);
        void GetArguments([Out, MarshalAs(UnmanagedType.LPWStr)] System.Text.StringBuilder pszArgs, int cchMaxPath);
        void SetArguments([MarshalAs(UnmanagedType.LPWStr)] string pszArgs);
        void GetHotkey(out short pwHotkey);
        void SetHotkey(short wHotkey);
        void GetShowCmd(out int piShowCmd);
        void SetShowCmd(int iShowCmd);
        void GetIconLocation([Out, MarshalAs(UnmanagedType.LPWStr)] System.Text.StringBuilder pszIconPath, int cchIconPath, out int piIcon);
        void SetIconLocation([MarshalAs(UnmanagedType.LPWStr)] string pszIconPath, int iIcon);
        void SetRelativePath([MarshalAs(UnmanagedType.LPWStr)] string pszPathRel, uint dwReserved);
        void Resolve(IntPtr hwnd, uint fFlags);
        void SetPath([MarshalAs(UnmanagedType.LPWStr)] string pszFile);
    }

    [ComImport, Guid("EA1AFB91-9E28-4B86-90E9-9E9F8A5EEFAF"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface ITaskbarList3
    {
        // ITaskbarList
        void HrInit();
        void AddTab(IntPtr hwnd);
        void DeleteTab(IntPtr hwnd);
        void ActivateTab(IntPtr hwnd);
        void SetActiveAlt(IntPtr hwnd);
        // ITaskbarList2
        void MarkFullscreenWindow(IntPtr hwnd, [MarshalAs(UnmanagedType.Bool)] bool fFullscreen);
        // ITaskbarList3
        void SetProgressValue(IntPtr hwnd, ulong ullCompleted, ulong ullTotal);
        void SetProgressState(IntPtr hwnd, int tbpFlags);
        void RegisterTab(IntPtr hwndTab, IntPtr hwndMDI);
        void UnregisterTab(IntPtr hwndTab);
        void SetTabOrder(IntPtr hwndTab, IntPtr hwndInsertBefore);
        void SetTabActive(IntPtr hwndTab, IntPtr hwndMDI, uint dwReserved);
        void ThumbBarAddButtons(IntPtr hwnd, uint cButtons, IntPtr pButton);
        void ThumbBarUpdateButtons(IntPtr hwnd, uint cButtons, IntPtr pButton);
        void ThumbBarSetImageList(IntPtr hwnd, IntPtr himl);
        void SetOverlayIcon(IntPtr hwnd, IntPtr hIcon, [MarshalAs(UnmanagedType.LPWStr)] string pszDescription);
    }

    [DllImport("shell32.dll")]
    private static extern int SHGetPropertyStoreForWindow(IntPtr hwnd, ref Guid riid, out IPropertyStore ppv);

    [DllImport("ole32.dll")]
    private static extern int PropVariantClear(ref PropVariant pvar);

    [DllImport("user32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool DestroyIcon(IntPtr hIcon);
}
