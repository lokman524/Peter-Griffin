---
status: draft
owner: planner
depends_on: [spec.md]
---

# Design: deployment-readiness (P0 deployment blockers)

Companion to `spec.md`. This document chooses the architecture; it does not order the
work (that is `tasks.md`). Nothing here is implemented yet.

## Decisions at a glance

| # | Question | Decision |
|---|---|---|
| 1 | Where does word alignment run? | Inside `voice_service` (option a). XTTS and Whisper share one torch; one new endpoint `POST /synthesize` returns audio bytes **and** word timings. |
| 2 | How does the backend find the audio file? | `VoiceService` returns a storage-relative filename; `ReelService` resolves it through `VoiceService.resolve(...)` against `VOICE_STORAGE`, and a missing file is an error, never a silent skip. |
| 3 | Who deletes audio? | `ReelService` only, in a `try/finally` over an explicit artifact list. |
| 4 | TTS concurrency | `def` handlers (threadpool), per-request `uuid4` file, one process-wide inference semaphore, unlink in `finally`. |
| 5 | Backend HTTP | `RestTemplateBuilder` with connect 5 s / read 120 s; stage-tagged 5xx from the controller instead of `200 null`. |
| 6 | Frontend | New `src/api/reel.js`; relative `/api` base; Vite dev proxy plus backend CORS for `http://localhost:5173`; sequential player with word highlighting. |
| 7 | Production serving | New compose `web` service (nginx serving `frontend/dist`, proxying `/api` to `backend:8080`) on documented port 3000. |
| 8 | Test | `ReelServiceTest` + `VoiceServiceTest` + controller test, all network-free; counted automatically by `check.mjs`. |

Port contract unchanged: backend **8080**, TTS **8000**, new web **3000**.

---

## 1. Alignment boundary

### Options considered

- **(a) TTS service owns XTTS + Whisper** — add `POST /synthesize` to
  `voice_service/main.py`; the response carries base64 WAV plus word timings.
- **(b) Separate aligner service** — a third Python service with its own image,
  port, and Whisper model.
- **(c) Python + Whisper in the backend image** — keep the `ProcessBuilder` boundary,
  add Python, torch, ffmpeg, and model weights to `eclipse-temurin:17-jre-jammy`.

### Decision: (a)

Rationale:

1. **One torch, not two.** `voice_service` is the only place that already ships
   `torch==2.8.0`/`torchaudio==2.8.0` (`voice_service/requirements.txt`). Whisper
   reuses them; option (b) would add a second multi-gigabyte image and a second copy
   of torch resident in RAM, which is the single largest cost on a CPU-only laptop.
2. **One round trip per line, one timeout surface.** Today the backend has to call
   TTS, wait, then shell out to an aligner. With (a) the backend makes exactly one
   HTTP call per line and gets a complete clip, so the timeout budget in §4 covers
   both stages.
3. **No new compose service or port.** AC 3 ("the same request works with
   `docker compose up`") and AC 10's port contract are satisfied without touching the
   existing `tts-api`/`backend` wiring, only adding `web`.
4. **Option (c) is the worst fit.** It bloats the JVM image with Python + torch +
   ffmpeg (~3 GB), and unless a long-lived Python server is embedded in the backend
   container, every line pays a process start *and* a model load — which is exactly
   the AC 4 failure mode, plus a cold start that would blow the first request's
   timeout.

The cost of (a) is coupling: the TTS service becomes "audio in, audio + timings out".
That is acceptable at this scale and is reversible — the aligner lives in its own
module (`voice_service/aligner.py`), so extracting option (b) later is mechanical.

### Model lifetime (AC 4)

- XTTS is already a module-level singleton (`main.py:15`). Whisper gets the same
  treatment: a module-level `_whisper` populated by a lazy `get_whisper()` guarded by
  a `threading.Lock`, **warmed once from a FastAPI startup handler** so the load
  happens at container boot, before any request.
- The startup path logs exactly one line, e.g. `whisper model loaded: base (cpu)`.
  That marker is what AC 4 counts: 0 markers during a request means the model was
  loaded at startup (preferred); 1 marker on the very first request after boot is
  also acceptable; N markers for N lines fails.
- Model size: `base` (current `whisper_aligner.py` default), overridable with
  `WHISPER_MODEL` env var (default `base`). Transcribe with
  `fp16=torch.cuda.is_available()` so a CPU container does not emit the FP16 warning
  or attempt half precision.
- Image build pre-downloads the weights the same way the Dockerfile already
  pre-downloads XTTS, so the first request is not a mystery 60-second stall.

### What happens to the existing backend Python

- `backend/backend/src/main/python/whisper_aligner.py` moves to
  `voice_service/aligner.py` (same `/`-joined `word/start/end` logic is replaced by
  returning structured `{word,start,end}` dicts, so the backend no longer parses
  text). The backend copy is deleted along with the `ProcessBuilder` call — leaving
  it would keep a dead Windows-only path that `scripts/check.mjs` still compiles.
- `backend/backend/requirements.txt` (`openai-whisper`, `ffmpeg`, `setuptools-rust`)
  is deleted: no Dockerfile copies it, no code reads it, and `ffmpeg` is not a valid
  pip package — it is a leftover of the venv era. This file is **not** covered by
  AC 12's dependency list, so deleting it is in bounds.
- `scripts/check.mjs` drops the now-nonexistent `whisper_aligner.py` target from its
  python step (it already `compileall`s `voice_service`, which now contains the
  aligner). The step keeps failing closed on syntax errors.

### AC 12 conflict — **flag to human, spec not edited**

Option (a) requires a dependency change that AC 12 currently forbids:

- `voice_service/requirements.txt` gains `openai-whisper` (pin it, e.g.
  `openai-whisper==20240930`). Whisper also pulls transitive packages not currently
  pinned — at minimum `tiktoken` (`numba`, `more-itertools`, `tqdm`, `torch`,
  `torchaudio` are already present at compatible versions).
- `voice_service/Dockerfile` gains the `ffmpeg` apt package (Whisper shells out to it
  to decode audio; `python:3.11-slim` does not include it) and a Whisper weight
  pre-download step.

AC 12 says `git diff --stat` is empty for `voice_service/requirements.txt`. That
cannot be true if alignment runs in that image. **Proposed minimal amendment** (for
the human to accept or reject; not applied by this document):

> AC 12, dependency clause — replace `voice_service/requirements.txt` in the
> protected list with `backend/backend/build.gradle` dependencies and
> `frontend/package.json` dependencies/devDependencies only.
> `voice_service/requirements.txt` may add **exactly one** new direct runtime
> dependency, `openai-whisper` (pinned), together with the transitive packages it
> requires and the `ffmpeg` system package in `voice_service/Dockerfile`. No other
> Python package may be added, and no frontend or Java dependency may change.

If the human rejects the amendment, the fallback is option (b) — a separate aligner
service with its own `voice_service`-style requirements file — which sidesteps the
literal wording but adds the second image and the second torch copy argued against
above. Option (c) is not a viable fallback because of AC 4.

### CPU contention and health responsiveness

- Whisper and XTTS are both CPU-heavy in the target deployment (no GPU assumed).
  A single `threading.Semaphore(1)` serializes `tts.tts_to_file` **and**
  `whisper.transcribe`, so two requests cannot interleave inside the two models.
- Both endpoints become plain `def` handlers. Starlette runs sync handlers on its
  worker threadpool, so the event loop stays free: `GET /health` remains an `async
  def` that returns a constant dict and answers in milliseconds even while a
  synthesis is running (AC 5c). Today's `async def` handlers call blocking
  `tts.tts_to_file` directly, which stalls the whole event loop — that is the bug.
- `uvicorn` stays single-worker until there is a real model server; the semaphore is
  process-local, which is correct for a single worker and merely conservative if
  someone raises `--workers` later (each worker loads its own models).

---

## 2. Data model changes

No database. All changes are in-memory shapes; the wire format must not shift.

| Shape | Change |
|---|---|
| `voice/VoiceClip.java` (new) | Value carrier: `String filename` (storage-relative), `WordSeqence wordSeqence`. Plain class with getters, matching repo style. |
| `voice/Voice.java` | Constructor becomes `Voice(Path audioFile, String transcription, WordSeqence wordSeqence)`. Loses `ProcessBuilder`, `getWordTimeStamps`, `parseAlignmentOutput`, and its own file deletion. Keeps `audioData` bytes, `getTranscription()`, `getWordSeqence()`. |
| `voice/VoiceService.java` | `getVoice(String)` → `synthesize(String text)` returning `VoiceClip`; adds `resolve(String filename)` and `deleteArtifact(Path)`. |
| `sequence/WordSeqence`, `WordSequenceElement`, `Sequence`, `SequenceElement`, `video/Video`, `reel/Reel`, `voice/Pause` | **Unchanged.** Specifically the serialized keys stay `wordSeqence`, `wordSequenceElements`, `word`, `start`, `end`, `transcription`, `audioData`, `sequence`, `sequenceElements`, `content`, `duration`. |
| `prompt/Prompt.java` | Binding only (see §3.4); wrapper text, `promptSettings` default, and getters unchanged. |

JSON key preservation is load-bearing: the frontend and the AC 1 assertion both read
`videoData.sequence.sequenceElements[].content.wordSeqence.wordSequenceElements`. The
`wordSeqence` misspelling is **not** corrected in this change.

---

## 3. Interface changes

### 3.1 TTS service — new primary endpoint

`POST /synthesize`

```json
// request
{ "text": "Question one, what is photosynthesis?", "language": "en" }

// 200
{
  "audio_base64": "UklGRiQAAABXQVZF...",
  "media_type": "audio/wav",
  "duration": 3.42,
  "words": [ { "word": "Question", "start": 0.0, "end": 0.42 }, ... ]
}
```

- `media_type` is always `audio/wav` and always matches the decoded bytes (RIFF/WAVE);
  the backend names the stored file `.wav` (AC 6).
- `words` are timestamps **relative to the returned clip**, which is what a per-line
  audio element needs.
- Errors: `400` empty/whitespace `text`; `422` pydantic shape; `503` when the models
  did not load at startup (with a message naming the model); `500` for a synthesis or
  transcription failure, with the failure stage in `detail`.

Preserved endpoints (existing callers depend on them):

- `GET /` with no `text` → `{"message": "TTS API is running", "status": "healthy"}`,
  which `scripts/smoke.mjs` asserts. Keep it.
- `GET /health` → `{"status": "healthy", "device": "cpu", "whisper": "base"}`; must
  stay non-blocking.
- `GET /?text=...` → raw `audio/wav` bytes, delegating to the same synthesis function
  (no duplicated code path) and still cleaning up its temp file. Kept so the smoke
  script and manual `curl` probing keep working.

### 3.2 Backend — reel endpoint

`POST /api/v1/reel/generate_reel` — request and 200 body **unchanged**.

Failure (new): non-2xx with a stage-tagged body, no typed contract:

```json
// 502 when the voice stage fails, 502 when the dialogue stage fails, 500 otherwise
{ "stage": "voice", "message": "voice stage failed: TTS read timeout after 120000 ms" }
```

`stage` is one of `dialogue`, `voice`, `reel`. `ReelController` returns
`ResponseEntity<Object>` so it can emit either a `Reel` or this map; it never returns
`null` with 200. `Prompt` validation, per-field messages, and error codes stay out of
scope (spec AC 7).

### 3.3 Internal Java contract

```java
// voice/VoiceService.java
VoiceClip synthesize(String text) throws VoiceServiceException;  // writes VOICE_STORAGE/<uuid>.wav
Path      resolve(String filename);                              // VOICE_STORAGE + filename, normalized
void      deleteArtifact(Path path);                             // idempotent deleteIfExists

// voice/VoiceClip.java  (getters: getFilename, getWordSeqence)

// voice/VoiceServiceException extends RuntimeException
//   stage() -> "voice"; message names the file or the timeout
```

`resolve` is a method on `VoiceService` rather than an inline `Paths.get` in
`ReelService` for two reasons: it keeps `VOICE_STORAGE` knowledge in one class, and it
gives the regression test a seam (a test can assert the joined path equals the storage
path, which is impossible to satisfy with the old filename-only join).

### 3.4 `Prompt` JSON binding

`Prompt` has one constructor, `Prompt(String promptContent)`. Spring's
`ParameterNamesModule` can treat that as a *delegating* creator, in which case a
two-field body (`promptContent` + `promptSettings`) may fail to bind or may ignore
`promptSettings`. Since nothing has ever posted to this endpoint, the current behavior
is unverified.

Decision: make binding explicit and deterministic — add
`@JsonCreator static Prompt fromJson(@JsonProperty("promptContent") String,
@JsonProperty("promptSettings") String)` that reuses the existing wrapper logic for
`promptContent` and falls back to the current default sentence when `promptSettings`
is absent. Request shape and prompt text are unchanged; only the ambiguity is removed.
The frontend sends `{ "promptContent": "<user text>" }`.

---

## 4. Main flow

1. Browser: user submits text → `POST /api/v1/reel/generate_reel` with `promptContent`.
2. `ReelController.generateReel(Prompt)` → `ReelService.createReel(prompt)`.
3. `DialogueService.GenerateDialogues(prompt)` returns lines (unchanged; a line
   containing `*` is a pause). A failure here is wrapped as stage `dialogue`.
4. For each non-pause line, `VoiceService.synthesize(line)`:
   1. `POST {VOICE_URL}/synthesize` with the configured timeouts.
   2. Decode `audio_base64`, write `VOICE_STORAGE/<uuid>.wav`, register the path in
      `ReelService`'s artifact list.
   3. Map `words` into `WordSeqence` (`word`, `start`, `end`).
   4. Return `VoiceClip(filename, wordSeqence)`.
5. `ReelService` calls `voiceService.resolve(clip.getFilename())`, requires
   `Files.isRegularFile`, and builds `new Voice(path, line, wordSeqence)` →
   `video.addAudioToSequence(...)`. A pause line → `video.addPauseToSequence()`.
6. `finally`: delete every registered artifact, whether the loop completed, threw, or
   was aborted mid-line.
7. Serialize `Reel` → 200 (audio bytes base64-encoded by Jackson as today).
8. Frontend plays elements in order, showing the caption and highlighted word.

---

## 5. TTS service design

File layout inside `voice_service/`:

| File | Role |
|---|---|
| `main.py` | FastAPI app, startup model warm-up, endpoints, locking, temp-file lifecycle. |
| `aligner.py` | `align(audio_path) -> list[{word,start,end}]` around `whisper.transcribe(..., word_timestamps=True)`. |

Concurrency and cleanup rules:

1. **Unique output.** `tempfile.mkdtemp(dir=OUTPUT_DIR)` per request, or
   `OUTPUT_DIR/<uuid4().hex>.wav`. `OUTPUT_DIR` defaults to `/app/output/tmp`
   (inside the existing `./output:/app/output` bind mount, so leftovers are visible
   on the host).
2. **Sync handlers.** `synthesize`, the legacy `GET /`, and the startup warm-up are
   `def`; only `/health` stays `async def`.
3. **Serialized inference.** `with _inference_lock:` around
   `tts.tts_to_file(...)` + `align(...)`. The lock exists because XTTS is not
   documented thread-safe and because two concurrent CPU inferences would double each
   other's latency.
4. **Read, then delete.** Read the WAV into memory, `os.unlink` in `finally`, then
   return the JSON/base64 body (or `Response(content=bytes, media_type="audio/wav")`
   for the legacy GET). No `FileResponse`, no background task, no window where a
   stale file survives a client disconnect.
5. **Startup sweep.** On startup, delete any `*.wav` left in `OUTPUT_DIR` older than
   one hour, so a hard kill cannot leave the volume dirty forever.
6. **Media type matches bytes.** WAV is the only output; the extension is `.wav`, the
   `media_type` is `audio/wav`, and the backend stores `.wav`. This removes the
   current WAV-bytes-as-`.mp3` mismatch.

---

## 6. Backend audio lifecycle

- `VoiceService` constructor takes `@Value("${app.api.voice-storage-path}")` and
  `RestTemplate` (constructor injection, matching the repo rule), calls
  `Files.createDirectories(storage)` once so the first write cannot fail with
  `NoSuchFileException`.
- `synthesize` writes inside a `try`; on any failure it deletes the partial file and
  throws `VoiceServiceException` naming the stage and the cause.
- `ReelService` owns cleanup:

```java
List<Path> artifacts = new ArrayList<>();
try {
    for (String line : dialogues) { ... artifacts.add(path); ... }
    return new Reel(dialogues, video);
} finally {
    for (Path p : artifacts) voiceService.deleteArtifact(p);   // deleteIfExists, logs only
}
```

- `Voice` no longer deletes the file — a single owner is what makes "empty
  `VOICE_STORAGE` on success *and* partial failure" (AC 2) verifiable.
- A resolvable-but-missing file is a hard error with the filename in the message,
  not a silent skip. Silent skipping is the root cause of the current
  "200 with no audio" behavior.

---

## 7. Backend HTTP hardening

`config/config.java`:

```java
@Bean
RestTemplate restTemplate(RestTemplateBuilder builder) {
    return builder
        .connectTimeout(Duration.ofMillis(connectTimeoutMs))   // default 5000
        .readTimeout(Duration.ofMillis(readTimeoutMs))         // default 120000
        .build();
}
```

- Boot 3.4 renamed these to `connectTimeout`/`readTimeout` (the `set*` variants are
  deprecated but still compile — use the current names).
- Both values are `@Value`-injected with defaults so a test can shrink them; they are
  not user input.
- 120 s read timeout covers the worst single line on CPU (XTTS synth plus Whisper
  `base` transcription of a short sentence). Connect timeout 5 s covers container DNS
  and refusal.
- `VoiceService` catches `RestClientException` (including `ResourceAccessException`
  for timeouts and `HttpStatusCodeException` for 4xx/5xx), maps both to
  `VoiceServiceException` with a message naming the HTTP failure, and includes
  `HttpStatus`/timeout in the text. No retries in P0 (a retry multiplies latency and
  hides a dead service).
- `ReelController` maps exceptions to status + stage:

| Exception | Status | `stage` |
|---|---|---|
| dialogue stage failure | 502 | `dialogue` |
| `VoiceServiceException` | 502 | `voice` |
| anything else | 500 | `reel` |

The controller also stops taking the unused `DialogueService` constructor argument.

---

## 8. Frontend

New/changed files (React function components, co-located CSS, no new npm package):

| File | Change |
|---|---|
| `src/api/reel.js` (new) | `generateReel(promptContent, { signal })` → `fetch(`${API_BASE}/api/v1/reel/generate_reel`, { method: "POST", headers, body })`. Throws `ReelApiError` carrying `status`, `stage`, and the server `message`; parses the stage-tagged error body when present. `API_BASE = import.meta.env.VITE_API_BASE_URL ?? ""` (empty ⇒ same origin, which is how prod works). |
| `src/App.jsx` | Owns the state machine `idle → loading → error → ready` plus the `reel` payload and elapsed-seconds counter. Renders `InputForm`, `Loading`, an error banner, and `ReelPlayer`. Aborts an in-flight fetch with `AbortController` on unmount/new submit. |
| `src/components/InputForm.jsx` | Becomes a controlled form that calls `onSubmit(text)`. Keeps client-side PDF extraction (pdf.js from CDN, unchanged, still out of the bundle) and passes the extracted text as `promptContent`; keeps the "enter text or attach a file" guard. No local submit-success state. |
| `src/components/ReelPlayer.jsx` + `.css` (new) | Sequential playback and captions (below). |
| `src/components/Loading.jsx` | Text replaced with a neutral "Generating dialogue and audio…" (the current string is a slur and cannot ship in a loading state — AC 8). |
| `src/components/Video.jsx` | Deleted; it *is* the hardcoded sample being replaced. |
| `src/components/Quiz.jsx`, `Results.jsx`, `Quiz.css` | Deleted; unreachable once the reel flow replaces the hardcoded question bank, and keeping a hardcoded quiz invites the regression AC 8 forbids. |

Playback/caption mechanics in `ReelPlayer`:

1. On a new reel, build an element queue from
   `reel.videoData.sequence.sequenceElements`:
   - voice element → `{ kind: "voice", transcription, words, url }` where `url` is
     `URL.createObjectURL(new Blob([Uint8Array.from(atob(audioData), c =>
     c.charCodeAt(0))], { type: "audio/wav" }))`;
   - pause element → `{ kind: "pause", duration: content.duration }` (5 s today).
2. One `<audio>` element. Play element 0; on `ended`, advance; for a pause, advance
   after `duration` seconds. This keeps a single clock and avoids N media elements.
3. `onTimeUpdate` → `t = audio.currentTime`; find the word where
   `start <= t < end`; highlight it inside the caption line rendered from
   `transcription` as individual `<span>`s. No word matched ⇒ keep the last
   highlighted word (natural gaps between tokens) and clear at element end.
4. `onError` on the audio element → surfaces as the same error banner.
5. Revoke every object URL on reel change and unmount (memory hygiene; a reel is
   megabytes of base64).

Dev base URL: `API_BASE` is `""`, so the browser requests `/api/...` on the Vite
origin; `vite.config.js` gains `server.proxy = { "/api": "http://localhost:8080" }`.
Dev therefore needs no env var and no rebuild. CORS (§9) still exists independently —
it is what AC 9 checks and what supports tools that call 8080 directly.

---

## 9. CORS and production serving

**Dev CORS.** New `config/WebConfig.java` implementing `WebMvcConfigurer`:

```java
registry.addMapping("/api/**")
        .allowedOrigins("http://localhost:5173")
        .allowedMethods("GET", "POST", "OPTIONS")
        .allowedHeaders("Content-Type")
        .maxAge(3600);
```

Explicit origin, never `*`, matching AC 9's negative check.

**Production single origin.** New `frontend/Dockerfile` (multi-stage, no npm
dependency added — nginx is an image, not a package):

- stage 1: `node:22-slim`, `npm ci`, `npm run build`;
- stage 2: `nginx:1.27-alpine`, copy `dist` to `/usr/share/nginx/html`, copy
  `nginx.conf`.

`frontend/nginx.conf`:

```nginx
server {
  listen 80;
  root /usr/share/nginx/html;
  location /api/ { proxy_pass http://backend:8080; }
  location /     { try_files $uri /index.html; }
}
```

`frontend/.dockerignore` must list `node_modules` and `dist` — on this Windows
checkout `node_modules` exists and would otherwise be copied into the build context.

`compose.yaml` gains:

```yaml
web:
  build: { context: ./frontend, dockerfile: Dockerfile }
  ports: ["3000:80"]
  depends_on: [backend]
```

Result: `http://localhost:3000` serves the app and `/api` on the same origin, so the
browser needs no CORS at all. Backend 8080 and TTS 8000 stay published as today.
Optionally add a `web` probe to `scripts/smoke.mjs` (small, non-breaking).

---

## 10. Tests

All new backend tests are plain JUnit unit tests — no `@SpringBootTest`, no network,
no Docker, no model download — so they run under `npm run check` on a bare JDK 17.
Mockito and `@TempDir` come from `spring-boot-starter-test` (already a dependency).

| Test | What it pins | Fails if |
|---|---|---|
| `reel/ReelServiceTest.mixedDialogueAssemblesAudioAndPauses` | With `VOICE_STORAGE` = `@TempDir` (**different from CWD**) and stubbed `dialogueService` returning `["Line one", "*TIME*", "Line two"]`, the sequence has 3 elements, 2 voice elements, each with non-empty `wordSequenceElements` and `start < end` | resolution reverts to `new File(filename)` — the stub's `a.wav` lives in storage, not CWD, so 0 voice elements and the assertion message names `a.wav` (AC 11) |
| `ReelServiceTest.artifactsAreDeletedOnSuccessAndOnFailure` | Storage directory is empty after both a clean run and a run where the second `synthesize` throws | cleanup is dropped or only runs on the happy path (AC 2) |
| `ReelServiceTest.missingArtifactFailsLoudly` | Stub returns a filename never written ⇒ `VoiceServiceException` whose message contains the filename | the pipeline goes back to silently skipping (root cause of the P0 defect) |
| `voice/VoiceServiceTest.synthesizeWritesIntoStorageAndReturnsResolvablePath` | Mocked `RestTemplate` returns the §3.1 JSON; result filename resolves to `<storage>/<uuid>.wav`, the file exists, bytes match the decoded base64, `WordSeqence` size matches `words` | the method returns only a filename that `resolve` cannot find, or drops the words |
| `voice/VoiceServiceTest.httpFailureBecomesStageTaggedError` | Mocked `RestTemplate` throws `ResourceAccessException` ⇒ `VoiceServiceException` with a message naming the timeout | timeouts resurface as `null`/`200 null` (AC 7) |
| `reel/ReelControllerTest.voiceFailureReturns502WithStage` | `MockMvcBuilders.standaloneSetup(controller)`; stubbed `ReelService` throws ⇒ 502, body `stage=voice` | the controller swallows to `200 null` |

`check.mjs` needs no change to *count* these: its backend step parses
`build/test-results/test/TEST-*.xml` and fails when zero tests execute. Its python
step does need the deleted `whisper_aligner.py` target removed (§1).

Frontend: no test framework is added (AC 8 is manual/browser), and `<audio>` playback
is not meaningfully unit-testable without a new dependency the spec forbids.

---

## 11. Documentation updates

- `AGENTS.md`: Commands — add the web URL (`docker compose up` ⇒ app on
  `localhost:3000`); Map — word timings now live in
  `voice_service/aligner.py`; keep the file short (the doctor check inspects its
  length).
- `docs/PROJECT_MAP.md`:
  - Entry points: frontend is built and served by the `web` compose service on 3000;
    Vite 5173 is dev-only.
  - Request flow: rewrite step 3–5 to the `POST /synthesize` single call and
    WordSeqence from the TTS service; note the `finally` cleanup.
  - Key files: add `voice_service/aligner.py`, `frontend/src/api/reel.js`,
    `frontend/src/components/ReelPlayer.jsx`, `frontend/nginx.conf`, `config/WebConfig.java`.
  - Data model: stored audio is `voice_storage/{uuid}.wav`, deleted per request.
  - Environment: `WHISPER_MODEL` (optional), `VITE_API_BASE_URL` (optional),
    `VOICE_URL`, `VOICE_STORAGE`.
  - Deploy: `docker compose up -d --build` ⇒ `http://localhost:3000`.
  - Gotchas: remove "the frontend is not containerized", "`Voice` shells out to
    `.\venv`", and "`ReelController` catches every exception and returns null"; add
    "dev CORS allows only `http://localhost:5173`" and "audio is deleted after each
    request, so `voice_storage/` should be empty".

---

## 12. Risks and failure modes

| Risk | Impact | Mitigation |
|---|---|---|
| Whisper weights (~145 MB) plus XTTS (~1.8 GB) download on first build | slow first `docker compose up --build`, possible failure behind a proxy | pre-download in the image like XTTS today; keep the tolerant `|| echo` warn-only pattern so a flaky download does not brick the build, and log loudly when weights are absent at startup |
| CPU-only latency | ~3–10 s XTTS + ~1–3 s Whisper per line; a 10-line reel can take 1–2 min | read timeout 120 s per line; frontend shows elapsed seconds; document expected duration |
| Serialized inference (§5.3) | two concurrent reels queue; the second looks stalled | correct but slow, which AC 5 allows; the health endpoint stays fast so the stack never *looks* dead |
| Large JSON (base64 WAV per line) | ~250 KB WAV ⇒ ~335 KB base64 per line; ~3.5 MB response for 10 lines | accepted for P0; MP3/streaming is explicitly out of scope |
| Whisper mishears TTS speech | captions drift from the source text | timings come from the audio, which is what the player needs; a wrong word is visible but harmless |
| `nginx` proxy path mismatch (`/api` vs `/api/`) | 404s in prod only | explicit `proxy_pass http://backend:8080;` without a trailing path; manual AC 10 check |
| Deleting `whisper_aligner.py` / `requirements.txt` surprises a local dev | Windows-only workflow disappears | documented in PROJECT_MAP gotchas; the Windows path was already broken in containers |
| Untracked, local-only CI | nothing gates the push; the docker job does not know about `frontend/Dockerfile` | verification is `npm run check` + local `docker compose up --build` + manual browser; flag to the human that the workflow's Docker assertions should learn about the new image |
| AC 12 vs the Whisper dependency (§1) | spec and implementation disagree | flagged with a proposed amendment; human decides before implementation starts |

---

## 13. Rollback

- Single branch, no schema, no migration: `git revert` of the feature commit restores
  the previous behavior. `voice_storage/` needs no cleanup — the new code only ever
  deletes files it wrote.
- Partial rollback levers: the legacy `GET /?text=` TTS path is kept, so the backend
  can be reverted independently of the TTS service; removing the `web` compose
  service restores the 8080/8000-only stack without touching the backend.
- If only the aligner is at fault, `POST /synthesize` can return `words: []` while
  the audio stays correct; the player degrades to a per-line caption with no
  highlight rather than failing the request.

---

## 14. Test plan → acceptance criteria

| AC | Proof |
|---|---|
| 1 reel returns audio + timings | `curl` + the `node -e` assertion from the spec; plus `ReelServiceTest.mixedDialogueAssemblesAudioAndPauses` |
| 2 storage resolution + cleanup | `ReelServiceTest.artifactsAreDeletedOnSuccessAndOnFailure`, `missingArtifactFailsLoudly`; manual `ls -A voice_storage` |
| 3 alignment on Linux | `grep` for venv/`activate.bat`; container run of AC 1; `docker compose logs` shows the startup model marker |
| 4 no per-line reload | one startup `whisper model loaded` marker per container boot; no marker per line |
| 5 concurrency | two parallel reel calls + two parallel TTS calls; `/health` under 1 s during inference |
| 6 TTS file naming/cleanup | `ls -A /app/output/tmp` empty; saved artifact starts with `RIFF`; `.wav`/`audio/wav` agreement; browser playback |
| 7 timeouts + no 200-null | `VoiceServiceTest.httpFailureBecomesStageTaggedError`, `ReelControllerTest…502…`; manual blackhole listener |
| 8 frontend wired | manual browser steps (submit, loading, error, playback, highlight) |
| 9 dev CORS | `curl` preflight for 5173 and for a foreign origin |
| 10 prod single origin | `docker compose up -d --build`, app on 3000, no console CORS errors |
| 11 `npm run check` + regression test | full `npm run check`; scratch-copy revert of `resolve()` fails `ReelServiceTest` naming `a.wav` |
| 12 no new deps | diff of `build.gradle` / `frontend/package.json`; **subject to the §1 amendment for the Whisper pin** |
| 13 docs | re-read both files against observed behavior; `npm run doctor` |
| 14 clean startup | `contextLoads` still passes; backend image still reaches `Started BackendApplication` |

---

## 15. Patterns followed / deliberately untouched

Followed: constructor injection (`ReelService`, `VoiceService` move off field
`@Value`), `@Configuration` + `WebMvcConfigurer`, plain value classes with getters,
React function components with co-located CSS, `fetch` instead of a new HTTP client,
Docker multi-stage builds, and the existing `scripts/check.mjs` contract.

Untouched on purpose (C-or-later): `DialogueService`'s token logging and duplicated
`role` key, prompt-content validation, auth/rate limiting, metrics, compose
healthchecks/resource limits, untracking `voice_storage/` and other committed media
(`frontend/src/assets/Sample video.mp4` stays on disk as harmless dead weight), MP4
and SRT output, and any quiz gameplay.
