// The host-networked browser can observe Docker's proxy listener immediately
// after it is published. Chromium occasionally reports this one transient
// transport error while the host network view settles, despite a trusted
// endpoint readiness probe having succeeded.
export async function navigateAfterEndpointReady(page, destination, {
  timeoutMs = 15000,
  intervalMs = 250,
  now = () => Date.now(),
  wait = delay => new Promise(resolve => setTimeout(resolve, delay)),
} = {}) {
  const deadline = now() + timeoutMs;
  for (;;) {
    try {
      return await page.goto(destination);
    } catch (error) {
      if (!String(error?.message || error).includes('net::ERR_NETWORK_CHANGED')) throw error;
      const remaining = deadline - now();
      if (remaining <= 0) throw error;
      await wait(Math.min(intervalMs, remaining));
    }
  }
}
