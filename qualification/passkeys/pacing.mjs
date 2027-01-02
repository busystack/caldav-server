// All Chromium contexts and the Node DAV client use one loopback address. Leave
// headroom under the deployed 30 r/s limit for redirects and readiness probes.
// Reserve only before dispatch. Never repeat a request or consume its response.
export function scheduleRequests({
  now = () => performance.now(),
  wait = ms => new Promise(resolve => setTimeout(resolve, ms)),
} = {}) {
  let available = 0;
  let tail = Promise.resolve();
  return () => {
    tail = tail.then(async () => {
      const delay = Math.ceil(available - now());
      if (delay > 0) await wait(delay);
      available = now() + 80;
    });
    return tail;
  };
}

const origin = process.env.BUSYSTACK_BROWSER_PROXY === 'true'
  ? new URL(process.env.BUSYSTACK_BROWSER_URL).origin : null;
const next = scheduleRequests();
if (origin) console.log('PROXY_BROWSER_AND_DAV_DISPATCH_INTERVAL_MS=80');
let limited = 0;

export async function beforeRequest() {
  if (origin) await next();
}

export function recordStatus(status) {
  if (status === 429) limited++;
}

export function verifyRequestLimits() {
  if (limited) throw new Error('The browser qualification received ' + limited + ' unexpected 429 responses');
}

export async function browserContext(browser) {
  const context = await browser.newContext();
  if (origin) {
    await context.route(url => url.origin === origin, async route => {
      await next();
      await route.continue();
    });
    context.on('response', response => {
      if (new URL(response.url()).origin === origin) recordStatus(response.status());
    });
  }
  return context;
}
