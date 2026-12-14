---
status: draft
owner: reviewer
depends_on: [spec.md]
---

# Review: deployment-readiness

Scope: the uncommitted working tree (`git status --short`: 25 modified/deleted, 20
untracked) reviewed against `spec.md`, `design.md`, `tasks.md`, `progress.md` and
`AGENTS.md`. Static review only — no image builds, no Docker stack, no `/synthesize`
runtime evidence (T1 is blocked). AC 1/2/5/6/10 live checks are treated as skipped,
not as defects.

Round 2 re-reviewed findings 1–8 against the implementer's fixes (static review plus
`npm run check`: `PASS frontend lint`, `PASS frontend build`, `PASS backend test —
9 test(s), 0 failure(s)`, `PASS python syntax` → `check passed.`). Each fix carries a
one-line evidence note below; 9–11 stay deferred.

## Findings

### 1. Medium — nginx's 60 s default proxy read timeout is shorter than one reel

`frontend/nginx.conf:7`

```nginx
location /api/ {
    proxy_pass http://backend:8080;
}
```

nginx's default `proxy_read_timeout` is 60 s and the backend writes nothing until the
whole reel is assembled. The backend budget is `app.api.voice-read-timeout-ms` = 120 s
*per line* (`config/config.java:26`), and design §12 puts a 10-line reel at 1–2 min. Any
reel that generates for more than 60 s therefore gets a `504` from the web tier while the
backend keeps working; the browser shows "The reel request failed with HTTP 504" and the
audio that was produced is thrown away. This directly blocks AC 10's end-to-end browser
check and AC 8 for longer prompts, and it only appears in the prod path (the Vite proxy
in dev has no such limit), so it cannot be caught before T6.

Minimal fix: add `proxy_read_timeout 600s; proxy_send_timeout 600s;` (and optionally
`proxy_buffering off;`) inside `location /api/` so the web tier outlasts the backend's
per-line budget times the line count.

**Resolved (round 2).** `frontend/nginx.conf:7-13` now sets `proxy_read_timeout 600s;`
and `proxy_send_timeout 600s;` inside `location /api/` with a comment naming the reason;
`proxy_pass` still has no trailing path, so the `/api` prefix is preserved.

### 2. Medium — a blank dialogue segment fails the whole reel with 502

`backend/backend/src/main/java/org/petergriffin/backend/reel/ReelService.java:54-60`

`ReelService` forwards every non-`*` line to `synthesize` without checking for a blank
string. `DialogueService` builds the list with `content.split("/")`
(`dialogue/DialogueService.java:130`), which produces `""` for a trailing/duplicated
separator, and the prompt (`prompt/Prompt.java:13`) literally instructs the model to
separate lines with `/`. The new TTS contract rejects blank text with `400`
(`voice_service/main.py:99-100`), which `VoiceService` maps to `VoiceServiceException` →
`502 {stage:"voice"}` for the entire request even though every other line was fine.
AC 1 and AC 10 are therefore flaky on ordinary LLM output.

Minimal fix: skip non-audio segments explicitly, e.g. `if (line.isBlank()) continue;`
above the `contains("*")` check. A blank string carries no audio, so skipping it is not
the silent-skip defect AC 2 forbids; alternatively let `VoiceService` prefix
`"voice stage failed: empty dialogue line"` so the message is actionable.

**Resolved (round 2).** `reel/ReelService.java:55-64` skips `line == null ||
line.isBlank()` before the `*`/pause check, so an empty segment can neither reach the
TTS `400` nor produce a spurious pause; `"*TIME TO THINK*"` still hits the pause branch.
Caveat (accepted, no action): the skipped entry still appears in the `dialogues` array
(the list is returned unchanged at `:96`), so `dialogues.length` can exceed the number
of sequence elements — no consumer reads `dialogues` for playback, and AC 1 only
requires it to be non-empty.

### 3. Low — a failed Whisper load is retried once per line

`voice_service/aligner.py:31-49`, `voice_service/main.py:145-149`

`get_whisper()` caches only success. If the startup warm-up fails (weights missing, no
network at runtime because the build's `|| echo` pre-download was skipped), `_whisper`
stays `None` and every subsequent `align()` call re-enters `whisper.load_model`, i.e. N
load attempts for N lines — the exact cost AC 4 exists to prevent, plus each attempt
occupies the shared inference semaphore. The `whisper model loaded` marker is only
printed on success, so the log evidence AC 4 asks for looks clean while the service is
pathologically slow.

Minimal fix: cache the failure (`_whisper_error` set under the lock on the first failed
load) and raise `WhisperUnavailable` immediately on later calls.

**Resolved (round 2).** `voice_service/aligner.py:19-66` caches the first load failure in
`_whisper_error` under `_whisper_lock` and re-raises `WhisperUnavailable(_whisper_error)`
before touching `whisper.load_model`, so the load is attempted once per process;
`is_loaded()`/`load_error()` expose the state to `main.py`. Accepted trade-off: a
transient failure at boot now requires a container restart (documented in the module
docstring at `:5-6`).

### 4. Low — health/status endpoints report "healthy" for any model state

`voice_service/main.py:169-171`

`/health` returns a constant `"status": "healthy"` and `"whisper": WHISPER_MODEL`
(the *configured* name), and `GET /` does the same, while `_tts` may be `None`
(`main.py:36-42`) and Whisper may have failed to warm up. Every synthesis then answers
`503`, yet `npm run smoke` (greps `healthy` from `GET :8000/`) and `npm run deploy`'s
health probe report success, and AC 10's "shows the frontend-serving service healthy"
evidence is taken from a service that cannot synthesize. Design §3.1 fixed the field
shape, so this is reported as a gap rather than a contract change.

Minimal fix: derive the fields from real state, e.g.
`{"status": "healthy" if _tts is not None else "degraded", "device": ..., "whisper": ..., "whisper_loaded": _whisper is not None}`,
keeping `status`/`device`/`whisper` so existing probes still match.

**Resolved (round 2).** `voice_service/main.py:51-74` (`_health_body()`) returns the
unchanged healthy bodies — `GET /` → `{"message": "TTS API is running", "status":
"healthy"}` (`:188-192`), `GET /health` → `{"status": "healthy", "device": ...,
"whisper": ...}` (`:198-203`) — and a `503` `"degraded"` body with `xtts_loaded`,
`whisper_loaded`, and the reason when a model is unusable. `scripts/smoke.mjs:19-20` and
`scripts/deploy.mjs:50-51` read `GET :8000/` and require `ok && body.includes("healthy")`,
so the healthy path still passes and a broken model now fails the probe instead of
passing silently. Consequence worth knowing, not a defect: `deploy.mjs`'s `waitFor` treats
"not healthy" as retryable, so a model that fails to load now burns that probe's 5-minute
budget before the deploy reports failure.

### 5. Low — the backend never checks that the payload it stores is WAV

`backend/backend/src/main/java/org/petergriffin/backend/voice/VoiceService.java:70-72`,
`113-118`

`decodeAudio` accepts any base64 string and `Files.write` stores it verbatim under
`<uuid>.wav`; the response's `media_type` is never read. AC 6 states the stored file's
"extension and declared type agree" with the bytes — here that agreement is assumed, so a
TTS regression (MP3 bytes, an HTML/base64 error page) produces a reel that looks
successful and is silently unplayable, which is the class of defect this feature exists
to remove.

Minimal fix: after decoding, assert the RIFF/WAVE magic
(`audioData.length > 12 && audioData[0]=='R' && audioData[1]=='I' && audioData[2]=='F' && audioData[3]=='F'`)
and throw `VoiceServiceException` naming the offending media type otherwise.

**Resolved (round 2).** `voice/VoiceService.java`'s `decodeAudio` (`:128-152`) now
requires `media_type` to be exactly `audio/wav`, wraps invalid base64 in
`VoiceServiceException`, and `isWav()` (`:154-158`) requires `RIFF` at offset 0 and
`WAVE` at offset 8 before anything is written; every rejection happens inside
`synthesize`'s `try`, so the `deleteArtifact(target)` cleanup still runs. The existing
`VoiceServiceTest` body (`media_type: "audio/wav"` plus a 44-byte RIFF header) exercises
the valid path and still passes, so valid WAVs are still written.

### 6. Low — an audio read failure is reported as `stage:"reel"` instead of `stage:"voice"`

`backend/backend/src/main/java/org/petergriffin/backend/reel/ReelService.java:37,74`,
`reel/ReelController.java:75-76`

`createReel` declares `throws IOException` and `new Voice(...)` (`voice/Voice.java:28`)
reads the clip from disk. If that read fails (file removed between the
`Files.isRegularFile` check and the read, transient FS error), the exception falls through
to the controller's generic `catch (Exception)` → `500 {stage:"reel"}`, contradicting
design §7's table (voice-stage failures are `502 stage:"voice"`). Anyone triaging by
`stage` is sent to the wrong component.

Minimal fix: wrap the construction in `ReelService`
(`catch (IOException e) { throw new VoiceServiceException("voice artifact " + audioFile + " could not be read: " + e.getMessage(), e); }`)
and drop `throws IOException` from `createReel`.

**Resolved (round 2).** `reel/ReelService.java:82-88` wraps the `new Voice(...)` read in
`catch (IOException e)` → `VoiceServiceException`, and `createReel` (`:37`) no longer
declares `throws IOException`, so the controller's generic catch can no longer swallow a
voice-stage read failure into `500 {stage:"reel"}`. The `java.io.IOException` import is
still used by that catch, and the real `ReelController` mapping is unchanged.

### 7. Low — artifact registration happens before the storage-containment check

`backend/backend/src/main/java/org/petergriffin/backend/reel/ReelService.java:62-68`,
`voice/VoiceService.java:94-96`

`artifacts.add(audioFile)` runs before `!audioFile.startsWith(storageRoot())` is evaluated,
so a name that escapes `VOICE_STORAGE` would still be passed to
`deleteArtifact` in the `finally` — deleting a file outside the owned directory. Today the
only producer of that name is `VoiceService` (`UUID` + `.wav`), so it is not reachable, but
`resolve()` is documented as "the only place that knows where audio lives" while accepting
`..` and absolute names unchecked, so the invariant is only enforced by one guard with the
wrong ordering.

Minimal fix: move `artifacts.add(audioFile)` after both guards, and make `resolve` reject
names that `normalize()` outside the storage root (or return `Optional.empty()`).

**Resolved (round 2).** `reel/ReelService.java:66-80` now registers the artifact only
after the containment and `Files.isRegularFile` guards, so the `finally` can only delete
validated paths. `voice/VoiceService.java:95-106` makes `resolve` itself the guard:
blank/null names, `..` escapes, absolute paths, and the storage root itself
(`resolved.equals(root)`) all throw `VoiceServiceException`. Spot-checked by path
semantics: `resolve("../x.wav")` → outside root → throws, `resolve("/etc/passwd")` →
throws, `resolve("uuid.wav")` → unchanged. The UUID name built in `synthesize`
(`:61`) still resolves, and the `VoiceServiceTest` assertion that
`resolve(clip.getFilename())` equals `storage.resolve(filename)` still holds (it is part
of the 9 passing tests).

### 8. Low — `docs/PROJECT_MAP.md` points at `docs/RELEASE.md`, which now contradicts it

`docs/PROJECT_MAP.md:105`, `docs/PROJECT_MAP.md:92-99`, `docs/RELEASE.md`

PROJECT_MAP's Deploy row now says the app is served on `:3000` "— see `docs/RELEASE.md`",
but `RELEASE.md` still claims `Frontend | static build, not deployed yet`, lists only
`backend`/`tts-api` in its deploy steps, and verifies with "Frontend: `npm run dev`". AC 13
only names `AGENTS.md` and `PROJECT_MAP.md`, so this is outside the letter of the criterion,
but the new cross-reference makes two documents disagree about how the app is served.
Second, smaller gap: `OUTPUT_DIR` (default `/app/output/tmp`, `voice_service/main.py:26`) is
a new, overridable env var that the Environment table at `PROJECT_MAP.md:92-99` does not
list, so a local `uvicorn main:app` run has no documented way to keep synthesis working.

Minimal fix: update `RELEASE.md`'s Frontend row/deploy step/verification to the `web`
service on `3000`, or drop the "see `docs/RELEASE.md`" clause; add an `OUTPUT_DIR` row.

**Resolved (round 2).** `docs/PROJECT_MAP.md:99` now lists `OUTPUT_DIR` (default
`/app/output/tmp`, scratch dir + stale sweep) in the Environment table, and
`docs/RELEASE.md` gained a `Web (3000)` target row, states the app is used through
`:3000` with 8080/8000 debugging-only, rebuilds/restarts `web` too, checks `web` in
`docker compose ps`, and replaces the "`npm run dev`" verification with
"Open `http://localhost:3000`". The remaining `RELEASE.md` statement about waiting
"up to 5 minutes" for the backend/TTS ports still matches `scripts/deploy.mjs:46-47`,
which waits on 8080 and 8000 only.

### 9. Nit — `Prompt` accepts a body without `promptContent` and sends the string "null" to the LLM

`backend/backend/src/main/java/org/petergriffin/backend/prompt/Prompt.java:27-32`, `40-45`

`fromJson` passes a `null` `promptContent` straight into the constructor, whose
`promptContent + CONTENT_WRAPPER` concatenation turns it into `"nullThe Above is the
content of..."`. `{}` or `{"promptSettings":"x"}` therefore produces a real OpenRouter call
and possibly a `200` reel instead of a `4xx`. Spec AC 7 explicitly excludes validation, and
the pre-existing constructor behaved the same way, so this is a nit — but the new
`@JsonCreator` is the natural place to reject it, and `ReelController` has no other guard.

Minimal fix: throw `IllegalArgumentException`/return a tagged `400` when
`promptContent == null || promptContent.isBlank()`.

### 10. Nit — the player swallows a blocked `play()` and a playback error does not leave the "ready" state

`frontend/src/components/ReelPlayer.jsx:112-120`, `frontend/src/App.jsx:56-58`

`audio.play()` is called from an effect after a request that can run for minutes; the
user-activation that the submit click granted will usually have expired, so browsers can
reject it with `NotAllowedError`. That rejection is ignored on purpose (the code comment
says the controls are the fallback), which means AC 8's "observe audio playing" can look
broken with no message at all. Separately, `handlePlayerError` only sets the error banner —
`status` stays `"ready"`, so the failure UI and a live player are shown at the same time.
No behavioral blocker; the spec's error requirement is about request failures.

Minimal fix: surface a one-line "Press play to start" hint on `NotAllowedError`, and have
`handlePlayerError` set `status` to `"error"` (or clear `reel`).

### 11. Nit — untested branches

`backend/backend/src/test/java/org/petergriffin/backend/reel/ReelControllerTest.java:39-75`

AC 11 is satisfied (the reel test fails on a filename-only lookup, and the 502 paths are
pinned), but three new branches have no test at all: the `reel == null → 500` guard and the
generic `500 {stage:"reel"}` fallback in `ReelController`, the `Prompt.fromJson` binding
plus `promptSettings` fallback, and the "`audio_base64` missing / not a string" branch in
`VoiceService.decodeAudio`. None is required by an AC; listing them so the gap is a
decision, not an oversight. Round 2 adds the same status to the new rejection branches:
wrong/absent `media_type`, invalid base64, a payload without a RIFF/WAVE header
(`VoiceService`, findings 5/7), and the `resolve` escape rejection — all covered only by
their valid-path counterparts. Deferred: no AC requires them.

## Verified, no finding

- `npm run check` (round 2): `PASS frontend lint`, `PASS frontend build`,
  `PASS backend test — 9 test(s), 0 failure(s), 0 error(s), 0 skipped`,
  `PASS python syntax` → `check passed.` The 9 tests are `BackendApplicationTests` 1 +
  `ReelServiceTest` 3 + `VoiceServiceTest` 2 + `ReelControllerTest` 3, so the blank-line
  skip, the artifact-registration order, `resolve`, and the strict audio validation did not
  regress the stubbed reel pipeline or the cleanup assertions.
- Diff hygiene: `git status --short` shows the same set as round 1 plus
  `docs/RELEASE.md`; `.gitignore` has no diff; `frontend/package.json` and
  `backend/backend/build.gradle` still have no diff; the only `scripts/` change remains
  `check.mjs`'s 4-line removal. No new media, `.env*`, `node_modules`, or `dist` file is
  tracked.
- AC 3 proxy: `grep` over `backend/backend/src/main` for `activate.bat`, `Scripts`, `venv`,
  `ProcessBuilder`, `getWordTimeStamps`, `whisper_aligner` returns nothing; the backend copy
  of the aligner and `backend/backend/requirements.txt` are deleted, and no image or script
  still references them.
- Cleanup: `VoiceService.synthesize` deletes the partial file on every failure branch, and
  `ReelService` deletes every registered artifact in a `finally` before returning, on the
  happy path and on a mid-loop failure (`ReelServiceTest` covers both).
- `ReelController` never returns `200` with `null`; error bodies are `{stage, message}` with
  `stage ∈ {dialogue, voice, reel}` and statuses `502/502/500`, matching design §7.
- `Voice` no longer shells out or deletes files; it reads `audioData` before the `finally`
  runs, so cleanup cannot truncate the response.
- AC 9: `WebConfig` allows only `http://localhost:5173`, no wildcard, `/api/**` mapping.
- AC 12: `backend/backend/build.gradle` and `frontend/package.json` have no diff; the only
  new direct pin in `voice_service/requirements.txt` is `openai-whisper==20240930`, and
  `tiktoken==0.8.0` plus the linux/x86-64 `triton==3.4.0` are whisper's own transitive
  requirements; `voice_service/Dockerfile` adds `ffmpeg`, the whisper pre-download, and the
  authorized CPU-torch/`PIP_CONSTRAINT` build change.
- `check.mjs`'s zero-test guard is untouched; only the dead `whisper_aligner.py` target was
  removed.
- Frontend: no new npm dependency, no stale import of the deleted `Quiz`/`Results`/`Video`,
  `nginx.conf` keeps the `/api` prefix (`proxy_pass` without a trailing path), and the port
  contract (`3000:80`, `8080:8080`, `8000:8000`) is intact.

## Verdict

**Approve.** Findings 1–8 are fixed and verified statically, each with the fix in the
right layer and no regression to the healthy paths (`npm run check` green with 9 tests,
`GET /`/`/health` healthy bodies byte-for-byte unchanged for `smoke`/`deploy`, valid WAVs
still written, `resolve` still resolves generated names, `ReelServiceTest` cleanup
assertions still hold). Findings 9–11 remain deferred nits, accepted as out of AC scope.

Remaining verification risk is unchanged and belongs to T1/T8, not to this diff: no
container ever ran `POST /synthesize`, so the strict `media_type`/RIFF gate in
`VoiceService` and the `503 degraded` health path are proven by code reading and unit
stubs only; AC 1/2/5/6/10 still need a live stack before they can be reported as passing.
