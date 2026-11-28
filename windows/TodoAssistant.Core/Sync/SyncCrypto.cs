using System.Globalization;
using System.Security.Cryptography;
using System.Text;
using TodoAssistant.Core.Protocol;

namespace TodoAssistant.Core.Sync;

/// <summary>
/// Parsed or formatted pairing URI payload conforming to spec/protocol.md §3.1.
/// </summary>
public sealed record PairingUri(
    int Version,
    string ServerDeviceId,
    string ServerDeviceName,
    IReadOnlyList<string> Hosts,
    int Port,
    string SecretBase64Url,
    string Token)
{
    public byte[] GetSecretBytes() => SyncCrypto.DecodeBase64Url(SecretBase64Url);

    public string Format() => Format(
        ServerDeviceId,
        ServerDeviceName,
        Hosts,
        Port,
        SecretBase64Url,
        Token,
        Version);

    public static string Format(
        string serverDeviceId,
        string serverDeviceName,
        IReadOnlyList<string> hosts,
        int port,
        string secretBase64Url,
        string token,
        int version = ProtocolConstants.ProtocolVersion)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(serverDeviceId);
        ArgumentException.ThrowIfNullOrWhiteSpace(serverDeviceName);
        ArgumentNullException.ThrowIfNull(hosts);
        if (port is <= 0 or > 65535)
        {
            throw new ArgumentOutOfRangeException(nameof(port), "Port must be between 1 and 65535.");
        }

        ArgumentException.ThrowIfNullOrWhiteSpace(secretBase64Url);
        ArgumentException.ThrowIfNullOrWhiteSpace(token);

        string encodedName = Uri.EscapeDataString(serverDeviceName);
        string joinedHosts = string.Join(",", hosts.Where(h => !string.IsNullOrWhiteSpace(h)).Select(h => h.Trim()));

        return string.Create(
            CultureInfo.InvariantCulture,
            $"todoassist://pair?v={version}&id={serverDeviceId.Trim()}&name={encodedName}&hosts={joinedHosts}&port={port}&secret={secretBase64Url.Trim()}&token={token.Trim()}");
    }

    public static bool TryParse(string? uri, out PairingUri? parsed)
    {
        parsed = null;
        if (string.IsNullOrWhiteSpace(uri))
        {
            return false;
        }

        string trimmed = uri.Trim();
        const string prefix = "todoassist://pair?";
        if (!trimmed.StartsWith(prefix, StringComparison.OrdinalIgnoreCase))
        {
            return false;
        }

        string query = trimmed[prefix.Length..];
        var map = new Dictionary<string, string>(StringComparer.Ordinal);
        foreach (string part in query.Split('&', StringSplitOptions.RemoveEmptyEntries))
        {
            int eq = part.IndexOf('=');
            if (eq <= 0)
            {
                return false;
            }

            string key = part[..eq];
            string rawValue = part[(eq + 1)..];
            map[key] = rawValue;
        }

        if (!map.TryGetValue("v", out string? vStr) ||
            !int.TryParse(vStr, NumberStyles.None, CultureInfo.InvariantCulture, out int version) ||
            version != ProtocolConstants.ProtocolVersion)
        {
            return false;
        }

        if (!map.TryGetValue("id", out string? rawId) || string.IsNullOrWhiteSpace(rawId))
        {
            return false;
        }

        if (!map.TryGetValue("name", out string? rawName))
        {
            return false;
        }

        string decodedName;
        try
        {
            // Accept both RFC 3986 %20 and form-encoded + when decoding.
            decodedName = Uri.UnescapeDataString(rawName.Replace('+', ' '));
        }
        catch (UriFormatException)
        {
            return false;
        }

        if (string.IsNullOrWhiteSpace(decodedName))
        {
            return false;
        }

        if (!map.TryGetValue("hosts", out string? rawHosts))
        {
            return false;
        }

        string decodedHosts;
        try
        {
            decodedHosts = Uri.UnescapeDataString(rawHosts);
        }
        catch (UriFormatException)
        {
            return false;
        }

        string[] hosts = decodedHosts
            .Split(',', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries);

        if (!map.TryGetValue("port", out string? portStr) ||
            !int.TryParse(portStr, NumberStyles.None, CultureInfo.InvariantCulture, out int port) ||
            port is <= 0 or > 65535)
        {
            return false;
        }

        if (!map.TryGetValue("secret", out string? secretBase64Url) ||
            !SyncCrypto.TryDecodeBase64Url(secretBase64Url, out byte[] secretBytes) ||
            secretBytes.Length != SyncCrypto.SharedSecretLength)
        {
            return false;
        }

        if (!map.TryGetValue("token", out string? token) || string.IsNullOrWhiteSpace(token))
        {
            return false;
        }

        string decodedId;
        try
        {
            decodedId = Uri.UnescapeDataString(rawId).Trim();
        }
        catch (UriFormatException)
        {
            return false;
        }

        if (string.IsNullOrWhiteSpace(decodedId))
        {
            return false;
        }

        parsed = new PairingUri(
            Version: version,
            ServerDeviceId: decodedId,
            ServerDeviceName: decodedName,
            Hosts: hosts,
            Port: port,
            SecretBase64Url: secretBase64Url.Trim(),
            Token: token.Trim());
        return true;
    }
}

/// <summary>
/// Cryptographic primitives for TodoAssistant LAN Sync Protocol v1 (spec/protocol.md §3).
/// </summary>
public static class SyncCrypto
{
    public const string HeaderDevice = "X-TA-Device";
    public const string HeaderTimestamp = "X-TA-Ts";
    public const string HeaderSignature = "X-TA-Sig";

    public const int SharedSecretLength = 32;
    public const int NonceLength = 12;
    public const int GcmTagLength = 16;
    public const int PairingTokenByteLength = 16;
    public const long ReplayWindowMs = 300_000L;

    private static readonly byte[] HmacKeyLabel = Encoding.UTF8.GetBytes("todoassistant-v1-hmac");
    private static readonly byte[] EncKeyLabel = Encoding.UTF8.GetBytes("todoassistant-v1-enc");

    public static string EncodeBase64Url(ReadOnlySpan<byte> bytes)
    {
        return Convert.ToBase64String(bytes)
            .TrimEnd('=')
            .Replace('+', '-')
            .Replace('/', '_');
    }

    public static byte[] DecodeBase64Url(string base64Url)
    {
        if (!TryDecodeBase64Url(base64Url, out byte[] bytes))
        {
            throw new FormatException("Invalid Base64URL string.");
        }

        return bytes;
    }

    public static bool TryDecodeBase64Url(string? base64Url, out byte[] bytes)
    {
        bytes = [];
        if (string.IsNullOrWhiteSpace(base64Url))
        {
            return false;
        }

        string trimmed = base64Url.Trim();
        // Reject padding or standard base64 chars '+' '/' if strict, though we check cleanly.
        for (int i = 0; i < trimmed.Length; i++)
        {
            char c = trimmed[i];
            bool valid = (c is >= 'A' and <= 'Z')
                || (c is >= 'a' and <= 'z')
                || (c is >= '0' and <= '9')
                || c == '-'
                || c == '_';
            if (!valid)
            {
                return false;
            }
        }

        int rem = trimmed.Length % 4;
        if (rem == 1)
        {
            return false;
        }

        string standard = trimmed.Replace('-', '+').Replace('_', '/');
        standard = rem switch
        {
            2 => standard + "==",
            3 => standard + "=",
            _ => standard
        };

        try
        {
            bytes = Convert.FromBase64String(standard);
            return true;
        }
        catch (FormatException)
        {
            return false;
        }
    }

    /// <summary>
    /// Decodes a shared secret stored as either standard Base64 or Base64URL.
    /// </summary>
    public static byte[] DecodeSharedSecret(string encoded)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(encoded);
        string trimmed = encoded.Trim();

        byte[] bytes;
        if (trimmed.Contains('-') || trimmed.Contains('_') || (trimmed.Length % 4 != 0 && !trimmed.Contains('=')))
        {
            bytes = DecodeBase64Url(trimmed);
        }
        else
        {
            bytes = Convert.FromBase64String(trimmed);
        }

        if (bytes.Length != SharedSecretLength)
        {
            throw new FormatException($"Shared secret must be {SharedSecretLength} bytes, got {bytes.Length}.");
        }

        return bytes;
    }

    public static (byte[] HmacKey, byte[] EncKey) DeriveKeys(byte[] sharedSecret)
    {
        ArgumentNullException.ThrowIfNull(sharedSecret);
        if (sharedSecret.Length != SharedSecretLength)
        {
            throw new ArgumentException($"Shared secret must be exactly {SharedSecretLength} bytes.", nameof(sharedSecret));
        }

        byte[] hmacKey = HMACSHA256.HashData(sharedSecret, HmacKeyLabel);
        byte[] encKey = HMACSHA256.HashData(sharedSecret, EncKeyLabel);
        return (hmacKey, encKey);
    }

    public static string ComputeBodySha256Hex(ReadOnlySpan<byte> body)
    {
        Span<byte> hash = stackalloc byte[32];
        SHA256.HashData(body, hash);
        return Convert.ToHexStringLower(hash);
    }

    public static string BuildCanonicalString(
        string method,
        string pathAndQuery,
        string deviceId,
        long timestampMs,
        string bodySha256Hex)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(method);
        ArgumentException.ThrowIfNullOrWhiteSpace(pathAndQuery);
        ArgumentException.ThrowIfNullOrWhiteSpace(deviceId);
        ArgumentException.ThrowIfNullOrWhiteSpace(bodySha256Hex);

        string upperMethod = method.Trim().ToUpperInvariant();
        return string.Create(
            CultureInfo.InvariantCulture,
            $"{upperMethod}\n{pathAndQuery}\n{deviceId}\n{timestampMs}\n{bodySha256Hex}");
    }

    public static string Sign(
        byte[] hmacKey,
        string method,
        string pathAndQuery,
        string deviceId,
        long timestampMs,
        ReadOnlySpan<byte> body)
    {
        ArgumentNullException.ThrowIfNull(hmacKey);
        string bodySha256Hex = ComputeBodySha256Hex(body);
        string canonical = BuildCanonicalString(method, pathAndQuery, deviceId, timestampMs, bodySha256Hex);
        byte[] mac = HMACSHA256.HashData(hmacKey, Encoding.UTF8.GetBytes(canonical));
        return Convert.ToHexStringLower(mac);
    }

    public static bool VerifySignature(
        byte[] hmacKey,
        string method,
        string pathAndQuery,
        string deviceId,
        long timestampMs,
        ReadOnlySpan<byte> body,
        string? signatureHex)
    {
        if (hmacKey is null || hmacKey.Length == 0 || string.IsNullOrWhiteSpace(signatureHex))
        {
            return false;
        }

        string trimmedSig = signatureHex.Trim();
        if (trimmedSig.Length != 64)
        {
            return false;
        }

        byte[] providedBytes;
        try
        {
            providedBytes = Convert.FromHexString(trimmedSig);
        }
        catch (FormatException)
        {
            return false;
        }

        if (providedBytes.Length != 32)
        {
            return false;
        }

        string bodySha256Hex = ComputeBodySha256Hex(body);
        string canonical = BuildCanonicalString(method, pathAndQuery, deviceId, timestampMs, bodySha256Hex);
        byte[] expectedBytes = HMACSHA256.HashData(hmacKey, Encoding.UTF8.GetBytes(canonical));

        return CryptographicOperations.FixedTimeEquals(expectedBytes, providedBytes);
    }

    public static byte[] BuildAad(string deviceId, long timestampMs)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(deviceId);
        string aadText = string.Create(CultureInfo.InvariantCulture, $"{deviceId}|{timestampMs}");
        return Encoding.UTF8.GetBytes(aadText);
    }

    public static EncryptedEnvelope EncryptEnvelope(
        byte[] encKey,
        string deviceId,
        long timestampMs,
        ReadOnlySpan<byte> plaintext,
        byte[]? explicitNonce = null)
    {
        ArgumentNullException.ThrowIfNull(encKey);
        if (encKey.Length != 32)
        {
            throw new ArgumentException("AES-256 encryption key must be 32 bytes.", nameof(encKey));
        }

        byte[] nonce;
        if (explicitNonce is not null)
        {
            if (explicitNonce.Length != NonceLength)
            {
                throw new ArgumentException($"AES-GCM nonce must be {NonceLength} bytes.", nameof(explicitNonce));
            }

            nonce = explicitNonce;
        }
        else
        {
            nonce = RandomNumberGenerator.GetBytes(NonceLength);
        }

        byte[] combined = new byte[plaintext.Length + GcmTagLength];
        Span<byte> ciphertextSpan = combined.AsSpan(0, plaintext.Length);
        Span<byte> tagSpan = combined.AsSpan(plaintext.Length, GcmTagLength);
        byte[] aad = BuildAad(deviceId, timestampMs);

        using var aes = new AesGcm(encKey, GcmTagLength);
        aes.Encrypt(nonce, plaintext, ciphertextSpan, tagSpan, aad);

        return new EncryptedEnvelope
        {
            V = ProtocolConstants.ProtocolVersion,
            Nonce = Convert.ToBase64String(nonce),
            Ciphertext = Convert.ToBase64String(combined)
        };
    }

    public static byte[] DecryptEnvelope(
        byte[] encKey,
        string deviceId,
        long timestampMs,
        EncryptedEnvelope envelope)
    {
        ArgumentNullException.ThrowIfNull(encKey);
        ArgumentNullException.ThrowIfNull(envelope);

        if (encKey.Length != 32)
        {
            throw new ArgumentException("AES-256 encryption key must be 32 bytes.", nameof(encKey));
        }

        if (envelope.V != ProtocolConstants.ProtocolVersion)
        {
            throw new CryptographicException($"Unsupported envelope version: {envelope.V}.");
        }

        byte[] nonce;
        byte[] combined;
        try
        {
            nonce = Convert.FromBase64String(envelope.Nonce);
            combined = Convert.FromBase64String(envelope.Ciphertext);
        }
        catch (FormatException ex)
        {
            throw new CryptographicException("Envelope contains invalid Base64.", ex);
        }

        if (nonce.Length != NonceLength)
        {
            throw new CryptographicException($"Invalid nonce length: {nonce.Length}.");
        }

        if (combined.Length < GcmTagLength)
        {
            throw new CryptographicException("Ciphertext is shorter than the GCM authentication tag.");
        }

        int plaintextLen = combined.Length - GcmTagLength;
        ReadOnlySpan<byte> ciphertextSpan = combined.AsSpan(0, plaintextLen);
        ReadOnlySpan<byte> tagSpan = combined.AsSpan(plaintextLen, GcmTagLength);
        byte[] plaintext = new byte[plaintextLen];
        byte[] aad = BuildAad(deviceId, timestampMs);

        using var aes = new AesGcm(encKey, GcmTagLength);
        aes.Decrypt(nonce, ciphertextSpan, tagSpan, plaintext, aad);
        return plaintext;
    }

    public static bool IsWithinReplayWindow(long serverNowMs, long requestTsMs, long maxSkewMs = ReplayWindowMs)
    {
        long diff = serverNowMs >= requestTsMs
            ? serverNowMs - requestTsMs
            : requestTsMs - serverNowMs;
        return diff <= maxSkewMs;
    }

    public static bool FixedTimeEqualsUtf8(string? a, string? b)
    {
        if (a is null || b is null)
        {
            return false;
        }

        byte[] bytesA = Encoding.UTF8.GetBytes(a);
        byte[] bytesB = Encoding.UTF8.GetBytes(b);
        return bytesA.Length == bytesB.Length && CryptographicOperations.FixedTimeEquals(bytesA, bytesB);
    }
}
