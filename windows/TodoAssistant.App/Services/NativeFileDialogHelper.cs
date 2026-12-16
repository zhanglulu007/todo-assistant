using System.Runtime.InteropServices;

namespace TodoAssistant.App.Services;

/// <summary>
/// Classic Win32 common file dialogs (GetSaveFileNameW / GetOpenFileNameW).
/// Unlike UWP FileSavePicker/FileOpenPicker, comdlg32 works reliably in unpackaged WinUI 3
/// apps under both standard and elevated Administrator sessions.
/// </summary>
public static class NativeFileDialogHelper
{
    private const int MaxFileLength = 32768;

    private const int OfnOverwritePrompt = 0x00000002;
    private const int OfnNoChangeDir = 0x00000008;
    private const int OfnPathMustExist = 0x00000800;
    private const int OfnFileMustExist = 0x00001000;
    private const int OfnExplorer = 0x00080000;

    public static string? ShowSaveFileDialog(
        IntPtr ownerHwnd,
        string title,
        string defaultFileName,
        string filter,
        string defaultExt)
    {
        var ofn = new OpenFileNameW
        {
            lStructSize = Marshal.SizeOf<OpenFileNameW>(),
            hwndOwner = ownerHwnd,
            lpstrFilter = filter,
            nFilterIndex = 1,
            lpstrFile = defaultFileName + new string('\0', Math.Max(0, MaxFileLength - defaultFileName.Length)),
            nMaxFile = MaxFileLength,
            lpstrTitle = title,
            lpstrDefExt = defaultExt,
            Flags = OfnExplorer | OfnOverwritePrompt | OfnPathMustExist | OfnNoChangeDir
        };

        return GetSaveFileNameW(ref ofn) ? ofn.lpstrFile.TrimEnd('\0') : null;
    }

    public static string? ShowOpenFileDialog(
        IntPtr ownerHwnd,
        string title,
        string filter)
    {
        var ofn = new OpenFileNameW
        {
            lStructSize = Marshal.SizeOf<OpenFileNameW>(),
            hwndOwner = ownerHwnd,
            lpstrFilter = filter,
            nFilterIndex = 1,
            lpstrFile = new string('\0', MaxFileLength),
            nMaxFile = MaxFileLength,
            lpstrTitle = title,
            Flags = OfnExplorer | OfnFileMustExist | OfnPathMustExist | OfnNoChangeDir
        };

        return GetOpenFileNameW(ref ofn) ? ofn.lpstrFile.TrimEnd('\0') : null;
    }

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct OpenFileNameW
    {
        public int lStructSize;
        public IntPtr hwndOwner;
        public IntPtr hInstance;
        [MarshalAs(UnmanagedType.LPWStr)] public string? lpstrFilter;
        [MarshalAs(UnmanagedType.LPWStr)] public string? lpstrCustomFilter;
        public int nMaxCustFilter;
        public int nFilterIndex;
        [MarshalAs(UnmanagedType.LPWStr)] public string lpstrFile;
        public int nMaxFile;
        [MarshalAs(UnmanagedType.LPWStr)] public string? lpstrFileTitle;
        public int nMaxFileTitle;
        [MarshalAs(UnmanagedType.LPWStr)] public string? lpstrInitialDir;
        [MarshalAs(UnmanagedType.LPWStr)] public string? lpstrTitle;
        public int Flags;
        public short nFileOffset;
        public short nFileExtension;
        [MarshalAs(UnmanagedType.LPWStr)] public string? lpstrDefExt;
        public IntPtr lCustData;
        public IntPtr lpfnHook;
        [MarshalAs(UnmanagedType.LPWStr)] public string? lpTemplateName;
        public IntPtr pvReserved;
        public int dwReserved;
        public int FlagsEx;
    }

    [DllImport("comdlg32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool GetSaveFileNameW(ref OpenFileNameW lpofn);

    [DllImport("comdlg32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool GetOpenFileNameW(ref OpenFileNameW lpofn);
}
