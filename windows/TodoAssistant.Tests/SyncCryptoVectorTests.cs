using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using TodoAssistant.Core.Sync;
using Xunit;

namespace TodoAssistant.Tests;

public sealed class SyncCryptoVectorTests
{
    private static JsonDocument LoadVectors()
    {
        string path = TestVectorPaths.GetVectorFilePath("sync_crypto_vectors.json");
        return JsonDocument.Parse(File.ReadAllText(path));
    }

    [Fact]
    public void KeyDerivation_MatchesAllGoldenVectors()
    {
        using JsonDocument doc = LoadVectors();
        JsonElement cases = doc.RootElement.GetProperty("keyDerivationCases");
        Assert.True(cases.GetArrayLength() >= 2);

        foreach (JsonElement tc in cases.EnumerateArray())
        {
            string secretB64Url = tc.GetProperty("sharedSecretBase64Url").GetString()!;
            string expectedHmacHex = tc.GetProperty("expectedHmacKeyHex").GetString()!;
            string expectedEncHex = tc.GetProperty("expectedEncKeyHex").GetString()!;

            byte[] secret = SyncCrypto.DecodeBase64Url(secretB64Url);
            Assert.Equal(32, secret.Length);
            Assert.Equal(secretB64Url, SyncCrypto.EncodeBase64Url(secret));

            (byte[] hmacKey, byte[] encKey) = SyncCrypto.DeriveKeys(secret);
            Assert.Equal(expectedHmacHex, Convert.ToHexStringLower(hmacKey));
            Assert.Equal(expectedEncHex, Convert.ToHexStringLower(encKey));
        }
    }

    [Fact]
    public void RequestAndResponseSigning_MatchesAllGoldenVectors()
    {
        using JsonDocument doc = LoadVectors();
        JsonElement cases = doc.RootElement.GetProperty("signingCases");
        Assert.True(cases.GetArrayLength() >= 3);

        foreach (JsonElement tc in cases.EnumerateArray())
        {
            byte[] secret = SyncCrypto.DecodeBase64Url(tc.GetProperty("sharedSecretBase64Url").GetString()!);
            (byte[] hmacKey, _) = SyncCrypto.DeriveKeys(secret);

            string method = tc.GetProperty("method").GetString()!;
            string pathAndQuery = tc.GetProperty("pathAndQuery").GetString()!;
            string deviceId = tc.GetProperty("deviceId").GetString()!;
            long timestampMs = tc.GetProperty("timestampMs").GetInt64();
            byte[] bodyBytes = Encoding.UTF8.GetBytes(tc.GetProperty("bodyUtf8").GetString()!);

            string expectedBodySha = tc.GetProperty("expectedBodySha256Hex").GetString()!;
            string expectedCanonical = tc.GetProperty("expectedCanonicalString").GetString()!;
            string expectedSig = tc.GetProperty("expectedSignatureHex").GetString()!;

            string actualBodySha = SyncCrypto.ComputeBodySha256Hex(bodyBytes);
            Assert.Equal(expectedBodySha, actualBodySha);

            string actualCanonical = SyncCrypto.BuildCanonicalString(method, pathAndQuery, deviceId, timestampMs, actualBodySha);
            Assert.Equal(expectedCanonical, actualCanonical);

            string actualSig = SyncCrypto.Sign(hmacKey, method, pathAndQuery, deviceId, timestampMs, bodyBytes);
            Assert.Equal(expectedSig, actualSig);

            Assert.True(SyncCrypto.VerifySignature(hmacKey, method, pathAndQuery, deviceId, timestampMs, bodyBytes, actualSig));
            Assert.False(SyncCrypto.VerifySignature(hmacKey, method, pathAndQuery + "?tamper=1", deviceId, timestampMs, bodyBytes, actualSig));
            Assert.False(SyncCrypto.VerifySignature(hmacKey, method, pathAndQuery, deviceId, timestampMs + 1, bodyBytes, actualSig));
            Assert.False(SyncCrypto.VerifySignature(hmacKey, method, pathAndQuery, deviceId, timestampMs, Encoding.UTF8.GetBytes("tampered"), actualSig));
        }
    }

    [Fact]
    public void Aes256GcmEncryption_MatchesAllGoldenVectors()
    {
        using JsonDocument doc = LoadVectors();
        JsonElement cases = doc.RootElement.GetProperty("encryptionCases");
        Assert.True(cases.GetArrayLength() >= 2);

        foreach (JsonElement tc in cases.EnumerateArray())
        {
            byte[] secret = SyncCrypto.DecodeBase64Url(tc.GetProperty("sharedSecretBase64Url").GetString()!);
            (_, byte[] encKey) = SyncCrypto.DeriveKeys(secret);

            byte[] nonce = Convert.FromBase64String(tc.GetProperty("nonceBase64").GetString()!);
            string deviceId = tc.GetProperty("deviceId").GetString()!;
            long timestampMs = tc.GetProperty("timestampMs").GetInt64();
            string expectedAad = tc.GetProperty("expectedAad").GetString()!;
            string plaintextUtf8 = tc.GetProperty("plaintextUtf8").GetString()!;
            string expectedCiphertextB64 = tc.GetProperty("expectedCiphertextBase64").GetString()!;

            Assert.Equal(expectedAad, Encoding.UTF8.GetString(SyncCrypto.BuildAad(deviceId, timestampMs)));

            EncryptedEnvelope envelope = SyncCrypto.EncryptEnvelope(
                encKey,
                deviceId,
                timestampMs,
                Encoding.UTF8.GetBytes(plaintextUtf8),
                explicitNonce: nonce);

            Assert.Equal(1, envelope.V);
            Assert.Equal(tc.GetProperty("nonceBase64").GetString()!, envelope.Nonce);
            Assert.Equal(expectedCiphertextB64, envelope.Ciphertext);

            byte[] decrypted = SyncCrypto.DecryptEnvelope(encKey, deviceId, timestampMs, envelope);
            Assert.Equal(plaintextUtf8, Encoding.UTF8.GetString(decrypted));
        }
    }

    [Fact]
    public void PairingUri_ParseAndFormat_MatchesAllGoldenVectors()
    {
        using JsonDocument doc = LoadVectors();
        JsonElement cases = doc.RootElement.GetProperty("pairingUriCases");
        Assert.True(cases.GetArrayLength() >= 1);

        foreach (JsonElement tc in cases.EnumerateArray())
        {
            string uri = tc.GetProperty("uri").GetString()!;
            int expectedVersion = tc.GetProperty("expectedVersion").GetInt32();
            string expectedServerId = tc.GetProperty("expectedServerDeviceId").GetString()!;
            string expectedServerName = tc.GetProperty("expectedServerDeviceName").GetString()!;
            string[] expectedHosts = tc.GetProperty("expectedHosts").EnumerateArray().Select(x => x.GetString()!).ToArray();
            int expectedPort = tc.GetProperty("expectedPort").GetInt32();
            string expectedSecret = tc.GetProperty("expectedSecretBase64Url").GetString()!;
            string expectedToken = tc.GetProperty("expectedToken").GetString()!;

            Assert.True(PairingUri.TryParse(uri, out PairingUri? parsed));
            Assert.NotNull(parsed);
            Assert.Equal(expectedVersion, parsed!.Version);
            Assert.Equal(expectedServerId, parsed.ServerDeviceId);
            Assert.Equal(expectedServerName, parsed.ServerDeviceName);
            Assert.Equal(expectedHosts, parsed.Hosts);
            Assert.Equal(expectedPort, parsed.Port);
            Assert.Equal(expectedSecret, parsed.SecretBase64Url);
            Assert.Equal(expectedToken, parsed.Token);

            string formatted = parsed.Format();
            Assert.Equal(uri, formatted);
        }
    }

    [Fact]
    public void DecryptEnvelope_RejectsTamperedCiphertext_WrongAad_AndWrongKey()
    {
        byte[] secret = RandomNumberGenerator.GetBytes(32);
        byte[] otherSecret = RandomNumberGenerator.GetBytes(32);
        (_, byte[] encKey) = SyncCrypto.DeriveKeys(secret);
        (_, byte[] otherEncKey) = SyncCrypto.DeriveKeys(otherSecret);

        const string deviceId = "0192f0c4-6f1e-7c3a-9b2d-4a5e6f708199";
        const long ts = 1764316800000L;
        byte[] plaintext = Encoding.UTF8.GetBytes("{\"title\":\"敏感待办\"}");

        EncryptedEnvelope env = SyncCrypto.EncryptEnvelope(encKey, deviceId, ts, plaintext);

        // Tamper ciphertext byte
        byte[] ctBytes = Convert.FromBase64String(env.Ciphertext);
        ctBytes[0] ^= 0xFF;
        EncryptedEnvelope tamperedCt = env with { Ciphertext = Convert.ToBase64String(ctBytes) };
        Assert.ThrowsAny<CryptographicException>(() => SyncCrypto.DecryptEnvelope(encKey, deviceId, ts, tamperedCt));

        // Tamper GCM tag byte (last byte)
        byte[] tagBytes = Convert.FromBase64String(env.Ciphertext);
        tagBytes[^1] ^= 0x01;
        EncryptedEnvelope tamperedTag = env with { Ciphertext = Convert.ToBase64String(tagBytes) };
        Assert.ThrowsAny<CryptographicException>(() => SyncCrypto.DecryptEnvelope(encKey, deviceId, ts, tamperedTag));

        // Wrong AAD (different timestamp or different deviceId)
        Assert.ThrowsAny<CryptographicException>(() => SyncCrypto.DecryptEnvelope(encKey, deviceId, ts + 1, env));
        Assert.ThrowsAny<CryptographicException>(() => SyncCrypto.DecryptEnvelope(encKey, "other-device", ts, env));

        // Wrong key
        Assert.ThrowsAny<CryptographicException>(() => SyncCrypto.DecryptEnvelope(otherEncKey, deviceId, ts, env));
    }

    [Fact]
    public void ReplayWindow_EnforcesFiveMinuteBoundary()
    {
        const long now = 1764316800000L;
        Assert.True(SyncCrypto.IsWithinReplayWindow(now, now));
        Assert.True(SyncCrypto.IsWithinReplayWindow(now, now + 300_000L));
        Assert.True(SyncCrypto.IsWithinReplayWindow(now, now - 300_000L));
        Assert.False(SyncCrypto.IsWithinReplayWindow(now, now + 300_001L));
        Assert.False(SyncCrypto.IsWithinReplayWindow(now, now - 300_001L));
    }

    [Fact]
    public void PairingSessionManager_EnforcesTtlAndSingleUseConsumption()
    {
        var clock = new FakeTimeProvider(DateTimeOffset.FromUnixTimeMilliseconds(1764316800000L));
        var manager = new PairingSessionManager(clock);

        PairingSession session = manager.CreateSession(
            "0192f0c4-6f1e-7c3a-9b2d-4a5e6f708192",
            "DESKTOP-TEST",
            ["192.168.50.10"],
            52817);

        Assert.Equal(32, session.SecretBytes.Length);
        Assert.Equal(43, session.SecretBase64Url.Length);
        Assert.Equal(32, session.Token.Length);
        Assert.True(PairingUri.TryParse(session.Uri, out PairingUri? parsedUri));
        Assert.Equal(session.Token, parsedUri!.Token);

        // Wrong token does not consume the active session.
        Assert.False(manager.TryValidateAndConsume("00000000000000000000000000000000", out _));
        Assert.NotNull(manager.GetActiveSession());

        // Valid token consumes session once; replay fails.
        Assert.True(manager.TryValidateAndConsume(session.Token, out PairingSession? consumed));
        Assert.NotNull(consumed);
        Assert.Null(manager.GetActiveSession());
        Assert.False(manager.TryValidateAndConsume(session.Token, out _));

        // Expiry check (5 minutes + 1 ms).
        PairingSession expiring = manager.CreateSession(
            "0192f0c4-6f1e-7c3a-9b2d-4a5e6f708192",
            "DESKTOP-TEST",
            ["192.168.50.10"],
            52817);
        clock.Advance(TimeSpan.FromMinutes(5) + TimeSpan.FromMilliseconds(1));
        Assert.Null(manager.GetActiveSession());
        Assert.False(manager.TryValidateAndConsume(expiring.Token, out _));
    }

    internal sealed class FakeTimeProvider(DateTimeOffset start) : TimeProvider
    {
        private DateTimeOffset _now = start;
        public override DateTimeOffset GetUtcNow() => _now;
        public void Advance(TimeSpan delta) => _now = _now.Add(delta);
    }
}
