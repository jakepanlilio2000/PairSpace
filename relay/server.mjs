#!/usr/bin/env node
// SPDX-License-Identifier: Apache-2.0
/**
 * PairSpace zero-knowledge relay — one Node 20 stdlib file, no dependencies.
 *
 * The server routes opaque `box` values by public-key fingerprint. It has no accounts, no keys
 * and no plaintext: it can drop, delay or replay a frame (the client detects all three) but it
 * cannot read, forge or re-address one. Contract: relay/contract/v1.json, docs §4 of
 * docs/design/G_BACKUP_DISCOVERY_RELAY.md.
 */
import { createServer } from 'node:http';
import { mkdir, readFile, readdir, rename, rm, writeFile } from 'node:fs/promises';
import { existsSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { randomUUID } from 'node:crypto';

const HERE = dirname(fileURLToPath(import.meta.url));
const CONTRACT_PATH = join(HERE, 'contract', 'v1.json');

export const DEFAULT_LIMITS = {
  maxBoxBytes: 61472,
  maxBodyBytes: 98304,
  maxResponseBytes: 524288,
  maxFramesPerRecipient: 64,
  maxBytesPerRecipient: 1048576,
  globalMaxFrames: 4096,
  globalMaxBytes: 67108864,
  pullMax: 4,
  ttlSeconds: 604800,
  maxTtlSeconds: 2592000,
  leaseSeconds: 60,
  maxDeliveries: 2,
  pushPerMinute: 30,
  pushBurst: 10,
  pullPerMinute: 60,
  pullBurst: 20,
  ackPerMinute: 120,
  perIpPerMinute: 240,
  maxConcurrency: 64,
};

const FP = /^[0-9a-f]{16}$/;
const FRAME_ID = /^[0-9a-f]{32}$/;
const B64URL = /^[A-Za-z0-9_-]+$/;

async function loadLimits() {
  try {
    const contract = JSON.parse(await readFile(CONTRACT_PATH, 'utf8'));
    return { ...DEFAULT_LIMITS, ...(contract.limits || {}) };
  } catch {
    return { ...DEFAULT_LIMITS };
  }
}

class Bucket {
  constructor(perMinute, burst) {
    this.perMinute = perMinute;
    this.burst = burst;
    this.tokens = burst;
    this.updated = Date.now();
  }
  take(now = Date.now()) {
    const elapsed = now - this.updated;
    this.tokens = Math.min(this.burst, this.tokens + (elapsed * this.perMinute) / 60000);
    this.updated = now;
    if (this.tokens < 1) return false;
    this.tokens -= 1;
    return true;
  }
}

export async function createRelay(options = {}) {
  const limits = { ...DEFAULT_LIMITS, ...(options.limits || {}) };
  const token = options.token ?? process.env.RELAY_TOKEN ?? '';
  const stateDir = options.stateDir ?? process.env.RELAY_STATE_DIR ?? '';
  const maxTtlSeconds = Number(options.maxTtlSeconds ?? process.env.MAX_TTL_SECONDS ?? limits.maxTtlSeconds);
  const log = options.log || ((line) => process.stdout.write(line + '\n'));

  /** @type {Map<string, Array<object>>} */
  const queues = new Map();
  const buckets = new Map();
  let sequence = 0;
  const nextCursor = () => ++sequence;
  let shuttingDown = false;

  if (stateDir) {
    await mkdir(join(stateDir, 'frames'), { recursive: true, mode: 0o700 });
    await loadFromDisk();
  }

  async function loadFromDisk() {
    const root = join(stateDir, 'frames');
    for (const recipient of await readdir(root)) {
      if (!FP.test(recipient)) continue;
      const dir = join(root, recipient);
      const frames = [];
      for (const name of await readdir(dir)) {
        try {
          const raw = JSON.parse(await readFile(join(dir, name), 'utf8'));
          if (raw && raw.frameId) {
            raw.leaseUntil = 0;
            frames.push(raw);
            sequence = Math.max(sequence, raw.cursor || 0);
          }
        } catch {
          // A torn file from a crash is ignored; the sender retries.
        }
      }
      if (frames.length) queues.set(recipient, frames.sort((a, b) => a.cursor - b.cursor));
    }
  }

  async function persist(frame) {
    if (!stateDir) return;
    const dir = join(stateDir, 'frames', frame.to);
    await mkdir(dir, { recursive: true, mode: 0o700 });
    const target = join(dir, `${frame.frameId}.json`);
    const temp = `${target}.tmp`;
    await writeFile(temp, JSON.stringify(frame), { mode: 0o600 });
    await rename(temp, target);
  }

  async function removeFrame(frame) {
    if (!stateDir) return;
    await rm(join(stateDir, 'frames', frame.to, `${frame.frameId}.json`), { force: true });
  }

  function framesOf(recipient) {
    if (!queues.has(recipient)) queues.set(recipient, []);
    return queues.get(recipient);
  }

  function globalCount() {
    let frames = 0;
    let bytes = 0;
    for (const list of queues.values()) {
      frames += list.length;
      for (const frame of list) bytes += frame.box.length;
    }
    return { frames, bytes };
  }

  function purgeExpired(now = Date.now()) {
    let purged = 0;
    for (const [recipient, list] of queues) {
      const keep = [];
      for (const frame of list) {
        const expired = frame.exp * 1000 <= now;
        const deliveredTooOften = frame.deliveries >= limits.maxDeliveries && frame.leaseUntil <= now;
        if (expired || deliveredTooOften) {
          purged += 1;
          removeFrame(frame).catch(() => {});
        } else {
          keep.push(frame);
        }
      }
      if (keep.length) queues.set(recipient, keep);
      else queues.delete(recipient);
    }
    return purged;
  }

  function sweep() {
    purgeExpired();
    // Cap enforcement (oldest first) after the TTL purge.
    const totals = globalCount();
    if (totals.frames <= limits.globalMaxFrames && totals.bytes <= limits.globalMaxBytes) return;
    const all = [];
    for (const list of queues.values()) all.push(...list);
    all.sort((a, b) => a.cursor - b.cursor);
    let current = globalCount();
    for (const frame of all) {
      if (current.frames <= limits.globalMaxFrames && current.bytes <= limits.globalMaxBytes) break;
      const list = queues.get(frame.to) || [];
      const index = list.indexOf(frame);
      if (index >= 0) list.splice(index, 1);
      if (!list.length) queues.delete(frame.to);
      removeFrame(frame).catch(() => {});
      current = globalCount();
    }
  }

  const sweeper = setInterval(() => {
    purgeExpired();
    sweep();
  }, 60_000);
  sweeper.unref?.();

  function error(status, code, message, extraHeaders = {}) {
    return { status, body: { v: 1, ok: false, code, message }, extraHeaders };
  }

  function json(status, body, extraHeaders = {}) {
    return { status, body, extraHeaders };
  }

  async function readBody(req) {
    const declared = Number(req.headers['content-length'] || '0');
    if (declared > limits.maxBodyBytes) return { error: error(413, 'too_large', 'request body too large') };
    let total = 0;
    const chunks = [];
    for await (const chunk of req) {
      total += chunk.length;
      if (total > limits.maxBodyBytes) return { error: error(413, 'too_large', 'request body too large') };
      chunks.push(chunk);
    }
    try {
      return { value: JSON.parse(Buffer.concat(chunks).toString('utf8')) };
    } catch {
      return { error: error(400, 'bad_request', 'malformed json') };
    }
  }

  function authorized(req) {
    if (!token) return true;
    const header = req.headers['authorization'] || '';
    return header === `Bearer ${token}`;
  }

  function rateKey(prefix, value) {
    const key = `${prefix}:${value}`;
    if (!buckets.has(key)) buckets.set(key, new Bucket(limits[`${prefix}PerMinute`] || limits.perIpPerMinute, limits[`${prefix}Burst`] || 10));
    return buckets.get(key);
  }

  async function route(req) {
    const started = Date.now();
    const url = new URL(req.url, 'http://relay.local');
    const path = url.pathname.replace(/\/+$/, '');
    const ip = req.socket.remoteAddress || 'unknown';

    const result = await handle(req, path, ip);
    const bytes = Buffer.byteLength(JSON.stringify(result.body || {}));
    log(`${req.method} ${path || '/'} ${result.status} ${bytes} ${Date.now() - started}ms`);
    return result;
  }

  async function handle(req, path, ip) {
    if (!authorized(req)) return error(401, 'auth', 'missing or wrong token');

    if (path === '/v1/sync/health') {
      if (req.method !== 'GET') return error(405, 'method_not_allowed', 'use GET', { Allow: 'GET' });
      return json(200, { v: 1, ok: true, service: 'pairspace-relay/1', now: Date.now(), frames: globalCount().frames });
    }

    if (path === '/v1/sync/push') {
      if (req.method !== 'POST') return error(405, 'method_not_allowed', 'use POST', { Allow: 'POST' });
      const perIp = buckets.get(`ip:${ip}`) || new Bucket(limits.perIpPerMinute, limits.perIpPerMinute);
      buckets.set(`ip:${ip}`, perIp);
      if (!perIp.take()) return error(429, 'rate_limited', 'too many requests', { 'Retry-After': '60' });
      const body = await readBody(req);
      if (body.error) return body.error;
      const payload = body.value;
      if (!payload || payload.v !== 1) return error(400, 'bad_request', 'unsupported version');
      if (typeof payload.from !== 'string' || !FP.test(payload.from)) return error(400, 'bad_request', 'bad from');
      if (typeof payload.to !== 'string' || !FP.test(payload.to)) return error(400, 'bad_request', 'bad to');
      if (typeof payload.frameId !== 'string' || !FRAME_ID.test(payload.frameId)) return error(400, 'bad_request', 'bad frameId');
      if (typeof payload.box !== 'string' || !B64URL.test(payload.box)) return error(400, 'bad_request', 'bad box');
      const boxBytes = Math.floor((payload.box.length * 3) / 4);
      if (boxBytes > limits.maxBoxBytes) return error(413, 'too_large', 'box too large');
      const bucket = rateKey('push', payload.from);
      if (!bucket.take()) return error(429, 'rate_limited', 'too many pushes', { 'Retry-After': '60' });
      purgeExpired();
      const queue = framesOf(payload.to);
      if (queue.some((frame) => frame.frameId === payload.frameId && frame.from === payload.from)) {
        return error(409, 'replay', 'frame already queued');
      }
      if (queue.length >= limits.maxFramesPerRecipient) return error(429, 'queue_full', 'recipient queue full', { 'Retry-After': '60' });
      const queuedBytes = queue.reduce((sum, frame) => sum + frame.box.length, 0);
      if (queuedBytes + payload.box.length > limits.maxBytesPerRecipient) {
        return error(429, 'queue_full', 'recipient queue full', { 'Retry-After': '60' });
      }
      const global = globalCount();
      if (global.frames >= limits.globalMaxFrames) return error(429, 'queue_full', 'relay full', { 'Retry-After': '60' });
      const now = Date.now();
      const exp = Math.min(
        Number(payload.exp) > 0 ? Number(payload.exp) : Math.floor(now / 1000) + limits.ttlSeconds,
        Math.floor(now / 1000) + maxTtlSeconds,
      );
      const frame = {
        frameId: payload.frameId,
        from: payload.from,
        to: payload.to,
        box: payload.box,
        receivedAt: now,
        exp,
        deliveries: 0,
        leaseUntil: 0,
        cursor: nextCursor(),
      };
      queue.push(frame);
      await persist(frame);
      return json(200, { v: 1, ok: true, accepted: 1, queued: queue.length, serverTime: now });
    }

    if (path === '/v1/sync/pull') {
      if (req.method !== 'POST') return error(405, 'method_not_allowed', 'use POST', { Allow: 'POST' });
      const body = await readBody(req);
      if (body.error) return body.error;
      const payload = body.value;
      if (!payload || payload.v !== 1) return error(400, 'bad_request', 'unsupported version');
      if (typeof payload.fp !== 'string' || !FP.test(payload.fp)) return error(400, 'bad_request', 'bad fp');
      const bucket = rateKey('pull', payload.fp);
      if (!bucket.take()) return error(429, 'rate_limited', 'too many pulls', { 'Retry-After': '60' });
      purgeExpired();
      const now = Date.now();
      const since = Number(payload.since || 0);
      const requested = Number(payload.max || limits.pullMax);
      const max = Math.max(1, Math.min(limits.pullMax, Number.isFinite(requested) ? requested : limits.pullMax));
      const queue = framesOf(payload.fp);
      const available = queue.filter((frame) => frame.cursor > since && frame.leaseUntil <= now);
      const page = available.slice(0, max);
      for (const frame of page) {
        frame.deliveries += 1;
        frame.leaseUntil = now + limits.leaseSeconds * 1000;
      }
      const cursor = page.length ? page[page.length - 1].cursor : since;
      const more = available.length > page.length;
      return json(200, {
        v: 1,
        ok: true,
        frames: page.map((frame) => ({
          frameId: frame.frameId,
          from: frame.from,
          receivedAt: frame.receivedAt,
          exp: frame.exp,
          box: frame.box,
        })),
        more,
        cursor,
        serverTime: now,
      });
    }

    if (path === '/v1/sync/ack') {
      if (req.method !== 'POST') return error(405, 'method_not_allowed', 'use POST', { Allow: 'POST' });
      const body = await readBody(req);
      if (body.error) return body.error;
      const payload = body.value;
      if (!payload || payload.v !== 1) return error(400, 'bad_request', 'unsupported version');
      if (typeof payload.fp !== 'string' || !FP.test(payload.fp)) return error(400, 'bad_request', 'bad fp');
      if (!Array.isArray(payload.ids) || payload.ids.some((id) => typeof id !== 'string' || !FRAME_ID.test(id))) {
        return error(400, 'bad_request', 'bad ids');
      }
      const bucket = rateKey('ack', payload.fp);
      if (!bucket.take()) return error(429, 'rate_limited', 'too many acks', { 'Retry-After': '60' });
      const queue = framesOf(payload.fp);
      const wanted = new Set(payload.ids);
      const removed = queue.filter((frame) => wanted.has(frame.frameId));
      for (const frame of removed) await removeFrame(frame);
      const keep = queue.filter((frame) => !wanted.has(frame.frameId));
      if (keep.length) queues.set(payload.fp, keep);
      else queues.delete(payload.fp);
      return json(200, { v: 1, ok: true, purged: removed.length });
    }

    return error(404, 'not_found', 'unknown path');
  }

  const server = createServer(async (req, res) => {
    if (shuttingDown) {
      res.writeHead(503, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ v: 1, ok: false, code: 'unavailable', message: 'shutting down' }));
      return;
    }
    let result;
    try {
      result = await route(req);
    } catch {
      result = error(500, 'internal', 'request failed');
    }
    const body = JSON.stringify(result.body || {});
    if (body.length > limits.maxResponseBytes) {
      res.writeHead(413, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ v: 1, ok: false, code: 'too_large', message: 'response too large' }));
      return;
    }
    const headers = { 'Content-Type': 'application/json; charset=utf-8', 'Cache-Control': 'no-store', ...(result.extraHeaders || {}) };
    res.writeHead(result.status, headers);
    res.end(body);
  });

  server.maxConnections = limits.maxConcurrency;

  function close() {
    shuttingDown = true;
    clearInterval(sweeper);
    return new Promise((resolve) => server.close(() => resolve()));
  }

  return { server, limits, close, stats: () => globalCount(), queues };
}

export async function startFromEnv() {
  const relay = await createRelay({ limits: await loadLimits() });
  const port = Number(process.env.PORT || 8080);
  const host = process.env.HOST || '0.0.0.0';
  relay.server.listen(port, host, () => {
    process.stdout.write(`pairspace-relay listening on ${host}:${port}\n`);
  });
  const shutdown = async (code) => {
    await relay.close();
    process.exit(code);
  };
  process.on('SIGTERM', () => shutdown(0));
  process.on('SIGINT', () => shutdown(0));
  process.on('unhandledRejection', () => {
    process.stderr.write('relay: unhandled rejection\n');
    process.exit(1);
  });
  return relay;
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  startFromEnv();
}

export { existsSync, randomUUID };
