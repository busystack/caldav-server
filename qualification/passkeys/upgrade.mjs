// Keep the original Chromium context, cookie jar and CTAP2 authenticator throughout replacement.
import assert from 'node:assert/strict';
import {randomUUID} from 'node:crypto';
import {issueDavCredential} from './dav-credentials.mjs';
import {call, json} from './transport.mjs';
import {qualifyOAuth} from './oauth.mjs';
import {verifyPasskey} from './authentication.mjs';
import {primaryCannotMutate} from './oidc.mjs';
import {openCollection} from './portal-helpers.mjs';

export async function createLegacyTasks(page, base, prefix) {
  const form = page.locator(`form[action="${prefix}/collections"]`);
  await form.locator('input[name=name]').fill('Browser-qualified tasks');
  await form.locator('select[name=component]').selectOption('VTODO');
  await Promise.all([page.waitForURL(base + '/'), form.locator('button').click()]);
  const row = page.locator('li').filter({has: page.getByText('Browser-qualified tasks', {exact: true})});
  assert.ok((await row.innerText()).includes('VTODO'));
}

async function oldDevice(page, base, privateValues) {
  await page.goto(base + '/');
  const form = page.locator('form').filter({has: page.locator('input[name=label]')});
  await form.locator('input[name=label]').fill('Before upgrade');
  await form.locator('input[name=days]').fill('1');
  await form.getByRole('button', {name: 'Issue credential', exact: true}).click();
  await page.getByRole('heading', {name: 'New DAV credential', exact: true}).waitFor();
  const credential = await page.locator('code').innerText();
  const encoded = Buffer.from(process.env.BUSYSTACK_BROWSER_USERNAME + ':' + credential).toString('base64');
  privateValues.push(credential, encoded);
  return {encoded};
}

async function property(page, base, path, headers, name) {
  const response = await call(base, path, {method: 'PROPFIND', headers: {...headers, Depth: '0'},
    body: `<D:propfind xmlns:D="DAV:"><D:prop><D:${name}/></D:prop></D:propfind>`});
  assert.equal(response.status, 207);
  const text = await page.evaluate(([xml, key]) =>
    new DOMParser().parseFromString(xml, 'application/xml').getElementsByTagNameNS('DAV:', key)[0]?.textContent,
    [response.body, name]);
  assert.ok(text, name);
  return text;
}

export async function replaceApplication({page, base, context, mfaSession, privateValues, waitFor, legacy}) {
  const device = legacy ? await oldDevice(page, base, privateValues)
    : await issueDavCredential(page, base, privateValues, 'Before upgrade');
  const headers = {Authorization: 'Basic ' + device.encoded};
  const principal = await property(page, base, '/dav/', headers, 'current-user-principal');
  const owner = new URL(principal, base).pathname.split('/').filter(Boolean).at(-1);
  assert.match(owner, /^[0-9a-f-]{36}$/);
  const collection = '/dav/calendars/' + owner + '/upgrade-' + randomUUID() + '/';
  assert.equal((await call(base, collection, {method: 'MKCALENDAR', headers})).status, 201);
  const path = collection + 'existing.ics';
  const content = ['BEGIN:VCALENDAR','VERSION:2.0','PRODID:-//BusyStack//Upgrade//EN','BEGIN:VEVENT',
    'UID:retained-appointment','DTSTAMP:20260102T120000Z','DTSTART:20261203T090000Z',
    'SUMMARY:Before upgrade','END:VEVENT','END:VCALENDAR',''].join('\r\n');
  assert.equal((await call(base, path, {method: 'PUT',
    headers: {...headers, 'Content-Type':'text/calendar; charset=utf-8', 'If-None-Match':'*'}, body:content})).status, 201);
  const before = await call(base, path, {headers});
  assert.equal(before.status, 200);
  assert.ok(before.body.includes('UID:retained-appointment'));
  const etag = await property(page, base, path, headers, 'getetag');
  const sync = await property(page, base, collection, headers, 'sync-token');
  const grant = await qualifyOAuth(page, base, privateValues, page, {
    clientId: 'upgrade-native-client', clientName: 'Upgrade Native Calendar', retainGrant: true
  });
  console.log('READY_UPGRADE');
  await waitFor('UPGRADED');
  const first = await page.goto(base + '/');
  assert.equal(first.status(), 200);
  const sessionId = async () => (await context.cookies()).find(cookie => cookie.name === '__Host-CalDAV')?.value;
  const current = await sessionId();
  assert.ok(current && current !== mfaSession, 'Rotate the pre-upgrade session identifier without losing its authentication');
  assert.equal((await context.cookies(base)).some(cookie => cookie.name === 'JSESSIONID'), false);
  const stale = await call(base, '/', {headers: {Cookie: 'JSESSIONID=' + mfaSession}});
  assert.ok([302, 303, 401, 403].includes(stale.status), 'The old session identifier must no longer authenticate');
  if (legacy) {
    // 0.1.0 has no assertion-key proof. Preserve primary authentication but never manufacture proof.
    assert.equal(new URL(page.url()).pathname, new URL(base + '/auth/continue').pathname);
    await primaryCannotMutate(page, base);
    await verifyPasskey(page, base);
    const renewed = await sessionId();
    assert.ok(renewed && renewed !== current, 'Reverification must rotate the session ID');
    console.log('LEGACY_PRIMARY_RETAINED_PROOF_REQUIRED_AND_KEY_REUSED_PASSED');
  } else {
    assert.ok(!first.request().redirectedFrom(), 'Unexpected authentication redirect after replacement');
    console.log('EXISTING_PROOF_ACCEPTED_WITHOUT_REAUTHENTICATION_PASSED');
  }
  await page.getByRole('heading', {name: 'Overview', exact: true}).waitFor();
  await openCollection(page, base, 'Browser-qualified tasks');
  const after = await call(base, path, {headers});
  assert.equal(after.status, 200);
  assert.equal(after.body, before.body);
  assert.equal(await property(page, base, path, headers, 'getetag'), etag);
  assert.equal(await property(page, base, collection, headers, 'sync-token'), sync);
  assert.equal((await call(base, path, {headers: {...headers, 'If-None-Match': etag}})).status, 304);
  const bearer = token => call(base, path, {headers: {Authorization: 'Bearer ' + token}});
  assert.equal((await bearer(grant.accessToken)).status, 200);
  const refresh = token => call(base, '/oauth2/token', {method: 'POST', form: {
    grant_type: 'refresh_token', client_id: grant.clientId, refresh_token: token
  }});
  const rotated = await refresh(grant.refreshToken);
  assert.equal(rotated.status, 200);
  const next = json(rotated);
  assert.ok(next.access_token && next.refresh_token && next.refresh_token !== grant.refreshToken);
  privateValues.push(next.access_token, next.refresh_token);
  assert.equal((await bearer(next.access_token)).status, 200);
  await page.goto(base + '/oauth-grants');
  const row = page.locator('tbody tr').filter({hasText: grant.clientId});
  await row.getByRole('link', {name: 'Revoke access', exact: true}).click();
  await Promise.all([page.waitForURL(base + '/oauth-grants'),
    page.getByRole('button', {name: 'Revoke app access', exact: true}).click()]);
  assert.equal((await bearer(next.access_token)).status, 401);
  const denied = await refresh(next.refresh_token);
  assert.equal(denied.status, 400);
  assert.equal(json(denied).error, 'invalid_grant');
  assert.equal((await call(base, path, {headers})).status, 200);
  console.log('UPGRADED_GRANT_ROTATION_REVOCATION_AND_DEVICE_INDEPENDENCE_PASSED');
  console.log('LIVE_UPGRADE_SESSION_PASSKEY_DEVICE_DATA_AND_VALIDATORS_PASSED');
}
