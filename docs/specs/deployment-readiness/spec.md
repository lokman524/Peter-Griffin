---
status: draft
owner: planner
depends_on: []
---

# Spec: deployment-readiness (P0 deployment blockers)

## Problem

The three services build and start, but the product does not work end to end and
cannot be run as one deployment. `ReelService` passes `voiceService.getVoice(i)` —
a bare filename — into `new File(...)`, while `VoiceService` writes into
`VOICE_STORAGE`; the file is therefore never found, every dialogue is silently
skipped, and the reel comes back with a dialogue list and no audio. When TTS fails,
`getVoice` returns `null` and `new File(null)` throws, which `ReelController`
swallows into `HTTP 200` with a `null` body. Word alignment cannot run in a
container at all: `Voice` shells out to `.\venv\Scripts\activate.bat` through a
Windows `&&`, and neither Python nor Whisper nor ffmpeg exists in the backend
image, so the one step that turns audio into captions is Windows-only. The TTS
service writes one fixed `output.wav`, so two overlapping requests overwrite each
other's audio, and it runs blocking inference inside `async def` handlers; the
backend stores WAV bytes under an `.mp3` name and calls the service through a
`RestTemplate` with no timeouts. On top of that the frontend never talks to the
API — `InputForm` only sets local state, `Quiz` renders a hardcoded question bank,
and `Video` plays a hardcoded sample clip with hardcoded words — so no user can
reach the pipeline, and there is neither CORS for the Vite origin nor any way to
serve the built UI alongside the API. This change makes the pipeline produce real
audio with real word timings, run in Linux containers, be reachable from the UI,
survive concurrent use, and fail loudly instead of hanging or lying.

## User stories

- As a user, I want to paste text and get back a reel with spoken audio and
  captions, so that the app does the thing it advertises.
- As a user, I want the page to tell me when it is working and when it failed, so
  that a slow generation does not look like a dead button.
- As the maintainer, I want alignment to run in the same container images that
  compose runs, so that "works on my Windows machine" stops being the only
  supported path.
- As the maintainer, I want two simultaneous generations to produce intact audio,
  so that a shared demo does not corrupt itself.
- As the maintainer, I want a dead TTS service to surface as an error within a
  bounded time, so that requests cannot hang forever.
- As a reviewer, I want a test that fails when the audio file is not resolved from
  storage, so that this specific defect cannot come back unnoticed.

## Acceptance criteria

Each criterion is checkable by a command, a test, or a manual step with an
expected output.

1. **Reel returns audio with word timings.** A local
   `POST /api/v1/reel/generate_reel` with a normal short prompt returns HTTP 200,
   a non-empty `dialogues` array, and a `videoData.sequence.sequenceElements` array
   in which at least one element is a voice element whose
   `content.wordSeqence.wordSequenceElements` array is non-empty and every entry
   has `start < end`. Check: run the request and assert with:
   `node -e "const r=require('./reel.json');const el=r.videoData.sequence.sequenceElements.filter(e=>e.content&&e.content.wordSeqence&&e.content.wordSeqence.wordSequenceElements&&e.content.wordSeqence.wordSequenceElements.length);if(!r.dialogues.length||!el.length)process.exit(1);const w=el.flatMap(e=>e.content.wordSeqence.wordSequenceElements);if(!w.every(x=>typeof x.start==='number'&&typeof x.end==='number'&&x.start<x.end))process.exit(1);console.log('ok',r.dialogues.length,w.length)"`
   exits 0. The response keys above are the current serialized class names, including
   the `wordSeqence` spelling; a rename is a breaking change to this criterion.
2. **Audio is resolved from `VOICE_STORAGE` and cleaned up.** The reel pipeline
   reads each generated file from the configured `VOICE_STORAGE` directory, not
   from the process working directory, and deletes every file it produced before
   the response is returned — on success and on partial failure. Check: note the
   contents of `voice_storage/` before the request (ignore files that predate it),
   run AC 1, then `ls -A voice_storage` shows no new file; a request that fails
   mid-pipeline also leaves no new file.
3. **Alignment runs on Linux without a Windows venv.** No code path in the reel
   pipeline references `venv`, `Scripts`, `activate.bat`, `&&`-chained shell
   commands, or a Windows absolute path; word timings are produced inside the Linux
   container(s) started by `docker compose up`. Check:
   `grep -rn -e "activate.bat" -e "Scripts" -e "venv" backend/backend/src/main`
   returns nothing; with the stack up, AC 1 passes against `http://localhost:8080`
   with containers (not host processes) doing the work; `docker compose logs` shows
   the alignment step running successfully.
4. **No per-line model reload.** A request with N dialogue lines does not load the
   alignment model N times. At most one load per request is allowed; **zero** loads
   per request — a model loaded once when the service starts — is acceptable and
   preferred. Check: run AC 1 on a prompt producing at least three non-pause lines
   and count model-load markers in the logs for one request; the count must not scale
   with the number of lines (N loads fails this criterion). 0 or 1 marker passes: 1
   means a lazily initialized singleton on first use, 0 means it was loaded at
   startup, and the startup load must be visible in the container logs before the
   first request. Total alignment time must not grow by a full model load per line.
5. **Concurrent requests are isolated.** Two overlapping reel/TTS requests produce
   distinct audio artifacts and both responses contain complete, decodable audio;
   neither is truncated, overwritten, or mixed with the other. The TTS service
   stays responsive while inference runs. Check: (a) issue two
   `POST /api/v1/reel/generate_reel` calls in parallel with different prompts —
   both return 200, AC 1's assertion holds for both, and each response's audio
   bytes differ; (b) hit the TTS endpoint directly with two simultaneous requests
   for different text and confirm two distinct output files and two complete audio
   streams; (c) while a TTS request is in flight, `curl -s http://localhost:8000/health`
   answers in under one second.
6. **TTS output files are unique, correctly named, and cleaned up.** The TTS
   service writes to a per-request unique path (not a fixed `output.wav`), returns
   the audio media type that matches the actual bytes, and removes its temporary
   file after the response. The backend persists the audio under an extension and
   media type that match the bytes it received — no WAV content stored as `.mp3`.
   Check: `docker compose exec tts-api ls -A /app/output` (or the service's output
   dir) is empty after a burst of requests; a saved backend artifact starts with a
   RIFF/WAVE header and its filename/declared type agree; the reel response's audio
   is playable in the browser (AC 8).
7. **Backend TTS calls are time-bounded and fail loudly.** The HTTP client used to
   reach the TTS service has connect and read timeouts, and the reel endpoint never
   answers `HTTP 200` with a `null` or empty body when a stage fails. Check: point
   `VOICE_URL` at a listener that accepts and never responds; the request returns a
   non-2xx status within the configured bound (well under 60 s) with a body naming
   the failing stage; `grep` shows no `HTTP 200` path that returns `null` on
   exception. Full typed error contracts, error codes, and field-level validation
   messages are explicitly **not** part of this criterion.
8. **The frontend drives the real API.** Submitting text from the UI issues
   `POST /api/v1/reel/generate_reel`, shows a loading state while waiting, renders a
   readable error state on failure, and on success plays the returned audio in
   order — including pauses between lines — while displaying the current caption and
   highlighting the current word from the returned word timings. The hardcoded
   question bank, sample clip, and sample word list no longer gate the flow. Check
   (manual, browser): enter a short paragraph, submit, observe a loading indicator,
   then observe audio playing and captions tracking the spoken words; stop the
   backend and submit again, and observe an error message rather than a silent
   nothing or a blank player.
9. **Dev CORS allows the Vite origin and nothing else.** With the Vite
   dev server on `http://localhost:5173`, the browser can call the backend without a
   CORS error, and the allowed origin is the dev origin only — not `*`. Check:
   `curl -s -D- -o /dev/null -X OPTIONS http://localhost:8080/api/v1/reel/generate_reel -H "Origin: http://localhost:5173" -H "Access-Control-Request-Method: POST"`
   includes `Access-Control-Allow-Origin: http://localhost:5173`, and the same
   preflight with `Origin: http://evil.example` does not echo that origin back.
10. **Production frontend is reachable as one deployment.** After
    `docker compose up -d --build`, the built UI is served from the compose stack
    on a documented port and can reach the API without cross-origin configuration
    (same origin, or a documented single-origin path). Check: `docker compose ps`
    shows the frontend-serving service healthy, `docker compose config -q` passes,
    and a fresh browser tab on the documented URL loads the app, submits text, and
    plays a reel end to end without CORS errors in the console. The port contract is
    unchanged: backend `8080`, TTS `8000`.
11. **`npm run check` passes, including a new reel test that would fail on the old
    path.** `npm run check` exits 0 and its backend step reports at least one new
    test beyond `BackendApplicationTests`. That test exercises reel sequence
    assembly against a stubbed TTS boundary (no network, no Docker, no model
    download), asserts that an audio element with non-empty word timings is present,
    and fails — rather than passing vacuously or throwing `NullPointerException` —
    when the file lookup is reverted to the filename-only join. Check: `npm run check`
    exits 0 and prints the new test count; on a scratch copy with the file-resolution
    fix reverted, `npm run check -- --only=backend` fails and the failing test names
    the missing audio file.
12. **Only the approved dependency change, and no unrelated behavior change.**
    `git diff --stat` is empty for `backend/backend/build.gradle` dependencies and
    `frontend/package.json` dependencies/devDependencies. `voice_service/requirements.txt`
    adds **exactly one** new direct runtime dependency, `openai-whisper` (pinned), plus
    the transitive packages that pin requires; `voice_service/Dockerfile` adds the
    `ffmpeg` system package and a Whisper weight pre-download step, and nothing else.
    No other Python package, frontend dependency, or Java dependency may change.
    `DialogueService` prompt/LLM behavior, the existing compose service names
    (`backend`, `tts-api` — the `web` service is authorized separately by AC 10), and
    the public request shape of `POST /api/v1/reel/generate_reel` (other than
    correctness and status codes) are unchanged. Check: inspect the diff and the two
    protected dependency files; confirm the only new direct pin in
    `voice_service/requirements.txt` is `openai-whisper==<version>` and that every
    other added line there is a transitive requirement of it (e.g. `tiktoken`);
    confirm `voice_service/Dockerfile` adds only `ffmpeg` to `apt-get install` plus the
    model pre-download; re-run AC 1 against the previous prompt shape.
13. **Docs match reality.** `AGENTS.md` and `docs/PROJECT_MAP.md` no longer claim the
    UI is unwired, that the frontend is not containerized, or that alignment is
    Windows-only, and they document the new compose service/port, the dev CORS
    origin, and the audio cleanup behavior. Check: read both files and confirm each
    statement matches observed behavior; `npm run doctor` reports no new errors.
14. **Existing behavior still starts cleanly.** The backend test suite still boots
    the Spring context, and the backend image still builds and starts under the
    unchanged entry point. Check: the backend step of `npm run check` shows
    `contextLoads` passing; if Docker is available, `docker build -t pg-backend:local
    backend/backend` and running it with the documented env vars reaches
    `Started BackendApplication`.

## Verification limits

- AC 1, 2, 5, 6, 10 require a live stack: Docker, an XTTS model (a large one-time
  download), and a valid `OPENROUTER_TOKEN`. If the Docker daemon or the model is
  unavailable on the dev machine, report the exact command that would be run and the
  step as skipped — never as passed.
- AC 1 depends on LLM output, which is non-deterministic. The assertions are
  structural (non-empty, `start < end`), not golden-text, and a prompt that yields
  only pause lines does not satisfy the criterion.
- CI is currently local-only and untracked; there is no GitHub Actions run to cite.
  Verification is local `npm run check`, local Docker, and manual browser steps.
- AC 3's Linux guarantee is only definitively proven by running inside the
  containers; a `grep` for Windows constructs is a proxy, not proof.
- AC 11's negative half uses a deliberately reverted scratch copy; it must be
  executed and discarded, never committed.
- This work does not push, deploy, tag, or rewrite history.

## Out of scope

- `DialogueService` defects: OpenRouter token logging, the duplicated `role` key,
  prompt-content validation, and any LLM prompt redesign.
- A general error-response contract (typed error bodies, error codes, per-field
  validation messages), authentication, rate limiting, and observability/metrics.
- Generating an actual MP4, or emitting SRT/VTT subtitle files.
- Compose hardening (healthchecks, resource limits, pinned images), repo media
  hygiene (untracking `voice_storage/`), and the removal of committed `.wav`/`.mp3`
  artifacts.
- `Quiz.jsx`/`Results.jsx` quiz gameplay, PDF upload feature completion, and visual
  redesign beyond what AC 8 requires.
- Any new dependency, test framework, TypeScript migration, or state library.
