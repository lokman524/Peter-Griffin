---
status: draft
owner: verifier
depends_on: [spec.md]
---

# Verify: deployment-readiness

Scope: light verification only. The Docker daemon is not running on this machine and
T1's TTS image is blocked (XTTS/Whisper weight download), so **no container, image
build, or live stack was started**. Everything below is either a real command result
from this machine or explicitly marked skipped with its command and reason.

Date: 2026-12-14. Working tree: uncommitted (25 modified/deleted, 20 untracked).

## 1. `npm run check` — PASS (exit 0)

Command: `npm run check` (repo root)

```
> node scripts/check.mjs
[PASS] frontend lint (0.9s)
[PASS] frontend build (3.8s)        vite v6.3.5 — 34 modules transformed, dist/ built
BUILD SUCCESSFUL in 11s             (Gradle test, cleanTest + test)
[PASS] backend test (11.2s) — 9 test(s), 0 failure(s), 0 error(s), 0 skipped
[PASS] python syntax (0.1s)
--------------------------------------------------------
PASS  frontend lint
PASS  frontend build
PASS  backend test
PASS  python syntax
--------------------------------------------------------
check passed.

EXIT_CODE=0
```

Four PASS lines, nine tests, `check passed.`, exit code 0. Non-fatal noise on stderr:
`OpenJDK 64-Bit Server VM warning: Sharing is only supported for boot loader classes`
plus a PowerShell `NativeCommandError` wrapper around it; the script's own exit code is
still 0.

Test XML (`backend/backend/build/test-results/test/*.xml`, read after the run):

```
BackendApplicationTests:  tests=1 failures=0 errors=0 skipped=0
   - contextLoads()
reel.ReelControllerTest:  tests=3 failures=0 errors=0 skipped=0
   - dialogueFailureReturns502WithDialogueStage()
   - voiceFailureReturns502WithVoiceStage()
   - successReturns200WithDialogues()
reel.ReelServiceTest:     tests=3 failures=0 errors=0 skipped=0
   - artifactsAreDeletedOnSuccessAndOnFailure()
   - mixedDialogueAssemblesAudioAndPauses()
   - missingArtifactFailsLoudly()
voice.VoiceServiceTest:   tests=2 failures=0 errors=0 skipped=0
   - synthesizeWritesIntoStorageAndReturnsResolvablePath(Path)
   - httpFailureBecomesStageTaggedError(Path)
```

Total 9 — matches `progress.md`/`review.md` (1 + 3 + 3 + 2).

## 2. `npm run doctor` — exit 0, 0 errors

```
PASS  file AGENTS.md … (all file/script/engines/AGENTS checks PASS)
PASS  JDK 17 for backend (Java 17)
PASS  docker available
PASS  frontend deps installed

0 error(s), 1 warning(s)
EXIT_CODE=0
```

Warning, verbatim (charset artifacts replaced by logical text):

```
WARN  generated media not tracked — 44 file(s) tracked, e.g. voice_storage/0c882d69-bb25-4fa1-b264-bb080255aa08.mp3
```

This is the pre-existing committed-media condition that spec "Out of scope" excludes
(media hygiene). No new doctor error.

## 3. Python syntax — exit 0

```
python -m compileall -q voice_service
EXIT_CODE=0        (no output)
```

## 4. Docker state (recorded to explain every skip)

```
docker info --format '{{.ServerVersion}}'
  failed to connect to the docker API at npipe:////./pipe/dockerDesktopLinuxEngine;
  ... The system cannot find the file specified.      INFO_EXIT=1

docker compose config -q
  level=warning msg="The \"GITHUB_TOKEN\" variable is not set. Defaulting to a blank string."
  level=warning msg="The \"OPENROUTER_TOKEN\" variable is not set. Defaulting to a blank string."
  level=warning msg="...compose.yaml: the attribute `version` is obsolete, it will be ignored..."
  CONFIG_EXIT=0
```

Daemon down; compose file itself parses (`config -q` exit 0). Nothing was built or
started. Live probes of the stack also failed, confirming no running services:

```
OPTIONS http://localhost:8080/api/v1/reel/generate_reel  -> connection timed out
GET     http://localhost:8000/health                    -> connection timed out
```

## 5. Acceptance criteria

| # | Criterion (short) | Status | Evidence |
|---|---|---|---|
| 1 | Reel returns audio with word timings | **not verified — blocked** | Needs live stack + XTTS/Whisper weights + `OPENROUTER_TOKEN`. Command that would be run: `curl -s -X POST http://localhost:8080/api/v1/reel/generate_reel -H "Content-Type: application/json" -d '{"promptContent":"Photosynthesis converts light into chemical energy."}' -o reel.json -w "%{http_code}\n"` then the spec's `node -e` assertion. Skipped: Docker daemon unreachable (`npipe:////./pipe/dockerDesktopLinuxEngine`), TTS image blocked. |
| 2 | Audio resolved from `VOICE_STORAGE`, cleaned up | **not verified — blocked** | Static support only: `VoiceService.resolve` resolves under `VOICE_STORAGE` and rejects escapes (`VoiceService.java:95-105`), `deleteArtifact` is called on every failure branch (`:74,77,80,84`); `ReelServiceTest.artifactsAreDeletedOnSuccessAndOnFailure` ran and passed; `ReelServiceTest.missingArtifactFailsLoudly` ran and passed. Live before/after `ls -A voice_storage` not run. `voice_storage/` currently holds 20 pre-existing `.mp3` files, newest mtime 2026-12-12 04:18, no new `.wav` — but no request was made, so this proves nothing about cleanup. |
| 3 | Alignment runs on Linux without Windows venv | **pass (static proxy)** | `grep` over `backend/backend/src/main` for `activate.bat|Scripts|venv|ProcessBuilder` → **no matches** (grep tool, exit: no matches). `voice_service/aligner.py` exists; `backend/backend/src/main/python/whisper_aligner.py` → `Test-Path` False; `backend/backend/requirements.txt` → False. The container half ("containers do the work", `docker compose logs` shows alignment) is **not verified — blocked** per spec's Verification limits (grep is a proxy, not proof). |
| 4 | No per-line model reload | **pass (static)** | `voice_service/aligner.py:43-66`: module-level `_whisper` singleton, double-checked under `_whisper_lock`, failed load cached in `_whisper_error`; `align()` (`:76`) calls `get_whisper()` and never `load_model` itself. `main.py:167-175` (`@app.on_event("startup") warm_models`) calls `get_whisper()` once at startup. Exactly one `print("whisper model loaded: ...")`. Log-marker count under load is **not verified — blocked** (no container). |
| 5 | Concurrent requests isolated | **not verified — blocked** | Needs two parallel reels + direct TTS calls + `/health` under 1 s during inference. Static support only: per-request `OUTPUT_DIR/{uuid4().hex}.wav` (`main.py:131`) unlinked in `finally` (`:156-162`), `threading.Semaphore(1)` serializes inference (`:32`), `/health` stays `async def` (`:199`). Commands (not run): two parallel `POST /api/v1/reel/generate_reel`; two simultaneous `POST :8000/synthesize`; `curl -s http://localhost:8000/health` during inference. |
| 6 | TTS files unique, correctly named, cleaned up | **not verified — blocked** | Needs the container: `docker compose exec tts-api ls -A /app/output/tmp` must be empty after a burst, and a stored artifact must start with `RIFF`. Static support only: unique `uuid4().hex + .wav`, `media_type: "audio/wav"` (`main.py:211`), `unlink` in `finally`; backend `VoiceService.decodeAudio/isWav` (`VoiceService.java:129-158`) requires `audio/wav` + RIFF/WAVE before writing. |
| 7 | Backend TTS calls time-bounded and fail loudly | **pass (unit + static; live bound skipped)** | `config/config.java:22-31` — `RestTemplateBuilder` `.connectTimeout(...)` (`${app.api.voice-connect-timeout-ms:5000}`) and `.readTimeout(...)` (`${app.api.voice-read-timeout-ms:120000}`). `ReelController.java:63-86` returns `ResponseEntity<Object>`; no `200` + `null` path (explicit `reel == null → 500`), `VoiceServiceException → 502 stage=voice`, `DialogueServiceException → 502 stage=dialogue`, else `500 stage=reel`. `ReelControllerTest.voiceFailureReturns502WithVoiceStage` **ran and passed** (`$.stage == "voice"`). Live blackhole check (`VOICE_URL` at a silent listener → non-2xx under bound with stage in body) **not verified — blocked** (no backend running). |
| 8 | Frontend drives the real API | **partial** | Loading + error path **pass** (evidence in `progress.md:15` T5: "Lint/build/check pass; loading + real 502 banner verified"; static: `App.jsx` owns `idle/loading/error/ready` + `AbortController` + `role="alert"` banner, `Loading.jsx` renders "Generating dialogue and audio… (Ns elapsed)", `api/reel.js` parses `{stage,message}` into `ReelApiError`). Playback/captions/word highlight **not verified — blocked**: `ReelPlayer.jsx` builds blob URLs (`audio/wav`), revokes them, tracks `start<=t<end`, plays pauses on a timer — but no reel was ever played in a browser (T1 blocked). Manual browser step not run. |
| 9 | Dev CORS allows the Vite origin only | **pass** | `config/WebConfig.java:17-23` — `addMapping("/api/**")`, `allowedOrigins("http://localhost:5173")`, `allowedMethods("GET","POST","OPTIONS")`, `allowedHeaders("Content-Type")`, `maxAge(3600)`; no `*` anywhere. Live preflight recorded by T4 (`progress.md:14`: "Positive 200/allow-origin; negative 403/no header; check passes") — **not independently reproduced here** because 8080 is closed; commands on record: the two spec `curl -X OPTIONS` preflights for `http://localhost:5173` and `http://evil.example`. |
| 10 | Production frontend reachable as one deployment | **not verified — blocked** | `docker compose config -q` → exit 0 (compose parses; warnings about unset `GITHUB_TOKEN`/`OPENROUTER_TOKEN` and obsolete `version:` key). Nothing could be started: `docker infra` daemon down. Skipped: `docker compose up -d --build`, `docker compose ps`, `curl http://localhost:3000/`, `POST :3000/api/...`, and the browser tab on `:3000`. Static support: `compose.yaml` `web` service `3000:80`, `frontend/nginx.conf` `/api/` → `http://backend:8080` (no trailing path) with `proxy_read_timeout/send_timeout 600s`, SPA fallback. Port contract intact: `backend 8080:8080`, `tts-api 8000:8000`, `web 3000:80`. |
| 11 | `npm run check` passes, reel test fails on old path | **pass** | `npm run check` exit 0, `9 test(s), 0 failure(s)`; XML shows `ReelServiceTest` 3 tests incl. `missingArtifactFailsLoudly` and `artifactsAreDeletedOnSuccessAndOnFailure`, plus `ReelControllerTest`/`VoiceServiceTest` beyond `BackendApplicationTests`. Negative half (revert file resolution on a scratch copy → check fails naming the missing `.wav`) is recorded from T2 (`progress.md:12`: "old lookup regression fails as expected"); **not re-executed in this pass** — a scratch copy would require copying the tree, and no source edit is allowed by this verification's rules. |
| 12 | Only approved dependency change | **pass (with one noted deviation)** | `git diff -- backend/backend/build.gradle frontend/package.json` → **empty**. `git diff -- voice_service/requirements.txt` → exactly three added lines: `openai-whisper==20240930`, `tiktoken==0.8.0`, `triton==3.4.0 ; sys_platform == "linux" and platform_machine == "x86_64"` (whisper's transitive requirements); nothing bumped/removed. `voice_service/Dockerfile`: `ffmpeg` added to `apt-get install`, Whisper weight pre-download (`|| echo` warn-only), **plus** a CPU-torch pre-install (`torch==2.8.0+cpu torchaudio==2.8.0+cpu` from the pytorch CPU index) and a `setuptools<81` `PIP_CONSTRAINT` for whisper's sdist build — both build-plumbing, accepted in review round 2, but beyond AC 12's literal "ffmpeg + pre-download, and nothing else" (see Notes). `DialogueService.java` is unmodified; request body binding (`Prompt.fromJson`) keeps `promptContent`/`promptSettings` and the original wrapper text. Live "re-run AC 1 against the previous prompt shape" **not verified — blocked**. |
| 13 | Docs match reality | **pass** | `git diff -- AGENTS.md` removes "frontend is not containerized", adds `web` (3000), `http://localhost:3000`, `compileall voice_service`, and `voice_service/aligner.py (Whisper, loaded once at startup)` — each claim matches code read here. `git diff -- docs/PROJECT_MAP.md` removes the unwired-UI / Windows-venv / `ReelController`-returns-null gotchas, adds dev CORS 5173-only, per-request audio cleanup, `POST /synthesize`, `OUTPUT_DIR`, `WHISPER_MODEL`, `VITE_API_BASE_URL`, deploy on `:3000`, and the `npm run smoke` row still says "ports 8080 and 8000" which matches the unmodified `scripts/smoke.mjs`. `docs/RELEASE.md` updated too (review finding 8). `npm run doctor` → 0 errors. |
| 14 | Existing behavior still starts cleanly | **pass (context only)** | `BackendApplicationTests.contextLoads()` ran and passed (XML: `tests=1 failures=0 errors=0`). Image build/start (`docker build -t pg-backend:local backend/backend`, `Started BackendApplication`) **not verified — blocked**: Docker daemon down. |

## 6. T9 diff audit

`git status --porcelain` (25 modified/deleted, 20 untracked):

```
 M AGENTS.md
 D backend/backend/requirements.txt                      (approved deletion)
 M backend/backend/src/main/java/…/config/config.java
 M backend/backend/src/main/java/…/prompt/Prompt.java
 M backend/backend/src/main/java/…/reel/ReelController.java
 M backend/backend/src/main/java/…/reel/ReelService.java
 M backend/backend/src/main/java/…/voice/Voice.java
 M backend/backend/src/main/java/…/voice/VoiceService.java
 D backend/backend/src/main/python/whisper_aligner.py    (approved deletion)
 M compose.yaml
 M docs/PROJECT_MAP.md
 M docs/RELEASE.md
 M frontend/src/App.jsx
 M frontend/src/components/InputForm.css
 M frontend/src/components/InputForm.jsx
 M frontend/src/components/Loading.jsx
 D frontend/src/components/Quiz.css                      (approved deletion)
 D frontend/src/components/Quiz.jsx                      (approved deletion)
 D frontend/src/components/Results.jsx                   (approved deletion)
 D frontend/src/components/Video.jsx                     (approved deletion)
 M frontend/vite.config.js
 M scripts/check.mjs
 M voice_service/Dockerfile
 M voice_service/main.py
 M voice_service/requirements.txt
 ?? backend/backend/src/main/java/…/config/WebConfig.java
 ?? backend/backend/src/main/java/…/dialogue/DialogueServiceException.java
 ?? backend/backend/src/main/java/…/voice/VoiceClip.java
 ?? backend/backend/src/main/java/…/voice/VoiceServiceException.java
 ?? backend/backend/src/test/java/…/reel/ReelControllerTest.java
 ?? backend/backend/src/test/java/…/reel/ReelServiceTest.java
 ?? backend/backend/src/test/java/…/voice/VoiceServiceTest.java
 ?? docs/specs/deployment-readiness/{design,progress,review,spec,tasks}.md
 ?? frontend/.dockerignore
 ?? frontend/Dockerfile
 ?? frontend/nginx.conf
 ?? frontend/src/api/reel.js
 ?? frontend/src/components/ReelPlayer.css
 ?? frontend/src/components/ReelPlayer.jsx
 ?? voice_service/aligner.py
```

`git diff --stat`: 25 files changed, 780 insertions(+), 785 deletions(-) — same set as
`review.md` round 2 plus nothing new.

Allowlist checks:

- **Backend** — only `voice/`, `reel/`, `dialogue/`, `config/`, `prompt/`, tests touched. ✔
- **scripts/** — only `check.mjs`; its diff is the 4-line removal of the dead
  `whisper_aligner.py` py_compile target. ✔
- **Frontend** — `App.jsx`, `InputForm.jsx/.css`, `Loading.jsx`, `ReelPlayer.jsx/.css`,
  `api/reel.js`, `vite.config.js`, `Dockerfile`, `nginx.conf`, `.dockerignore`. ✔
- **`compose.yaml`, `voice_service/*`, `AGENTS.md`, `docs/PROJECT_MAP.md`,
  `docs/RELEASE.md`, spec folder** — allowed; no other path touched. ✔
- **`.gitignore`** — `git diff -- .gitignore` empty. ✔
- **Deleted files** — exactly `Quiz.jsx`, `Quiz.css`, `Results.jsx`, `Video.jsx`,
  `whisper_aligner.py`, `backend/backend/requirements.txt`; none reappears as untracked. ✔
- **Dependencies** — `build.gradle` and `package.json` diffs empty; no new npm/Java
  dependency; `voice_service/requirements.txt` adds only the approved pins. ✔
- **Media / build output** — `git status --untracked-files=all` shows no `voice_storage/`,
  no `node_modules/`, no `dist/`, no `.env*`. `voice_storage/` on disk has 20 `.mp3`
  files, all mtime 2026-12-12 (pre-existing; directory is gitignored). ✔
- **Port contract** — `compose.yaml`: `backend` `8080:8080`, `tts-api` `8000:8000`,
  `web` `3000:80`. ✔
- **Token logging** — `Select-String` over `backend`, `voice_service`, `frontend/src`,
  `scripts`, `frontend/*.{js,mjs}` for `OPENROUTER_TOKEN|GITHUB_TOKEN|Using API Token|api_key|Authorization`
  excluding `DialogueService.java` → **no matches**. The known defect is documented as
  such in `docs/PROJECT_MAP.md` gotchas. ✔
- **Spec files unchanged by implementation** — `git diff --stat -- docs/specs/deployment-readiness/`
  empty (folder is untracked-new, so its files are additions only). ✔

## 7. Unexpected / noteworthy files (for the reviewer, not silently accepted)

1. `backend/backend/src/main/java/org/petergriffin/backend/dialogue/DialogueServiceException.java`
   (untracked, new) is **not listed** in `tasks.md` T2/T3 file tables nor in
   `design.md`. It is inside the allowed `dialogue/` package, is stage-tagged
   (`stage() → "dialogue"`), and is used by `ReelService.java:45`,
   `ReelController.java:3,73`, and `ReelControllerTest.java:66` to satisfy AC 7's
   `stage:"dialogue"` mapping. Classified as in-scope plumbing, not a diff violation.
2. `voice_service/Dockerfile` carries two changes beyond AC 12's literal wording —
   the CPU-only torch pre-install and the `setuptools<81` build constraint. Review
   round 2 recorded them as authorized build plumbing; flagged here so the AC 12
   audit trail is explicit rather than implicit.
3. `scripts/smoke.mjs` was **not** extended with a `web`/3000 target (T6 marked this
   "recommended; drop only if the reviewer prefers"). Docs do not claim it, so no
   documentation mismatch; recorded because T6 suggested it.

## 8. Skipped commands (recorded, never counted as passes)

| Command | Why skipped |
|---|---|
| `docker build --check voice_service`, `docker compose up -d --build [tts-api]` | Docker daemon unreachable (`docker info` → npipe not found); TTS image blocked at XTTS/Whisper download. |
| `docker compose logs tts-api \| grep -c "whisper model loaded"`, `curl :8000/health`, `POST :8000/synthesize`, `docker compose exec tts-api ls -A /app/output/tmp` | No running `tts-api`. |
| AC 1 `POST http://localhost:8080/api/v1/reel/generate_reel` + `node -e` assertion, AC 2 `ls -A voice_storage` before/after | No backend, no TTS, no `OPENROUTER_TOKEN` in shell. |
| AC 5 two-parallel-reel and `/health`-under-1 s checks | Same. |
| AC 7 live bound check (`VOICE_URL` at a silent listener) | No backend process to restart with the env var. |
| AC 9 live OPTIONS preflights on `:8080` | Port closed (`Invoke-WebRequest` → connection timed out); T4's recorded result cited instead. |
| AC 10 `docker compose up -d --build`, `docker compose ps`, `curl :3000/`, browser tab on `:3000` | Docker daemon down. |
| AC 11 scratch-copy revert | Would require duplicating/editing the tree; source edits are out of bounds for this pass. T2's recorded run cited. |
| AC 14 `docker build -t pg-backend:local backend/backend` and startup log | Docker daemon down. |
| AC 8 browser playback/caption check | No reel can be generated (T1 blocked). |

## Verdict

**Local static/unit verification: PASS.** All runnable checks are green —
`npm run check` exit 0 with 4 PASS lines and 9 passing backend tests (incl.
`contextLoads`, the 502 `stage=voice` test, and the reel cleanup/missing-artifact
tests), `npm run doctor` 0 errors, `python -m compileall voice_service` exit 0,
`docker compose config -q` exit 0, and the AC 3/4/9/12/13 static criteria plus the
T9 diff allowlist all hold with no unexpected tracked file.

**Not verified — blocked (not failures):** AC 1, AC 2, AC 5, AC 6, AC 10, and AC 8's
playback/caption half. Each needs a working TTS image (XTTS + Whisper weights) and a
live `docker compose up` stack; the Docker daemon is unavailable on this machine and
nothing was built or started. Those criteria remain **pending**, not passing.
