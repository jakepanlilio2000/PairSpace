# LAN Pairing & Sync — design note

Status: design accepted; phase 1 (crypto/protocol core) in progress.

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
- Delete-all removes peer table, transport keys, sync cursors and the beta module store.
- Export includes peers (public keys only) and sync events (decrypted) for portability.

## Rollout

1. **Phase 1 — core (this iteration):** crypto primitives, SAS derivation, frame codec,
   replay window, event merge; all pure JVM and unit-tested.
2. Phase 2 — TCP transport + in-process end-to-end test with two loopback endpoints.
3. Phase 3 — pairing UI (QR/manual code, SAS confirmation, revoke), manifest/export/wipe wiring.
4. Phase 4 — sync of chat/check-ins/location, conflict UI, last-synced surfaces.

## Open questions

- QR generation without a third-party library (draw the matrix ourselves) vs 8-char manual code only.
- Whether to allow an optional UDP beacon (off by default) to avoid typing an IP address.
- Key rotation cadence and how silent rotation interacts with SAS pinning.
