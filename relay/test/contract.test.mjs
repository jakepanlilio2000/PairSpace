// SPDX-License-Identifier: Apache-2.0
// Contract suite for the zero-knowledge relay (node --test relay/test, no install).
import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtemp, rm, readdir } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { createRelay } from '../server.mjs';

const FROM = '9f0c1a2b3c4d5e6f';
const TO = '0a1b2c3d4e5f6071';
const FRAME = '8e2f0a1b9c3d4e5f6a7b8c9d0e1f2a3b';

async function start(extra = {}) {
  const relay = await createRelay({ limits: { pushPerMinute: 1000, pullPerMinute: 1000, ackPerMinute: 1000 }, ...extra });
  await new Promise((resolve) => relay.server.listen(0, '127.0.0.1', resolve));
  const port = relay.server.address().port;
  return { relay, base: `http://127.0.0.1:${port}` };
}

async function post(base, path, body) {
  return fetch(`${base}${path}`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body),
  });
}

function pushBody(overrides = {}) {
  return {
    v: 1,
    from: FROM,
    to: TO,
    frameId: FRAME,
    exp: Math.floor(Date.now() / 1000) + 600,
    box: 'AbCd-_',
    ...overrides,
  };
}

test('health answers the documented shape', async () => {
  const { relay, base } = await start();
  try {
    const response = await fetch(`${base}/v1/sync/health`);
    assert.equal(response.status, 200);
    assert.match(response.headers.get('content-type'), /application\/json/);
    const body = await response.json();
    assert.equal(body.v, 1);
    assert.equal(body.ok, true);
    assert.equal(body.service, 'pairspace-relay/1');
    assert.equal(typeof body.now, 'number');
  } finally {
    await relay.close();
  }
});

test('push -> pull -> ack round trip keeps the box byte identical', async () => {
  const { relay, base } = await start();
  try {
    const health = await (await fetch(`${base}/v1/sync/health`)).json();
    assert.equal(health.frames, 0);
    const pushed = await post(base, '/v1/sync/push', pushBody());
    assert.equal(pushed.status, 200);
    const pushedBody = await pushed.json();
    assert.equal(pushedBody.accepted, 1);
    assert.equal(pushedBody.queued, 1);

    const pulled = await (await post(base, '/v1/sync/pull', { v: 1, fp: TO, max: 4, since: 0 })).json();
    assert.equal(pulled.ok, true);
    assert.equal(pulled.frames.length, 1);
    assert.equal(pulled.frames[0].frameId, FRAME);
    assert.equal(pulled.frames[0].from, FROM);
    assert.equal(pulled.frames[0].box, 'AbCd-_');

    const acked = await (await post(base, '/v1/sync/ack', { v: 1, fp: TO, ids: [FRAME] })).json();
    assert.equal(acked.purged, 1);
    const empty = await (await post(base, '/v1/sync/pull', { v: 1, fp: TO, max: 4, since: 0 })).json();
    assert.equal(empty.frames.length, 0);
  } finally {
    await relay.close();
  }
});

test('a leased frame is not re-delivered before the ack', async () => {
  const { relay, base } = await start();
  try {
    await post(base, '/v1/sync/push', pushBody());
    const first = await (await post(base, '/v1/sync/pull', { v: 1, fp: TO })).json();
    assert.equal(first.frames.length, 1);
    const second = await (await post(base, '/v1/sync/pull', { v: 1, fp: TO })).json();
    assert.equal(second.frames.length, 0);
  } finally {
    await relay.close();
  }
});

test('unknown paths, methods, versions and malformed bodies use the error contract', async () => {
  const { relay, base } = await start();
  try {
    const missing = await fetch(`${base}/nope`);
    assert.equal(missing.status, 404);
    const missingBody = await missing.json();
    assert.equal(missingBody.ok, false);
    assert.equal(missingBody.code, 'not_found');

    const wrongMethod = await fetch(`${base}/v1/sync/push`);
    assert.equal(wrongMethod.status, 405);
    assert.equal(wrongMethod.headers.get('allow'), 'POST');

    const malformed = await post(base, '/v1/sync/push', { nope: true });
    assert.equal(malformed.status, 400);
    assert.equal((await malformed.json()).code, 'bad_request');

    const badHex = await post(base, '/v1/sync/push', pushBody({ to: 'XYZ' }));
    assert.equal(badHex.status, 400);

    const duplicate = await post(base, '/v1/sync/push', pushBody());
    assert.equal(duplicate.status, 200);
    const repeated = await post(base, '/v1/sync/push', pushBody());
    assert.equal(repeated.status, 409);
  } finally {
    await relay.close();
  }
});

test('trailing slashes are equivalent', async () => {
  const { relay, base } = await start();
  try {
    const response = await fetch(`${base}/v1/sync/health/`);
    assert.equal(response.status, 200);
  } finally {
    await relay.close();
  }
});

test('the optional relay token gates every route', async () => {
  const { relay, base } = await start({ token: 'secret' });
  try {
    const unauthorized = await fetch(`${base}/v1/sync/health`);
    assert.equal(unauthorized.status, 401);
    const authorized = await fetch(`${base}/v1/sync/health`, { headers: { Authorization: 'Bearer secret' } });
    assert.equal(authorized.status, 200);
  } finally {
    await relay.close();
  }
});

test('an expired frame is accepted but never delivered', async () => {
  const { relay, base } = await start();
  try {
    const pushed = await post(base, '/v1/sync/push', pushBody({ exp: Math.floor(Date.now() / 1000) - 10 }));
    assert.equal(pushed.status, 200);
    const pulled = await (await post(base, '/v1/sync/pull', { v: 1, fp: TO })).json();
    assert.equal(pulled.frames.length, 0);
  } finally {
    await relay.close();
  }
});

test('the disk mirror survives a restart and is emptied by the ack', async () => {
  const dir = await mkdtemp(join(tmpdir(), 'pairspace-relay-'));
  try {
    const first = await start({ stateDir: dir });
    await post(first.base, '/v1/sync/push', pushBody());
    await first.relay.close();

    const second = await start({ stateDir: dir });
    try {
      const pulled = await (await post(second.base, '/v1/sync/pull', { v: 1, fp: TO })).json();
      assert.equal(pulled.frames.length, 1);
      await post(second.base, '/v1/sync/ack', { v: 1, fp: TO, ids: [FRAME] });
      const recipientDir = join(dir, 'frames', TO);
      const left = await readdir(recipientDir).catch(() => []);
      assert.equal(left.length, 0);
    } finally {
      await second.relay.close();
    }
  } finally {
    await rm(dir, { recursive: true, force: true });
  }
});

test('no box value is ever written to the log', async () => {
  const lines = [];
  const { relay, base } = await start({ log: (line) => lines.push(line) });
  try {
    await post(base, '/v1/sync/push', pushBody({ box: 'U0VDUkVUX0JPWF9WQUxVRQ' }));
    await post(base, '/v1/sync/pull', { v: 1, fp: TO });
    const joined = lines.join('\n');
    assert.ok(!joined.includes('U0VDUkVUX0JPWF9WQUxVRQ'));
    assert.ok(lines.some((line) => line.startsWith('POST /v1/sync/push 200')));
  } finally {
    await relay.close();
  }
});
