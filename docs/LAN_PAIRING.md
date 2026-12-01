# LAN Pairing & Sync — design note

Status: Phase 1 (crypto/protocol core) and Phase 2 (TCP transport + pairing/peers UI) are
implemented and unit-tested. Phase 3 persistence (the `peers` table, export/wipe wiring and real
peer storage) and Phase 4 (content sync) remain open — see the rollout section.

## Goal

Turn PairSpace's simulated partner into a **real two-device pairing** without any
server, account or cloud. Two phones on the same Wi-Fi link once, verify each other
visually, and then exchange encrypted updates while both apps are open.

Non-goals: internet relay, background sync service, multi-partner, group chats.

## Threat model

| Assumed | Mitigation |
|---|---|
| LAN is hostile (passive sniffing, ARP spoofing, rogue AP) | E2E encryption with ephemeral ECDH; nothing readable on the wire |
| Active MITM on first pairing | Short Authentication String (SAS) shown on both devices and compared by the humans |
| Replay / reorder | Per-direction sequence numbers + 64-frame replay window + AES-GCM nonce uniqueness |
| Stolen device | Keys in Android Keystore; app lock; peer revocation; delete-all wipes keys and tables |
| Metadata exposure | No discovery by default (manual IP/QR); no analytics; only ciphertext on the wire |

Out of scope: compromised OS, malicious app with root, traffic correlation by the AP.

## Pairing protocol (v1)

1. **Invite.** Device A generates an ephemeral ECDH P-256 key pair and a random 128-bit
   `pairNonce`; displays `ip:port` and a QR (or 8-char code carrying address + fingerprint).
2. **Hello.** B connects over TCP, sends `PAIRSPACE/1` + its ephemeral public key + nonce.
   A replies with its public key + nonce. Both compute `Z = ECDH(priv, peerPub)`.
3. **Key derivation.** `HKDF-SHA256(Z, salt = nonceA||nonceB, info = "pairspace/pair/v1")`
   yields `k_ab` (confirm), `k_a2b`, `k_b2a`.
4. **SAS.** Six decimal digits derived from `HMAC(k_ab, transcript)`; both devices display it.
   The users compare and confirm. Mismatch ⇒ abort and delete the ephemeral keys.
5. **Persist.** On confirm, store peer `{deviceId, publicKey, lastSasVerifiedAt}` in a new
   `peers` table, plus the shared transport keys in Keystore-wrapped storage. Peer is
   revocable from Settings.

Re-pairing after a wipe or key rotation repeats the same flow; a changed public key for a
known device requires SAS confirmation again.

## Transport

- TCP on an ephemeral port (default 47832), length-prefixed frames (u32 big-endian), JSON payload.
- Frame: `{v:1, dir:"a2b"|"b2a", seq:n, nonce:b64, ciphertext:b64}` where ciphertext is
  AES-256-GCM over the JSON body with AAD = `v|dir|seq`.
- Max frame 64 KiB; handshake timeout 10 s; idle close 30 s; no pipelining beyond 8 frames.

## Sync model

- Local append-only `sync_events(id ULID, entity, op, payload, lamport, originDevice, createdAt)`
  for: chat messages, check-ins, location points, stories, cycle-sharing flags, pinned status.
- `pull(sinceLamport)` returns events older than the peer cursor; `push` sends local events.
- Merge is last-writer-wins on `(lamport, deviceId)` with tombstones for deletes; content
  conflicts are surfaced as "two versions" rather than silently overwritten.
- Sync runs only while the app is in the foreground on the same subnet; a manual "Sync now"
  button and a last-synced indicator keep behaviour predictable. No background service.

## Privacy guarantees added

- Nothing leaves the two devices; the server-based `RemoteBackendProvider` remains optional
  and separate.
- Delete-all clears the pairing session, transport keys and the app-private caches; once the `peers`
  table lands (Phase 3) it, the sync cursors and the peer rows join the same wipe and the export.
- Today the peer session is one in-memory link, so there is nothing on disk to export; the export
  will include peers (public keys only) and sync events (decrypted) when Phase 3/4 ship.

## Rollout

1. **Phase 1 — core (done).** Crypto primitives, SAS derivation, frame codec, replay window, event
   merge; all pure JVM and unit-tested in `PairingCryptoTest`, `PairingCodeTest`, `FrameCodecTest`,
   `ReplayWindowTest` and `SyncMergeTest`.
2. **Phase 2 — transport + pairing UI (done).** `LanTransport` hosts and joins over TCP, performs the
   handshake, shows the SAS and completes a single-peer session; `PeerDirectory` is the storage seam;
   `LanTransportTest` covers the protocol including a loopback end-to-end run. The private
   `PairingActivity` and `PeersActivity` screens are wired into the manifest, the hub's Connection
   group and Settings › Security, and the pairing screen aborts an attempt when it is screenshotted.
3. **Phase 3 — persistence (remaining).** The `peers` table (`deviceId`, public key, last verified
   timestamp, label), Keystore-wrapped transport keys, export/wipe registration (the v7 schema
   change) and revoke-from-Settings. Today the peer session is in memory for one pairing; the peers
   screen renders that session, so a restart requires pairing again.
4. **Discovery and QR (done, 1.1.0).** `features/pairing/NsdDiscovery.kt` advertises and discovers
   `_pairspace._tcp.` with a serialised resolve queue (one resolve, 300 ms gap, depth 8, two
   attempts, 4 s timeout, 30 s window); `pairing/DiscoveryRecord.kt` owns the TXT parse and state
   machine. `domain/qr/` is a pure byte-mode/ECC-M encoder (versions 1–10) and `QrPayload` carries
   `pairspace://pair/1?c=…&e=…&f=…`; `features/pairing/QrView.kt` paints it with palette tokens and a
   four-module quiet zone. Discovery and QR only prefill the invite — the SAS is still the proof.
5. **Zero-knowledge relay (done, 1.1.0; sync engine still open).** `relay/` holds sealed frames by
   public-key fingerprint with no key and no plaintext; `pairing/RelayFrames.kt` seals under the paired
   root keys with AAD `relay/1|from|to|frameId` and `providers/RelayProvider.kt` is the default-off
   HTTPS seam. The engine that decides which events to seal remains Phase 4 work.
6. **Phase 4 — content sync (remaining).** Sync of chat, check-ins, location, roadmap content and
   cycle-sharing flags, the conflict UI, and a last-synced indicator. No background service and no
   internet relay are planned.

## Implemented modules

| File | Role |
|---|---|
| `PairingCrypto` | P-256 ECDH + HKDF-SHA256 + AES-256-GCM, on-curve validation |
| `PairingCode` / `Sas` | 8-character invite code (no look-alike characters), 6-digit safety code |
| `FrameCodec` | u32 length-prefixed frames, 64 KiB cap, AAD `1|dir|seq` |
| `ReplayWindow` | 64-frame sliding window |
| `SyncMerge` | lamport/device LWW, tombstones, conflict surfacing |
| `LanTransport` | TCP host/join, handshake, SAS confirmation, idle/timeout policy |
| `PeerDirectory` | peer lookup/storage seam implemented by the Keystore-backed vault |

## Open questions

- QR generation without a third-party library (draw the matrix ourselves) vs 8-char manual code only.
- Whether to allow an optional UDP beacon (off by default) to avoid typing an IP address.
- Key rotation cadence and how silent rotation interacts with SAS pinning.
