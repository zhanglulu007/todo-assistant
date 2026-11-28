# TodoAssistant Sync Fuzzer (`tools/sync-fuzzer`)

Cross-peer randomized consistency fuzzer for TodoAssistant LAN Sync Protocol v1 (`spec/protocol.md`).

## What It Verifies
1. **Real Kestrel HTTP + WebSocket Server** (`SyncProtocolProcessor` + real SQLite WAL DB).
2. **Encrypted Pairing & Replay Protection**: `PairingUri` parsing, AES-256-GCM + HMAC-SHA256 `/api/v1/pair`, and 401 rejection on single-use token replay.
3. **Authenticated WebSocket**: `/api/v1/ws` `hello`, `ping`/`pong`, and live `data_changed` broadcast on local server writes.
4. **Randomized Multi-Peer Concurrent Fuzzing**:
   - Independent SQLite WAL DBs per peer with simulated clock skews (`-45s`, `+35s`, etc.).
   - Concurrent offline/online mutations across all 8 trigger types, subtasks, occurrence transitions (`done`/`skip`/`snooze`/`fire`/`reopen`), soft-delete tombstones, and offline same-name Chinese tags.
   - Injected cursor drift verifying **digest mismatch → full-sync fallback** convergence.
5. **Assertions**: Bit-for-bit identical canonical SHA-256 digest, exact row-by-row equality across all 5 tables (`tasks`, `occurrences`, `tags`, `task_tags`, `action_logs`), and strict no-op idempotence (`0` rows transferred, unchanged `local_seq`).

## Run

```powershell
dotnet run --project tools/sync-fuzzer/SyncFuzzer.csproj -- --seed 20261128 --rounds 250 --clients 2
```
