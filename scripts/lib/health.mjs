import { httpBody, waitFor } from "./net.mjs";

/** 15 minutes covers a slow first CPU model download/load on a new machine. */
export const TTS_HEALTH_TIMEOUT_MS = 15 * 60 * 1000;

function compact(text) {
  return String(text || "").replace(/\s+/g, " ").slice(0, 140);
}

/**
 * Check the TTS root endpoint (same health report as /health, without treating
 * 503 as a transport error). "loading" is a normal first-run state, "degraded"
 * is terminal for this start, so callers can fail fast instead of waiting.
 */
export async function checkTtsHealth() {
  const res = await httpBody("http://127.0.0.1:8000/");
  const body = res.body || "";
  if (res.ok && body.includes('"healthy"')) return { ok: true, detail: "healthy" };
  if (body.includes('"degraded"')) {
    return { ok: false, fatal: true, detail: `degraded — ${compact(body)}` };
  }
  if (body.includes('"loading"')) {
    return {
      ok: false,
      detail: "loading models (the first run downloads about 2 GB; later starts load from the volume)",
    };
  }
  return { ok: false, detail: res.error || `HTTP ${res.status}` };
}

export function waitForTtsHealth({ timeoutMs = TTS_HEALTH_TIMEOUT_MS, onWait } = {}) {
  return waitFor(checkTtsHealth, { label: "tts-api health", timeoutMs, onWait });
}
