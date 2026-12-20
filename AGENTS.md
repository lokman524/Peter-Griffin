# Peter Griffin — TTS video generator

Turns text (or an uploaded PDF) into Peter Griffin dialogue, per-line TTS audio,
word-level subtitle timings, and a playable video reel.

## Stack

- `frontend/` — React 19 + Vite 6, **JavaScript (JSX)**, no TypeScript
- `backend/backend/` — Spring Boot 3.4, Java **17** toolchain, Gradle 8.13 wrapper
- `voice_service/` — FastAPI + Coqui XTTS v2, Python 3.11 (in Docker)
- `compose.yaml` — portable CPU base, wires `web` (3000) → `backend` (8080) → `tts-api` (8000)
- `compose.gpu.yaml` — NVIDIA/AMD64 CUDA overlay for `tts-api` (same services, ports, volumes)

## Commands

- install: `npm run setup` (frontend deps only; Java/Python run in Docker or via local toolchains)
- dev: `npm run dev` — Vite on 5173, **dev only**; full stack serves the app at
  `http://localhost:3000` (`web` nginx proxies `/api` to backend 8080)
- stack: `npm run deploy` builds all images and starts the right mode (auto: CUDA on
  NVIDIA/AMD64, portable CPU on macOS/everything else; `--cpu`/`--gpu` override) then
  health-probes; `npm run up` / `npm run down` are the daily start/stop. Raw CPU:
  `docker compose up -d --build`; raw CUDA: add `-f compose.gpu.yaml`. The first run
  downloads XTTS + Whisper (~2 GB) into `tts-models`; later starts reuse it (`/health`
  answers 503 `loading` until both models are ready; Macs run CPU-only)
- check: `npm run check` — frontend lint+build (Linux-safe), backend tests (fails if 0
  execute), python syntax (`compileall voice_service`)
- ci: push any branch — `.github/workflows/ci.yml` runs `check` + `docker`
- doctor: `npm run doctor` — repo consistency and toolchain checks
- smoke: `npm run smoke` — probe 8080/8000 on a running stack
- migrate: `npm run migrate` — **none**, this stack has no database
- deploy: `npm run deploy` — mode-aware `up -d --build` + health probe (15 min max)
- rollback: `npm run rollback -- --yes` — redeploy the previous recorded commit
- destructive: `npm run down -- -v` / `docker compose down -v` (drops the `tts-models`
  volume → ~2 GB model re-download), `git reset --hard`, `git clean`, deleting `voice_storage/`

## Map

- API routes: `backend/backend/src/main/java/org/petergriffin/backend/*/*Controller.java`
- Reel pipeline: `reel/ReelService.java` → `dialogue/DialogueService.java` → `voice/VoiceService.java`
- Word timings: `voice_service/aligner.py` (Whisper, loaded once at startup)
- TTS service: `voice_service/main.py`
- UI: `frontend/src/components/`
- Full map: `docs/PROJECT_MAP.md` (read before broad searching)

## Rules

- Follow the existing style: Spring constructor injection, `record`-like value
  classes, React function components with co-located CSS.
- Validate external input at the controller boundary; never log secrets.
- Do not edit `.env*`, `voice_storage/` (generated audio), or build output.
- Do not add a dependency without asking. No TypeScript migration, no state
  library, no test framework swap unless the task says so.
- Keep the compose port contract: backend `8080`, voice `8000`.
- Never commit WAV/MP3 artifacts or model caches.

## Verify before done

- Run `npm run check` and report the real result.
- If Java 17 or Docker is unavailable locally, say which step was skipped and
  why instead of claiming a pass.
