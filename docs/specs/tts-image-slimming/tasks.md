---
status: draft
owner: planner
depends_on: [design.md]
---

# Tasks: tts-image-slimming

One task at a time, in order. Each task is independently reviewable and must
leave `npm run check` green (and `python -m compileall -q voice_service` clean)
before the next one starts.

## Ground rules for every task

- **No** commits, pushes, merges, deploys, tags, or history rewrites.
- **No** edits to `spec.md` or `design.md`. If a task reveals a contradiction,
  stop and report it.
- **No** edits to `backend/` or `frontend/` (spec AC 13). If an implementation
  appears to need one, stop: the design says it does not.
- **No** new dependency beyond the approved set in `voice_service/requirements.txt`:
  replace the editable `-e git+…coqui-ai-TTS@ccc75ae` pin with `coqui-tts==0.27.1`;
  remove the `triton` pin; replace `openai-whisper` + `tiktoken` with
  `faster-whisper` and its transitive pins (`ctranslate2`, `onnxruntime`, `av`,
  …). Every other line stays at its current pin unless T4b proves a removal.
  No frontend or Java dependency may change.
- Never edit `.env*`, `voice_storage/` contents, `node_modules/`, `build/`,
  `dist/`, or `voice_service/output/`.
- The only binary allowed to change is `voice_service/ref.wav` (T3). Never commit
  WAV/MP3 artifacts, model caches, or scratch Dockerfiles.
- Model weights, images, and containers are **never** passed as verified because
  a command "would" work. When Docker, a model download, a hosted-provider key,
  or a browser step is unavailable, record the exact command and the reason it
  was skipped. A skip is not a pass.
- Evidence goes in the task report and, where a table is required, in
  `docs/specs/tts-image-slimming/measurements.md`. Do not create `progress.md`;
  `verify.md` belongs to the verifier.
- Commands below are written for a POSIX shell. On this Windows checkout run them
  in Git Bash/WSL or translate them; PowerShell's `Get-Content`/`Invoke-WebRequest`
  are acceptable equivalents as long as the asserted output is the same.

## Recorder file

`docs/specs/tts-image-slimming/measurements.md` is created by T1 and appended to
by T1–T4b. It holds three tables: build/image size before and after, model-volume
and startup timings, and the alignment + per-dependency justification tables.
Every number cites the command that produced it; anything unmeasurable is
`not measured — <command> — <reason>`.

---

## T1 — Build architecture: two stages, wheelhouse, no git in the runtime

**Advances:** AC 1, AC 3 (first measurement), AC 6, AC 7, AC 14 (baseline).

**Files**

| File | Change |
|---|---|
| `voice_service/requirements.txt` | Replace the `-e git+https://github.com/idiap/coqui-ai-TTS@ccc75ae…#egg=coqui_tts` line with `coqui-tts==0.27.1`. Change nothing else. Keep `coqui-tts-trainer==0.3.1` (0.27.1 requires `<0.4,>=0.3`), `transformers==4.56.1`, `torch==2.8.0`, `torchaudio==2.8.0`. |
| `voice_service/Dockerfile` | Rewrite as two stages. **Builder:** `python:3.11-slim`; `apt-get install build-essential` (compilers only here); `pip install --no-cache-dir --extra-index-url https://download.pytorch.org/whl/cpu torch==2.8.0+cpu torchaudio==2.8.0+cpu`; `pip wheel --wheel-dir /wheels -r requirements.txt` with a BuildKit cache mount on `/root/.cache/pip`. **Runtime:** `python:3.11-slim`; `apt-get install libsndfile1 ffmpeg` only (drop `git`, drop `curl`); `COPY --from=builder /wheels /wheels`; `pip install --no-cache-dir --no-index --find-links=/wheels -r requirements.txt`; `rm -rf /wheels`; `COPY main.py aligner.py ref.wav`; `ENV PYTHONUNBUFFERED=1 PYTHONDONTWRITEBYTECODE=1`; `EXPOSE 8000`; `CMD ["uvicorn","main:app","--host","0.0.0.0","--port","8000"]`. Delete both model pre-download `RUN` blocks (XTTS and Whisper). Delete the `TTS_CACHE_DIR` env (superseded by T2's `TTS_HOME`/`HF_HOME`/`XDG_CACHE_HOME`). |
| `voice_service/.dockerignore` | **New.** `__pycache__/`, `*.pyc`, `output/`, `output.wav`, `.git/`, `.env*`, `.venv/`, `.tts_cache/`, `*.log`, `Dockerfile`, `.dockerignore`. Must not exclude `main.py`, `aligner.py`, `ref.wav`, `requirements.txt`. |
| `docs/specs/tts-image-slimming/measurements.md` | **New.** Image-size table with a baseline row (see below). |

**Change details**

- Keep the `setuptools<81` PIP_CONSTRAINT for now: `openai-whisper` is still in
  the requirements until T4, and its sdist needs it.
- The CPU torch pre-install must stay before the requirements install so the
  resolver sees `torch==2.8.0` satisfied by `2.8.0+cpu` and does not pull the
  CUDA wheels.
- Baseline: the pre-change image cannot be built here. Record
  `baseline: estimated` = sum of `docker history` layer sizes from the furthest
  successful build attempt *plus* the documented weight sizes (XTTS ≈1.87 GB,
  Whisper base ≈145 MB, `ref.wav` 86,286,594 B), and label it **estimated**.
  Never present it as measured (spec AC 3, Verification limits).
- Do not tag with a registry-looking name yet; T5 adds `petergriffin/tts-api:local`
  in compose. Local tag for this task: `pg-tts:local`.

**Verify**

```
python -m compileall -q voice_service                              # exit 0, no output
npm run check                                                      # 4 PASS lines, "check passed.", exit 0

docker build --progress=plain -t pg-tts:local voice_service         # ends "exporting to image" / DONE
docker image inspect -f '{{.Size}}' pg-tts:local                    # record bytes; target <= 1.5e9

# no weight download during build
docker build --progress=plain -t pg-tts:local voice_service 2>&1 | grep -Ei 'xtts|whisper|huggingface|snapshot_download' || echo "no download lines"

# no weights in the image (the accepted, narrowed check)
docker run --rm --entrypoint sh pg-tts:local -c "find /root /models -name 'model.pth' -o -name '*.pt' -o -name '*.bin' -o -name 'model.bin' 2>/dev/null"   # no output
docker run --rm --entrypoint sh pg-tts:local -c "du -sh /root/.cache 2>/dev/null || echo 'no /root/.cache'"   # "no /root/.cache" or a few MB

# no git, no compilers, no pip cache in the runtime stage
docker run --rm --entrypoint sh pg-tts:local -c 'command -v git gcc cc make g++ || echo none'   # none
docker run --rm --entrypoint sh pg-tts:local -c 'ls /root/.cache/pip 2>/dev/null || echo "no pip cache"'
docker history --no-trunc pg-tts:local | grep -Ei 'apt-get install.*git' || echo "no git layer"
```

**Done when:** the build succeeds on this 16 GB machine (or is reported skipped
with the exact failing output), image size is recorded, the no-weights and
no-tooling commands produce the expected empty/`none` output, context transfer is
small, `npm run check` is green, and the one synthesis check from T1's own
container run — `docker compose up -d` (T2's volume makes this cheap) then a
`POST /synthesize` — either passes or is recorded as skipped. **Replacing the
VCS pin is not "done" on a green build alone: the HTTP synthesis path must work
with `coqui-tts==0.27.1`, or the fallback in the design (non-editable
`git+sha` in the builder) is used and the reason recorded.**

---

## T2 — Model volume and non-blocking startup

**Advances:** AC 2, AC 4 (loading-state half), AC 11 (provider reporting).

**Files**

| File | Change |
|---|---|
| `voice_service/main.py` | Move `TTS(...)` out of import time (currently line 38) into a `_bootstrap()` function run in a daemon thread from the startup handler. Add state: `loading` → `ready` | `failed` for XTTS and Whisper independently. `_health_body()` returns 200 only when both are ready; otherwise 503 with `status: "loading"` or `"degraded"` and a `detail`. `get_tts()` raises 503 while loading/failed and never blocks. Keep the inference semaphore around inference only. Log one grep-able line per transition (`xtts: downloading…`, `xtts: ready in <s>`, and the existing `whisper model loaded: <name> (<device>)`). Keep the stale-output sweep at startup, ahead of the bootstrap thread. Keep every endpoint and response shape exactly as it is. |
| `compose.yaml` | Add a named volume `tts-models` mounted at `/models` on `tts-api`, and env `TTS_HOME=/models`, `HF_HOME=/models/hf`, `XDG_CACHE_HOME=/models/cache`, `COQUI_TOS_AGREED=1`. Keep `./output:/app/output` and the port. Add a top-level `volumes:` block. Nothing else yet (T5 owns image/restart/healthcheck). |
| `docs/specs/tts-image-slimming/measurements.md` | Append the volume/startup table (first-run download time, cached startup time, `/health` response time while loading). |

**Change details**

- `COQUI_TOS_AGREED=1` replaces the removed `echo "y" |` pipe; without it XTTS v2
  (`tos_required: true`) calls `input()` and blocks forever in a container.
- XTTS v2 is a Hub model (`repo_id: tts-hub/XTTS-v2`), so its weights land in
  `$HF_HOME`, not `$TTS_HOME`. `$TTS_HOME` still gets `tos_agreed.txt` and any
  non-Hub model. Whisper caches under `$XDG_CACHE_HOME` (openai) or `$HF_HOME`
  (faster-whisper after T4) — the single volume must cover both.
- Retry is "restart the container"; no in-process download retry loop.
- While loading, `POST /synthesize` and `GET /?text=` must answer 503 **fast**
  (< 2 s), not queue behind the bootstrap.

**Verify**

```
python -m compileall -q voice_service          # exit 0
npm run check                                  # green

docker compose up -d
docker compose logs -f tts-api                 # expect "xtts: downloading…" then "xtts: ready in <s>"
curl -s -o /dev/null -w '%{http_code} %{time_total}\n' http://localhost:8000/health   # during load: 503 with time_total < 2
curl -s http://localhost:8000/health           # once ready: {"status":"healthy","device":"cpu","whisper":"..."} 200

docker volume ls | grep tts-models             # volume exists
docker run --rm -v <project>_tts-models:/m alpine du -sh /m     # multi-GB after first run

docker compose restart tts-api
docker compose logs --since 5m tts-api | grep -ci 'downloading' # 0
curl -s -o /dev/null -w '%{http_code}\n' http://localhost:8000/health   # 200

docker compose down
docker compose up -d
docker compose logs --since 2m tts-api | grep -ci 'downloading' # 0, health 200 from cache
```

If Docker or the ~2 GB download is unavailable, report **skipped** with the
command and the failure text. Do not claim AC 2.

**Done when:** compileall and `npm run check` pass; the two-start sequence above
is either recorded verbatim (first run downloads, second does not, `down`/`up`
keeps the volume) or explicitly skipped with its commands. `/health` answers
promptly in all three states.

---

## T3 — Trim `ref.wav` (voice-preserving)

**Advances:** AC 5, AC 3 (context and image size), AC 1.

**Files**

| File | Change |
|---|---|
| `voice_service/ref.wav` | **Replace** with a 20–30 s mono 24 kHz 16-bit PCM clip cut from the existing recording (same speaker, continuous speech). Target ≈1.15 MB. |
| `docs/specs/tts-image-slimming/measurements.md` | Append the trim record: exact `<start>`, `<length>`, the command, before/after byte size and duration, and the A/B status (`pending human review`). |

**Change details**

- Do not read the output path and input path from the same file. Write to a temp
  file, verify it, then move it over `voice_service/ref.wav`.
- Choose the window by listening and/or a silence scan: no music, no laughter-only
  stretch, no leading breath/level ramp, no long internal pause.
- Probe a few candidate offsets (e.g. 0–20 s in, 60 s apart), synthesize the same
  fixed sentence with each, and keep the one that sounds most like the current
  reel. This is the human-facing part of AC 5; the agent prepares the candidates
  and records them, the human accepts one.
- A/B material is not committed: recover the original with
  `git show d1f6c8b:voice_service/ref.wav > /tmp/ref.orig.wav`, render the same
  sentence against both files into `voice_service/output/` (gitignored) or
  `$TMPDIR`, and record only paths, checksums, and the verdict.

**Verify**

```
ffmpeg -y -ss <start> -t 24 -i voice_service/ref.wav \
  -ac 1 -ar 24000 -c:a pcm_s16le -map_metadata -1 /tmp/ref.trim.wav
mv /tmp/ref.trim.wav voice_service/ref.wav          # PowerShell: Move-Item -Force

ls -l voice_service/ref.wav                          # < 10,000,000 bytes (expect ~1.15 MB)
node -e "const b=require('fs').readFileSync('voice_service/ref.wav');const r=b.readUInt32LE(24),ch=b.readUInt16LE(22);console.log('bytes',b.length,'sec',((b.length-44)/(r*ch*2)).toFixed(2),'ch',ch,'rate',r)"
                                                     # sec between 20 and 30, ch 1, rate 24000
npm run check                                        # green
```

If the container can run, one `POST /synthesize` with a fixed sentence must
return 200 with non-empty `words`; if not, record the command as skipped.

**Done when:** size/duration/format assertions pass, the trim parameters and
command are recorded, and the A/B is marked `pending human review` with the two
file paths. Do not mark the fidelity half as passed.

---

## T4 — Alignment: drop `triton`, swap to `faster-whisper`

**Advances:** AC 8, AC 9, AC 6 (size), AC 1 (build stays weight-free).

**Files**

| File | Change |
|---|---|
| `voice_service/requirements.txt` | Remove `triton==3.4.0 ; sys_platform == …`. Replace `openai-whisper==20240930` and `tiktoken==0.8.0` with `faster-whisper==1.2.1` plus its transitive pins (`ctranslate2`, `onnxruntime`, `av`, and any others the install log shows), fully pinned like the rest of the file. Remove the now-unused `setuptools<81` machinery if the build no longer needs it. |
| `voice_service/aligner.py` | Use `faster_whisper.WhisperModel` with `device="cpu"`, `compute_type="int8"`. Keep the module-level singleton + `threading.Lock` + cached failure. Keep the exported names `WHISPER_MODEL`, `WhisperUnavailable`, `is_loaded()`, `load_error()`, `get_whisper()`, `align()`. `WHISPER_MODEL` defaults to `base.en`; a bare `base.en`/`tiny.en` maps to `Systran/faster-whisper-<name>`, anything with `/` is an explicit repo id. `align()` keeps returning `[{"word","start","end"}]` with `word.strip()`, dropping empties and any entry where `end <= start`. |
| `voice_service/Dockerfile` | Only if needed: drop the `setuptools<81` constraint file from the builder step (T4 owns that line now). No new system packages unless a measurement proves one is required. |
| `docs/specs/tts-image-slimming/measurements.md` | Append the alignment measurement table (image size, idle RAM, RAM while aligning, per-line time mean/max for `base.en` and `tiny.en`, model size on disk) plus the chosen default and a one-line reason. |

**Change details**

- Do **not** change `/synthesize`, `/health`'s key set, `main.py`'s call sites, or
  the `words` semantics. The backend and frontend are untouched.
- `main.py` still imports the same names from `aligner`; if a rename is truly
  unavoidable, it must be reflected in `main.py` and nowhere else.
- Alignment latency reported must come from timed runs (5 fixed sentences × 3),
  not from a single feeling.
- If `faster-whisper` cannot be installed or its accuracy on the five sentences is
  worse than `base`, revert the swap in this same task, keep the `triton` removal,
  and record the reason in the measurements table. AC 8 is then satisfied by
  "triton removed, alignment unchanged".

**Verify**

```
python -m compileall -q voice_service                          # exit 0
npm run check                                                  # green
docker build -t pg-tts:local voice_service                     # succeeds
docker run --rm pg-tts:local pip show openai-whisper           # "WARNING: Package(s) not found"
docker run --rm pg-tts:local pip show triton                   # not found
docker run --rm pg-tts:local pip show faster-whisper           # present, 1.2.1

docker compose up -d
docker compose logs tts-api | grep -c "whisper model loaded"   # exactly 1, names base.en
curl -s -X POST http://localhost:8000/synthesize -H 'Content-Type: application/json' \
  -d '{"text":"Question one, what is photosynthesis?"}' \
  | node -e "let s='';process.stdin.on('data',d=>s+=d).on('end',()=>{const j=JSON.parse(s);const b=Buffer.from(j.audio_base64,'base64');const w=j.words;const ok=w.length>0&&w.every(x=>x.start<x.end&&x.word===x.word.trim()&&x.word.length>0);console.log(b.subarray(0,4).toString(),j.media_type,w.length,ok?'OK':'BAD');process.exit(ok?0:1)})"
                                                               # RIFF audio/wav <n> OK, exit 0
```

If Docker is unavailable, run the `node -e` assertion against a saved JSON body
from a previous run only to validate the assertion itself, and report the live
half skipped.

**Done when:** the unit-level checks (compileall/check/build) pass, the live
assertion passes or is skipped with the command, both packages are proven
present/absent, and the measurement table is filled or marked not measured.

---

## T4b — Dependency pruning, proven by test

**Advances:** AC 3 (per-dependency justification), AC 6.

**Files**

| File | Change |
|---|---|
| `voice_service/requirements.txt` | Remove **only** lines whose removal survived a synthesis run. Expected candidates in this order: `Cython` (build-time), `scikit-learn`, `gruut-lang-de/es/fr`, `audioread`/`soxr`/`pooch`/`docopt`/`jsonlines`/`typeguard`. Keep `matplotlib`, `librosa`, `numba`, `scipy`, `soundfile`, `transformers`, `huggingface-hub`, and the whole `coqui-tts-trainer` chain (`tensorboard` et al. are required at import time by `TTS.utils.manage`). |
| `docs/specs/tts-image-slimming/measurements.md` | Append the per-dependency table: package, size removed or kept, the test that decided it, and the failing import/traceback for anything kept. |

**Change details**

- Method: in a scratch runtime (`docker run --rm -it pg-tts:local sh`), or a
  scratch stage, `pip uninstall -y <pkg>` then run the fixed-sentence synthesis
  **and** an alignment run. Only a passing run authorizes deleting the line from
  `requirements.txt`. Record the traceback for every rejection.
- Do not delete a line on reasoning alone. "Likely unused" is not evidence.
- This task may legitimately end with **nothing removed** beyond what T4 already
  did. That is a valid result, not a failure — but then the AC 3 table must say
  so per package.

**Verify**

```
python -m compileall -q voice_service
npm run check
docker build -t pg-tts:local voice_service
docker image inspect -f '{{.Size}}' pg-tts:local          # record; compare to T1's number
docker compose up -d && <the T4 synth assertion>          # still RIFF … OK
```

**Done when:** every removal is backed by a passing test, every kept large
package has a recorded reason, and image size is re-measured after the prunes.

---

## T5 — Daily startup: compose surface

**Advances:** AC 4, AC 2 (`down`/`up` proof), AC 13 (compose-only change).

**Files**

| File | Change |
|---|---|
| `compose.yaml` | On `tts-api`: `image: petergriffin/tts-api:local` alongside the existing `build:`; `restart: unless-stopped`; a `healthcheck` with `test: ["CMD","python","-c","import urllib.request; urllib.request.urlopen('http://127.0.0.1:8000/health', timeout=4)"]`, `interval: 30s`, `timeout: 5s`, `retries: 3`, `start_period: 600s`. Keep ports, the `tts-models` volume, env, and `./output`. Do **not** add `depends_on: condition: service_healthy` anywhere. |
| `docs/specs/tts-image-slimming/measurements.md` | Append the daily-start timings (cached `up -d` → healthy, first-run → healthy) and the `down -v` warning. |

**Change details**

- `image:` + `build:` is what makes `docker compose up -d` reuse an existing image
  instead of rebuilding. Rebuilds stay explicit (`--build`, or `npm run deploy`).
- `start_period: 600s` exists so a many-minute first download is *starting*, not
  *unhealthy*. Compose does not restart on unhealthy, so this is cosmetic but it
  keeps `docker compose ps` honest.
- Healthcheck uses stdlib only; `curl` was removed from the image in T1.

**Verify**

```
docker compose config -q                                   # exit 0
docker compose build tts-api                               # one explicit build
time docker compose up -d                                  # output has no "Building"; finishes in seconds
docker compose ps                                          # tts-api "running (healthy)" once models are cached
docker compose down
time docker compose up -d                                  # still no build; health 200 within 120 s
docker compose logs --since 3m tts-api | grep -ci downloading   # 0
```

**Done when:** the two timed `up -d` runs show no build step and a bounded
startup, `ps` reports healthy, and `config -q` passes — or the whole block is
reported skipped with the commands.

---

## T6 — Phase 3 decision gate (measure, do not implement)

**Advances:** AC 10, AC 11, AC 12.

**Files**

| File | Change |
|---|---|
| `docs/specs/tts-image-slimming/decision-tts-provider.md` | **New.** Method + commands, the five fixed sentences, the comparison table (image size, idle/peak RAM, startup-to-healthy, per-line latency mean/max, on-disk model size, human fidelity rating), a Licensing section (XTTS/Coqui CPML non-commercial; Piper engine permissive but per-voice model-card terms; hosted provider ToS + user text leaving the machine), **one recommendation**, and the follow-up boundary (`tts-provider-swap` if the recommendation is not XTTS). |
| `.deploy/scratch/` (untracked) | Scratch Piper Dockerfile/script and any hosted-provider probe. `.deploy/` is gitignored; verify with `git status --porcelain` that nothing escapes. |

**Change details**

- **No product code changes.** `voice_service/main.py`, the Dockerfile, compose,
  and both other services stay exactly as T1–T5 left them. The default provider
  after T6 is still XTTS v2 with the trimmed clip (AC 11).
- Piper: `piper-tts` + `onnxruntime` + one public voice in a scratch image; same
  five sentences.
- Hosted: one documented provider, key from the human via env. No key ⇒ the row
  is **not measured** with the command that would have been run. Do not invent
  numbers, prices, or quality scores.
- Fidelity is a human rating on a stated 1–5 scale with blind A/B audio in the
  untracked scratch dir. The agent prepares the files and the rubric; it does not
  rate the voice itself.
- Licensing ends with the human's decision or `pending`. The record must not
  conclude on the human's behalf.

**Verify**

```
git status --porcelain | grep -Ei 'piper|scratch|decision' || echo "no scratch artifacts tracked"
grep -c "not measured" docs/specs/tts-image-slimming/decision-tts-provider.md   # allowed; every one has a reason
grep -Ei 'recommendation|follow-up|CPML|licence|license' docs/specs/tts-image-slimming/decision-tts-provider.md
git diff --stat -- voice_service compose.yaml                                  # empty: nothing implemented
```

**Done when:** the record exists with the table, licensing, one recommendation,
and the follow-up boundary; the default provider is provably unchanged; scratch
artifacts are untracked. **This task is a gate.** Ending with `not measured` rows
for Piper or hosted TTS (missing key, no tooling, no Docker) is an acceptable
outcome when each row carries its command and reason; a record with silent blanks
or no recommendation is not.

---

## T7 — Documentation matches the new reality

**Advances:** AC 16.

**Files**

| File | Change |
|---|---|
| `AGENTS.md` | Stack/Commands: `docker compose up -d` reuses the built image (no rebuild); first run downloads models into a volume. Destructive list: add `docker compose down -v` (deletes the model volume, forces a ~2 GB re-download). Keep the file short — `npm run doctor` checks its length. |
| `docs/PROJECT_MAP.md` | TTS service: models live in the `tts-models` volume (`TTS_HOME`/`HF_HOME`/`XDG_CACHE_HOME`, `COQUI_TOS_AGREED=1`), first-run download, background bootstrap and the `loading`/`ready`/`failed` `/health` states, `WHISPER_MODEL` default `base.en` (faster-whisper), trimmed `ref.wav`, build does not download weights. Environment table: add the volume paths and `COQUI_TOS_AGREED`. Gotchas: replace the "first `tts-api` image build downloads weights" bullet with the volume behaviour; add "`down -v` is destructive". |
| `docs/RELEASE.md` | Preconditions/steps: first run downloads models (allow time, health reports `loading`); `npm run deploy` rebuilds, `up -d` does not; verification step for `/health` and the volume; rollback note that `down -v` loses the cache. |

**Change details**

- Every statement must match what T1–T6 actually observed. No aspirational docs.
- If a claim in the design did not survive implementation (e.g. `coqui-tts==0.27.1`
  needed the `git+sha` fallback), the docs state the implemented reality.

**Verify**

```
npm run doctor                     # 0 error(s); no new warnings beyond the pre-existing media one
npm run check                      # green
grep -n "down -v" AGENTS.md docs/RELEASE.md
grep -n -Ei "volume|loading|base.en|ref.wav" docs/PROJECT_MAP.md
```

**Done when:** the three files describe the observed system, `doctor` reports no
new error, and `check` is green.

---

## T8 — Full verification of AC 1–16

**Advances:** all criteria; closes the `deployment-readiness` criteria this
feature unblocks.

**Files**

| File | Change |
|---|---|
| none | Read-only. Evidence goes in the task report; the verifier owns `verify.md`. |

**Change details**

- Walk AC 1–16 in order, running the exact command each AC names (AC 1 uses the
  **narrowed** `/root` + `/models` check — do not substitute a `/` scan).
- Re-run the `deployment-readiness` criteria this feature was blocking: its AC 1,
  2, 5, 6, 10 and AC 8's playback half. Record them as newly observed, not as
  inherited.
- Re-measure the image size and startup time last, after all tasks landed, so the
  numbers describe the shipped state.
- Anything that cannot run (no Docker daemon, no `OPENROUTER_TOKEN`, no model
  download, no browser) is **skipped** with the exact command and the failure
  text. No criterion is called passing without output.

**Verify**

```
npm run check
python -m compileall -q voice_service
docker compose config -q
docker image inspect -f '{{.Size}}' petergriffin/tts-api:local
docker compose up -d && docker compose ps
curl -s http://localhost:8000/health
curl -s -X POST http://localhost:8000/synthesize -H 'Content-Type: application/json' -d '{"text":"Hello there."}' | <node assertion>
curl -s -X POST http://localhost:3000/api/v1/reel/generate_reel -H 'Content-Type: application/json' -d '{"promptContent":"Photosynthesis converts light into chemical energy."}' -o reel.json -w '%{http_code}\n'
node -e "const r=require('./reel.json');const el=(r.videoData?.sequence?.sequenceElements||[]).filter(e=>e.content?.wordSeqence?.wordSequenceElements?.length);if(!r.dialogues?.length||!el.length)process.exit(1);const w=el.flatMap(e=>e.content.wordSeqence.wordSequenceElements);if(!w.every(x=>typeof x.start==='number'&&typeof x.end==='number'&&x.start<x.end))process.exit(1);console.log('ok',r.dialogues.length,w.length)"
```

**Done when:** every AC has a status (`pass` with output, or `skipped` with
command + reason), the image size and startup numbers are the final ones, and the
`deployment-readiness` blocked criteria are re-evaluated against live output.

---

## T9 — Diff audit

**Advances:** AC 13, AC 3, AC 5, AC 1.

**Files**

| File | Change |
|---|---|
| none | Read-only. |

**Change details**

- Allowlist: `voice_service/{Dockerfile,requirements.txt,main.py,aligner.py,ref.wav,.dockerignore}`,
  `compose.yaml`, `AGENTS.md`, `docs/PROJECT_MAP.md`, `docs/RELEASE.md`,
  `docs/specs/tts-image-slimming/*`. Nothing else.
- Must be **empty**: `git diff --stat -- backend frontend`,
  `git diff --stat -- package.json frontend/package.json backend/backend/build.gradle`.
- Must be **absent from git**: `voice_service/output/`, `.deploy/scratch/`,
  `__pycache__/`, any new `*.wav`/`*.mp3`, model caches.
- Binary changes: exactly one, `voice_service/ref.wav`, and it must be smaller
  than the old one. Use `git diff --stat` and `git status --porcelain`.
- Dependencies: enumerate every added/removed line in
  `voice_service/requirements.txt` and match it to the design's approved set
  (`coqui-tts==0.27.1`, `triton` removed, `openai-whisper`+`tiktoken` out,
  `faster-whisper`+transitives in). Anything else is a finding, not a footnote.
- Report anything unexpected even if it looks harmless.

**Verify**

```
git status --porcelain
git diff --stat
git diff --stat -- backend frontend                                   # empty
git diff --stat -- voice_service/ref.wav                              # one binary, smaller
git diff -- voice_service/requirements.txt                            # line-by-line justification
git status --porcelain --untracked-files=all | grep -Ei 'wav|mp3|cache|__pycache__|\.deploy' || echo "clean"
```

**Done when:** the diff contains only allowlisted files, no backend/frontend
change, exactly one (smaller) binary, and every dependency line accounted for.
