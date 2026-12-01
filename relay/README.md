# PairSpace relay — zero-knowledge store-and-forward

A single-file Node 20 server (standard library only — no `npm install`, no lockfile, no
`node_modules`) that lets two already-paired phones exchange the same sealed frames they would
exchange on a LAN when they are not on the same network. It has **no accounts, no keys and no
plaintext**: a `box` is AES-256-GCM ciphertext sealed under the pair's root keys, so the operator
cannot read, forge or re-address a frame.

The wire contract is pinned in [`contract/v1.json`](contract/v1.json) and shared byte-for-byte with
the Android suite. Design: `docs/design/G_BACKUP_DISCOVERY_RELAY.md` §4.

## Run it

```bash
# 1. tests (offline, no install)
node --test relay/test

# 2. locally
PORT=8080 node relay/server.mjs
curl -s http://127.0.0.1:8080/v1/sync/health
```

### Docker

```bash
docker build -t pairspace-relay relay/
docker run --rm -p 127.0.0.1:8080:8080 pairspace-relay
```

The image is the Node runtime plus `server.mjs` and `contract/`; no build step, no shell tooling.

### Environment

| Variable | Default | Meaning |
|---|---|---|
| `PORT` | `8080` | listen port |
| `HOST` | `0.0.0.0` | bind address (keep it on loopback behind a proxy) |
| `RELAY_TOKEN` | *(unset)* | optional shared bearer token; every route then requires it |
| `RELAY_STATE_DIR` | *(unset)* | optional disk mirror (`<dir>/frames/<fingerprint>/<frameId>.json`, mode 0700); in-memory only by default |
| `MAX_TTL_SECONDS` | `2592000` | upper clamp for a frame's `exp` (30 days) |
| `RATE_PUSH_PER_MINUTE` etc. | see `contract/v1.json` | limits are read from the contract |

## Endpoints

| Method | Path | Purpose |
|---|---|---|
| `POST` | `/v1/sync/push` | queue one opaque box |
| `POST` | `/v1/sync/pull` | fetch frames addressed to a fingerprint (lease, not purge) |
| `POST` | `/v1/sync/ack` | purge delivered frame ids |
| `GET` | `/v1/sync/health` | liveness + frame count |

Trailing slashes are normalised. A push to an unknown/empty queue still returns `200` (no
"is this fingerprint known" signal). Delivered frames are **leased** for 60 s and purged on `ack`;
an unacked frame is delivered at most twice and then dropped. TTL defaults to 7 days.

Limits: box ≤ 61,472 B, request body ≤ 96 KiB, 64 frames / 1 MiB per recipient, 4,096 frames /
64 MiB globally, pull page ≤ 4, push 30/min (burst 10), per-IP 240/min. Violations answer
`429`/`413` with a `Retry-After` where it makes sense.

## Deployments

### Cloudflare Tunnel (recommended — no inbound port)

```powershell
cloudflared tunnel create pairspace-relay
cloudflared tunnel route dns pairspace-relay relay.example.com
# ~/.cloudflared/config.yml:
# ingress: relay.example.com -> service http://127.0.0.1:8080
cloudflared tunnel run pairspace-relay
```

Publish only `127.0.0.1:8080` from the container. Cloudflare terminates TLS with a publicly trusted
certificate; configure the app with `https://relay.example.com`.

### VPS behind nginx (TLS terminates at the proxy)

```nginx
server {
  listen 443 ssl http2;
  server_name relay.example.com;
  ssl_certificate     /etc/letsencrypt/live/relay.example.com/fullchain.pem;
  ssl_certificate_key /etc/letsencrypt/live/relay.example.com/privkey.pem;
  add_header Strict-Transport-Security "max-age=31536000" always;
  client_max_body_size 128k;
  location / {
    proxy_pass http://127.0.0.1:8080;
    proxy_set_header Host $host;
    proxy_set_header X-Forwarded-For $remote_addr;   # never logged by the relay
  }
}
```

The app talks **HTTPS only** for a real host (`HttpJson` refuses plain HTTP and the network
security config denies cleartext); redirects are not followed, so configure the final origin. TLS
1.2+, no client certificates, no pinning, no cookies. Loopback tests use
`http://127.0.0.1:<port>`, the one documented cleartext exception.

## Threat model

| Assumed | Mitigation |
|---|---|
| Hostile network / passive observer | TLS at the edge; the body is ciphertext regardless |
| Malicious relay operator | it never holds a key; `box` is AES-256-GCM with AAD `relay/1\|from\|to\|frameId`; it may drop or replay, and both are detected client-side |
| Anyone can reach the relay | no accounts; per-IP/per-fingerprint rate limits, per-recipient and global caps, short TTL, optional `RELAY_TOKEN` |
| Queue flooding a victim | per-recipient cap; unauthenticatable frames are dropped by the client, never rendered |
| Blind enumeration | no listing endpoint, same `200` for an empty queue, `pull` only returns frames addressed to `fp` (a 64-bit digest prefix) |
| Compromised container | runs as `node`, ciphertext only, `RELAY_STATE_DIR` is the only writable path, no build tooling in the image |
| Metadata leakage (accepted, stated) | the operator sees sender/recipient *fingerprint pairs*, frame sizes and timing; a 64-bit prefix is pseudonymous, not anonymous |
| Logs | exactly `method path status bytes ms`; no `box`, no JSON body, no fingerprint, no `Authorization`, no `X-Forwarded-For` |
| Deletion / retention | TTL purge, ack purge, 60 s sweeper; deleting the state dir purges everything; nothing is written to disk by default |

Out of scope: a compromised *device*, traffic analysis by the hosting provider, and delivery
guarantees (the relay is best-effort; the sync engine re-sends from its cursors).

## Contract tests

`node --test relay/test` exercises: health shape, push→pull→ack byte-identical round trip, lease
(no duplicate delivery before ack), expiry, per-recipient caps, oversized box/body, rate limits,
error codes/`Allow`, trailing slashes, token auth, log hygiene, and the disk mirror across a
restart. The Android JVM suite reads the same `contract/v1.json` for bodies and limits, so a contract
change is one edit.
