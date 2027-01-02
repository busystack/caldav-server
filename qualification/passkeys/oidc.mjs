import {browserContext} from './pacing.mjs';
import {verifyPasskey,assertRejectedPasskey} from './authentication.mjs';
import {createCollection} from './portal-helpers.mjs';
import {navigateAfterEndpointReady} from './navigation.mjs';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';

export function accountLocation(url, base) {
  const publicUrl = new URL(base);
  const prefix = publicUrl.pathname.replace(/\/$/, '');
  if (url.origin !== publicUrl.origin || url.pathname !== prefix + '/auth/continue' || url.hash) return false;
  if (new Set(url.searchParams.keys()).size !== url.searchParams.size) return false;
  return [...url.searchParams].every(([key, value]) =>
    key === 'continue' && value === ''
      || key === 'flow' && /^[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}$/.test(value));
}

export async function organizationPrimary(page, base, privateValues, requirePasswordForm = false) {
  const password = readFileSync(process.env.BUSYSTACK_UPSTREAM_PASSWORD_FILE, 'utf8').trimEnd();
  privateValues.push(password);
  await navigateAfterEndpointReady(page, base + '/login');
  const failedRequests = [];
  const recordFailure = request => {
    if (!request.isNavigationRequest()) return;
    const url = new URL(request.url());
    failedRequests.push({origin: url.origin, path: url.pathname, error: request.failure()?.errorText});
  };
  page.on('requestfailed', recordFailure);
  const dashboard = page.getByRole('heading', {name: /^(Create a passkey|Verify your passkey|Overview)$/});
  const providerLogin = page.locator('#kc-login');
  let destination;
  try {
    await page.getByRole('link', {name: "Sign in with your organization's identity provider", exact: true}).click();
    await providerLogin.or(dashboard).first().waitFor();
    destination = await providerLogin.isVisible() ? 'provider-password' : 'application';
  } catch (error) {
    // No URL query, form values, cookies or tokens enter retained diagnostics.
    const location = new URL(page.url());
    const headings = await page.locator('h1, h2').allTextContents();
    console.error('ORGANIZATION_PRIMARY_FAILURE=' + JSON.stringify({
      origin: location.origin, path: location.pathname,
      headings: headings.map(value => privateValues.reduce((text, secret) => text.replaceAll(secret, '[redacted]'), value)).slice(0, 8),
      requirePasswordForm, failedRequests: failedRequests.slice(-6)
    }));
    throw error;
  } finally {
    page.off('requestfailed', recordFailure);
  }
  if (requirePasswordForm) assert.equal(destination, 'provider-password', 'The first organization login must exercise real upstream password authentication');
  if (destination === 'provider-password') {
    assert.equal(new URL(page.url()).hostname, 'idp.identity.test');
    const username = page.locator('#username');
    if (await username.count()) {
      if (await username.isEditable()) await username.fill(process.env.BUSYSTACK_UPSTREAM_USERNAME);
      else assert.equal(await username.inputValue(), process.env.BUSYSTACK_UPSTREAM_USERNAME);
    }
    await page.locator('#password').fill(password);
    await Promise.all([page.waitForURL(url => accountLocation(url, base)), page.locator('#kc-login').click()]);
  }
  await page.waitForURL(url => accountLocation(url, base));
  await dashboard.waitFor();
  assert.ok(await page.locator('form[action$="/logout"]').count(),'Provider login retains authenticated logout and CSRF');
  const cookies = await page.context().cookies(base + '/');
  const cookie = cookies.find(value => value.name === '__Host-CalDAV')
    ?? (process.env.BUSYSTACK_UPGRADE_FROM && cookies.find(value => value.name === 'JSESSIONID'));
  assert.ok(cookie && cookie.secure && cookie.httpOnly && cookie.sameSite === 'Lax', 'Cross-site OIDC callback must retain a protected Lax session');
}

export async function signOut(page, base) {
  await page.goto(base + '/');
  const prefix = new URL(base).pathname.replace(/\/$/, '');
  await Promise.all([page.waitForURL(url => url.pathname === prefix + '/login'),
    page.locator(`form[action="${prefix}/logout"]`).getByRole('button', {name: 'Sign out', exact: true}).click()]);
}

export async function primaryCannotMutate(page, base) {
  const prefix = new URL(base).pathname.replace(/\/$/, '');
  const status = await page.evaluate(async target => {
    const csrf = document.querySelector('input[name=_csrf]').value;
    return (await fetch(target, {method: 'POST', redirect: 'manual', headers: {'Content-Type': 'application/x-www-form-urlencoded'},
      body: new URLSearchParams({_csrf: csrf, name: 'must fail', component: 'VTODO'})})).status;
  }, prefix + '/collections');
  assert.equal(status, 403, 'Organization login alone must not authorize a protected mutation');
}

export async function newFederatedUser(browser, base, privateValues) {
  const context = await browserContext(browser);
  const page = await context.newPage();
  const cdp = await context.newCDPSession(page);
  await cdp.send('WebAuthn.enable');
  const authenticator = await cdp.send('WebAuthn.addVirtualAuthenticator', {options: {protocol: 'ctap2', transport: 'internal',
    hasResidentKey: true, hasUserVerification: true, isUserVerified: true, automaticPresenceSimulation: true}});
  await organizationPrimary(page, base, privateValues, true);
  await primaryCannotMutate(page, base);
  await page.goto(base + '/security/passkeys');
  await page.getByRole('button', {name: 'Create passkey', exact: true}).click();
  await page.locator('#security-status').filter({hasText: 'Passkey saved.'}).waitFor();
  await verifyPasskey(page,base);
  const prefix = new URL(base).pathname.replace(/\/$/, '');
  await createCollection(page,base,'Federated browser-qualified tasks','VTODO');
  assert.equal(await page.getByText('Browser-qualified tasks', {exact: true}).count(), 0, 'An organization user must not discover the local administrator collection');
  const forbidden = await page.goto(base + '/admin');
  assert.equal(forbidden.status(), 403, 'Upstream realm roles must not grant application administration');
  await page.goto(base + '/');
  await signOut(page, base);
  await page.locator('input[name=username]').fill(process.env.BUSYSTACK_FEDERATED_USERNAME);
  const upstreamPassword = readFileSync(process.env.BUSYSTACK_UPSTREAM_PASSWORD_FILE, 'utf8').trimEnd();
  await page.locator('input[name=password]').fill(upstreamPassword);
  await Promise.all([page.waitForURL(url => url.pathname === prefix + '/login' && url.searchParams.has('error')),
    page.getByRole('button', {name: 'Sign in', exact: true}).click()]);
  await organizationPrimary(page, base, privateValues);
  await primaryCannotMutate(page, base);
  await page.goto(base + '/login');
  await verifyPasskey(page,base);
  console.log('FEDERATED_LOCAL_PASSWORD_FALLBACK_DENIED');
  console.log('CROSS_SITE_ORGANIZATION_PLUS_PASSKEY_AND_NONADMIN_PROVISIONING_PASSED');
  return {context, page, cdp, authenticatorId: authenticator.authenticatorId};
}
