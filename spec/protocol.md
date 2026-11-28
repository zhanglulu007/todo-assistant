# TodoAssistant LAN Protocol (draft, protocol version 1)

This is the shared contract between the Android app (`android/`) and the Windows app (`windows/`).
Both implementations MUST follow this document and pass the shared vectors in `spec/vectors/`.

Status: **M0 subset** (discovery + ping). Sync endpoints are added in M2.

## 1. Identity

- `deviceId`: UUIDv7 string, generated once on first launch, persisted locally, never changes.
- `deviceName`: human readable (Windows: machine name; Android: `Build.MODEL`, user-editable later).
- `platform`: `"windows"` | `"android"`.

## 2. Roles

- Windows runs the **sync server** (always on, tray resident).
- Android is the **client** and initiates all connections.
- Data authority is decided by HLC (see M2), never by role.

## 3. Discovery

Order of attempts on the client:

1. **mDNS / DNS-SD**
   - Service type: `_todoassist._tcp` (domain `local.`)
   - Instance name: `deviceName` of the PC
   - Port: the HTTP port (default `52817`)
   - TXT records: `id=<deviceId>`, `v=1` (protocol version), `name=<deviceName>`
2. **UDP broadcast fallback** (M2): client sends `TODOASSIST_DISCOVER 1` to `255.255.255.255:52818`; server replies unicast with the ping JSON.
3. **Last known address** (persisted after a successful sync).
4. **Manual address** entered by the user (`host:port`).

Windows installer/first run must add an inbound firewall rule for TCP 52817 and UDP 52818 (private networks).

## 4. HTTP API

Base URL: `http://<host>:<port>/api/v1`. Content type `application/json; charset=utf-8`.
JSON uses camelCase. Timestamps are Unix epoch **milliseconds** (int64) unless stated otherwise.

> M0 is plain HTTP without auth. M2 adds pairing (QR code with 32-byte secret), HMAC request signing
> and AES-GCM payload encryption. Clients must be ready to send headers `X-TA-Device`, `X-TA-Ts`, `X-TA-Sig` later.

### `GET /api/v1/ping`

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

Clients use `serverTime` to estimate clock offset (`offset = serverTime - (sendTime + rtt/2)`), logged for diagnostics.

### Planned (M2)

- `POST /api/v1/pair` – pairing handshake
- `POST /api/v1/sync/pull` – changes since peer seq + digest
- `POST /api/v1/sync/push` – client changes
- `GET  /api/v1/ws` – WebSocket for realtime change notifications
