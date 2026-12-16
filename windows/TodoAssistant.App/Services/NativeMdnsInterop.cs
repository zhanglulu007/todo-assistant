using System.Runtime.InteropServices;

namespace TodoAssistant.App.Services;

/// <summary>
/// P/Invoke definitions for Win32 DNS-SD (mDNS) registration via dnsapi.dll.
/// </summary>
internal static class NativeMdnsInterop
{
    public const uint DnsQueryRequestVersion1 = 1;
    public const uint DnsRequestPending = 9506; // 0x2522
    public const uint ErrorSuccess = 0;

    [UnmanagedFunctionPointer(CallingConvention.Winapi)]
    public delegate void DnsServiceRegisterCompleteCallback(
        uint status,
        IntPtr pQueryContext,
        IntPtr pInstance);

    [StructLayout(LayoutKind.Sequential)]
    public struct DnsServiceRegisterRequest
    {
        public uint Version;
        public uint InterfaceIndex;
        public IntPtr pServiceInstance;
        public IntPtr pRegisterCompletionCallback;
        public IntPtr pQueryContext;
        public IntPtr hCredentials;
        [MarshalAs(UnmanagedType.Bool)]
        public bool UnicastEnabled;
    }

    [StructLayout(LayoutKind.Sequential)]
    public struct DnsServiceCancel
    {
        public IntPtr Reserved;
    }

    [DllImport("dnsapi.dll", CharSet = CharSet.Unicode, CallingConvention = CallingConvention.Winapi)]
    public static extern IntPtr DnsServiceConstructInstance(
        [MarshalAs(UnmanagedType.LPWStr)] string pServiceName,
        [MarshalAs(UnmanagedType.LPWStr)] string pHostName,
        IntPtr pIp4,
        IntPtr pIp6,
        ushort wPort,
        ushort wPriority,
        ushort wWeight,
        uint dwPropertiesCount,
        [MarshalAs(UnmanagedType.LPArray, ArraySubType = UnmanagedType.LPWStr)] string[] keys,
        [MarshalAs(UnmanagedType.LPArray, ArraySubType = UnmanagedType.LPWStr)] string[] values);

    [DllImport("dnsapi.dll", CallingConvention = CallingConvention.Winapi)]
    public static extern void DnsServiceFreeInstance(IntPtr pInstance);

    [DllImport("dnsapi.dll", CallingConvention = CallingConvention.Winapi)]
    public static extern uint DnsServiceRegister(
        ref DnsServiceRegisterRequest pRequest,
        ref DnsServiceCancel pCancel);

    [DllImport("dnsapi.dll", CallingConvention = CallingConvention.Winapi)]
    public static extern uint DnsServiceRegisterCancel(
        ref DnsServiceCancel pCancel);

    [DllImport("dnsapi.dll", CallingConvention = CallingConvention.Winapi)]
    public static extern uint DnsServiceDeRegister(
        ref DnsServiceRegisterRequest pRequest,
        IntPtr pCancel);
}
