/**
 * Client for the backend reel endpoint.
 *
 * `API_BASE` is empty in dev (Vite proxies `/api` to :8080) and in production
 * (nginx serves the API on the same origin), so no rebuild is needed locally.
 */
const API_BASE = import.meta.env.VITE_API_BASE_URL ?? "";

/** Error carrying the backend's stage plus the HTTP status when there is one. */
export class ReelApiError extends Error {
  constructor(message, { status = 0, stage = null } = {}) {
    super(message);
    this.name = "ReelApiError";
    this.status = status;
    this.stage = stage;
  }
}

/**
 * Read an error body as `{stage, message}` when the server sent the
 * stage-tagged JSON, otherwise fall back to the raw text so a proxy or a
 * Spring error page still produces something readable.
 */
async function readErrorBody(response) {
  let text = "";
  try {
    text = await response.text();
  } catch {
    text = "";
  }

  if (text.trim()) {
    try {
      const body = JSON.parse(text);
      if (body && typeof body === "object") return body;
    } catch {
      return { message: text.replace(/\s+/g, " ").trim().slice(0, 200) };
    }
  }
  return null;
}

/**
 * POST `{promptContent}` to `/api/v1/reel/generate_reel`.
 *
 * Resolves with the reel payload. Rejects with `ReelApiError` for HTTP and
 * network failures (and rethrows `AbortError` untouched so callers can ignore
 * a request they cancelled themselves).
 */
export async function generateReel(promptContent, { signal } = {}) {
  let response;
  try {
    response = await fetch(`${API_BASE}/api/v1/reel/generate_reel`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ promptContent }),
      signal,
    });
  } catch (cause) {
    if (cause?.name === "AbortError") throw cause;
    throw new ReelApiError(
      `Could not reach the reel API: ${cause?.message ?? "network error"}`,
    );
  }

  if (!response.ok) {
    const body = await readErrorBody(response);
    const stage = typeof body?.stage === "string" ? body.stage : null;
    const fallback = `The reel request failed with HTTP ${response.status}.`;
    const message =
      typeof body?.message === "string" && body.message.trim()
        ? body.message.trim()
        : fallback;
    throw new ReelApiError(message, { status: response.status, stage });
  }

  try {
    return await response.json();
  } catch {
    throw new ReelApiError("The reel API returned a body that is not JSON.", {
      status: response.status,
      stage: "reel",
    });
  }
}
