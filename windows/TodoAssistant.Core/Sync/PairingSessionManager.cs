using System.Security.Cryptography;

namespace TodoAssistant.Core.Sync;

public sealed record PairingSession(
    string Token,
    byte[] SecretBytes,
    string SecretBase64Url,
    long CreatedAtMs,
    long ExpiresAtMs,
    IReadOnlyList<string> Hosts,
    int Port,
    string Uri);

/// <summary>
/// Manages short-lived (default 5-minute TTL), single-use pairing sessions for QR code onboarding.
/// </summary>
public sealed class PairingSessionManager
{
    public static readonly TimeSpan DefaultTtl = TimeSpan.FromMinutes(5);

    private readonly TimeProvider _timeProvider;
    private readonly Lock _sync = new();

    private PairingSession? _activeSession;

    public PairingSessionManager(TimeProvider? timeProvider = null)
    {
        _timeProvider = timeProvider ?? TimeProvider.System;
    }

    public PairingSession CreateSession(
        string serverDeviceId,
        string serverDeviceName,
        IReadOnlyList<string> hosts,
        int port,
        TimeSpan? ttl = null)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(serverDeviceId);
        ArgumentException.ThrowIfNullOrWhiteSpace(serverDeviceName);
        ArgumentNullException.ThrowIfNull(hosts);

        TimeSpan effectiveTtl = ttl is { TotalMilliseconds: > 0 } ? ttl.Value : DefaultTtl;
        long nowMs = _timeProvider.GetUtcNow().ToUnixTimeMilliseconds();
        long expiresAtMs = nowMs + (long)effectiveTtl.TotalMilliseconds;

        byte[] secretBytes = RandomNumberGenerator.GetBytes(SyncCrypto.SharedSecretLength);
        string secretBase64Url = SyncCrypto.EncodeBase64Url(secretBytes);
        byte[] tokenBytes = RandomNumberGenerator.GetBytes(SyncCrypto.PairingTokenByteLength);
        string token = Convert.ToHexStringLower(tokenBytes);

        string[] cleanHosts = hosts
            .Where(h => !string.IsNullOrWhiteSpace(h))
            .Select(h => h.Trim())
            .Distinct(StringComparer.Ordinal)
            .ToArray();

        string uri = PairingUri.Format(
            serverDeviceId,
            serverDeviceName,
            cleanHosts,
            port,
            secretBase64Url,
            token);

        var session = new PairingSession(
            Token: token,
            SecretBytes: secretBytes,
            SecretBase64Url: secretBase64Url,
            CreatedAtMs: nowMs,
            ExpiresAtMs: expiresAtMs,
            Hosts: cleanHosts,
            Port: port,
            Uri: uri);

        lock (_sync)
        {
            _activeSession = session;
        }

        return session;
    }

    public PairingSession? GetActiveSession()
    {
        long nowMs = _timeProvider.GetUtcNow().ToUnixTimeMilliseconds();
        lock (_sync)
        {
            if (_activeSession is null)
            {
                return null;
            }

            if (nowMs > _activeSession.ExpiresAtMs)
            {
                _activeSession = null;
                return null;
            }

            return _activeSession;
        }
    }

    public bool TryValidateAndConsume(string? providedToken, out PairingSession? consumedSession)
    {
        consumedSession = null;
        if (string.IsNullOrWhiteSpace(providedToken))
        {
            return false;
        }

        long nowMs = _timeProvider.GetUtcNow().ToUnixTimeMilliseconds();
        lock (_sync)
        {
            if (_activeSession is null)
            {
                return false;
            }

            if (nowMs > _activeSession.ExpiresAtMs)
            {
                _activeSession = null;
                return false;
            }

            if (!SyncCrypto.FixedTimeEqualsUtf8(_activeSession.Token, providedToken.Trim()))
            {
                return false;
            }

            consumedSession = _activeSession;
            _activeSession = null;
            return true;
        }
    }

    public void ClearSession()
    {
        lock (_sync)
        {
            _activeSession = null;
        }
    }
}
