namespace TodoAssistant.Core.Ai;

/// <summary>
/// Platform-backed local secret protector (Windows DPAPI CurrentUser in TodoAssistant.App;
/// injectable in tests). Plaintext secrets must never be written to disk or synced.
/// </summary>
public interface ISecretProtector
{
    byte[] Protect(byte[] plaintext);
    byte[] Unprotect(byte[] ciphertext);
}
