# Project Map

## What this is

A text-to-video generator. The user pastes text or uploads a PDF; the Spring Boot
API asks an LLM (OpenCode Go, OpenAI-compatible) to split it into a Peter +
Stewie dialogue (strictly PETER/STEWIE lines), sends each line with its speaker
to a Coqui XTTS v2 FastAPI service that voices PETER with `ref.wav` and STEWIE
with `speaker_refs/stewie.wav` and returns WAV audio **and** word timings
(Whisper, in that same service), and returns a reel (audio + word sequence) that
the React frontend renders with synced subtitles.

## Entry points

| App | Entry file | How it starts |
|---|---|---|
| Backend API | `backend/backend/src/main/java/org/petergriffin/backend/BackendApplication.java` | `./gradlew bootRun` or the `backend` compose service |
| TTS service | `voice_service/main.py` | `uvicorn main:app --port 8000` (compose service `tts-api`); models load from the `tts-models` volume in a background thread |
| Frontend (prod) | `frontend/src/main.jsx` → `App.jsx` → `InputForm.jsx` | `docker compose up` builds `frontend/Dockerfile` and nginx serves the bundle as the `web` service on `http://localhost:3000` (`/api` proxied to the backend) |
| Frontend (dev) | same | `npm run dev` — Vite on 5173, **dev only**, proxying `/api` to 8080 |

## Request flow

1. **Generate a reel** — `POST /api/v1/reel/generate_reel` with `{ promptContent }`
   1. `reel/ReelController.generateReel` → `reel/ReelService.createReel`
   2. `dialogue/DialogueService.GenerateDialogues` posts to OpenCode Go —
      `POST https://opencode.ai/inference/go/openai/v1/chat/completions`, model
      `deepseek-v4.1-flash`, `Authorization: Bearer $OPENCODE_API_KEY`, a fresh
      `x-opencode-session: ses_<uuid>` per call — with a `system` message from
      `promptSettings` and a `user` message from `promptContent`, and returns
      lines. A line containing `*` is treated as a pause. Successful results are
      kept in a bounded in-memory access-order **LRU cache (32 entries)** keyed by
      `(promptContent, promptSettings)`, returning a fresh copy of the line list;
      failures are not cached and a restart clears it.
   3. `voice/VoiceService.synthesizeBatch` posts all speech lines in one
      `POST {VOICE_URL}/synthesize_batch`
      (`{lines, language: "en", speakers: ["PETER"|"STEWIE", ...]}`; the
      `speakers` field is aligned 1:1 with the lines and omitted by the
      legacy/default overload, which means all PETER) and gets
      `{results: [{audio_base64, media_type, duration, words}, ...]}` in input
      order. Every clip is validated (`audio/wav` + RIFF/WAVE), decoded to
      `VOICE_STORAGE/{uuid}.wav`, and its `words` mapped into the reel's
      `WordSeqence` — the TTS service owns alignment, the backend does not align
      anything. Blank lines carry no audio; `*` becomes a pause. The batch POST
      uses `app.api.voice-read-timeout-ms` (default **300000 ms**) so a
      CPU-fallback batch of ~17 lines (~10 s/line) finishes as one request;
      `VOICE_READ_TIMEOUT_MS`/`VOICE_CONNECT_TIMEOUT_MS` override it.
   4. `ReelService` parses only PETER/STEWIE speaker prefixes (`PETER`,
      `STEWIE`, `PETER GRIFFIN`, `STEWIE GRIFFIN`, case-insensitive) and strips
      them before TTS; an unknown speaker label is kept in the text and falls
      back to PETER. `ReelService` resolves each returned filename
      under `VOICE_STORAGE` (a missing artifact is a hard failure, never a
      skip), builds `Voice(path, line, wordSeqence, speaker)`, and deletes every
      file the request produced in a `finally` block.
   5. `Reel` (dialogues + `Video` sequence) is serialized back to the browser.
      Failures are stage-tagged: `502 {stage: "dialogue"|"voice"}`, `500 {stage: "reel"}`.
2. **Stream a reel** — `POST /api/v1/reel/generate_reel/stream` with the same
   `{ promptContent }` returns `application/x-ndjson`:
   - the dialogue stage still runs before headers, so its failure stays
     `502 {stage: "dialogue"}`;
   - events are `{"type":"dialogues","dialogues":[...]}`,
     `{"type":"segment","index":n,"element":{"content":{...}}}` in sequence order
     (pauses as soon as reached, voice segments as `/synthesize_batch_stream`
     yields them), then `{"type":"done"}`;
   - a failure after streaming starts becomes
     `{"type":"error","stage":"voice"|"reel","message":...}` and ends the stream
     without `done`; artifacts are deleted on every path including a client
     disconnect;
   - the frontend consumes NDJSON, rejects stream-level errors and a clean EOF
     without `done` as `ReelApiError` with no HTTP status (only real non-OK HTTP
     responses carry one), and a failed stream keeps the already-streamed player
     marked incomplete so it shows a neutral stopped state rather than the
     success endcard.
3. **Direct TTS** — `POST http://localhost:8000/synthesize` with
   `{text, language?, speaker?}` returns
   `{audio_base64, media_type: "audio/wav", duration, words}`;
   `POST /synthesize_batch` with `{lines, language, speakers?}` returns
   `{"results": [...]}` in input order; `POST /synthesize_batch_stream` with the
   same body streams one NDJSON event per line in input order as each is ready —
   `{"index": n, "result": {...}}` or `{"index": n, "error": "..."}` ending the
   stream. Speaker support: `speaker` (single) / `speakers` (batch, aligned
   with `lines`) accept `PETER` or `STEWIE` case-insensitively, default `PETER`;
   an unsupported speaker or a `speakers` length that does not match `lines`
   returns `400` before any model or stream work (`/` takes a `speaker` query
   param and `/get_voice` takes `{text, speaker?}`). Cache hits skip both models; misses synthesize serially under
   `_tts_lock` while a dedicated Whisper worker aligns, and the streaming path
   starts line N+1's synthesis on a synth worker while line N aligns so line N
   yields immediately on alignment. `GET /` with no `text` returns
   `{"message": ..., "status": "healthy"}` (`GET /?text=...` still streams a raw
   WAV); `GET /health` also reports `provider` (`xtts_v2`), the active `device`
   and the Whisper model name, and the optional `language` (default `en`) is
   passed to both XTTS and the aligner. Until both models are loaded, `/health`
   answers `503` with `{"status": "loading" | "degraded", ...}` and the synthesis
   endpoints answer `503` instead of queueing behind the bootstrap — including
   in the window where XTTS is ready but Whisper is not.
4. **Frontend** — `InputForm.jsx` extracts PDF text in the browser (PDF.js
   vendored under `frontend/public/pdfjs/`, served same-origin), `App.jsx` calls
   `api/reel.js` and renders `ReelPlayer.jsx`, which plays
   the sequence in order at a fixed 1.5× with preserved (original) pitch and
   highlights the spoken word; the MP4 export mirrors that (1.5×, pitch
   preserved). Reels are Peter +
   Stewie only: `ReelPlayer.jsx` maps only `PETER` (`characters/peter.png`) and
   `STEWIE` (`characters/stewie.png`) to portraits/handles and normalizes any
   unknown or missing speaker to `PETER`; the server-side MP4 renderer uses the
   same two-portrait allowlist (`voice_service/render.py` `SPEAKER_FILES`) with
   the same `PETER` fallback.

## TTS service (`tts-api`): models and startup

- **Models live in the `tts-models` volume** mounted at `/models`, never in the
  image: the build downloads no weights. `TTS_HOME=/models` holds XTTS v2 under
  `/models/tts/tts_models--multilingual--multi-dataset--xtts_v2/` — on
  `coqui-tts==0.27.1` those files are fetched by URL, not through the Hub, so
  `HF_HOME=/models/hf` stays empty until Whisper runs. `HF_HOME` holds the
  faster-whisper checkpoint (`hub/models--Systran--faster-whisper-base.en`,
  ≈141 MB); `XDG_CACHE_HOME=/models/cache` catches the remaining caches.
  `COQUI_TOS_AGREED=1` accepts the XTTS licence non-interactively (without it the
  container blocks on `input()`).
- **First run downloads, later runs reuse.** An empty volume means
  `xtts: downloading…` → `xtts: ready in 148.3s` → `whisper model loaded:
  base.en (cpu)` and ≈2.0 GB in the volume (≈2.5 min total). A cached `restart`
  or `down` + `up -d` logs no download and is healthy in ≈15–30 s (recent CUDA
  restart: `xtts: ready on cuda in 12.8s`, Whisper loaded ~0.6 s later,
  `/health` 200 ~2 s after that).
- **GPU/CUDA and CPU fallback.** The image ships CUDA-enabled
  `torch==2.8.0+cu128` / `torchaudio==2.8.0+cu128` with nvidia runtime wheels;
  `compose.yaml` reserves one NVIDIA GPU for `tts-api`
  (`deploy.resources.reservations.devices`) and sets `TTS_DEVICE=auto`.
  `_resolve_device()` uses CUDA when torch can initialise a device and falls
  back to CPU otherwise; `/health` reports the actual `device`, and an explicit
  `TTS_DEVICE=cuda` that cannot initialise fails into `degraded` instead of
  silently downgrading. `TTS_DEVICE=cpu` forces CPU. `WHISPER_DEVICE` defaults
  to `cpu` (`compute_type="int8"`; `cuda` opts into CTranslate2 `float16` and
  its own CUDA/cuDNN requirements) so Whisper stays off the GPU and XTTS keeps
  the card. Hosts without the nvidia runtime use the CPU overlay
  `docker compose -f compose.yaml -f compose.cpu.yaml up -d --build`, which
  removes the GPU reservation and sets `TTS_DEVICE=cpu` while reusing the same
  image and `tts-models` volume.
- **Persistent synthesis cache.** `SYNTH_CACHE_DIR` (default
  `/models/cache/synth`, compose sets the same, inside the `tts-models` volume)
  stores one `{sha256}.json` per voiced line with base64 WAV, duration and word
  timings. The key covers cache version `v3`, exact text, language, speaker
  (`PETER`/`STEWIE`), XTTS model, `WHISPER_MODEL`, SHA-256 of that speaker's
  reference clip and the XTTS voice settings, so changing the alignment model,
  a reference clip, the speaker or settings cannot return stale audio/words and
  the same text voiced by PETER vs STEWIE produces distinct cache entries.
  Writes are atomic (`*.tmp` + replace); reads are best-effort
  (missing/corrupt/unwritable entries warn and recompute). Stale `*.tmp` files
  older than an hour are swept at startup like the output scratch directory;
  existing `{key}.json` entries are **unbounded** (no entry cap) and are reclaimed
  by deleting the directory (`docker compose exec tts-api rm -rf
  /models/cache/synth`). Older `v2` entries are simply ignored (cache miss).
- **Background bootstrap.** `TTS(...)` is built in a daemon thread from the
  startup handler, not at import time, so uvicorn listens immediately. `/health`
  reports `loading` → `healthy` (200) or `degraded` (503 with a `detail`), tracked
  independently for XTTS and Whisper. Log markers: `xtts: downloading…`,
  `xtts: speaker latents ready for PETER in <s>`,
  `xtts: speaker latents ready for STEWIE in <s>`, `xtts: ready in <s>`,
  `whisper model loaded: <name> (<device>)`. Latents are precomputed per
  speaker (`_speaker_latents: dict`); if one speaker's latents fail, only that
  speaker falls back to `tts_to_file(speaker_wav=<its reference>)`.
- **Alignment is `faster-whisper==1.2.1`** on CPU by default (`WHISPER_DEVICE`
  defaults to `cpu`, `compute_type="int8"`; `WHISPER_DEVICE=cuda` uses
  CTranslate2 `float16`); `WHISPER_MODEL` is set to `base.en` in compose (code
  default the same) → `Systran/faster-whisper-base.en`, ≈0.7 s per line; a value
  containing `/` is used as an explicit HF repo id. It is also part of the synth
  cache key. `POST /synthesize`'s `language` reaches `align()`, but the `base.en`
  checkpoint is English-only: faster-whisper logs
  `The current model is English-only but the language parameter is set to 'de';
  using 'en' instead.` and `words` for non-English audio stay English text. The
  product path never sends a language.
- **Speaker references**: `PETER` → `voice_service/ref.wav`, `STEWIE` →
  `voice_service/speaker_refs/stewie.wav`. Both are trimmed 24 s, ~1.15 MB, mono
  24 kHz 16-bit PCM clips (Peter's `ref.wav` was 86 MB / 8:09 stereo 44.1 kHz
  before trimming) and both files are copied into the `tts-api` image
  (`Dockerfile` builds fail if either is missing).
- **Measured timings** (2026-12-15, this host, `/health` → `device: cuda`,
  `whisper: base.en` on CPU): fresh 5-line `/synthesize_batch_stream` returned
  segment 0 at **2.8 s**, then +1.6 s / +1.9 s / +1.5 s / +1.5 s, total **9.2 s**;
  the identical cached repeat returned segment 0 at 55 ms and all 5 by 73 ms.
  Through the backend `:3000` stream, OpenCode dialogue took 21.4 s, the first
  segment followed 1.46 s later (2.9 s after dialogues), and 3 segments + `done`
  completed in order at 25.2 s. CPU fallback costs ~10 s/line (~17 lines ≈170 s),
  which is why the backend voice read timeout is 300 s.
- The image is `petergriffin/tts-api:local`, ≈12.7 GB on disk with the CUDA
  torch/torchaudio and nvidia runtime libraries (`docker image inspect .Size` =
  12,720,335,757 B), with no model weights in it; the previous CPU-only image
  was ≈3.0 GB.

## Key files

| Area | File |
|---|---|
| Reel orchestration | `backend/backend/src/main/java/org/petergriffin/backend/reel/ReelService.java` |
| LLM dialogue split | `backend/backend/src/main/java/org/petergriffin/backend/dialogue/DialogueService.java` |
| TTS client + storage | `backend/backend/src/main/java/org/petergriffin/backend/voice/VoiceService.java` |
| Voice value object | `backend/backend/src/main/java/org/petergriffin/backend/voice/Voice.java` (`audioData`, `transcription`, `wordSeqence`) |
| Word timings (faster-whisper `base.en`) | `voice_service/aligner.py` |
| Config / timeouts | `backend/backend/src/main/resources/application.properties`, `backend/backend/src/main/java/org/petergriffin/backend/config/config.java` |
| Dev CORS | `backend/backend/src/main/java/org/petergriffin/backend/config/WebConfig.java` |
| TTS model, `/synthesize*`, synth cache | `voice_service/main.py` (XTTS v2 via `coqui-tts==0.27.1`; per-speaker refs `ref.wav` (PETER) and `speaker_refs/stewie.wav` (STEWIE), per-speaker latents) |
| API client | `frontend/src/api/reel.js` |
| UI components | `frontend/src/components/` (`InputForm`, `Loading`, `ReelPlayer`) |
| Playback + word highlight | `frontend/src/components/ReelPlayer.jsx` |
| Prod web serving | `frontend/nginx.conf`, `frontend/Dockerfile` |
| Container wiring | `compose.yaml`, `compose.cpu.yaml`, `backend/backend/Dockerfile`, `voice_service/Dockerfile` |

## Data model

No database. In-memory/on-disk only:

- `Prompt` — `promptContent` + `promptSettings` (LLM system message); the
  wrapper appended to `promptContent` requires a strictly Peter + Stewie
  conversation with `PETER`/`STEWIE` labels, so editing it changes the dialogue
  cache key naturally
- `Reel` — `List<String> dialogues` + `Video`
- `Video` → `Sequence` → `SequenceElement` — either a `Voice` (transcription,
  `WordSeqence`, `audioData`, `speaker` = `PETER`/`STEWIE`) or a `Pause`
- `WordSeqence` (spelling kept on purpose) → `WordSequenceElement` — word +
  start/end seconds, clip-relative floats taken from Whisper
- Generated audio: `voice_storage/{uuid}.wav`, deleted per request, so the
  directory is empty once a reel finishes
- Dialogue cache: process-local in-memory access-order LRU (max 32) keyed by
  `(promptContent, promptSettings)`, immutable line snapshots, successful calls
  only; cleared on backend restart
- Synth cache: `SYNTH_CACHE_DIR/{sha256}.json` in the `tts-models` volume, one
  WAV + duration + words entry per (text, language, speaker, ref hash,
  settings) key; best-effort atomic writes, unbounded entry count

## Commands

| Command | Does |
|---|---|
| `npm run setup` | install frontend dependencies |
| `npm run dev` | Vite dev server on 5173 (dev only) |
| `docker compose up -d` | `web` (3000) + backend (8080) + TTS API (8000); reuses the built images (no rebuild — `--build`/`npm run deploy` rebuild) |
| `docker compose -f compose.yaml -f compose.cpu.yaml up -d --build` | CPU-only host override: same stack with the GPU reservation removed and `TTS_DEVICE=cpu` |
| `npm run check` | frontend lint+build (Linux-safe), backend tests (fails if 0 execute), python syntax (`compileall voice_service`) |
| `npm run doctor` | consistency and toolchain checks |
| `npm run smoke` | probe ports 8080 and 8000 |
| `npm run deploy` | rebuild and restart the compose stack, then probe |
| `npm run rollback -- --yes` | redeploy the previously recorded commit |

## Environment

| Variable | Purpose | Required |
|---|---|---|
| `OPENCODE_API_KEY` | LLM dialogue generation: OpenCode personal key (`oc_sk_...`) sent as `Authorization: Bearer` | yes (checked at request time) |
| `OPENCODE_CHAT_URL` | chat endpoint; default `https://opencode.ai/inference/go/openai/v1/chat/completions` | no |
| `OPENCODE_MODEL` | chat model; default `deepseek-v4.1-flash` (must be Go/paid-covered) | no |
| `OPENCODE_USER_AGENT` | `User-Agent` sent to the chat provider; default `peter-griffin/1.0` | no |
| `GITHUB_TOKEN` | passed to the backend; legacy GitHub Models path is unused | compose sets it |
| `VOICE_URL` | TTS base URL (`http://tts-api:8000` in compose) | yes |
| `VOICE_STORAGE` | directory the backend writes/reads generated WAV files in | yes |
| `VOICE_CONNECT_TIMEOUT_MS` | backend TTS connect timeout in ms (default `5000`) | no |
| `VOICE_READ_TIMEOUT_MS` | backend TTS read timeout in ms (default `300000`, covers one CPU-fallback `/synthesize_batch`) | no |
| `WHISPER_MODEL` | alignment checkpoint for faster-whisper; compose sets `base.en` → `Systran/faster-whisper-base.en`, a value with `/` is an explicit HF repo id; part of the synth cache key | compose sets it |
| `WHISPER_DEVICE` | faster-whisper device; default `cpu` (`int8`), `cuda` opts into CTranslate2 `float16` | no |
| `TTS_DEVICE` | XTTS device request: `auto` (default, CUDA when available else CPU), `cuda` (fail loud if unavailable), `cpu`; `compose.cpu.yaml` sets `cpu` | compose sets `auto` |
| `SYNTH_CACHE_DIR` | persistent synth cache dir; default and compose `/models/cache/synth` (in `tts-models` volume) | compose sets it |
| `TTS_HOME` | Coqui model dir; compose sets `/models` (XTTS v2 lands in `/models/tts/…`) | compose sets it |
| `HF_HOME` | Hub cache; compose sets `/models/hf` (faster-whisper checkpoint) | compose sets it |
| `XDG_CACHE_HOME` | other model/tool caches; compose sets `/models/cache` | compose sets it |
| `COQUI_TOS_AGREED` | `1` accepts the XTTS licence without a prompt; without it the container blocks on `input()` | compose sets it |
| `OUTPUT_DIR` | scratch directory the TTS service writes per-request WAVs in and sweeps stale files from (default `/app/output/tmp`) | no |
| `VITE_API_BASE_URL` | frontend API base; empty means same-origin (nginx or the Vite proxy) | no |

## Deploy

| Target | How |
|---|---|
| Local / single host | `docker compose up -d --build` ⇒ `http://localhost:3000` (single origin: nginx serves the UI and proxies `/api`; backend 8080 and TTS 8000 stay published for debugging) — see `docs/RELEASE.md` |
| Local / single host without NVIDIA runtime | `docker compose -f compose.yaml -f compose.cpu.yaml up -d --build` ⇒ same URLs, CPU synthesis (`TTS_DEVICE=cpu`), no GPU device request |
| Hosted | not configured yet |

## Gotchas

- **Java 8 is the default `java` on this machine.** The build needs JDK 17
  (`build.gradle` toolchain). Set `JAVA_HOME` to a 17 JDK before running Gradle.
- **Docker Desktop is installed**, but older shells may still not have `docker` on
  PATH: prepend its directory for the current shell,
  `$env:Path = "$env:LOCALAPPDATA\Programs\DockerDesktop\resources\bin;$env:Path"`;
  restarting the shell is the permanent fix. Do not call `docker.exe` by full path —
  that breaks `docker-credential-desktop` lookups, which live on PATH too.
- **Backend tests need `useJUnitPlatform()`** on the `test` task in
  `backend/backend/build.gradle`; `npm run check` fails when zero tests execute.
- **CI runs on every branch** (`.github/workflows/ci.yml` → `check` + `docker`), so
  only a human push can confirm a run, and Actions must be enabled in the repo
  settings.
- **The backend image uses `eclipse-temurin:17-*`**; the old `openjdk:` tags no
  longer exist, so `backend/backend/Dockerfile` must not go back to them.
- **Local CORS allows `http://localhost:5173` (Vite dev) and
  `http://localhost:3000` (nginx single-origin stack)** (`config/WebConfig.java`,
  no wildcard). Unknown origins are still rejected by the negative preflight; a
  new local origin has to be added there explicitly. Production should be
  same-origin and needs no CORS at all.
- **Audio is deleted after each request** (`ReelService` `finally` →
  `VoiceService.deleteArtifact`), so `voice_storage/` should be empty after a
  successful reel. The TTS service also unlinks its own
  `/app/output/tmp/{uuid}.wav` per request.
- **The `tts-api` build downloads no weights.** XTTS v2 (~1.7 GB) and the
  faster-whisper `base.en` checkpoint (~141 MB, ≈2.0 GB together) are fetched on
  the first start into the `tts-models` volume (`docker volume ls` →
  `peter-griffin_tts-models`). That first start takes ≈2.5 min (`xtts: ready in
  148.3s` plus the Whisper fetch) and `/health` answers 503 `loading` in
  milliseconds meanwhile; later starts download nothing and are healthy in ≈15–30 s.
- **Default `compose.yaml` requires the NVIDIA container runtime** for the
  `tts-api` GPU reservation even though `TTS_DEVICE=auto` supports CPU. On a host
  without the nvidia runtime use `compose.cpu.yaml`
  (`docker compose -f compose.yaml -f compose.cpu.yaml ...`): it removes the GPU
  device request and sets `TTS_DEVICE=cpu`. `docker compose config` shows
  `driver: nvidia` under reservations; adding `-f compose.cpu.yaml` leaves no
  `devices` entry.
- **The backend voice read timeout is 300 s** (`app.api.voice-read-timeout-ms`),
  because `createReel` posts the whole reel to `/synthesize_batch` in one request
  and CPU fallback costs ~10 s per line. Raise `VOICE_READ_TIMEOUT_MS` if a reel
  can exceed ~30 CPU lines; the stream path reads NDJSON incrementally but shares
  the same per-read socket timeout.
- **`docker compose up -d` does not rebuild.** Compose builds only when the image
  named by `image:` (`petergriffin/tts-api:local`) is absent; rebuilds stay
  explicit (`docker compose up -d --build`, or `npm run deploy`). A cached
  `up -d` finishes in ≈1 s (a machine that has never built the backend still
  builds that one image once, which is pre-existing compose behaviour).
- **`docker compose down -v` is destructive**: it deletes the `tts-models`
  volume, so the next start is a first run again (~2 GB re-download). Use plain
  `docker compose down` for daily stops.
- **`DialogueService` no longer prints the token and no longer duplicates `role`.**
  The old `"Using API Token: " + key` log line and the duplicated `role` key (which
  overwrote the system prompt with the user prompt) are fixed: the payload is two
  messages (`system` = `promptSettings`, then `user` = `promptContent`), nothing logs
  the key or session, and exception text redacts both the exact key and the
  `oc_sk_…` pattern.
- **Free-tier chat models are refused (403) for external clients.** `OPENCODE_MODEL`
  must name a Go/paid-covered model; the default `deepseek-v4.1-flash` is covered. A
  non-2xx chat answer becomes `502 {"stage": "dialogue"}` carrying the status and a
  redacted body, so a 403 means "change `OPENCODE_MODEL`", not "bad key" (401).
- **The Go endpoint keeps `/go`.** `OPENCODE_CHAT_URL` defaults to
  `https://opencode.ai/inference/go/openai/v1/chat/completions`; the pay-as-you-go
  endpoint drops that segment, so a wrong base path fails as 404/403.
- 20 generated `.mp3` files are still committed from the pre-WAV era; `voice_storage/`
  should be untracked and never receive new media.
