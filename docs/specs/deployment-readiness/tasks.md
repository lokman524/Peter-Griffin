---
status: draft
owner: planner
depends_on: [design.md]
---

# Tasks: deployment-readiness (P0 deployment blockers)

One task at a time, in order. Each task is independently reviewable and must leave
`npm run check` green before the next one starts.

## Ground rules for every task

- **No** commits, pushes, merges, deploys, tags, or history rewrites.
- **No** edits to `spec.md` or `design.md`. If a task reveals a contradiction, stop
  and report it.
- **No** new dependencies beyond the approved change: `openai-whisper` (pinned) plus
  its transitive packages in `voice_service/requirements.txt`, and `ffmpeg` in
  `voice_service/Dockerfile`. Frontend and Java dependencies must not change.
- Never edit `.env*`, `voice_storage/` contents, `node_modules/`, or `build/dist`
  output.
- The GitHub Actions workflow is local-only and untracked. Verification is
  `npm run check`, local Docker, and manual browser steps. **Never cite a CI run.**
- When a Docker/model/token/browser check cannot run, record the exact command and
  the reason it was skipped. A skip is not a pass.
- Report the real output of every command. "Should pass" is not a result.

## Intentional deletions (approved; do not "restore" these in review)

- `backend/backend/src/main/python/whisper_aligner.py` and
  `backend/backend/requirements.txt` — the Windows-venv aligner is replaced by
  `voice_service/aligner.py`. The requirements file was never used by any image and
  lists `ffmpeg`, which is not a pip package.
- `frontend/src/components/Quiz.jsx`, `Results.jsx`, `Quiz.css`, `Video.jsx` — the
  hardcoded quiz bank and sample clip are the gate AC 8 removes. They are unreachable
  after T5 and must not be kept as dead code.

---

## T1 — TTS service: alignment, `POST /synthesize`, concurrency-safe files

**Advances:** AC 3, AC 4, AC 5, AC 6. Unblocks T2.

**Files**

| File | Change |
|---|---|
| `voice_service/aligner.py` | **New.** `align(audio_path) -> list[{word, start, end}]` around `whisper.transcribe(path, word_timestamps=True, fp16=torch.cuda.is_available())`. Model comes from a module-level lazy singleton guarded by a `threading.Lock`, warmed by a `get_whisper()` call from startup. |
| `voice_service/main.py` | Load Whisper once in a FastAPI lifespan/startup handler and log exactly one `whisper model loaded: <name> (<device>)` line. Add `POST /synthesize` → `{audio_base64, media_type: "audio/wav", duration, words}`. Make `synthesize`, the legacy `GET /` text path, and startup `def` (sync) handlers. Serialize XTTS + Whisper under one `threading.Semaphore(1)`. Per-request unique file `OUTPUT_DIR/<uuid4().hex>.wav` (`OUTPUT_DIR` = `/app/output/tmp`, overridable), read the bytes, `unlink` in `finally`, then respond. Sweep stale `*.wav` older than 1 h at startup. `GET /` with no `text` keeps returning `{"message": ..., "status": "healthy"}`; `GET /health` stays `async def` and adds `whisper`. `POST /get_voice` may delegate to the same function or be dropped. |
| `voice_service/requirements.txt` | Add `openai-whisper==20240930` as the single new direct pin, plus the transitive pins it requires so the file stays fully pinned — at minimum `tiktoken==0.8.0`; take the rest from the install log/dry run. Nothing else may be added or bumped. |
| `voice_service/Dockerfile` | Add `ffmpeg` to the existing `apt-get install` list. Add a Whisper weight pre-download alongside the XTTS block, using the same tolerant warn-only pattern (`|| echo ...`), inline explanation that a failed download must not brick the build. |

**Change details**

- Error mapping: `400` blank text, `422` pydantic shape, `503` models not loaded,
  `500` synthesis/transcription failure with the stage in `detail`.
- Word timings are clip-relative seconds (floats), emitted as-is; no string
  `/`-joined format anywhere.
- One WAV format only: `.wav` file, `audio/wav` media type, RIFF/WAVE bytes.

**Verify**

```
python -m compileall -q voice_service        # exit 0, no output
npm run check -- --only=python               # [PASS] python syntax
docker build --check voice_service           # exit 0 (BuildKit)
```

If the image can be built (slow: XTTS + Whisper weights):

```
docker compose up -d --build tts-api
docker compose logs tts-api | grep -c "whisper model loaded"    # exactly 1, at startup
curl -s http://localhost:8000/health        # {"status":"healthy","device":"cpu","whisper":"base"}
curl -s -X POST http://localhost:8000/synthesize -H "Content-Type: application/json" \
  -d '{"text":"Hello there."}' \
  | node -e "let s='';process.stdin.on('data',d=>s+=d).on('end',()=>{const j=JSON.parse(s);const b=Buffer.from(j.audio_base64,'base64');console.log(b.subarray(0,4).toString(),j.media_type,j.words.length)})"
                                            # RIFF audio/wav <n>  with n >= 1
docker compose exec tts-api ls -A /app/output/tmp   # empty
```

If Docker or the model download is unavailable, report the four commands above with
the failure text as **skipped**, not passed.

**Done when:** compileall and the python check step pass, `docker build --check`
passes (or is reported skipped with its output), and the container smoke above is
either recorded verbatim or explicitly skipped.

---

## T2 — Backend: resolve audio from `VOICE_STORAGE`, clean up, own the contract

**Advances:** AC 1, AC 2, AC 3, AC 11. Depends on T1.

**Files**

| File | Change |
|---|---|
| `voice/VoiceClip.java` | **New.** Value carrier `VoiceClip(String filename, WordSeqence wordSeqence)` with getters (`getFilename`, `getWordSeqence`). |
| `voice/VoiceServiceException.java` | **New.** `RuntimeException` subclass; message names the file or the HTTP failure. Stage is always `voice`. |
| `voice/VoiceService.java` | Replace `getVoice` with `VoiceClip synthesize(String text)`: `POST {VOICE_URL}/synthesize`, decode `audio_base64`, write `VOICE_STORAGE/<uuid>.wav`, map `words` into `WordSeqence`, return the **storage-relative** filename. Add `Path resolve(String filename)` = `Paths.get(VOICE_STORAGE, filename).toAbsolutePath().normalize()`, and `void deleteArtifact(Path)` = `Files.deleteIfExists` that logs and never throws. Create the storage directory in the constructor. Move to constructor injection (`RestTemplate`, `@Value` voice url + storage). Wrap every failure in `VoiceServiceException`. |
| `voice/Voice.java` | Constructor becomes `Voice(Path audioFile, String transcription, WordSeqence wordSeqence)`. Delete `getWordTimeStamps`, `parseAlignmentOutput`, the `ProcessBuilder`, and the internal file deletion. Keep `audioData`, `getTranscription()`, `getWordSeqence()`. |
| `reel/ReelService.java` | Constructor injection (`DialogueService`, `VoiceService`, `@Value` storage path). For each line: `synthesize` → `resolve(clip.getFilename())` → require `Files.isRegularFile`, else throw `VoiceServiceException` naming the file → `new Voice(path, line, clip.getWordSeqence())`. Track every produced `Path` in a list and delete all of them in `finally`. |
| `backend/backend/src/main/python/whisper_aligner.py` | **Delete.** |
| `backend/backend/requirements.txt` | **Delete.** |
| `scripts/check.mjs` | Drop the `whisper_aligner.py` py_compile target; keep the `compileall voice_service` target. The zero-test guard and everything else stay as they are. |
| `reel/ReelServiceTest.java` | **New.** Mockito stubs for `DialogueService`/`VoiceService`, `@TempDir` as the storage directory (deliberately different from CWD). Cases: mixed lines+pause assemble voice elements with non-empty `wordSequenceElements` and `start < end`; storage empty after success and after a second-line failure; a stub returning an unwritten filename fails with the filename in the message. |
| `voice/VoiceServiceTest.java` | **New.** Mocked `RestTemplate` returns the T1 JSON body; assert the returned filename resolves under storage, the file exists, bytes match the decoded base64, and words map 1:1. A transport exception surfaces as `VoiceServiceException`. |

**Change details**

- JSON keys stay `wordSeqence`, `wordSequenceElements`, `word`, `start`, `end`,
  `transcription`, `audioData`, `sequence`, `sequenceElements`, `content`, `duration`.
  Do not rename the `wordSeqence` field.
- A missing artifact is a hard failure, never a silent skip — that skip is the P0
  defect.
- Tests must not touch the network, Docker, Whisper, or OpenRouter.

**Verify**

PowerShell-safe, with the JDK 17 path from `docs/PROJECT_MAP.md` (adjust it if that
install is absent):

```
$env:JAVA_HOME='C:\Program Files\Eclipse Adoptium\jdk-17.0.21.10002-hotspot'; cd backend/backend; .\gradlew.bat --no-daemon cleanTest test
                                            # BUILD SUCCESSFUL; test XML has >= 6 tests
                                            # (BackendApplicationTests 1 + ReelServiceTest 3 + VoiceServiceTest 2;
                                            #  T3's ReelControllerTest brings the total to 7)
cd ..\..; npm run check                     # check passed.; backend line: N test(s), 0 failure(s)
```

`npm run check` is the authoritative gate; the direct Gradle run is only for inspecting
the test XML.

Confirm the regression property by hand on a throwaway copy (not committed): change
`ReelService` to `new File(clip.getFilename())`-style resolution, re-run
`npm run check -- --only=backend`, and confirm `ReelServiceTest` fails with a message
naming the missing `.wav`. Revert the copy. If the scratch step cannot run, say so.

**Done when:** `npm run check` is green, the backend test count increased, and the
scratch-copy revert is demonstrated or reported skipped.

---

## T3 — Backend: timeouts, stage-tagged errors, explicit `Prompt` binding

**Advances:** AC 7, AC 11. Depends on T2.

**Files**

| File | Change |
|---|---|
| `config/config.java` | Build `RestTemplate` from `RestTemplateBuilder` with `.connectTimeout(...)` (default 5000 ms) and `.readTimeout(...)` (default 120000 ms), values injected via `@Value` with defaults so tests can shorten them. Keep it a bean; remove the commented-out block. |
| `reel/ReelController.java` | Return `ResponseEntity<Object>`: `200` + `Reel` on success; `502` + `{"stage": "dialogue"\|"voice", "message": ...}` per the design table; `500` + `stage: "reel"` otherwise. Never return `null` with `200`. Remove the unused `DialogueService` constructor argument. |
| `prompt/Prompt.java` | Add `@JsonCreator static Prompt fromJson(@JsonProperty("promptContent") String, @JsonProperty("promptSettings") String)` reusing the existing wrapper text, with the current default sentence as the settings fallback. Keep the existing constructor for Java callers. |
| `reel/ReelControllerTest.java` | **New.** `MockMvcBuilders.standaloneSetup(controller)`; stubbed `ReelService` throwing `VoiceServiceException` ⇒ 502 and `stage=voice`; success path ⇒ 200 with `dialogues`. No `@SpringBootTest`, no network. |

**Change details**

- `VoiceService` already throws `VoiceServiceException` (T2); this task only maps it
  and puts a bound on the HTTP call.
- No retries, no typed error contract, no per-field validation (spec AC 7 scope).
- Do not touch `application.properties`; defaults live in the `@Value` expressions.

**Verify**

```
npm run check                       # check passed.; backend count includes ReelControllerTest
grep -n "connectTimeout\|readTimeout" backend/backend/src/main/java/org/petergriffin/backend/config/config.java
                                    # both present
```

Optional live bound check (needs the backend running): point `VOICE_URL` at a
listener that accepts and never answers, POST a reel, and confirm a non-2xx body with
`"stage":"voice"` inside the read timeout. Report skipped with the command if not run.

**Done when:** `npm run check` is green and `ReelControllerTest` proves the 502 path.

---

## T4 — Dev CORS limited to the Vite origin

**Advances:** AC 9.

**Files**

| File | Change |
|---|---|
| `config/WebConfig.java` | **New.** `@Configuration implements WebMvcConfigurer`; `addMapping("/api/**")`, `allowedOrigins("http://localhost:5173")`, `allowedMethods("GET","POST","OPTIONS")`, `allowedHeaders("Content-Type")`, `maxAge(3600)`. No `*` anywhere. |

**Verify** (backend must be running; `docker compose up -d backend tts-api`):

```
curl -s -D- -o /dev/null -X OPTIONS http://localhost:8080/api/v1/reel/generate_reel \
  -H "Origin: http://localhost:5173" -H "Access-Control-Request-Method: POST" \
  | grep -i access-control-allow-origin
                                    # Access-Control-Allow-Origin: http://localhost:5173

curl -s -D- -o /dev/null -X OPTIONS http://localhost:8080/api/v1/reel/generate_reel \
  -H "Origin: http://evil.example" -H "Access-Control-Request-Method: POST" \
  | grep -i "access-control-allow-origin\|^HTTP"
                                    # no Allow-Origin line naming evil.example
```

`npm run check` must stay green. If the backend cannot start, report both commands as
skipped with the reason.

**Done when:** the positive and negative preflights are recorded, or explicitly
skipped with commands.

---

## T5 — Frontend: real API flow, sequential playback, word highlighting

**Advances:** AC 8 (and AC 9's frontend half). Depends on T1–T3.

**Files**

| File | Change |
|---|---|
| `frontend/src/api/reel.js` | **New.** `generateReel(promptContent, { signal })` posting `{ promptContent }` to `${API_BASE}/api/v1/reel/generate_reel`; `API_BASE = import.meta.env.VITE_API_BASE_URL ?? ""`. Parse a stage-tagged error body into a `ReelApiError` carrying `status`, `stage`, `message`; non-JSON failures still throw a readable message. |
| `frontend/src/App.jsx` | Own the `idle → loading → error → ready` state, the `reel`, and an elapsed-seconds counter. `AbortController` on unmount/new submit. Render `InputForm`, `Loading`, an error banner, `ReelPlayer`. |
| `frontend/src/components/InputForm.jsx` | Controlled form calling `onSubmit(text)`; drop `submittedData`/`isFormSubmitted`/`Quiz`; keep the client-side PDF extraction (pdf.js via CDN) and pass its text as prompt content; keep the "enter text or attach a file" guard. |
| `frontend/src/components/ReelPlayer.jsx` + `ReelPlayer.css` | **New.** Build a queue from `videoData.sequence.sequenceElements` (voice ⇒ blob URL from `audioData` with type `audio/wav`; pause ⇒ `content.duration` seconds), drive one `<audio>` element sequentially, highlight the word whose `start <= currentTime < end` inside the caption rendered from `transcription`, revoke every object URL on change/unmount, surface audio errors to the parent. |
| `frontend/src/components/Loading.jsx` | Replace the current string with neutral text ("Generating dialogue and audio…") and show elapsed seconds. |
| `frontend/vite.config.js` | Add `server.proxy = { "/api": "http://localhost:8080" }` so dev uses a relative base. |
| `frontend/src/components/Quiz.jsx`, `Results.jsx`, `Quiz.css`, `Video.jsx` | **Delete** (intentional, see above). |
| `frontend/src/components/InputForm.css` | Add only what the error banner needs; do not restyle the app. |

**Change details**

- No new npm package. `fetch` only; no axios, no test framework, no state library.
- Word timings are clip-relative, matching each element's own `currentTime`.
- Pauses advance on a timer, not on media events.

**Verify**

```
npm --prefix frontend run lint     # exit 0, no errors
npm --prefix frontend run build    # exit 0; dist/ produced
npm run check                      # check passed.
```

Manual browser flow with the stack up (`npm run dev` + backend on 8080, or after T6 on
`:3000`): submit a short paragraph, observe the loading state, then audio playing with
the caption and a highlighted word advancing; stop the backend and submit again, and
observe an error message instead of a blank player. If the browser flow cannot run,
report it as skipped with the exact steps and the reason.

**Done when:** lint, build, and `npm run check` pass, and the browser flow is recorded
or explicitly skipped.

---

## T6 — Production serving: `web` service on 3000

**Advances:** AC 10. Depends on T5.

**Files**

| File | Change |
|---|---|
| `frontend/Dockerfile` | **New.** Stage 1 `node:22-slim`: `npm ci`, `npm run build`. Stage 2 `nginx:1.27-alpine`: copy `dist` to `/usr/share/nginx/html`, copy `nginx.conf`, expose 80. |
| `frontend/nginx.conf` | **New.** `root /usr/share/nginx/html;` `location /api/ { proxy_pass http://backend:8080; }` (no trailing path); `location / { try_files $uri /index.html; }`. |
| `frontend/.dockerignore` | **New.** `node_modules`, `dist`, plus the usual local noise. Required — a Windows checkout has `node_modules` on disk. |
| `compose.yaml` | Add `web`: build `./frontend`, `ports: ["3000:80"]`, `depends_on: [backend]`. Leave `backend` 8080 and `tts-api` 8000 untouched. |
| `scripts/smoke.mjs` | Add a `web` target on port 3000 (recommended; drop only if the reviewer prefers a minimal diff). |

**Verify**

```
docker compose config -q                       # exit 0, no output
docker build -t pg-web:local frontend          # exit 0
docker compose up -d --build                   # web, backend, tts-api up
docker compose ps                              # web published on 3000->80
curl -s -o /dev/null -w "%{http_code}\n" http://localhost:3000/          # 200
curl -s -o /dev/null -w "%{http_code}\n" http://localhost:3000/api/v1/reel/generate_reel -X POST \
  -H "Content-Type: application/json" -d '{"promptContent":"test"}'      # any non-404/502 from Spring (proves the proxy)
```

Then the manual AC 10 check: fresh tab on `http://localhost:3000`, submit text, get a
playable reel, no CORS errors in the console. `npm run check` stays green. Report
skips with the exact command if Docker is unavailable.

**Done when:** `docker compose config -q` and the image build pass (or are reported
skipped), and the 3000 single-origin check is recorded.

---

## T7 — Docs match reality

**Advances:** AC 13.

**Files**

| File | Change |
|---|---|
| `AGENTS.md` | Commands: `docker compose up` ⇒ app on `http://localhost:3000`. Map: word timings live in `voice_service/aligner.py`. Keep it short — `npm run doctor` checks its length. |
| `docs/PROJECT_MAP.md` | Entry points (frontend served by `web` on 3000; 5173 dev-only), request flow (`POST /synthesize`, WordSeqence from the TTS service, `finally` cleanup), key files (`aligner.py`, `api/reel.js`, `ReelPlayer.jsx`, `nginx.conf`, `WebConfig.java`), data model (`voice_storage/{uuid}.wav`, deleted per request), environment (`WHISPER_MODEL`, `VITE_API_BASE_URL`), deploy (3000). Gotchas: delete the "frontend is not containerized", "`Voice` shells out to `.\venv`", and "`ReelController` catches every exception and returns null" entries; add dev CORS limited to 5173 and per-request audio cleanup. |

**Verify**

```
npm run doctor     # exit 0
npm run check      # check passed.
```

Then read both files back and confirm every command and path they name actually
exists.

**Done when:** the two files describe the shipped behavior and both commands pass.

---

## T8 — Full verification against the spec (no edits)

**Advances:** AC 1–14 evidence. Depends on T1–T7.

No file changes. Run and record:

```
npm run check
docker compose config -q
docker compose up -d --build
curl -s -X POST http://localhost:8080/api/v1/reel/generate_reel \
  -H "Content-Type: application/json" \
  -d '{"promptContent":"Photosynthesis converts light into chemical energy."}' -o reel.json -w "%{http_code}\n"
node -e "const r=require('./reel.json');const el=r.videoData.sequence.sequenceElements.filter(e=>e.content&&e.content.wordSeqence&&e.content.wordSeqence.wordSequenceElements&&e.content.wordSeqence.wordSequenceElements.length);if(!r.dialogues.length||!el.length)process.exit(1);const w=el.flatMap(e=>e.content.wordSeqence.wordSequenceElements);if(!w.every(x=>x.start<x.end))process.exit(1);console.log('ok',r.dialogues.length,w.length)"
ls -A voice_storage                                  # no new .wav
```

Also run: the two-parallel-request check (AC 5), `/health` under 1 s during inference
(AC 5c), `docker compose exec tts-api ls -A /app/output/tmp` empty (AC 6), the CORS
preflights from T4 (AC 9), the browser flow on :3000 (AC 8/AC 10), the scratch-copy
revert from T2 (AC 11), `npm run doctor` (AC 13), and the backend image startup (AC
14). `reel.json` is a scratch artifact — delete it, do not commit it.

Each line is recorded as pass (with output) or skipped (with the command and reason).
Requires Docker + XTTS/Whisper weights + a valid `OPENROUTER_TOKEN`; without them AC
1/2/5/6/10 are reported skipped.

**Done when:** every AC in the spec has a recorded pass or an explicitly skipped check
with its command.

---

## T9 — Final diff audit (no edits)

**Advances:** AC 11, AC 12.

No file changes. Run and record:

```
git status --porcelain
git diff --stat
git diff -- backend/backend/build.gradle frontend/package.json     # empty (dependencies untouched)
git diff -- voice_service/requirements.txt                        # exactly one new direct pin: openai-whisper==20240930 (+ its transitive pins)
git diff -- voice_service/Dockerfile                              # only ffmpeg + whisper pre-download
grep -rn "OPENROUTER_TOKEN\|GITHUB_TOKEN\|Using API Token" --include="*.java" --include="*.py" \
  --include="*.jsx" --include="*.js" . | grep -v DialogueService  # nothing new
grep -n "8080:8080\|8000:8000\|3000:80" compose.yaml              # port contract intact
git diff --stat -- docs/specs/deployment-readiness/               # spec+design unchanged by implementation
```

Confirm by inspection: no `voice_storage/` media or `node_modules`/`dist` files added,
no `.env*` changes, no `Quiz.jsx`/`Results.jsx`/`Video.jsx`/`whisper_aligner.py`/
`backend/backend/requirements.txt` reappearing, no new package in `frontend/package.json`.

**Done when:** the allowlist above is demonstrated line by line, with any unexpected
file called out for the reviewer rather than quietly accepted.
