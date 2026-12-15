---
status: draft
owner: reviewer
depends_on: [spec.md]
---

# Review: tts-image-slimming

Reviewed the working tree against `spec.md` (AC 1-16), `design.md`, `tasks.md`,
`measurements.md`, `decision-tts-provider.md`, and the live image/stack. Docker is
running; the slim stack is healthy; AC 15 is still blocked by the missing
`OPENROUTER_TOKEN` and was **not** re-run.

The implementation itself is sound: the two-stage build is correct, no weights or
tooling reach the runtime, the bootstrap state machine behaves as designed, the
alignment swap preserves the `/synthesize` shape, and compose gives the daily
start it promised. What blocked approval was one acceptance criterion (AC 3) and
the records around it.

**Round 2 (2026-12-14): findings 1-6 and 10-12 are resolved and re-verified below.
Findings 7-9 are accepted as deferred nits, 13 is informational, 14 is answered
(AC 16 read collectively). Two new non-blocking nits were raised in round 2.
Final verdict: approve with nits.**

## Findings

### 1. High - AC 3 is not met, and the human approval the spec requires is not recorded

`docs/specs/tts-image-slimming/measurements.md:856-859` (with `spec.md:99-101`).

The shipped image is **2,988,254,699 B (2.99 GB)** on the AC's own command
(`docker image inspect -f '{{.Size}}'`, re-confirmed in this review). AC 3 says
`> 2.0 GB` "requires explicit human approval recorded in the feature folder
before the criterion is considered met". No such line exists anywhere in the
feature folder: `measurements.md:132-138` (section 1.4) explicitly ends with "This
needs a decision; T1 does not make it", and `:856-859` only restates the overrun.
The same section also substitutes a different metric - the 670 MB *compressed*
content size - for the AC's literal `inspect .Size`; that substitution is
reasonable engineering, but it is a change to the acceptance measurement, so it
is exactly what the approval gate exists for and cannot be self-granted.

Why it matters: this is the feature's headline numeric goal. Reporting it as
"inside the target for the number that is actually pulled" without a recorded
decision turns a gate into a footnote, and the verifier will have to either fail
AC 3 or pass it on no authority.

Minimal fix: add an explicit block to `measurements.md` section 7.7.3 (or a new
section 9) - "AC 3 overrun approved by <human> on <date>: 2.99 GB on
`inspect .Size`, 670 MB compressed; the accepted metric is ..." - or get the image
under 2.0 GB. Do not mark AC 3 as passing until one of those exists.

### 2. Medium - AC 3's per-dependency justification covers only the pruning candidates

`docs/specs/tts-image-slimming/measurements.md:633-654`, against `:87-108`.

AC 3 requires, for every large package the image still carries (~> 50 MB), its
size, *why it cannot be removed without breaking XTTS inference*, and *the
synthesis test that proved it*. Section 7.2 gives that for the eleven T4b
candidates (`Cython` 16 MB ... `typeguard` 340 KB) but not for the packages that
actually make up the 2.1 GB of site-packages: `torch` 722 MB,
`ctranslate2`+`.libs` 146 MB, `llvmlite` 129 MB, `scipy` 119 MB, `transformers`
115 MB, `av`+`.libs` 115 MB, `sympy` 80 MB, `onnxruntime` 58 MB. Their sizes
appear in 1.3/6.1 with no removal attempt and no failing import, which is the
"could not be bothered" case the spec names.

Minimal fix: extend 7.2 with one row per > 50 MB survivor (name, size, the
dependency that requires it, the uninstall/failing-import evidence, or "imported
by the inference path - `pip uninstall` -> `ModuleNotFoundError` at
`TTS.api`/`faster_whisper`"). Most of it is already implied by 7.1's `probe.py`;
it just needs to be written down.

### 3. Medium - `progress.md` is stale and contradicts `tasks.md`

`docs/specs/tts-image-slimming/progress.md:9-20`.

`tasks.md:34-36` says "Do not create `progress.md`", yet the file exists and is
frozen at T4: it reports T4 "doing"/"pending" and T4b-T9 "todo", while
`measurements.md` sections 6-8 record T4, T4b and T5 as done and T6/T7 as
delivered. Anyone opening the feature folder reads a status table that is false,
and T9's own audit step ("report anything unexpected even if it looks harmless")
misses it because `git status --short` collapses the untracked directory.

Minimal fix: delete the file before the feature commit (it is not in the T9
allowlist). If it must stay, correct it and record the deviation from
`tasks.md` in the same edit.

### 4. Medium - the whole feature folder is untracked, so none of the evidence is durable

`git status`: `?? docs/specs/tts-image-slimming/` (no `.gitignore` match -
`git check-ignore` exits 1).

Everything that justifies this feature's claims lives only in the working tree:
the measurements, the A/B acceptance (`measurements.md:379-400`), the decision
record, and - once it exists - the AC 3 approval from finding 1. A clean clone,
`git clean -xdf`, or a reviewer on another machine sees none of it, and T9's
allowlist expects these files to be committed.

Minimal fix: `git add docs/specs/tts-image-slimming` (after removing
`progress.md`) with the rest of the feature commit; do not rely on "it is on
disk".

### 5. Low - `align()` now forces `language="en"`, which changes non-English `words`

`voice_service/aligner.py:90-95` (line 92), and the record at
`measurements.md:877-879`.

Pre-change `openai-whisper` was called without a language and auto-detected it;
now `language="en"` is hard-coded. `SynthRequest` still accepts
`{"text": ..., "language": "de"}`, and `main.py:265` passes it through to XTTS, so
a non-English request now returns *English* transcripts of German audio as
`words` (measured and visible in 7.7.4: `"Hello,", "Darcy"`). That is a change in
`/synthesize` word semantics for a documented request field, not "the pre-existing
behaviour (T4's contract)" as 7.7.4 claims - the old code had no language pin at
all. The product path is unaffected (`VoiceService.synthesize(String text)` never
sends a language), which is why this is Low.

Minimal fix: either plumb the request language into `align(audio_path,
language=None)` and pass `text_input.language`, or correct 7.7.4 to state the
change and note the limitation next to the `/synthesize` contract in
`docs/PROJECT_MAP.md`.

### 6. Low - a request in the whisper-loading window waits instead of getting the designed 503

`voice_service/main.py:90-95`, `:98-104`, `:186`; recorded as a deviation at
`measurements.md:249-253`.

`_bootstrap` loads XTTS first and Whisper second, and `get_tts()` gates on XTTS
only. Between "XTTS ready" and "whisper loaded" (a ~141 MB checkpoint fetch on a
cold volume, ~10-35 s; ~1 s cached) a `/synthesize` passes `get_tts()`, takes
`_inference_lock`, and blocks inside `align()` on `aligner`'s `_whisper_lock` -
measured once at 6.5 s/200. `design.md` section 2 rule 1 asked for a fast 503
while models are loading; this window is the one place that does not hold. It is
a bounded wait, not a hang, and the same window existed in T2 - but T4 now owns
`aligner.py`, so the stated reason for leaving it ("that gate was not moved
here") no longer applies.

Minimal fix: in `_synthesize`, before `get_tts()`, raise 503 when
`not is_loaded() and load_error() is None`; or load Whisper first in
`_bootstrap` so the window is ~1 s instead of ~35 s.

### 7. Low - a cold first run has only ~2 minutes of slack inside `npm run deploy`'s health wait

`scripts/deploy.mjs:48-54` with `scripts/lib/net.mjs:30` (`timeoutMs = 300000`).

Before this feature the ~2 GB weight download happened inside the untimed
`docker compose up -d --build`. Now `up -d` returns in ~1 s and the download
happens behind a 300 s wait for `GET /` to contain `"healthy"`. Measured cold
cost is 148.3 s XTTS + the ~10-35 s Whisper fetch (sections 4, 6.5) ~ 3 minutes,
i.e. ~2 minutes of headroom; a slower link makes `deploy` fail on a *correct*
first run and print "Run `npm run rollback -- --yes` if this was a regression"
(`deploy.mjs:61`), which is the wrong advice for a first run. `smoke.mjs:19-21`
also FAILs while loading, because `GET /` is now 503 - expected, but only if the
operator knows it.

Minimal fix: pass a longer `timeoutMs` (e.g. 900000) for the TTS health probe.
`scripts/` is outside T9's allowlist, so either record it as a follow-up in
`docs/RELEASE.md` or fold the script change into a separate task - do not leave
the 5-minute claim in `RELEASE.md` richer than the code.

### 8. Low - `_xtts_cached()` reimplements Coqui's cache path and can read a truncated download as "cached"

`voice_service/main.py:41-66` (`_XTTS_FILES` at `:42`).

Two consequences, both marker-level rather than behavioural: (a) the check
duplicates `trainer.io.get_user_data_dir` plus the model directory name, so a
`coqui-tts` upgrade silently turns `xtts: downloading...` into a lie; (b)
`hash.md5` - which Coqui writes last and which `measurements.md` section 4
confirms lands in that directory - is not in `_XTTS_FILES`, so an interrupted
download that left a truncated `model.pth` plus the JSON files reports "cached",
logs no download line, and then fails in `TTS()` -> `/health` `degraded` until a
human deletes the volume. The "retry is restart" rule then does not restart.

Minimal fix: add `hash.md5` to `_XTTS_FILES` (and, if cheap, a size check on
`model.pth`), and add one comment line naming the library function the path
mirrors so the next upgrade re-checks it.

### 9. Low - the builder fetches torch twice, and the comment credits the wrong guard

`voice_service/Dockerfile:34-49`.

`pip wheel` resolves dependencies, so `torch`/`torchaudio` (transitive from
`coqui-tts`) are already built into `/wheels` under the `PIP_CONSTRAINT` pin; the
following `pip download torch==2.8.0+cpu torchaudio==2.8.0+cpu` is redundant on a
cold build (mitigated by the pip cache mount, so the cost is small). The comment
at `:34-37` says the filtered requirements file is what stops the resolver pulling
CUDA wheels - it is not; the `PIP_CONSTRAINT` at `:25-26` is, and the `nvidia`
assertion is the backstop. A future editor who drops the constraint believing the
filter protects them gets a red build rather than a subtle one, so this is
documentation, not a defect.

Minimal fix: fix the comment; drop the `pip download` line only if you re-verify
that a cold build still puts `torch-2.8.0+cpu-*.whl` in `/wheels`.

### 10. Low - `WHISPER_MODEL` is in the design's compose contract but not in compose

`compose.yaml:16-25`.

`design.md` section 6 lists `- WHISPER_MODEL=base.en`; compose omits it and relies
on `aligner.py:21`'s default. Behaviour is identical and `PROJECT_MAP.md:134`
honestly says "compose does not set it", so this is a contract/record mismatch
rather than a bug - but the alignment model is discoverable only from code.

Minimal fix: add `- WHISPER_MODEL=base.en` to the env block (it also makes a
`tiny.en` experiment a compose edit), or note the deliberate omission in
`measurements.md` section 8.

### 11. Nit - `PROJECT_MAP.md` prints a log marker that does not exist

`docs/PROJECT_MAP.md:61` writes `... -> Whisper loaded: ~2.5 min`, reading like the
`whisper model loaded:` marker that line `:68` correctly names. A grep against
the map for the first-run markers will miss.

Minimal fix: rewrite the sentence as `... -> whisper model loaded (~2.5 min
total, ~2.0 GB in the volume)`.

### 12. Nit - provider reporting is log-only

`voice_service/main.py:107-132`.

AC 11 accepts "`/health` (or the startup log)", so `xtts: ready in <s>` satisfies
it, and the decision record states the default is unchanged. Still, `/health`
carries `device` and `whisper` but no engine, so "the voice did not change
silently" cannot be checked without reading logs.

Minimal fix (optional; the backend reads only `words`/`audio_base64`, so the
contract is unaffected): add `"provider": "xtts_v2"` to the healthy body. If you
prefer the key set frozen, say so in the record instead.

### 13. Info - `voice_service/output.wav` remains tracked

`.gitignore:26` cannot untrack an already-tracked file; the file is unchanged by
this diff and is now excluded from the build context (`.dockerignore:4`). No
action in this feature - flagged only so it is not read as a new artifact by T9.

### 14. Question - AC 16 read per-document or collectively?

`AGENTS.md:18-21` documents the volume and the first-run download but not the
trimmed reference clip or the alignment-model choice; `docs/PROJECT_MAP.md:69-77`
covers all of it. If AC 16 is a collective "the three files together", it passes;
if it is "all three say all of it", `AGENTS.md` fails. Worth one sentence in
`verify.md` so the verifier does not have to invent the reading.

## Verified in this review

- **`npm run check`** - 4 PASS lines (`frontend lint`, `frontend build`, `backend
  test`, `python syntax`), `check passed.`, exit 0; backend reports **9 test(s),
  0 failure(s)**. `python -m compileall -q voice_service` exit 0.
- **AC 1 / AC 6 on the live image** (`petergriffin/tts-api:local` on this host):
  `inspect .Size` = 2,988,254,699 B; `command -v git gcc cc make g++` -> `none`;
  `/root/.cache/pip` -> `no-pip-cache`; `find /root /models -name '*.pt' -o -name
  '*.bin' ...` -> empty; `/wheels` absent; `/app` holds only
  `main.py aligner.py ref.wav requirements.txt`; site-packages 2.1 GB; the container
  starts and `/health` -> 200.
- **Dockerfile** - builder holds `build-essential` + the BuildKit pip cache mount
  and is discarded; runtime apt is `libsndfile1` only (no `ffmpeg`, `git`, or
  `curl`); the wheelhouse is `--mount=from=builder` (no 640 MB COPY layer);
  `gruut-lang-de/es/fr` are uninstalled in the *same* `RUN` as the install;
  `setuptools<81` and its `PIP_CONSTRAINT` are gone; `PIP_CONSTRAINT` is
  builder-scoped and does not leak into the runtime stage; no model pre-download
  step survives; `PYTHONDONTWRITEBYTECODE=1` matches the `.dockerignore`.
- **`requirements.txt`** - `-e git+...ccc75ae` -> `coqui-tts==0.27.1`; `triton`,
  `openai-whisper`, `tiktoken` out; `faster-whisper==1.2.1` + `ctranslate2`,
  `onnxruntime`, `av`, `flatbuffers` in; no unrelated pin moved.
- **`main.py`** - no import-time `TTS(...)`; `loading -> ready | failed` per model;
  `/health` 200 only when both are ready, 503 `loading` vs `degraded` chosen from
  `_xtts_state`/`load_error()`; `/synthesize` keys unchanged (`audio_base64,
  media_type, duration, words`); the no-text `GET /` body is unchanged when
  healthy; the stale-output sweep runs before the bootstrap thread; `Semaphore(1)`
  wraps inference only; `get_tts()` never waits.
- **`aligner.py`** - singleton + `threading.Lock` + cached `_whisper_error`;
  `base.en` -> `Systran/faster-whisper-base.en`, a `/` in the name = explicit repo
  id; `word.strip()`, empty/timing-less words skipped, `end <= start` dropped;
  exports `WHISPER_MODEL`, `WhisperUnavailable`, `is_loaded`, `load_error`,
  `get_whisper`, `align` unchanged; no caller of the removed `whisper_device()`
  remains.
- **`compose.yaml`** - `image:` + `build:`, `tts-models:/models` + the four env
  lines, `restart: unless-stopped`, healthcheck 30 s / 5 s / 3 /
  `start_period: 600s` with a stdlib-only probe, ports unchanged, and **no**
  `depends_on: condition: service_healthy` anywhere (backend keeps its plain
  `depends_on: [tts-api]`); `docker compose config -q` valid (only the
  pre-existing `version` and unset-token warnings).
- **AC 5** - `ref.wav` header read in this review: 1,152,078 B, 24.00 s, 1 channel,
  24 kHz; the human A/B acceptance is recorded at `measurements.md:379-400`; the
  trim window and the same-speaker / no-music evidence at `:281-311`.
- **AC 13** - `git diff --stat -- backend frontend` is empty; the changed files are
  exactly `AGENTS.md`, `compose.yaml`, `docs/PROJECT_MAP.md`, `docs/RELEASE.md`,
  `voice_service/{Dockerfile,aligner.py,main.py,ref.wav,requirements.txt}` plus the
  two new paths (`voice_service/.dockerignore`, `docs/specs/tts-image-slimming/`);
  one binary changed and it shrank (86,286,594 -> 1,152,078 B).
- **AC 15** - **not run** here: it needs `OPENROUTER_TOKEN`. It must stay
  `skipped` with its command in `verify.md`; nothing in this diff blocks it.
- **AC 2 / 4 / 7 measurements** - taken as recorded (`measurements.md` sections 2,
  4, 8); the cached `up -d` -> healthy 30-32 s is inside the 120 s bound, and the
  first run is recorded rather than asserted.

## Round 1 verdict (superseded)

**Request changes.** The code and compose changes were approvable as they stood -
the two-stage build, the bootstrap state machine, the faster-whisper swap and the
compose surface all do what the design says, and `npm run check` was green. What
blocked was the evidence layer: AC 3's 2.99 GB overrun had no recorded human
approval and only a partial per-dependency table (findings 1-2), and the feature
folder that should hold that approval was stale and untracked (findings 3-4).

## Round 2 - resolution of round 1 findings

Re-reviewed only the fixes and their blast radius, on the live slim stack
(container healthy, `petergriffin/tts-api:local` = 2,988,259,100 B).

| # | Round 1 finding | Status | Round 2 evidence |
|---|---|---|---|
| 1 | High - AC 3 unapproved | **Resolved** | `measurements.md:134-165` (section 1.4) records the human's decision on **2026-12-14** with both exact numbers: `2,988,254,699 B` on `docker image inspect -f '{{.Size}}'` / `670 MB` compressed, the accepted metric named, and "XTTS is kept". Section 7.7.3 (:889) and section 9.3 restate it. Re-measured today: 2,988,259,100 B, i.e. +401 B of new source lines inside the same approved 2.99 GB / 670 MB state. |
| 2 | Medium - justification table partial | **Resolved** | `measurements.md:930-979` (section 7.8): nine rows for every package over 50 MB in the *shipped* image - `torch` 722, `ctranslate2`+libs 146, `llvmlite` 129, `scipy` 119, `transformers` 115, `av`+libs 115, `sympy` 80, `onnxruntime` 58, `scikit-learn` 52 - each with Required-by, why it cannot go, the probe result and the failing import. Independently checked with `du -sk *` inside the image: exactly those nine are above 50 MB and `numpy` 46 MB is next, so no survivor is missing from the table. |
| 3 | Medium - stale `progress.md` | **Resolved** | `progress.md:1-19` is now `status: done`, T1-T9 final (AC 3 accepted, AC 15 skipped), and `:9-14` records the deviation from `tasks.md:34-36` explicitly (the human chose keep-and-correct). It no longer contradicts `measurements.md` sections 6-9. |
| 4 | Medium - folder untracked | **Open by design (git step)** | Still `?? docs/specs/tts-image-slimming/`; recorded at `measurements.md:1218-1220` as a commit-time step, not a code defect. Must be staged with `voice_service/.dockerignore` when the feature is committed. |
| 5 | Low - `language` ignored | **Resolved, limitation recorded** | `aligner.py:80-100`: `align(audio_path, language=None)` passes `language or None`; `main.py:219` passes the request language. Live German request returns the unchanged four-key body; `words` stay English because `base.en` is English-only - the override is logged and documented at `measurements.md:1158-1170` and `PROJECT_MAP.md:75-79`. No `/synthesize` contract change. |
| 6 | Low - whisper-loading window | **Resolved** | `main.py:197-200` raises the designed 503 before `get_tts()` and before `_inference_lock`. Independently re-run in a throwaway container of the shipped image: `loading` -> 503 `models are still loading` in **0.0000 s**; `failed` -> 503 `whisper unavailable: simulated load failure` in **0.0000 s**. |
| 10 | Low - `WHISPER_MODEL` not in compose | **Resolved** | `compose.yaml:29-32` adds `WHISPER_MODEL=base.en`; `docker compose config` renders `WHISPER_MODEL: base.en`. |
| 11 | Nit - invented marker | **Resolved** | `PROJECT_MAP.md:64` and `:71` now print `whisper model loaded:`; `provider` and the language limitation are documented at `:41-43` and `:73-79`. |
| 12 | Nit - provider log-only | **Resolved** | `main.py:118-124` and `:131-139` add `provider: "xtts_v2"` to the healthy **and** the 503 bodies. Live: `{"status":"healthy","provider":"xtts_v2","device":"cpu","whisper":"base.en"}`. `GET /` keeps `{"message": ..., "status": "healthy"}`, so `smoke.mjs`/`deploy.mjs` greps still pass. |

## Round 2 findings (none blocking)

### R2-1. Low - `docs/RELEASE.md` still quotes the pre-fix `/health` body

`docs/RELEASE.md:49`.

The verification line says `GET /health` returns
`{"status": "healthy", "device": "cpu", "whisper": "base.en"}`. The service now
also returns `provider`, so the quoted literal is stale; AC 16 is the
"docs match reality" criterion and this is the one place round 1's doc sweep
did not follow the fix.

Minimal fix: add `"provider": "xtts_v2",` to that quoted body (docs only).

### R2-2. Nit - `design.md`'s `/health` key list is now stale by one key

`docs/specs/tts-image-slimming/design.md:484` still lists `/health` as
`{"status", "device", "whisper"}`. `tasks.md` forbids editing `design.md`, so
this cannot be fixed in place; record the one-key addition as a deviation in
`verify.md` so it is not later read as an undocumented contract change.

### R2-3. Nit - "both models failed" now reports the Whisper reason first

`voice_service/main.py:197-200`. When XTTS *and* Whisper both failed, the client's
503 `detail` names Whisper, while `/health` still lists both reasons. Cosmetic:
the backend maps any non-2xx to `502 stage:"voice"` and `/health` carries the
full picture.

## Round 2 verification (commands run in this round)

- **`npm run check`** -> 4 PASS (`frontend lint`, `frontend build`,
  `backend test` **9 test(s), 0 failure(s)**, `python syntax`), `check passed.`,
  exit 0.
- **`GET /health`** -> 200 in 3.6 ms, `{"status":"healthy","provider":"xtts_v2",
  "device":"cpu","whisper":"base.en"}`; **`GET /`** -> `{"message": "TTS API is
  running", "status": "healthy"}` (shape unchanged).
- **`POST /synthesize` (English)** -> 200, 8.52 s,
  `keys=audio_base64,media_type,duration,words head=RIFF mt=audio/wav dur=3.147
  words=5 [Question|1.|What|is|photosynthesis?] OK` (all `start < end`, stripped).
- **`POST /synthesize` (`language=de`)** -> 200,
  `dur=3.243 words=5 [Hello,|does|ist|and|test.] OK` - English transcript of
  German audio, i.e. the documented `base.en` limitation, contract unchanged.
- **Whisper gate probe** (throwaway container of the shipped image, XTTS stubbed
  ready): both unloaded states raise 503 in **0.0000 s**; the 503 body also
  carries `provider`.
- **`docker compose config`** -> `WHISPER_MODEL: base.en`, `TTS_HOME`, `HF_HOME`,
  `XDG_CACHE_HOME`, `COQUI_TOS_AGREED: "1"`, `restart: unless-stopped`,
  `start_period: 10m0s`, volume `peter-griffin_tts-models`.
- **Image / stack** -> `inspect .Size` = 2,988,259,100 B (+401 B of new source on
  the approved state); `docker compose ps` -> tts-api `Up 4 minutes (healthy)`.
- **Site-packages audit** -> `du -sk *` returns exactly the nine packages in
  section 7.8 above 50 MB, in the recorded order.
- **Diff surface** -> `git status --porcelain` shows the same nine modified files
  and the same two untracked paths; no backend/frontend change, no new artefact,
  no commit.

## Accepted deferrals

Recorded at `measurements.md:1222-1234`, unchanged in severity from round 1:
finding 7 (`scripts/deploy.mjs`'s 300 s health wait on a cold first run), finding
8 (`_xtts_cached()` mirrors Coqui's cache path and omits `hash.md5`), finding 9
(the builder's redundant `pip download torch==2.8.0+cpu` and the comment that
credits the requirements filter instead of `PIP_CONSTRAINT`), plus the newly
measured `onnxruntime` 58 MB layer prune. Finding 13 (`voice_service/output.wav`
still tracked) is informational.

## Final verdict

**Approve with nits.** AC 3 now carries the human's explicit, dated approval with
both exact numbers and a complete justification for every package over 50 MB; the
fast-503 gate, the `language` pass-through, the `provider` field and
`WHISPER_MODEL` are implemented and independently re-verified on the live stack;
`progress.md` no longer contradicts `tasks.md`. What remains is one stale JSON
literal in `RELEASE.md` (R2-1, one line), two record notes (R2-2, R2-3) and the
accepted deferrals - none of which block merge. AC 15 must still be recorded as
`skipped` (no `OPENROUTER_TOKEN`), and the untracked feature folder plus
`voice_service/.dockerignore` must be committed with the feature.
