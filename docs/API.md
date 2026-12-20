# API reference

## Backend (`http://localhost:8080`)

| Method | Path | Request → response |
|---|---|---|
| `POST` | `/api/v1/reel/generate_reel` | `{promptContent, promptSettings?}` → reel JSON `{dialogues, videoData: {sequence: {sequenceElements: [...]}}}`. Failures: `502 {stage: "dialogue"\|"voice", message}`, `500 {stage: "reel"}` |
| `POST` | `/api/v1/reel/generate_reel/stream` | Same body → `application/x-ndjson` events: `dialogues`, `segment` (`{type, index, element}`), `done`, or `error` (`{type, stage, message}`). Dialogue failures still return `502 {stage: "dialogue"}` before headers |
| `POST` | `/api/v1/reel/export` | `{reel, background?: "default"\|"minecraft", speed?: 1.5, preservePitch?: true}` → `video/mp4` (`family-guy-reel.mp4`). `speed` must be 1.0–2.0; validation failures are `400`, renderer/transport failures `502` |

### Stream lifecycle

`/generate_reel/stream` generates dialogue before response headers, then streams NDJSON:

1. `{"type":"dialogues","dialogues":[...]}`
2. Zero or more `{"type":"segment","index":n,"element":{"content":{...}}}`, in sequence order
3. `{"type":"done"}` on success, or `{"type":"error","stage":"voice"|"reel","message":...}` on a mid-stream failure

The browser-facing stream is bounded by the backend async timeout (`STREAM_ASYNC_TIMEOUT_MS`): 10 minutes by default, 45 minutes on the CPU stack. See [`CONFIGURATION.md`](CONFIGURATION.md#timeout-profiles). A stream cut off by that timeout has already sent HTTP 200 and some segments, so it ends without a `done` event; the player reports the number of segments received before stopping.

## TTS service (`http://localhost:8000`)

| Method | Path | Purpose |
|---|---|---|
| `GET` | `/health` | `200` with `{status: "healthy", provider: "xtts_v2", device, whisper, xtts_loaded, whisper_loaded}`; `503` with `loading` or `degraded` (plus `detail`) while models load/fail |
| `GET` | `/` | No `text`: service status JSON (same health state). `?text=...` (optional `speaker`, `language_id`) returns raw `audio/wav` |
| `POST` | `/synthesize` | `{text, language?: "en", speaker?: "PETER"\|"STEWIE"}` → `{audio_base64, media_type, duration, words}` |
| `POST` | `/synthesize_batch` | `{lines, language?, speakers?}` → `{results: [...]}` in input order; `speakers` aligns 1:1 with `lines` |
| `POST` | `/synthesize_batch_stream` | Same body → NDJSON, one event per line in order: `{index, result}` or `{index, error}` (ends the stream) |
| `POST` | `/render_reel` | `{sequence, background?, speed?, preserve_pitch?}` → `video/mp4`. Renders are serialized; invalid/oversized payloads return `400`/`413`, missing assets `503`; disconnects cancel the render (`499`) |

Speakers are `PETER` (default) or `STEWIE` (case-insensitive); an unknown speaker or mismatched `speakers` length returns `400`. Synthesis endpoints return `503` until both XTTS and Whisper are ready. A legacy `POST /get_voice` (`{text, speaker?}` → raw WAV) also exists.
