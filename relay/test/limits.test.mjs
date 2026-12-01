// SPDX-License-Identifier: Apache-2.0
// Limits and queue caps (node --test relay/test).
import test from 'node:test';
import assert from 'node:assert/strict';
import { createRelay } from '../server.mjs';

const FROM = '9f0c1a2b3c4d5e6f';
const TO = '0a1b2c3d4e5f6071';

async function start(limits = {}) {
  const relay = await createRelay({ limits });
  await new Promise((resolve) => relay.server.listen(0, '127.0.0.1', resolve));
  return { relay, base: `http://127.0.0.1:${relay.server.address().port}` };
}

async function push(base, index, box = 'AbCd') {
  return fetch(`${base}/v1/sync/push`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({
      v: 1,
      from: FROM,
      to: TO,
      frameId: index.toString(16).padStart(32, '0'),
      exp: Math.floor(Date.now() / 1000) + 600,
      box,
    }),
  });
}

test('the per-recipient frame cap answers queue_full', async () => {
  const { relay, base } = await start({ maxFramesPerRecipient: 4, pushPerMinute: 1000 });
  try {
    for (let index = 0; index < 4; index++) assert.equal((await push(base, index)).status, 200);
    const full = await push(base, 99);
    assert.equal(full.status, 429);
    assert.equal((await full.json()).code, 'queue_full');
  } finally {
    await relay.close();
  }
});

test('an oversized box is refused before it is stored', async () => {
  const { relay, base } = await start({ maxBoxBytes: 8, pushPerMinute: 1000 });
  try {
    const response = await push(base, 1, 'A'.repeat(64));
    assert.equal(response.status, 413);
    assert.equal((await response.json()).code, 'too_large');
  } finally {
    await relay.close();
  }
});

test('the push rate limit answers 429 with Retry-After', async () => {
  const { relay, base } = await start({ pushPerMinute: 2, pushBurst: 2 });
  try {
    assert.equal((await push(base, 1)).status, 200);
    assert.equal((await push(base, 2)).status, 200);
    const limited = await push(base, 3);
    assert.equal(limited.status, 429);
    assert.equal((await limited.json()).code, 'rate_limited');
    assert.ok(limited.headers.get('retry-after'));
  } finally {
    await relay.close();
  }
});
