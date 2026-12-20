import net from "node:net";

export function probePort({ host = "127.0.0.1", port, timeoutMs = 2000 }) {
  return new Promise((resolve) => {
    const socket = new net.Socket();
    let settled = false;
    const done = (ok, detail) => {
      if (settled) return;
      settled = true;
      socket.destroy();
      resolve({ ok, detail });
    };
    socket.setTimeout(timeoutMs);
    socket.once("connect", () => done(true, "tcp open"));
    socket.once("timeout", () => done(false, `no response in ${timeoutMs}ms`));
    socket.once("error", (err) => done(false, err.code || err.message));
    socket.connect(port, host);
  });
}

export async function httpBody(url, timeoutMs = 5000) {
  try {
    const res = await fetch(url, { signal: AbortSignal.timeout(timeoutMs) });
    return { ok: res.ok, status: res.status, body: (await res.text()).slice(0, 500) };
  } catch (err) {
    return { ok: false, status: 0, body: "", error: err.code || err.message };
  }
}

export async function waitFor(
  check,
  { timeoutMs = 300000, intervalMs = 3000, label = "condition", onWait } = {},
) {
  const deadline = Date.now() + timeoutMs;
  let last = "";
  let lastNotified = "";
  while (Date.now() < deadline) {
    const result = await check();
    if (result.ok || result.fatal) return result;
    last = result.detail || result.error || "";
    if (onWait && last !== lastNotified) {
      onWait(last, Math.max(0, deadline - Date.now()));
      lastNotified = last;
    }
    await new Promise((resolve) => setTimeout(resolve, intervalMs));
  }
  return { ok: false, detail: `${label} not ready after ${Math.round(timeoutMs / 1000)}s (${last})` };
}
