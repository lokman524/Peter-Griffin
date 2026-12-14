# Project Map

## What this is

A text-to-video generator. The user pastes text or uploads a PDF; the Spring Boot
API asks an LLM (OpenRouter) to split it into Peter Griffin dialogue lines, sends
each line to a Coqui XTTS v2 FastAPI service that returns WAV audio **and** word
timings (Whisper, in that same service), and returns a reel (audio + word
sequence) that the React frontend renders with synced subtitles.

## Entry points

| App | Entry file | How it starts |
|---|---|---|
| Backend API | `backend/backend/src/main/java/org/petergriffin/backend/BackendApplication.java` | `./gradlew bootRun` or the `backend` compose service |
| TTS service | `voice_service/main.py` | `uvicorn main:app --port 8000` (compose service `tts-api`) |
| Frontend (prod) | `frontend/src/main.jsx` → `App.jsx` → `InputForm.jsx` | `docker compose up` builds `frontend/Dockerfile` and nginx serves the bundle as the `web` service on `http://localhost:3000` (`/api` proxied to the backend) |
| Frontend (dev) | same | `npm run dev` — Vite on 5173, **dev only**, proxying `/api` to 8080 |

## Request flow

1. **Generate a reel** — `POST /api/v1/reel/generate_reel` with `{ promptContent }`
   1. `reel/ReelController.generateReel` → `reel/ReelService.createReel`
   2. `dialogue/DialogueService.GenerateDialogues` posts to OpenRouter
      (`deepseek/deepseek-chat-v3.1:free`) and returns lines. A line containing `*`
      is treated as a pause.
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
   streams a raw WAV); `GET /health` also reports the Whisper model name.
3. **Frontend** — `InputForm.jsx` extracts PDF text in the browser (PDF.js from a
   CDN), `App.jsx` calls `api/reel.js` and renders `ReelPlayer.jsx`, which plays
   the sequence in order and highlights the spoken word.

## Key files

| Area | File |
|---|---|
| Reel orchestration | `backend/backend/src/main/java/org/petergriffin/backend/reel/ReelService.java` |
| LLM dialogue split | `backend/backend/src/main/java/org/petergriffin/backend/dialogue/DialogueService.java` |
| TTS client + storage | `backend/backend/src/main/java/org/petergriffin/backend/voice/VoiceService.java` |
| Voice value object | `backend/backend/src/main/java/org/petergriffin/backend/voice/Voice.java` (`audioData`, `transcription`, `wordSeqence`) |
| Word timings (Whisper) | `voice_service/aligner.py` |
| Config / timeouts | `backend/backend/src/main/resources/application.properties`, `backend/backend/src/main/java/org/petergriffin/backend/config/config.java` |
| Dev CORS | `backend/backend/src/main/java/org/petergriffin/backend/config/WebConfig.java` |
| TTS model + `/synthesize` | `voice_service/main.py` (XTTS v2, `ref.wav` speaker reference) |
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
| `docker compose up -d` | `web` (3000) + backend (8080) + TTS API (8000) |
| `npm run check` | frontend lint+build (Linux-safe), backend tests (fails if 0 execute), python syntax (`compileall voice_service`) |
| `npm run doctor` | consistency and toolchain checks |
| `npm run smoke` | probe ports 8080 and 8000 |
| `npm run deploy` | rebuild and restart the compose stack, then probe |
| `npm run rollback -- --yes` | redeploy the previously recorded commit |

## Environment

| Variable | Purpose | Required |
|---|---|---|
| `OPENROUTER_TOKEN` | LLM dialogue generation | yes |
| `GITHUB_TOKEN` | passed to the backend; legacy GitHub Models path is unused | compose sets it |
| `VOICE_URL` | TTS base URL (`http://tts-api:8000` in compose) | yes |
| `VOICE_STORAGE` | directory the backend writes/reads generated WAV files in | yes |
| `WHISPER_MODEL` | Whisper checkpoint name for alignment (default `base`) | no |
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
- **The first `tts-api` image build downloads weights**: XTTS (~1.8 GB) plus
  Whisper (~145 MB). It is slow and warn-only (`|| echo`), so a flaky download
  does not brick the build — the failure then shows up at startup instead.
- **`DialogueService` prints the OpenRouter token** (`"Using API Token: " + key`)
  and builds the chat payload with a duplicated `role` key, so the system prompt
  is overwritten by the user prompt. Both are known defects, not intended design.
- 20 generated `.mp3` files are still committed from the pre-WAV era; `voice_storage/`
  should be untracked and never receive new media.
