import assert from 'node:assert/strict';
import test from 'node:test';
import {scheduleRequests,recordStatus,verifyRequestLimits} from './pacing.mjs';
import {checkSyncDepth} from './dav-credentials.mjs';

test('concurrent browser and DAV dispatches share one queue and never catch up in bursts', async () => {
  let now = 0;
  const next = scheduleRequests({now: () => now, wait: async ms => {now += ms;}});
  const starts = [];
  await Promise.all(Array.from({length:200}, () => next().then(() => starts.push(now))));
  assert.equal(starts.length, 200);
  for (let i=1; i<starts.length; i++) assert.ok(starts[i]-starts[i-1]>=80);
  now += 10000;
  const afterPause = [];
  await Promise.all([next().then(() => afterPause.push(now)),next().then(() => afterPause.push(now))]);
  assert.equal(afterPause[1]-afterPause[0],80);
});

test('a 429 is a qualification failure even on a subresource', () => {
  recordStatus(200);
  verifyRequestLimits();
  recordStatus(429);
  assert.throws(verifyRequestLimits, /429/);
});

test('a throttled REPORT and failing DELETE are each submitted once and both failures survive', async () => {
  const sent = [];
  await assert.rejects(checkSyncDepth('https://localhost','/fixture/',{},async (base,path,request)=>{
    sent.push([request.method,request.headers.Depth]);
    return {status:request.method==='DELETE'?503:request.headers.Depth==='0'?429:207};
  }), error=>error instanceof AggregateError && error.errors.length===2
    && error.errors[0].actual===429 && error.errors[1].actual===503
    && error.message.includes('429') && error.message.includes('503'));
  assert.deepEqual(sent,[['REPORT',undefined],['REPORT','0'],['REPORT','1'],['DELETE',undefined]]);
});

test('a lone cleanup failure still fails the full sync qualification', async () => {
  process.env.BUSYSTACK_SYNC_DEPTH_EXPECTED='true';
  const sent = [];
  await assert.rejects(checkSyncDepth('https://localhost','/fixture/',{},async (base,path,request)=>{
    sent.push(request.method);
    return {status:request.method==='DELETE'?429:request.body.includes('level>2')?403:207};
  }, () => {}), error=>error instanceof assert.AssertionError && error.actual===429 && error.expected===204);
  assert.deepEqual(sent,['REPORT','REPORT','REPORT','REPORT','DELETE']);
});
