using System.Globalization;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.Json.Serialization.Metadata;
using Microsoft.Data.Sqlite;
using TodoAssistant.Core.Data;

namespace TodoAssistant.Core.Sync;

public sealed record SyncHttpRequest(
    string Method,
    string PathAndQuery,
    string? DeviceIdHeader,
    string? TimestampHeader,
    string? SignatureHeader,
    byte[] RawBody);

public sealed record SyncHttpResponse(
    int StatusCode,
    byte[] Body,
    IReadOnlyDictionary<string, string> Headers,
    string? PeerDeviceId = null,
    string? PeerDeviceName = null,
    int AppliedCount = 0);

public sealed record WsAuthResult(
    bool IsAuthenticated,
    int FailureStatusCode,
    byte[]? FailureBody,
    SyncPeerRecord? Peer);

public sealed class PeerPairedEventArgs(SyncPeerRecord peer) : EventArgs
{
    public SyncPeerRecord Peer { get; } = peer;
}

public sealed class RemoteSyncMergedEventArgs(
    SyncPeerRecord peer,
    long prePushServerSeq,
    long serverSeq,
    int appliedCount,
    bool digestMatched,
    IReadOnlyList<string> cancelledOccurrenceIds) : EventArgs
{
    public SyncPeerRecord Peer { get; } = peer;
    public long PrePushServerSeq { get; } = prePushServerSeq;
    public long ServerSeq { get; } = serverSeq;
    public int AppliedCount { get; } = appliedCount;
    public bool DigestMatched { get; } = digestMatched;
    public IReadOnlyList<string> CancelledOccurrenceIds { get; } = cancelledOccurrenceIds;
}

public sealed class SyncPullServedEventArgs(
    SyncPeerRecord peer,
    long serverSeq,
    int exportedCount,
    bool isFull) : EventArgs
{
    public SyncPeerRecord Peer { get; } = peer;
    public long ServerSeq { get; } = serverSeq;
    public int ExportedCount { get; } = exportedCount;
    public bool IsFull { get; } = isFull;
}

/// <summary>
/// Framework-agnostic M2 sync protocol processor implementing POST /api/v1/pair,
/// POST /api/v1/sync/pull, POST /api/v1/sync/push, and GET /api/v1/ws authentication
/// verbatim per spec/protocol.md §3–5.
/// </summary>
public sealed class SyncProtocolProcessor
{
    private static readonly IReadOnlyDictionary<string, string> EmptyHeaders =
        new Dictionary<string, string>(StringComparer.Ordinal);
    private const long WsReplayWindowMs = 10L * 60 * 1000;
    private const int WsReplayCacheMaxEntries = 4096;

    private readonly AppDatabase _database;
    private readonly TodoRepository _repository;
    private readonly PairingSessionManager _pairingManager;
    private readonly Func<string> _getServerDeviceId;
    private readonly Func<string> _getServerDeviceName;
    private readonly TimeProvider _timeProvider;
    private readonly Lock _wsReplayLock = new();
    private readonly Dictionary<string, LinkedListNode<(string Key, long SeenAtMs)>> _wsReplayIndex = new(StringComparer.Ordinal);
    private readonly LinkedList<(string Key, long SeenAtMs)> _wsReplayOrder = new();

    public event EventHandler<PeerPairedEventArgs>? PeerPaired;
    public event EventHandler<RemoteSyncMergedEventArgs>? RemoteSyncMerged;
    public event EventHandler<SyncPullServedEventArgs>? SyncPullServed;

    public SyncProtocolProcessor(
        AppDatabase database,
        TodoRepository repository,
        PairingSessionManager pairingManager,
        Func<string> getServerDeviceId,
        Func<string> getServerDeviceName,
        TimeProvider? timeProvider = null)
    {
        _database = database ?? throw new ArgumentNullException(nameof(database));
        _repository = repository ?? throw new ArgumentNullException(nameof(repository));
        _pairingManager = pairingManager ?? throw new ArgumentNullException(nameof(pairingManager));
        _getServerDeviceId = getServerDeviceId ?? throw new ArgumentNullException(nameof(getServerDeviceId));
        _getServerDeviceName = getServerDeviceName ?? throw new ArgumentNullException(nameof(getServerDeviceName));
        _timeProvider = timeProvider ?? TimeProvider.System;
    }

    public SyncProtocolProcessor(
        AppDatabase database,
        TodoRepository repository,
        PairingSessionManager pairingManager,
        string serverDeviceId,
        string serverDeviceName,
        TimeProvider? timeProvider = null)
        : this(database, repository, pairingManager, () => serverDeviceId, () => serverDeviceName, timeProvider)
    {
    }

    private long NowMs() => _timeProvider.GetUtcNow().ToUnixTimeMilliseconds();

    public async Task<SyncHttpResponse> HandlePairAsync(
        SyncHttpRequest request,
        CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(request);
        long nowMs = NowMs();

        if (!TryParseAuthHeaders(request.DeviceIdHeader, request.TimestampHeader, request.SignatureHeader,
            out string deviceId, out long reqTs, out string signature))
        {
            return Error(401, "invalid_signature");
        }

        if (!SyncCrypto.IsWithinReplayWindow(nowMs, reqTs))
        {
            return Error(401, "clock_skew", serverTime: nowMs);
        }

        PairingSession? activeSession = _pairingManager.GetActiveSession();
        if (activeSession is null)
        {
            return Error(401, "invalid_or_expired_token");
        }

        (byte[] hmacKey, byte[] encKey) = SyncCrypto.DeriveKeys(activeSession.SecretBytes);

        if (!SyncCrypto.VerifySignature(hmacKey, request.Method, request.PathAndQuery, deviceId, reqTs, request.RawBody, signature))
        {
            return Error(401, "invalid_signature");
        }

        if (!TryDecryptPayload(encKey, deviceId, reqTs, request.RawBody, SyncJsonContext.Default.PairRequest, out PairRequest? pairReq) ||
            pairReq is null)
        {
            return Error(401, "decrypt_failed");
        }

        if (string.IsNullOrWhiteSpace(pairReq.DeviceId) ||
            string.IsNullOrWhiteSpace(pairReq.DeviceName) ||
            string.IsNullOrWhiteSpace(pairReq.Platform))
        {
            return Error(400, "invalid_payload");
        }

        if (!string.Equals(pairReq.DeviceId.Trim(), deviceId, StringComparison.Ordinal))
        {
            return Error(401, "invalid_signature");
        }

        if (!_pairingManager.TryValidateAndConsume(pairReq.PairingToken, out PairingSession? consumed) || consumed is null)
        {
            return Error(401, "invalid_or_expired_token");
        }

        var peer = new SyncPeerRecord(
            DeviceId: pairReq.DeviceId.Trim(),
            DeviceName: pairReq.DeviceName.Trim(),
            Platform: pairReq.Platform.Trim().ToLowerInvariant(),
            SharedSecretB64: Convert.ToBase64String(consumed.SecretBytes),
            PairedAtMs: nowMs,
            LastSyncAtMs: null,
            LastClientSeq: 0,
            Revoked: false);

        await _database.UpsertSyncPeerAsync(peer, cancellationToken).ConfigureAwait(false);

        long respTs = NowMs();
        var respDto = new PairResponse
        {
            Paired = true,
            ServerDeviceId = _getServerDeviceId(),
            ServerDeviceName = _getServerDeviceName(),
            ServerTime = respTs
        };

        SyncHttpResponse response = BuildEncryptedSignedResponse(
            request.PathAndQuery,
            hmacKey,
            encKey,
            respTs,
            respDto,
            SyncJsonContext.Default.PairResponse,
            peerDeviceId: peer.DeviceId,
            peerDeviceName: peer.DeviceName);

        PeerPaired?.Invoke(this, new PeerPairedEventArgs(peer));
        return response;
    }

    public async Task<SyncHttpResponse> HandlePullAsync(
        SyncHttpRequest request,
        CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(request);
        long nowMs = NowMs();

        var (authError, peer, hmacKey, encKey, reqTs) = await AuthenticatePeerHttpRequestAsync(
            request, nowMs, cancellationToken).ConfigureAwait(false);
        if (authError is not null || peer is null || hmacKey is null || encKey is null)
        {
            return authError!;
        }

        if (!TryDecryptPayload(encKey, peer.DeviceId, reqTs, request.RawBody, SyncJsonContext.Default.SyncPullRequest, out SyncPullRequest? pullReq) ||
            pullReq is null)
        {
            return Error(401, "decrypt_failed");
        }

        long sinceSeq = Math.Max(0, pullReq.SinceSeq);
        var (currentSeq, digest, changes) = await _repository.ExportChangesSinceAsync(
            sinceSeq: sinceSeq,
            full: pullReq.Full,
            clientDigest: pullReq.ClientDigest,
            cancellationToken: cancellationToken).ConfigureAwait(false);

        long respTs = NowMs();
        await _database.UpdateSyncPeerLastSyncAsync(peer.DeviceId, respTs, cancellationToken: cancellationToken)
            .ConfigureAwait(false);

        var respDto = new SyncPullResponse
        {
            ServerSeq = currentSeq,
            ServerDigest = digest,
            ServerTime = respTs,
            IsFull = pullReq.Full,
            Changes = changes
        };

        SyncHttpResponse response = BuildEncryptedSignedResponse(
            request.PathAndQuery,
            hmacKey,
            encKey,
            respTs,
            respDto,
            SyncJsonContext.Default.SyncPullResponse,
            peerDeviceId: peer.DeviceId,
            peerDeviceName: peer.DeviceName);

        SyncPullServed?.Invoke(this, new SyncPullServedEventArgs(peer, currentSeq, changes.TotalCount, pullReq.Full));
        return response;
    }

    public async Task<SyncHttpResponse> HandlePushAsync(
        SyncHttpRequest request,
        CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(request);
        long nowMs = NowMs();

        var (authError, peer, hmacKey, encKey, reqTs) = await AuthenticatePeerHttpRequestAsync(
            request, nowMs, cancellationToken).ConfigureAwait(false);
        if (authError is not null || peer is null || hmacKey is null || encKey is null)
        {
            return authError!;
        }

        if (!TryDecryptPayload(encKey, peer.DeviceId, reqTs, request.RawBody, SyncJsonContext.Default.SyncPushRequest, out SyncPushRequest? pushReq) ||
            pushReq is null)
        {
            return Error(401, "decrypt_failed");
        }

        MergeRemoteResult mergeResult;
        try
        {
            mergeResult = await _repository.MergeRemoteChangesAsync(
                pushReq.Changes ?? new SyncChangeset(),
                originDeviceId: peer.DeviceId,
                nowMs: nowMs,
                cancellationToken: cancellationToken).ConfigureAwait(false);
        }
        catch (Exception ex) when (ex is ArgumentException or FormatException)
        {
            return Error(400, "invalid_payload", message: ex.Message);
        }
        catch (SqliteException ex) when (ex.SqliteExtendedErrorCode == 787 ||
                                         (ex.SqliteErrorCode == 19 &&
                                          ex.Message.Contains("FOREIGN KEY", StringComparison.OrdinalIgnoreCase)))
        {
            // S-20: Orphan FK reference in push payload returns HTTP 400 orphan_reference (not 500).
            return Error(400, "orphan_reference", message: ex.Message);
        }

        long respTs = NowMs();
        await _database.UpdateSyncPeerLastSyncAsync(
            peer.DeviceId,
            respTs,
            lastClientSeq: pushReq.ClientSeq,
            cancellationToken: cancellationToken).ConfigureAwait(false);

        bool digestMatched = !string.IsNullOrEmpty(pushReq.ClientDigest) &&
            string.Equals(pushReq.ClientDigest, mergeResult.PostMergeDigest, StringComparison.OrdinalIgnoreCase);

        var respDto = new SyncPushResponse
        {
            Accepted = true,
            PrePushServerSeq = mergeResult.PreMergeSeq,
            ServerSeq = mergeResult.PostMergeSeq,
            ServerDigest = mergeResult.PostMergeDigest,
            ServerTime = respTs,
            AppliedCount = mergeResult.AppliedCount,
            DigestMatched = digestMatched
        };

        SyncHttpResponse response = BuildEncryptedSignedResponse(
            request.PathAndQuery,
            hmacKey,
            encKey,
            respTs,
            respDto,
            SyncJsonContext.Default.SyncPushResponse,
            peerDeviceId: peer.DeviceId,
            peerDeviceName: peer.DeviceName,
            appliedCount: mergeResult.AppliedCount);

        RemoteSyncMerged?.Invoke(this, new RemoteSyncMergedEventArgs(
            peer,
            mergeResult.PreMergeSeq,
            mergeResult.PostMergeSeq,
            mergeResult.AppliedCount,
            digestMatched,
            mergeResult.CancelledOccurrenceIds));

        return response;
    }

    public async Task<WsAuthResult> VerifyWebSocketUpgradeAsync(
        string pathAndQuery,
        string? deviceIdHeader,
        string? timestampHeader,
        string? signatureHeader,
        CancellationToken cancellationToken = default)
    {
        long nowMs = NowMs();

        if (!TryParseAuthHeaders(deviceIdHeader, timestampHeader, signatureHeader,
            out string deviceId, out long reqTs, out string signature))
        {
            return new WsAuthResult(false, 401, SerializeError("invalid_signature"), null);
        }

        if (!SyncCrypto.IsWithinReplayWindow(nowMs, reqTs))
        {
            return new WsAuthResult(false, 401, SerializeError("clock_skew", serverTime: nowMs), null);
        }

        SyncPeerRecord? peer = await _database.GetSyncPeerAsync(deviceId, cancellationToken).ConfigureAwait(false);
        if (peer is null || peer.Revoked)
        {
            return new WsAuthResult(false, 401, SerializeError("unknown_peer"), null);
        }

        byte[] sharedSecret;
        try
        {
            sharedSecret = SyncCrypto.DecodeSharedSecret(peer.SharedSecretB64);
        }
        catch (Exception ex) when (ex is FormatException or ArgumentException)
        {
            return new WsAuthResult(false, 401, SerializeError("invalid_signature"), null);
        }

        (byte[] hmacKey, _) = SyncCrypto.DeriveKeys(sharedSecret);
        if (!SyncCrypto.VerifySignature(hmacKey, "GET", pathAndQuery, deviceId, reqTs, ReadOnlySpan<byte>.Empty, signature))
        {
            return new WsAuthResult(false, 401, SerializeError("invalid_signature"), null);
        }

        // S-26: Reject replayed WebSocket upgrade signatures within the 10-minute sliding LRU window.
        if (!TryRecordWsUpgradeNonce(deviceId, reqTs, signature, nowMs))
        {
            return new WsAuthResult(false, 401, SerializeError("replay_detected"), null);
        }

        return new WsAuthResult(true, 200, null, peer);
    }

    private bool TryRecordWsUpgradeNonce(string deviceId, long reqTs, string signature, long nowMs)
    {
        // P1-5: Normalize hex signature casing so toggling A-F/a-f cannot bypass the 10-minute WS replay window.
        string normalizedSig = signature.Trim().ToLowerInvariant();
        string replayKey = $"{deviceId}|{reqTs.ToString(CultureInfo.InvariantCulture)}|{normalizedSig}";
        lock (_wsReplayLock)
        {
            // Lazily evict expired entries from the tail (oldest first).
            while (_wsReplayOrder.Last is LinkedListNode<(string Key, long SeenAtMs)> tail &&
                   nowMs - tail.Value.SeenAtMs > WsReplayWindowMs)
            {
                _wsReplayOrder.RemoveLast();
                _wsReplayIndex.Remove(tail.Value.Key);
            }

            if (_wsReplayIndex.ContainsKey(replayKey))
            {
                return false;
            }

            while (_wsReplayOrder.Count >= WsReplayCacheMaxEntries &&
                   _wsReplayOrder.Last is LinkedListNode<(string Key, long SeenAtMs)> oldest)
            {
                _wsReplayOrder.RemoveLast();
                _wsReplayIndex.Remove(oldest.Value.Key);
            }

            LinkedListNode<(string Key, long SeenAtMs)> node = _wsReplayOrder.AddFirst((replayKey, nowMs));
            _wsReplayIndex[replayKey] = node;
            return true;
        }
    }

    private async Task<(SyncHttpResponse? ErrorResponse, SyncPeerRecord? Peer, byte[]? HmacKey, byte[]? EncKey, long ReqTs)>
        AuthenticatePeerHttpRequestAsync(
            SyncHttpRequest request,
            long nowMs,
            CancellationToken cancellationToken)
    {
        if (!TryParseAuthHeaders(request.DeviceIdHeader, request.TimestampHeader, request.SignatureHeader,
            out string deviceId, out long reqTs, out string signature))
        {
            return (Error(401, "invalid_signature"), null, null, null, 0);
        }

        if (!SyncCrypto.IsWithinReplayWindow(nowMs, reqTs))
        {
            return (Error(401, "clock_skew", serverTime: nowMs), null, null, null, 0);
        }

        SyncPeerRecord? peer = await _database.GetSyncPeerAsync(deviceId, cancellationToken).ConfigureAwait(false);
        if (peer is null || peer.Revoked)
        {
            return (Error(401, "unknown_peer"), null, null, null, 0);
        }

        byte[] sharedSecret;
        try
        {
            sharedSecret = SyncCrypto.DecodeSharedSecret(peer.SharedSecretB64);
        }
        catch (Exception ex) when (ex is FormatException or ArgumentException)
        {
            return (Error(401, "invalid_signature"), null, null, null, 0);
        }

        (byte[] hmacKey, byte[] encKey) = SyncCrypto.DeriveKeys(sharedSecret);
        if (!SyncCrypto.VerifySignature(hmacKey, request.Method, request.PathAndQuery, deviceId, reqTs, request.RawBody, signature))
        {
            return (Error(401, "invalid_signature"), null, null, null, 0);
        }

        return (null, peer, hmacKey, encKey, reqTs);
    }

    private SyncHttpResponse BuildEncryptedSignedResponse<T>(
        string requestPathAndQuery,
        byte[] hmacKey,
        byte[] encKey,
        long serverTimestampMs,
        T payload,
        JsonTypeInfo<T> typeInfo,
        string? peerDeviceId = null,
        string? peerDeviceName = null,
        int appliedCount = 0)
    {
        string serverDeviceId = _getServerDeviceId();
        byte[] plaintextBytes = JsonSerializer.SerializeToUtf8Bytes(payload, typeInfo);
        EncryptedEnvelope envelope = SyncCrypto.EncryptEnvelope(encKey, serverDeviceId, serverTimestampMs, plaintextBytes);
        byte[] envelopeBytes = JsonSerializer.SerializeToUtf8Bytes(envelope, SyncJsonContext.Default.EncryptedEnvelope);

        string sig = SyncCrypto.Sign(hmacKey, "RESP", requestPathAndQuery, serverDeviceId, serverTimestampMs, envelopeBytes);
        var headers = new Dictionary<string, string>(StringComparer.Ordinal)
        {
            [SyncCrypto.HeaderDevice] = serverDeviceId,
            [SyncCrypto.HeaderTimestamp] = serverTimestampMs.ToString(CultureInfo.InvariantCulture),
            [SyncCrypto.HeaderSignature] = sig
        };

        return new SyncHttpResponse(
            StatusCode: 200,
            Body: envelopeBytes,
            Headers: headers,
            PeerDeviceId: peerDeviceId,
            PeerDeviceName: peerDeviceName,
            AppliedCount: appliedCount);
    }

    private static bool TryParseAuthHeaders(
        string? deviceIdHeader,
        string? timestampHeader,
        string? signatureHeader,
        out string deviceId,
        out long timestampMs,
        out string signature)
    {
        deviceId = string.Empty;
        timestampMs = 0;
        signature = string.Empty;

        if (string.IsNullOrWhiteSpace(deviceIdHeader) ||
            string.IsNullOrWhiteSpace(timestampHeader) ||
            string.IsNullOrWhiteSpace(signatureHeader))
        {
            return false;
        }

        if (!long.TryParse(timestampHeader.Trim(), NumberStyles.Integer, CultureInfo.InvariantCulture, out timestampMs))
        {
            return false;
        }

        deviceId = deviceIdHeader.Trim();
        signature = signatureHeader.Trim();
        return true;
    }

    private static bool TryDecryptPayload<T>(
        byte[] encKey,
        string deviceId,
        long reqTs,
        byte[] rawBody,
        JsonTypeInfo<T> typeInfo,
        out T? result)
    {
        result = default;
        if (rawBody is null || rawBody.Length == 0)
        {
            return false;
        }

        EncryptedEnvelope? envelope;
        try
        {
            envelope = JsonSerializer.Deserialize(rawBody, SyncJsonContext.Default.EncryptedEnvelope);
        }
        catch (JsonException)
        {
            return false;
        }

        if (envelope is null)
        {
            return false;
        }

        byte[] plaintext;
        try
        {
            plaintext = SyncCrypto.DecryptEnvelope(encKey, deviceId, reqTs, envelope);
        }
        catch (CryptographicException)
        {
            return false;
        }

        try
        {
            result = JsonSerializer.Deserialize(plaintext, typeInfo);
            return result is not null;
        }
        catch (JsonException)
        {
            return false;
        }
    }

    private static SyncHttpResponse Error(int statusCode, string errorCode, long? serverTime = null, string? message = null) =>
        new(statusCode, SerializeError(errorCode, serverTime, message), EmptyHeaders);

    private static byte[] SerializeError(string errorCode, long? serverTime = null, string? message = null)
    {
        var dto = new ErrorResponse
        {
            Error = errorCode,
            ServerTime = serverTime,
            Message = message
        };
        return JsonSerializer.SerializeToUtf8Bytes(dto, SyncJsonContext.Default.ErrorResponse);
    }
}
