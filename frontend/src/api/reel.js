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

/** Build the ReelApiError for a non-OK HTTP response. */
async function toHttpError(response, fallbackStage = null) {
  const body = await readErrorBody(response);
  const stage = typeof body?.stage === "string" ? body.stage : fallbackStage;
  const fallback = `The reel request failed with HTTP ${response.status}.`;
  const message =
    typeof body?.message === "string" && body.message.trim()
      ? body.message.trim()
      : fallback;
  return new ReelApiError(message, { status: response.status, stage });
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
    throw await toHttpError(response);
  }

  try {
    return await response.json();
  } catch {
    throw new ReelApiError("The reel API returned a body that is not JSON.", {
      stage: "reel",
    });
  }
}

/**
 * POST `{reel, background, speed, preservePitch}` to `/api/v1/reel/export`
 * and resolve with the rendered MP4 `Blob`.
 *
 * Rejects with `ReelApiError` (stage `"export"`) for HTTP, network and empty
 * body failures, and rethrows `AbortError` untouched so callers can ignore a
 * request they cancelled themselves.
 */
export async function exportReelMp4(
  reel,
  { background = "default", speed = 1.5, preservePitch = true, signal } = {},
) {
  let response;
  try {
    response = await fetch(`${API_BASE}/api/v1/reel/export`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ reel, background, speed, preservePitch }),
      signal,
    });
  } catch (cause) {
    if (cause?.name === "AbortError") throw cause;
    throw new ReelApiError(
      `Could not reach the reel API: ${cause?.message ?? "network error"}`,
      { stage: "export" },
    );
  }

  if (!response.ok) {
    throw await toHttpError(response, "export");
  }

  let blob;
  try {
    blob = await response.blob();
  } catch (cause) {
    if (cause?.name === "AbortError") throw cause;
    throw new ReelApiError(
      `The reel export response could not be read: ${cause?.message ?? "network error"}`,
      { stage: "export" },
    );
  }
  if (!blob || blob.size === 0) {
    throw new ReelApiError("The reel export returned an empty video body.", {
      stage: "export",
    });
  }
  return blob;
}

/**
 * POST `{promptContent}` to `/api/v1/reel/generate_reel/stream` and consume
 * the NDJSON event stream:
 *   {"type":"dialogues","dialogues":[...]}
 *   {"type":"segment","index":n,"element":{"content":{...}}}
 *   {"type":"done"} or {"type":"error","stage":...,"message":...}
 *
 * `onDialogues(dialogues)`, `onSegment(index, element)` and `onDone()` fire as
 * events arrive. Rejects with `ReelApiError` on HTTP, stream error events,
 * malformed lines and a clean EOF without a `done` event. Stream-level errors
 * carry no HTTP status (only a real non-OK response has one); `AbortError`
 * passes through untouched.
 */
export async function generateReelStream(
  promptContent,
  { signal, onDialogues, onSegment, onDone } = {},
) {
  let response;
  try {
    response = await fetch(`${API_BASE}/api/v1/reel/generate_reel/stream`, {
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
    throw await toHttpError(response);
  }

  if (!response.body || typeof response.body.getReader !== "function") {
    throw new ReelApiError("The reel API did not return a streaming body.", {
      stage: "reel",
    });
  }

  const reader = response.body.getReader();
  const decoder = new TextDecoder();
  let sawDone = false;

  const handleLine = (rawLine) => {
    const line = rawLine.replace(/\r$/, "").trim();
    if (!line) return;

    let event;
    try {
      event = JSON.parse(line);
    } catch {
      throw new ReelApiError("The reel API stream contained invalid JSON.", {
        stage: "reel",
      });
    }
    if (!event || typeof event !== "object") return;

    switch (event.type) {
      case "dialogues":
        onDialogues?.(Array.isArray(event.dialogues) ? event.dialogues : []);
        break;
      case "segment":
        onSegment?.(event.index, event.element);
        break;
      case "done":
        sawDone = true;
        onDone?.();
        break;
      case "error": {
        const stage = typeof event.stage === "string" ? event.stage : null;
        const fallback = "The reel stream failed.";
        const message =
          typeof event.message === "string" && event.message.trim()
            ? event.message.trim()
            : fallback;
        throw new ReelApiError(message, { stage });
      }
      default:
        break;
    }
  };

  let buffer = "";
  try {
    for (;;) {
      const { value, done } = await reader.read();
      if (done) break;
      buffer += decoder.decode(value, { stream: true });
      let newlineIndex;
      while (!sawDone && (newlineIndex = buffer.indexOf("\n")) !== -1) {
        const line = buffer.slice(0, newlineIndex);
        buffer = buffer.slice(newlineIndex + 1);
        handleLine(line);
      }
      if (sawDone) break;
    }
    if (!sawDone) {
      buffer += decoder.decode();
      if (buffer.trim()) handleLine(buffer);
    }
    if (!sawDone) {
      throw new ReelApiError("The reel stream ended before the reel was complete.", {
        stage: "reel",
      });
    }
  } catch (cause) {
    if (cause instanceof ReelApiError) {
      try {
        await reader.cancel();
      } catch {
        // The stream may already be closed.
      }
      throw cause;
    }
    if (cause?.name === "AbortError") throw cause;
    if (signal?.aborted) {
      const error = new Error("The reel request was aborted.");
      error.name = "AbortError";
      throw error;
    }
    throw new ReelApiError(
      `The reel stream failed: ${cause?.message ?? "network error"}`,
      { stage: "reel" },
    );
  } finally {
    try {
      reader.releaseLock();
    } catch {
      // Ignore an already released or pending reader.
    }
  }
}
