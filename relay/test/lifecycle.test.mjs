// SPDX-License-Identifier: Apache-2.0
// Lifecycle: clean shutdown and a bounded body (node --test relay/test).
import test from 'node:test';
import assert from 'node:assert/strict';
import { createRelay } from '../server.mjs';

test('close() stops accepting and resolves once', async () => {
  const relay = await createRelay({ limits: { maxBodyBytes: 1024 } });
  await new Promise((resolve) => relay.server.listen(0, '127.0.0.1', resolve));
  const base = `http://127.0.0.1:${relay.server.address().port}`;
  assert.equal((await fetch(`${base}/v1/sync/health`)).status, 200);
  await relay.close();
  await assert.rejects(fetch(`${base}/v1/sync/health`));
});

test('a body above the cap is refused without crashing', async () => {
  const relay = await createRelay({ limits: { maxBodyBytes: 512 } });
  await new Promise((resolve) => relay.server.listen(0, '127.0.0.1', resolve));
  const base = `http://127.0.0.1:${relay.server.address().port}`;
  try {
    const response = await fetch(`${base}/v1/sync/push`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ v: 1, from: 'x', to: 'y', pad: 'a'.repeat(2048) }),
    });
    assert.equal(response.status, 413);
    assert.equal((await fetch(`${base}/v1/sync/health`)).status, 200);
  } finally {
    await relay.close();
  }
});
