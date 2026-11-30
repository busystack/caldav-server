import assert from 'node:assert/strict';
import test from 'node:test';
import { navigateAfterEndpointReady } from './navigation.mjs';

test('retries only Chromium transient network-change navigation failures', async () => {
  let calls = 0;
  const waits = [];
  const page = {goto: async destination => {
    assert.equal(destination, 'https://localhost:8443/team/login');
    calls += 1;
    if (calls === 1) throw new Error('page.goto: net::ERR_NETWORK_CHANGED');
    return {status: () => 200};
  }};
  const response = await navigateAfterEndpointReady(page, 'https://localhost:8443/team/login', {
    now: () => 0,
    wait: async delay => waits.push(delay),
  });
  assert.equal(response.status(), 200);
  assert.equal(calls, 2);
  assert.deepEqual(waits, [250]);
});

test('does not mask other navigation failures', async () => {
  const failure = new Error('page.goto: net::ERR_CERT_AUTHORITY_INVALID');
  let calls = 0;
  await assert.rejects(
    navigateAfterEndpointReady({goto: async () => {
      calls += 1;
      throw failure;
    }}, 'https://localhost:8443/login', {wait: async () => assert.fail('must not retry')}),
    error => error === failure,
  );
  assert.equal(calls, 1);
});

test('bounds repeated transient network-change failures', async () => {
  const failure = new Error('page.goto: net::ERR_NETWORK_CHANGED');
  let clock = 0;
  let calls = 0;
  const waits = [];
  await assert.rejects(
    navigateAfterEndpointReady({goto: async () => {
      calls += 1;
      throw failure;
    }}, 'https://localhost:8443/login', {
      timeoutMs: 10,
      intervalMs: 5,
      now: () => clock,
      wait: async delay => {
        waits.push(delay);
        clock += delay;
      },
    }),
    error => error === failure,
  );
  assert.equal(calls, 3);
  assert.deepEqual(waits, [5, 5]);
});
