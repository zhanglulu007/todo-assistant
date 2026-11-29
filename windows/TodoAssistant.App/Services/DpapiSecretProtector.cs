using System.ComponentModel;
using System.Runtime.InteropServices;
using System.Text;
using TodoAssistant.Core.Ai;

namespace TodoAssistant.App.Services;

/// <summary>
/// Windows DPAPI (CryptProtectData / CryptUnprotectData, CurrentUser scope, CRYPTPROTECT_UI_FORBIDDEN)
/// secret protector requiring zero external NuGet packages.
/// </summary>
public sealed class DpapiSecretProtector : ISecretProtector
{
    private const uint CryptProtectUiForbidden = 0x01;
    private static readonly byte[] AppEntropy = Encoding.UTF8.GetBytes("TodoAssistant.Windows.AiSecrets.v1");

    public byte[] Protect(byte[] plaintext)
    {
        ArgumentNullException.ThrowIfNull(plaintext);
        if (plaintext.Length == 0)
        {
            return [];
        }

        DATA_BLOB inputBlob = default;
        DATA_BLOB entropyBlob = default;
        DATA_BLOB outputBlob = default;

        try
        {
            inputBlob = AllocBlob(plaintext);
            entropyBlob = AllocBlob(AppEntropy);

            bool ok = CryptProtectData(
                ref inputBlob,
                szDataDescr: "TodoAssistant AI API Key",
                ref entropyBlob,
                pvReserved: IntPtr.Zero,
                pPromptStruct: IntPtr.Zero,
                dwFlags: CryptProtectUiForbidden,
                out outputBlob);

            if (!ok)
            {
                throw new Win32Exception(Marshal.GetLastWin32Error(), "Windows DPAPI CryptProtectData failed.");
            }

            return CopyFromBlob(outputBlob);
        }
        finally
        {
            FreeInputBlob(ref inputBlob);
            FreeInputBlob(ref entropyBlob);
            FreeLocalBlob(ref outputBlob);
        }
    }

    public byte[] Unprotect(byte[] ciphertext)
    {
        ArgumentNullException.ThrowIfNull(ciphertext);
        if (ciphertext.Length == 0)
        {
            return [];
        }

        DATA_BLOB inputBlob = default;
        DATA_BLOB entropyBlob = default;
        DATA_BLOB outputBlob = default;

        try
        {
            inputBlob = AllocBlob(ciphertext);
            entropyBlob = AllocBlob(AppEntropy);

            bool ok = CryptUnprotectData(
                ref inputBlob,
                ppszDataDescr: IntPtr.Zero,
                ref entropyBlob,
                pvReserved: IntPtr.Zero,
                pPromptStruct: IntPtr.Zero,
                dwFlags: CryptProtectUiForbidden,
                out outputBlob);

            if (!ok)
            {
                throw new Win32Exception(Marshal.GetLastWin32Error(), "Windows DPAPI CryptUnprotectData failed.");
            }

            return CopyFromBlob(outputBlob);
        }
        finally
        {
            FreeInputBlob(ref inputBlob);
            FreeInputBlob(ref entropyBlob);
            FreeLocalBlob(ref outputBlob);
        }
    }

    private static DATA_BLOB AllocBlob(byte[] bytes)
    {
        IntPtr ptr = Marshal.AllocHGlobal(bytes.Length);
        Marshal.Copy(bytes, 0, ptr, bytes.Length);
        return new DATA_BLOB
        {
            cbData = (uint)bytes.Length,
            pbData = ptr
        };
    }

    private static byte[] CopyFromBlob(DATA_BLOB blob)
    {
        if (blob.pbData == IntPtr.Zero || blob.cbData == 0)
        {
            return [];
        }

        byte[] result = new byte[blob.cbData];
        Marshal.Copy(blob.pbData, result, 0, result.Length);
        return result;
    }

    private static void FreeInputBlob(ref DATA_BLOB blob)
    {
        if (blob.pbData != IntPtr.Zero)
        {
            if (blob.cbData > 0)
            {
                byte[] zeros = new byte[blob.cbData];
                Marshal.Copy(zeros, 0, blob.pbData, zeros.Length);
            }

            Marshal.FreeHGlobal(blob.pbData);
            blob.pbData = IntPtr.Zero;
            blob.cbData = 0;
        }
    }

    private static void FreeLocalBlob(ref DATA_BLOB blob)
    {
        if (blob.pbData != IntPtr.Zero)
        {
            if (blob.cbData > 0)
            {
                byte[] zeros = new byte[blob.cbData];
                Marshal.Copy(zeros, 0, blob.pbData, zeros.Length);
            }

            LocalFree(blob.pbData);
            blob.pbData = IntPtr.Zero;
            blob.cbData = 0;
        }
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct DATA_BLOB
    {
        public uint cbData;
        public IntPtr pbData;
    }

    [DllImport("crypt32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool CryptProtectData(
        ref DATA_BLOB pDataIn,
        string? szDataDescr,
        ref DATA_BLOB pOptionalEntropy,
        IntPtr pvReserved,
        IntPtr pPromptStruct,
        uint dwFlags,
        out DATA_BLOB pDataOut);

    [DllImport("crypt32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool CryptUnprotectData(
        ref DATA_BLOB pDataIn,
        IntPtr ppszDataDescr,
        ref DATA_BLOB pOptionalEntropy,
        IntPtr pvReserved,
        IntPtr pPromptStruct,
        uint dwFlags,
        out DATA_BLOB pDataOut);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern IntPtr LocalFree(IntPtr hMem);
}
