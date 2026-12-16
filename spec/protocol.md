# TodoAssistant LAN Sync Protocol (v1 — M2 Full Specification)

This is the shared contract between the Android app (`android/`) and the Windows app (`windows/`).
Both implementations MUST follow this document and pass ALL 9 shared golden test vectors in `spec/vectors/`:
- `spec/vectors/hlc_vectors.json`
- `spec/vectors/recurrence_vectors.json`
- `spec/vectors/nag_policy_vectors.json`
- `spec/vectors/dnd_summary_vectors.json`
- `spec/vectors/attention_vectors.json`
- `spec/vectors/presentation_vectors.json`
- `spec/vectors/nl_parser_vectors.json`
- `spec/vectors/sync_crypto_vectors.json`
- `spec/vectors/sync_merge_vectors.json`

Status: **M2 Complete Protocol v1** (Discovery + Pairing + Auth/Encryption + Incremental/Full LWW Sync + WebSocket + UDP Fallback + Pre-Fire Quick Check).

---

## 1. Identity & Roles

- `deviceId`: RFC 9562 UUIDv7 lowercase string (`36` chars), generated once on first launch, persisted locally, never changes.
- `deviceName`: human readable (Windows: machine name; Android: `Build.MODEL`).
- `platform`: `"windows"` | `"android"`.
- **Roles**:
  - Windows runs the **sync server** (always on, tray resident, HTTP + WebSocket + UDP discovery).
  - Android is the **client** and initiates all connections.
  - **Data authority is ALWAYS decided by HLC (LWW), NEVER by server/client role.**

---

## 2. Discovery & Online Announcement

### 2.1 Discovery Order on Client (Android)

When paired with server `serverDeviceId`:
1. **Last known / manual endpoint** (if configured or previously reachable — fast path for LAN & Tailscale/VPN).
2. **mDNS / DNS-SD**:
   - Service type: `_todoassist._tcp` (domain `local.`)
   - Instance name: sanitized `deviceName` of the PC
   - Port: actual bound HTTP port (default `52817`)
   - TXT records: `id=<deviceId>`, `v=1`, `name=<deviceName>`
   - Client filters by `id == serverDeviceId` (automatically follows DHCP IP changes).
3. **UDP Broadcast Fallback** (port `52818`):
   - Client broadcasts UTF-8 `"TODOASSIST_DISCOVER 1"` to `255.255.255.255:52818`.
   - Windows listens on UDP `52818` and replies unicast to the sender with Ping JSON plus `"port"`:
     ```json
     {
       "app": "todoassistant",
       "protocol": 1,
       "deviceId": "0192f0c4-6f1e-7c3a-9b2d-4a5e6f708192",
       "deviceName": "DESKTOP-ABC",
       "platform": "windows",
       "serverTime": 1764316800000,
       "port": 52817
     }
     ```
4. **Manual address** entered by the user (`host:port`, including Tailscale/ZeroTier IPs).

### 2.2 PC Online Announcement (UDP `52818`)

On Windows startup, resume from sleep (`WM_POWERBROADCAST`), or network address change, Windows broadcasts UTF-8:
```text
TODOASSIST_ONLINE 1 <serverDeviceId> <httpPort>
```
to `255.255.255.255:52818` (and directed subnet broadcast addresses), 2–3 packets spaced 400 ms apart.
When Android receives an announcement whose `<serverDeviceId>` matches its paired PC, it records the sender's IP + `<httpPort>` and triggers an immediate incremental sync.

Windows firewall inbound rules MUST permit TCP `52817` and UDP `52818` (private networks).

---

## 3. Security: Pairing, Key Derivation, Request Signing & Payload Encryption

### 3.1 Pairing URI (QR Code & Copyable Code)

Windows starts a short-lived pairing session (TTL = 5 minutes, single-use upon successful pairing, refreshable on demand) with:
- `secret`: 32 cryptographically random bytes, encoded as **Base64URL without padding** (`-`, `_`, no `=`, 43 chars).
- `token`: 16 cryptographically random bytes, encoded as lowercase hex (32 chars).

Canonical URI format:
```text
todoassist://pair?v=1&id=<serverDeviceId>&name=<urlEncodedUtf8DeviceName>&hosts=<commaSeparatedIpv4s>&port=<httpPort>&secret=<base64url32Bytes>&token=<hexToken>
```
- URL encoding of `name` uses standard RFC 3986 percent-encoding (`%20` or `+` accepted when decoding; canonical encoder uses percent-encoding with `%20` for spaces).
- `hosts` is a comma-separated list of candidate LAN IPv4 addresses (preferred LAN adapters first).

### 3.2 Key Derivation

From the 32-byte raw `sharedSecret`:
```text
hmacKey = HMAC-SHA256(key = sharedSecret, msg = UTF8("todoassistant-v1-hmac"))  // 32 bytes
encKey  = HMAC-SHA256(key = sharedSecret, msg = UTF8("todoassistant-v1-enc"))   // 32 bytes (AES-256)
```

### 3.3 HTTP Request & Response Signing

All authenticated HTTP/WebSocket requests MUST include:
- `X-TA-Device`: sender's `deviceId` (UUIDv7 string)
- `X-TA-Ts`: Unix epoch milliseconds as base-10 integer string
- `X-TA-Sig`: lowercase 64-char hex of `HMAC-SHA256(hmacKey, UTF8(canonicalString))`

Canonical string:
```text
{METHOD}\n{PATH_AND_QUERY}\n{X-TA-Device}\n{X-TA-Ts}\n{lowercaseHex(SHA256(rawBodyBytes))}
```
- `{METHOD}`: uppercase HTTP method (`GET`, `POST`).
- `{PATH_AND_QUERY}`: exact request path starting with `/`, plus `?query` if non-empty (e.g., `/api/v1/sync/pull`, `/api/v1/ws`).
- For empty body (such as `GET /api/v1/ws`), `rawBodyBytes` is 0 bytes (`SHA256("") = e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855`).
- **Replay window**: Server rejects requests where `|serverNowMs - X-TA-Ts| > 300_000` (5 minutes) with HTTP `401` JSON `{"error":"clock_skew","serverTime":<ms>}`.
- Authenticated HTTP responses (`200` from `/pair`, `/sync/pull`, `/sync/push`) also carry `X-TA-Device` (server's `deviceId`), `X-TA-Ts` (server's timestamp), and `X-TA-Sig` computed with `METHOD = "RESP"`, `PATH_AND_QUERY = <requestPath>` (e.g. `RESP\n/api/v1/sync/pull\n<serverDeviceId>\n<serverTs>\n<sha256Hex(rawResponseBody)>`). Client MUST verify the response signature and decrypt using the response's `X-TA-Device` and `X-TA-Ts`.

### 3.4 Payload Encryption Envelope (AES-256-GCM)

All authenticated JSON request/response bodies are wrapped in:
```json
{
  "v": 1,
  "nonce": "<standard Base64 of 12 random bytes>",
  "ciphertext": "<standard Base64 of AES-256-GCM ciphertext || 16-byte authentication tag>"
}
```
- Key: `encKey` (32 bytes, AES-256).
- Nonce: 12 random bytes per message (never reused).
- Tag length: 128 bits (16 bytes), appended to the end of ciphertext (RFC 5116 / Java `AES/GCM/NoPadding` convention).
- AAD (Associated Authenticated Data): UTF-8 bytes of `"{X-TA-Device}|{X-TA-Ts}"`.
- `X-TA-Sig` is computed over the **raw UTF-8 bytes of the serialized `EncryptedEnvelope` JSON** (Encrypt-then-MAC).

---

## 4. Sync Data Wire Schema & Merge Semantics

### 4.1 Wire DTOs (`SyncChangeset`)

JSON uses `camelCase`, `int64` UTC epoch milliseconds, lowercase `snake_case` enum strings. `localSeq` is strictly local and MUST NOT be transmitted on the wire.

```json
{
  "tasks": [
    {
      "id": "uuidv7",
      "title": "string",
      "notes": "string",
      "triggerType": "once|rrule|interval|timer|deadline|lunar|workday|inbox",
      "rrule": "string|null",
      "intervalDays": 7,
      "timerMinutes": 45,
      "dueAtMs": 1796086800000,
      "timeOfDayMinutes": 540,
      "timezone": "Asia/Shanghai",
      "leadRemindersJson": "[]",
      "lunarMonth": null,
      "lunarDay": null,
      "lunarIsLeap": false,
      "ackMode": "notify|confirm|alarm",
      "nagPolicyJson": "{\"intervalMinutes\":10,\"maxCount\":6,\"graceMinutes\":120}",
      "calendarMode": "off|display|remind",
      "subtasksJson": "[]",
      "archived": false,
      "createdAtMs": 1764316800000,
      "updatedAtMs": 1764316800000,
      "hlc": "001764316800000-0000-0192f0c4-...",
      "deleted": false
    }
  ],
  "occurrences": [
    {
      "id": "{taskId}@{scheduledAtMs}",
      "taskId": "uuidv7",
      "scheduledAtMs": 1796086800000,
      "state": "pending|fired|snoozed|done|skipped|missed",
      "snoozeUntilMs": null,
      "nagCount": 0,
      "firedLeadIndicesJson": "[]",
      "nextFireAtMs": 1796086800000,
      "lastFiredAtMs": null,
      "completedAtMs": null,
      "updatedAtMs": 1764316800000,
      "hlc": "001764316800000-0001-0192f0c4-...",
      "deleted": false
    }
  ],
  "tags": [
    {
      "id": "uuidv7",
      "name": "家务",
      "colorHex": "#2563EB",
      "hlc": "001764316800000-0002-0192f0c4-...",
      "deleted": false
    }
  ],
  "taskTags": [
    {
      "taskId": "uuidv7",
      "tagId": "uuidv7",
      "hlc": "001764316800000-0003-0192f0c4-...",
      "deleted": false
    }
  ],
  "actionLogs": [
    {
      "id": "uuidv7",
      "occurrenceId": "{taskId}@{scheduledAtMs}",
      "taskId": "uuidv7",
      "action": "done|skip|snooze|start_timer|fire|miss|reopen",
      "deviceId": "uuidv7",
      "atMs": 1764316900000,
      "payloadJson": null
    }
  ]
}
```

### 4.2 Deterministic LWW Merge Rules

Merge MUST execute inside a single atomic SQLite transaction in foreign-key order:
1. `tasks` (PK: `id`)
2. `tags` (PK: `id`)
3. `occurrences` (PK: `id`)
4. `task_tags` (PK: `(taskId, tagId)`)
5. `action_logs` (PK: `id`)

Rules:
- **HLC Advancement**: For every incoming record with an `hlc` field (`tasks`, `tags`, `occurrences`, `task_tags`), advance the local HLC clock via `hlcClock.receive(remote.hlc, nowMs)` (even if local wins), so future local writes causally follow all observed remote events.
- **Mutable tables (`tasks`, `tags`, `occurrences`, `task_tags`)**:
  - If local row does not exist: **INSERT** remote row verbatim (preserving `remote.hlc`), assigning a fresh monotonic `local_seq = nextLocalSeq()`. Increment `appliedCount`.
  - If local row exists: compare `CompareOrdinal(remote.hlc, local.hlc)`:
    - `> 0` (remote strictly newer): **UPDATE** local row with remote fields verbatim (preserving `remote.hlc`), assigning `local_seq = nextLocalSeq()`. Increment `appliedCount`.
    - `<= 0` (local equal or newer): **NO-OP** (do NOT write, do NOT bump `local_seq`).
- **Tombstones**: Soft-deleted records (`deleted = true`) participate in LWW identically to active records and are never hard-deleted.
- **Same-name Tags**: `tags.name` MUST NOT have a strict SQLite `UNIQUE` constraint; offline-created tags with identical names on two devices have distinct UUIDv7 IDs and both survive merge deterministically, preserving commutativity and digest convergence.
- **Append-only `action_logs`**:
  - If `id` does not exist locally: **INSERT** row with `local_seq = nextLocalSeq()`. Increment `appliedCount`.
  - If `id` already exists locally: **NO-OP** (immutable).

### 4.3 Canonical Full-Dataset Digest

To detect any drift and trigger full-sync fallback, both ends compute an identical SHA-256 hex digest over ALL rows (including `deleted = true` tombstones!) in fixed order, sorted by ASCII/UTF-8 ordinal PK:

1. `tasks` sorted by `id` ASC: `T|{id}|{hlc}|{deleted?1:0}\n`
2. `occurrences` sorted by `id` ASC: `O|{id}|{hlc}|{deleted?1:0}\n`
3. `tags` sorted by `id` ASC: `G|{id}|{hlc}|{deleted?1:0}\n`
4. `task_tags` sorted by `task_id` ASC, `tag_id` ASC: `L|{taskId}|{tagId}|{hlc}|{deleted?1:0}\n`
5. `action_logs` sorted by `id` ASC: `A|{id}\n`

`digest = lowercaseHex(SHA-256(UTF8(concatenatedLines)))`. An empty database hashes empty bytes (`e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855`).

---

## 5. HTTP & WebSocket Endpoints

Base URL: `http://<host>:<port>/api/v1`. Content-Type: `application/json; charset=utf-8`.

### 5.1 `GET /api/v1/ping` (Unauthenticated)

Response `200`:
```json
{
  "app": "todoassistant",
  "protocol": 1,
  "deviceId": "0192f0c4-6f1e-7c3a-9b2d-4a5e6f708192",
  "deviceName": "DESKTOP-ABC",
  "platform": "windows",
  "serverTime": 1764316800000
}
```

### 5.2 `POST /api/v1/pair` (Encrypted + Signed with QR `secret`)

Decrypted Request:
```json
{
  "pairingToken": "0123456789abcdef0123456789abcdef",
  "deviceId": "0192f0c4-6f1e-7c3a-9b2d-4a5e6f708199",
  "deviceName": "24129PN74C",
  "platform": "android"
}
```

Decrypted Response `200`:
```json
{
  "paired": true,
  "serverDeviceId": "0192f0c4-6f1e-7c3a-9b2d-4a5e6f708192",
  "serverDeviceName": "DESKTOP-ABC",
  "serverTime": 1764316800000
}
```

Errors: `401` (`invalid_signature`, `clock_skew`, `invalid_or_expired_token`, `decrypt_failed`).

### 5.3 `POST /api/v1/sync/pull` (Encrypted + Signed with Peer `secret`)

Decrypted Request:
```json
{
  "sinceSeq": 0,
  "clientDigest": "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
  "full": false
}
```

Decrypted Response `200`:
```json
{
  "serverSeq": 42,
  "serverDigest": "...",
  "serverTime": 1764316800000,
  "isFull": false,
  "changes": { "tasks": [], "occurrences": [], "tags": [], "taskTags": [], "actionLogs": [] }
}
```
- If `full == false && sinceSeq == currentServerSeq && clientDigest == currentServerDigest`: server returns an empty `changes` object immediately (fast path for pre-fire quick checks).
- If `full == true`: server returns all rows across all 5 tables (`isFull = true`).

### 5.4 `POST /api/v1/sync/push` (Encrypted + Signed with Peer `secret`)

Decrypted Request:
```json
{
  "clientSeq": 18,
  "clientDigest": "...",
  "changes": { "tasks": [], "occurrences": [], "tags": [], "taskTags": [], "actionLogs": [] }
}
```

Decrypted Response `200`:
```json
{
  "accepted": true,
  "prePushServerSeq": 42,
  "serverSeq": 45,
  "serverDigest": "...",
  "serverTime": 1764316800000,
  "appliedCount": 3,
  "digestMatched": true
}
```
- `prePushServerSeq` is the server's `local_seq` immediately before applying this push inside the serialized write transaction.
- If `prePushServerSeq == clientLastPulledServerSeq`, client may immediately advance `lastPulledServerSeq = serverSeq` without an unnecessary echo pull on the next sync.

### 5.5 Standard Sync Cycle & Full-Sync Fallback

1. Client calls `POST /api/v1/sync/pull` with `sinceSeq = lastPulledServerSeq`, `clientDigest = localDigest()`, `full = false`.
2. Client merges `response.changes` atomically, advances `lastPulledServerSeq = response.serverSeq`.
3. Client collects local changes with `local_seq > lastPushedLocalSeq`.
4. If local changes are non-empty (or `localDigest() != response.serverDigest`):
   - Client calls `POST /api/v1/sync/push`.
   - Advances `lastPushedLocalSeq = pushedMaxSeq`; if `prePushServerSeq == lastPulledServerSeq`, advances `lastPulledServerSeq = pushResponse.serverSeq`.
5. **Digest check & full-sync fallback**:
   - After step 4, compare `localDigest()` with latest `serverDigest`.
   - If still unequal:
     1. `POST /api/v1/sync/pull` with `{sinceSeq: 0, full: true}` -> merge locally.
     2. `POST /api/v1/sync/push` with ALL local rows (`sinceSeq = 0`) -> server merges.
     3. Verify `localDigest() == serverDigest`.

### 5.6 Pre-Fire Quick Check (Android, 1.5s Total Timeout)

Right before `OccurrenceAlarmReceiver` shows a due/nag notification (when paired):
1. Run `POST /api/v1/sync/pull` (`full = false`) against the best-known endpoint with a **strict 1,500 ms total timeout**.
2. If reachable and changes arrive, merge atomically and re-read the firing occurrence from Room:
   - If now `done`, `skipped`, `missed`, `deleted`, or `snoozed` (with `nextFireAtMs > nowMs + 15_000`), or parent task is `deleted`/`archived`: **suppress notification** and cancel/reschedule alarms accordingly.
3. If unreachable, timed out, or error: **ignore and fire notification immediately** (reliability first).

### 5.7 `GET /api/v1/ws` (Authenticated WebSocket)

Upgrade request carries `X-TA-Device`, `X-TA-Ts`, `X-TA-Sig` (empty body hash).
Text JSON messages (no sensitive task content):
- Server → Client on connect: `{"type":"hello","serverDeviceId":"...","serverSeq":45,"serverTime":1764316800000}`
- Server → Client on change: `{"type":"data_changed","serverSeq":46,"serverTime":1764316800100,"originDeviceId":"..."}`
- Client → Server heartbeat: `{"type":"ping","atMs":1764316830000}`
- Server → Client heartbeat reply: `{"type":"pong","serverTime":1764316830002}`

### 5.8 `GET /api/v1/calendar.ics?token=<hex>` (Optional Read-Only Localhost ICS Feed, v1.6.0 / F-16)

Optional Windows-local read-only iCalendar (RFC 5545) subscription endpoint for local desktop calendar clients (e.g., Outlook, Thunderbird, Windows Calendar):
- Disabled by default (`settings.calendarSubscriptionEnabled = false`).
- **Loopback only**: MUST reject non-loopback remote IPs (`!IPAddress.IsLoopback`) with HTTP `403`.
- **Token auth**: MUST compare query parameter `token` against `settings.calendarSubscriptionToken` (32-char lowercase random hex, regeneratable on demand) in constant time; missing/invalid token returns HTTP `401`; disabled feed returns HTTP `404`.
- **Read-only 60-day horizon**: Returns `200 text/calendar; charset=utf-8` (`Cache-Control: no-store`) containing upcoming non-deleted, non-archived scheduled occurrences (`once`, `deadline`, `rrule`, `lunar`, `workday`, `interval`) over the next 60 days without mutating SQLite or advancing `local_seq`.
