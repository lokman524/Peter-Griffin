# Project Map

## What this is

A text-to-video generator. The user pastes text or uploads a PDF; the Spring Boot
API asks an LLM (OpenRouter) to split it into Peter Griffin dialogue lines, sends
each line to a Coqui XTTS v2 FastAPI service for audio, aligns words to timings
with a Whisper-based Python script, and returns a reel (audio + word sequence)
that the React frontend renders with synced subtitles.

## Entry points

| App | Entry file | How it starts |
|---|---|---|
| Backend API | `backend/backend/src/main/java/org/petergriffin/backend/BackendApplication.java` | `./gradlew bootRun` or the `backend` compose service |
| TTS service | `voice_service/main.py` | `uvicorn main:app --port 8000` (compose service `tts-api`) |
| Frontend | `frontend/src/main.jsx` → `App.jsx` → `InputForm.jsx` | `npm run dev` (Vite, port 5173) |

## Request flow

1. **Generate a reel** — `POST /api/v1/reel/generate_reel` with `{ promptContent, promptSettings }`
   1. `reel/ReelController.generateReel` → `reel/ReelService.createReel`
   2. `dialogue/DialogueService.GenerateDialogues` posts to OpenRouter
      (`deepseek/deepseek-chat-v3.1:free`) and returns lines. A line containing `*`
      is treated as a pause.
   3. `voice/VoiceService.getVoice` calls `GET {VOICE_URL}?text=...` on the TTS
      service, writes `{uuid}.mp3` into `VOICE_STORAGE`.
   4. `voice/Voice` runs `src/main/python/whisper_aligner.py` through a local
      `venv` to get word-level timings, embeds the audio bytes, then deletes the file.
   5. `Reel` (dialogues + `Video` sequence) is serialized back to the browser.
2. **Direct TTS** — `GET http://localhost:8000/?text=...` returns a WAV file;
   `GET /` with no `text` returns `{"status":"healthy"}`.
3. **Frontend PDF extraction** — `InputForm.jsx` loads PDF.js from a CDN, extracts
   text in the browser, then shows `Quiz.jsx`. The API call is **not wired yet**;
   the current UI is a prototype flow.

## Key files

| Area | File |
|---|---|
| Reel orchestration | `backend/backend/src/main/java/org/petergriffin/backend/reel/ReelService.java` |
| LLM dialogue split | `backend/backend/src/main/java/org/petergriffin/backend/dialogue/DialogueService.java` |
| TTS client + storage | `backend/backend/src/main/java/org/petergriffin/backend/voice/VoiceService.java` |
| Word alignment | `backend/backend/src/main/java/org/petergriffin/backend/voice/Voice.java`, `backend/backend/src/main/python/whisper_aligner.py` |
| Config | `backend/backend/src/main/resources/application.properties`, `backend/backend/src/main/java/org/petergriffin/backend/config/config.java` |
| TTS model | `voice_service/main.py` (XTTS v2, `ref.wav` speaker reference) |
| UI components | `frontend/src/components/` (`InputForm`, `Quiz`, `Video`, `Results`) |
| Container wiring | `compose.yaml`, `backend/backend/Dockerfile`, `voice_service/Dockerfile` |

## Data model

No database. In-memory/on-disk only:

- `Prompt` — `promptContent` + `promptSettings` (LLM system message)
- `Reel` — `List<String> dialogues` + `Video`
- `Video` → `Sequence` → `SequenceElement` — either a `Voice` (transcription,
  `WordSeqence`, `audioData`) or a `Pause`
- `WordSequenceElement` — word + start/end seconds
- Generated audio: `voice_storage/{uuid}.mp3` (compose volume, git-tracked today)

## Commands

| Command | Does |
|---|---|
| `npm run setup` | install frontend dependencies |
| `npm run dev` | Vite dev server |
| `docker compose up -d` | backend + TTS API |
| `npm run check` | frontend lint+build (Linux-safe), backend tests (fails if 0 execute), python syntax incl. `whisper_aligner.py` |
| `npm run doctor` | consistency and toolchain checks |
| `npm run smoke` | probe ports 8080 and 8000 |
| `npm run deploy` | rebuild and restart the compose stack, then probe |
| `npm run rollback -- --yes` | redeploy the previously recorded commit |

## Environment

| Variable | Purpose | Required |
|---|---|---|
| `OPENROUTER_TOKEN` | LLM dialogue generation | yes |
| `GITHUB_TOKEN` | passed to the backend; legacy GitHub Models path is commented out | compose sets it |
| `VOICE_URL` | TTS base URL (`http://tts-api:8000` in compose) | yes |
| `VOICE_STORAGE` | directory for generated mp3 files | yes |

## Deploy

| Target | How |
|---|---|
| Local / single host | `docker compose up -d --build` (see `docs/RELEASE.md`) |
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
- **`Voice` shells out to `.\venv\Scripts\activate.bat`**, a Windows-only path.
  It will fail inside the Linux backend container unless a venv exists there.
- **`DialogueService` prints the OpenRouter token** (`"Using API Token: " + key`)
  and builds the chat payload with a duplicated `role` key, so the system prompt
  is overwritten by the user prompt. Both are known defects, not intended design.
- `ReelController` catches every exception and returns `null` with HTTP 200.
- `frontend/` is not part of `compose.yaml`; the README's `localhost:3000` claim is outdated.
- 20 generated `.mp3` files and 4 `.wav` files are committed; `voice_storage/` should be untracked.
