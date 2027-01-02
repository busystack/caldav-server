import assert from 'node:assert/strict';
import test from 'node:test';
import {upgradedSession} from './upgrade.mjs';

const base = 'https://app.busystack.test/team';
const cookie = {name:'__Host-CalDAV', value:'rotated', secure:true, httpOnly:true, path:'/', sameSite:'Lax'};
const previous = {name:'JSESSIONID', value:'prior', path:'/team'};

test('retained session has a fresh protected host cookie and an independently rejected old id', async () => {
  const privateValues = [];
  const current = await upgradedSession({cookies: async url => {
    assert.equal(url, base + '/');
    return [cookie];
  }}, base, previous.value, privateValues, async (origin, path, options) => {
    assert.equal(origin, base);
    assert.equal(path, '/');
    assert.deepEqual(options.headers, {Cookie:'JSESSIONID=prior'});
    return {status:302};
  });
  assert.equal(current, cookie.value);
  assert.deepEqual(privateValues, [cookie.value]);
});

test('session preservation cannot pass on stale, missing, exposed or replayable cookies', async () => {
  for (const cookies of [[], [previous], [cookie, cookie], [cookie, previous], [{...cookie, value:previous.value}],
    [{...cookie, secure:false}], [{...cookie, httpOnly:false}], [{...cookie, path:'/team'}],
    [{...cookie, sameSite:'None'}]]) {
    await assert.rejects(upgradedSession({cookies: async () => cookies},
      base, previous.value, [], async () => ({status:401})), assert.AssertionError);
  }
  await assert.rejects(upgradedSession({cookies: async () => [cookie]},
    base, previous.value, [], async () => ({status:200})), /must no longer authenticate/);
});
