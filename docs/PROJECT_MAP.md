# Project Map

## What this is

A text-to-video generator. The user pastes text or uploads a PDF; the Spring Boot
API asks an LLM (OpenCode Go, OpenAI-compatible) to split it into Peter Griffin
dialogue lines, sends each line to a Coqui XTTS v2 FastAPI service that returns
WAV audio **and** word timings (Whisper, in that same service), and returns a
reel (audio + word sequence) that the React frontend renders with synced
subtitles.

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
      lines. A line containing `*` is treated as a pause.
   3. `voice/VoiceService.synthesize` makes one `POST {VOICE_URL}/synthesize`
      per line and gets back `{audio_base64, media_type, duration, words}`. It
      decodes the WAV to `VOICE_STORAGE/{uuid}.wav` and maps `words` into the
      reel's `WordSeqence` — the TTS service owns alignment, the backend does not
      align anything.
   4. `ReelService` resolves each returned filename under `VOICE_STORAGE` (a
      missing artifact is a hard failure, never a skip), builds
      `Voice(path, line, wordSeqence)`, and deletes every file the request
      produced in a `finally` block.
   5. `Reel` (dialogues + `Video` sequence) is serialized back to the browser.
      Failures are stage-tagged: `502 {stage: "dialogue"|"voice"}`, `500 {stage: "reel"}`.
2. **Direct TTS** — `POST http://localhost:8000/synthesize` with `{text}` returns
   `{audio_base64, media_type: "audio/wav", duration, words}`; `GET /` with no
   `text` returns `{"message": ..., "status": "healthy"}` (`GET /?text=...` still
   streams a raw WAV); `GET /health` also reports `provider` (`xtts_v2`), the
   `device` and the Whisper model name, and `POST /synthesize` takes an optional
   `language` (default `en`) that is passed to both XTTS and the aligner.
   Until both models are loaded, `/health` answers `503` with
   `{"status": "loading" | "degraded", ...}` and `/synthesize` answers `503`
   instead of queueing behind the bootstrap — including in the window where XTTS
   is ready but Whisper is not.
3. **Frontend** — `InputForm.jsx` extracts PDF text in the browser (PDF.js from a
   CDN), `App.jsx` calls `api/reel.js` and renders `ReelPlayer.jsx`, which plays
   the sequence in order and highlights the spoken word.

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
  or `down` + `up -d` logs no download and is healthy in ≈30 s.
- **Background bootstrap.** `TTS(...)` is built in a daemon thread from the
  startup handler, not at import time, so uvicorn listens immediately. `/health`
  reports `loading` → `healthy` (200) or `degraded` (503 with a `detail`), tracked
  independently for XTTS and Whisper. Log markers: `xtts: downloading…`,
  `xtts: ready in <s>`, `whisper model loaded: <name> (<device>)`.
- **Alignment is `faster-whisper==1.2.1`** on CPU with `compute_type="int8"`;
  `WHISPER_MODEL` is set to `base.en` in compose (code default the same) →
  `Systran/faster-whisper-base.en`, ≈0.7 s per line; a value containing `/` is used
  as an explicit HF repo id. `POST /synthesize`'s `language` reaches `align()`, but
  the `base.en` checkpoint is English-only: faster-whisper logs
  `The current model is English-only but the language parameter is set to 'de';
  using 'en' instead.` and `words` for non-English audio stay English text. The
  product path never sends a language.
- **`ref.wav` is the trimmed speaker reference**: 24 s, 1.15 MB, mono 24 kHz
  16-bit PCM (was 86 MB / 8:09 stereo 44.1 kHz), cut from the same speaker and
  accepted by ear.
- The image is `petergriffin/tts-api:local`, ≈3.0 GB on disk
  (`docker image inspect .Size` = 2,988,254,699 B) / ≈670 MB compressed, with no
  model weights in it.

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
| TTS model + `/synthesize` | `voice_service/main.py` (XTTS v2 via `coqui-tts==0.27.1`; `ref.wav` = trimmed 24 s, 1.15 MB speaker reference) |
| API client | `frontend/src/api/reel.js` |
| UI components | `frontend/src/components/` (`InputForm`, `Loading`, `ReelPlayer`) |
| Playback + word highlight | `frontend/src/components/ReelPlayer.jsx` |
| Prod web serving | `frontend/nginx.conf`, `frontend/Dockerfile` |
| Container wiring | `compose.yaml`, `backend/backend/Dockerfile`, `voice_service/Dockerfile` |

## Data model

No database. In-memory/on-disk only:

- `Prompt` — `promptContent` + `promptSettings` (LLM system message)
- `Reel` — `List<String> dialogues` + `Video`
- `Video` → `Sequence` → `SequenceElement` — either a `Voice` (transcription,
  `WordSeqence`, `audioData`) or a `Pause`
- `WordSeqence` (spelling kept on purpose) → `WordSequenceElement` — word +
  start/end seconds, clip-relative floats taken from Whisper
- Generated audio: `voice_storage/{uuid}.wav`, deleted per request, so the
  directory is empty once a reel finishes

## Commands

| Command | Does |
|---|---|
| `npm run setup` | install frontend dependencies |
| `npm run dev` | Vite dev server on 5173 (dev only) |
| `docker compose up -d` | `web` (3000) + backend (8080) + TTS API (8000); reuses the built images (no rebuild — `--build`/`npm run deploy` rebuild) |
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
| `WHISPER_MODEL` | alignment checkpoint for faster-whisper; compose sets `base.en` → `Systran/faster-whisper-base.en`, a value with `/` is an explicit HF repo id | compose sets it |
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
- **Dev CORS allows only `http://localhost:5173`** (`config/WebConfig.java`, no
  wildcard). A new dev origin has to be added there explicitly; production goes
  through the nginx single origin and needs no CORS at all.
- **Audio is deleted after each request** (`ReelService` `finally` →
  `VoiceService.deleteArtifact`), so `voice_storage/` should be empty after a
  successful reel. The TTS service also unlinks its own
  `/app/output/tmp/{uuid}.wav` per request.
- **The `tts-api` build downloads no weights.** XTTS v2 (~1.7 GB) and the
  faster-whisper `base.en` checkpoint (~141 MB, ≈2.0 GB together) are fetched on
  the first start into the `tts-models` volume (`docker volume ls` →
  `peter-griffin_tts-models`). That first start takes ≈2.5 min (`xtts: ready in
  148.3s` plus the Whisper fetch) and `/health` answers 503 `loading` in
  milliseconds meanwhile; later starts download nothing and are healthy in ≈30 s.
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
