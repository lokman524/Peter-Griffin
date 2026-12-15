# Measurements: tts-image-slimming

Recorder file owned by T1 and appended to by T2–T4b (see `tasks.md`,
"Recorder file"). Every number below cites the command that produced it. A number
that could not be measured says `not measured — <command> — <reason>`; it is
never estimated silently and never reported as a pass.

Machine: Windows 11 host, Docker Desktop 29.10.1 (BuildKit/buildx 0.39.0),
~61 GB free disk, 16 GB RAM. All commands run from the repo root on
2026-12-14 unless stated otherwise.

---

## 1. Image size (T1)

Two states are recorded because T1 had to be corrected once: **v1** copied the
wheelhouse into the runtime stage (`COPY --from=builder /wheels /wheels` …
`rm -rf /wheels`), which left all ~640 MB of wheels in the image history;
**v2** mounts the same wheelhouse (`RUN --mount=from=builder,source=/wheels,target=/wheels`)
so it never enters a layer. v2 is the current image.

| What | v1 (COPY) | **v2 (mount, current)** | Command | Status |
|---|---|---|---|---|
| `inspect .Size` | 5,615,580,046 B (5.62 GB) | **4,355,550,650 B (4.36 GB)** | `docker image inspect -f '{{.Size}}' pg-tts:local` | measured |
| `docker image ls --tree` → DISK USAGE | 5.62 GB | **4.36 GB** | `docker image ls --tree pg-tts:local` | measured |
| `docker image ls --tree` → CONTENT SIZE (compressed push/pull) | 1.65 GB | **1.02 GB** | `docker image ls --tree pg-tts:local` | measured |
| content on disk inside the container | 3.1 GB | **3.1 GB** | `docker run --rm --entrypoint sh pg-tts:local -c 'du -sh /'` | measured |
| `/wheels` in the running image | absent | **absent (`no-wheels`)** | `docker run --rm --entrypoint sh pg-tts:local -c 'ls -d /wheels 2>/dev/null \|\| echo no-wheels'` | measured |
| `docker history` layer sum | ≈ 3.97 GB | **≈ 3.33 GB** | `docker history --no-trunc pg-tts:local` | measured |
| **Baseline (pre-change image), `inspect` scale** | **≈ 6.37 GB** | **≈ 6.37 GB** | see §1.2 | **estimated — not measured** |
| Baseline (pre-change image), content scale | ≈ 5.1 GB | ≈ 5.1 GB | see §1.2 | **estimated — not measured** |

Change from the wheelhouse fix: **−1,260,029,396 B on `inspect .Size` (−22.4 %)**
and **−0.63 GB on the compressed content size**; `du -sh /` is unchanged at 3.1 GB
because the container never ran with `/wheels` present — the saving is entirely in
the image store, which is where the layer was being counted. The 636 MB
`COPY --from=builder /wheels /wheels` layer is **gone** from
`docker history --no-trunc pg-tts:local`; the runtime install step is now
`RUN --mount=from=builder,source=/wheels,target=/wheels …` (40.0 s, builder fully
cached, export 78.5 s).

AC 3 target (`spec.md`): `docker image inspect -f '{{.Size}}'` **≤ 1.5e9**.
**At T1 this was not met: 4,355,550,650 B is 2.9× the target.** Reported as a
finding, not as a pass. Where the remaining bytes are is in §1.3; T4 removes
`triton` (542 MB) and T4b owns the per-dependency justification — together they
plausibly reach the target on the compressed measure but not on `inspect .Size`,
so the human had to decide which of these numbers is the acceptance number. **That
question was answered on 2026-12-14 — see §1.4: the shipped 2.99 GB / 670 MB state
is approved with XTTS kept** (the T1 numbers above are kept as the history).

### 1.1 Which number is "the size"?

The three commands disagree on this host, so all three are recorded:

- `inspect .Size` **4.36 GB** — the number AC 3 names. It exceeds both the sum of
  `docker history` layer sizes (≈ 3.33 GB) and the real content (`du -sh /` =
  3.1 GB); `python:3.11-slim` shows the same inflation on the same host (inspect
  187,074,554 B vs `du -sh /` = 132 MB). The ratio is a property of this Docker
  Desktop image store, not of the build.
- `docker image ls --tree` → **CONTENT SIZE 1.02 GB** — the compressed size that
  is pushed/pulled.
- `du -sh /` inside the running image → **3.1 GB** — what the container actually
  occupies.

### 1.2 Estimated baseline (pre-change image)

The pre-change image **was never built on this machine** — `docker images` has no
`tts-api`/`pg-tts` image older than this task, and commit `d1f6c8b` records the
`deployment-readiness` T1 image as blocked. There is therefore no `docker history`
of the old image to sum, which is the method AC 3 asks for. The estimate below is
built the only honest way left: T1's measured (v2) image, adjusted by exactly the
layers T1 removed.

| Component | Δ vs T1 v2 image | Source |
|---|---|---|
| XTTS v2 weights (were a build layer) | +1.87 GB | documented, `spec.md` AC 3 / `design.md` §1 |
| Whisper `base` weights (was a build layer) | +145 MB | documented, `spec.md` AC 3 |
| `git` + `curl` apt packages | +~35 MB | **not measured** — old image never built; small enough not to move the total |
| wheelhouse | 0 (v2 keeps it out of the image; the old image never had one) | measured, `docker history --no-trunc pg-tts:local` |
| app dependencies, `ref.wav`, base image | unchanged | measured, same image |

Arithmetic, inspect scale: `4,355,550,650 + 2,015,000,000` ≈
**6.37 GB** (± the unmeasured `git`/`curl` term). Content scale:
`3.1 + 2.015` ≈ **5.1 GB**.

This is labelled **estimated**. It is not a measured baseline and must not be
quoted as one.

### 1.3 Where the 3.1 GB of content goes (measured in the T1 image)

`docker run --rm --entrypoint sh pg-tts:local -c 'du -sh /usr/local/lib/python3.11/site-packages/* | sort -hr | head -15'`
→ site-packages **2.5 GB**:

| Package dir | Size | Note |
|---|---|---|
| `torch` | 722 MB | `torch.__version__` = `2.8.0+cpu`, `pip list \| grep -ci nvidia` = 0 |
| `triton` | 542 MB | still pinned until T4 removes the line |
| `llvmlite` | 129 MB | numba dependency |
| `gruut_lang_es` | 129 MB | XTTS multilingual |
| `scipy` | 119 MB | |
| `transformers` | 115 MB | |
| `sympy` | 80 MB | torch dependency |
| `gruut_lang_de` | 72 MB | XTTS multilingual |
| `sklearn` | 52 MB | |
| `numpy` | 47 MB | |
| `gruut_lang_en` | 38 MB | |
| `numba` | 36 MB | |
| `babel` | 33 MB | |
| `matplotlib` | 32 MB | |
| `gruut_lang_fr` | 28 MB | |

Layer accounting from `docker history --no-trunc pg-tts:local` (v2; this command's
numbers sum to ≈ 3.33 GB, i.e. neither the 3.1 GB content nor the 4.36 GB
inspect figure — see §1.1):

| Layer | Size |
|---|---|
| `apt-get install libsndfile1 ffmpeg` (runtime) | 457 MB |
| `RUN --mount=from=builder,source=/wheels,target=/wheels pip install …` | 2.65 GB |
| `COPY ref.wav` | 86.3 MB |
| `python:3.11-slim` base | 87.7 MB + 4.93 MB + 48.9 MB |
| `main.py`, `aligner.py`, `requirements.txt` | < 1 MB total |

The v1 `COPY --from=builder /wheels /wheels` layer (636 MB) is **not** in this
list: the wheelhouse is now a read-only bind mount from the builder stage, so it
never becomes a layer. `ls -d /wheels` inside the image → `no-wheels`.

One consequence is still worth a reviewer's attention and is unchanged in T1:

1. `apt-get install libsndfile1 ffmpeg` costs 457 MB because Debian's `ffmpeg`
   pulls `libsdl2`/`mesa`/`libllvm19`. Nothing in the service needs the ffmpeg
   *CLI* unless `main.py` shells out to it — T4b owns proving that.

### 1.4 AC 3 decision — approved by the human, 2026-12-14

T1 raised the question of which number "image size" means (§1.1). The human
answered it on **2026-12-14**, after the T4b layer prune recorded in §7.7:

> **AC 3 overrun approved: 2,988,254,699 B on `docker image inspect -f '{{.Size}}'`
> (2.99 GB, the AC's literal command) / 670 MB compressed
> (`docker image ls --tree` CONTENT SIZE). The accepted metric is the compressed
> content size; the on-disk figure is recorded and accepted. XTTS is kept.**
> — human, 2026-12-14, recorded here by the implementer from the human's
> instruction.

That is the `> 2.0 GB` band of AC 3, which says it requires "explicit human
approval recorded in the feature folder before the criterion is considered met",
"together with the same per-dependency justification". This block is the approval;
the justification is **§7.8** (every package still in the image at > 50 MB).

Consequences, so the record is not read either way:

- AC 3 is **met by explicit approval at 2.99 GB on `inspect .Size` / 670 MB
  compressed**, not by hitting the ≤ 1.5 GB target. The target was missed:
  T1 landed at 4.36 GB, T4/T4b took the shipped image to 2.99 GB (§7.7.3) and
  the remaining site-packages are the XTTS stack itself (§7.8).
- Keeping XTTS v2 is part of the approval: no Phase 3 swap was implemented, and
  `decision-tts-provider.md` still holds the measured recommendation and the
  licensing status — this approval does not pre-empt it.
- The 670 MB figure is not a substitute for having recorded the 2.99 GB one; both
  are in the table above and both are approved.

The historical text, kept so the sequence is visible: T1 was at 4.36 GB against a
1.5 GB target and §1.4 originally ended with "This needs a decision; T1 does not
make it". The decision is the paragraph above.

---

## 2. Build behaviour (T1)

| What | Result | Command |
|---|---|---|
| Build context transferred | **12.56 kB** (was ~87 MB: `ref.wav` 86,286,594 B + `output.wav` 62,028 B + `__pycache__/`) | `docker build --progress=plain -t pg-tts:local voice_service` → `#8 transferring context: 12.56kB done` |
| First full build, wall clock | ≈ 4 min 44 s (03:38:51 → 03:43:35 host time) | coarse: log file creation/last-write timestamps; per-step `DONE` lines: wheelhouse 106.4 s, export 86.8 s, runtime apt 43.4 s, torch 30.2 s |
| Rebuild with warm cache | exit 0, all steps `CACHED`, export 0.1 s | same command |
| Wheelhouse-fix rebuild (v2) | exit 0; builder fully `CACHED`, runtime install from the bind mount 40.0 s, export 78.5 s | `docker build --progress=plain -t pg-tts:local voice_service` |
| Weight downloads during build | **none.** Warm/cached rebuild: the grep matches nothing at all. Cold build: the only matches are pip *package names* from the requirements (`Collecting openai-whisper==20240930`, `Saved /wheels/huggingface_hub-0.34.4-…whl`), because `openai-whisper` and `huggingface-hub` are still pinned until T4. Zero `xtts` lines, zero `snapshot_download` calls, no `.pth`/`model.bin` URLs | `docker build --progress=plain -t pg-tts:local voice_service 2>&1 \| Select-String -Pattern 'xtts\|whisper\|huggingface\|snapshot_download'` → warm build: no matches; cold build: 10 `whisper` lines + 5 `huggingface` lines, all pip resolution lines, 0 `xtts`, 0 `snapshot_download` |
| CUDA wheels in the wheelhouse | none; the builder asserts it | build log: `wheelhouse ok: no nvidia wheels`; runtime `pip list \| grep -ci nvidia` = **0** |
| CPU torch | `2.8.0+cpu` | `docker run --rm pg-tts:local python -c "import torch; print(torch.__version__)"` |
| `coqui-tts` imports | `0.27.1`, `from TTS.api import TTS` → `import-ok`, `pip show coqui-tts` → `Version: 0.27.1` | `docker run --rm pg-tts:local python -c "import TTS; print(TTS.__version__)"` etc. |

### 2.1 Image contents (AC 1 / AC 6 / AC 7)

| Check | Output | Command |
|---|---|---|
| weights in the image | empty | `docker run --rm --entrypoint sh pg-tts:local -c 'find /root /models -name model.pth -o -name "*.pt" -o -name "*.bin" 2>/dev/null'` |
| `/root/.cache` | absent (`no-root-cache`) | `… -c 'du -sh /root/.cache 2>/dev/null \|\| echo no-root-cache'` |
| tooling (`git`, `gcc`, `cc`, `make`, `g++`) | `none` | `… -c 'command -v git gcc cc make g++ \|\| echo none'` |
| pip cache | absent (`no-pip-cache`) | `… -c 'ls /root/.cache/pip 2>/dev/null \|\| echo no-pip-cache'` |
| `/wheels` after install | absent (`no-wheels`) | `… -c 'ls -d /wheels 2>/dev/null \|\| echo no-wheels'` |
| `git` layer in history | none | `docker history --no-trunc pg-tts:local \| Select-String 'apt-get install.*git'` → no matches |

---

## 3. Synthesis with `coqui-tts==0.27.1`

**not run / deferred to T2.** The VCS pin was replaced in T1 and the package is
proven importable inside the new image (§2), but the HTTP synthesis path itself
was **not** exercised: with the weight pre-download blocks removed (as T1
requires), the first `POST /synthesize` triggers the ~2 GB XTTS v2 download into
whatever the container's cache path is, and T2 is the task that introduces the
`tts-models` volume that makes that download survive a restart. Command that
would have been run:

```
docker compose up -d
curl -s -X POST http://localhost:8000/synthesize \
  -H 'Content-Type: application/json' -d '{"text":"Hello there."}'
```

Status: **deferred to T2** (T1's `Done when` allows this only if recorded —
recorded here). `coqui-tts==0.27.1` is therefore *importable*, not yet
*synthesis-validated*; `design.md` §1.3's mandatory synthesis validation and the
`git+sha` fallback decision stay open until T2 runs it.

**T2 follow-up: synthesis validated.** With the `tts-models` volume in place and
both models ready:

```
curl -s -X POST http://localhost:8000/synthesize -H 'Content-Type: application/json' \
  --data-binary @body.json -o synth.json -w 'http=%{http_code} time=%{time_total}'   # body.json = {"text":"Hello there."}
node -e "<the T4 assertion: RIFF header, media_type, words non-empty, start<end, stripped>"
```
→ `http=200 time=8.787122`, `RIFF audio/wav dur=2.272666666666667 words=2 OK`,
first words `[{"word":"Hello","start":0,"end":0.4},{"word":"there!","start":0.4,"end":1.48}]`,
node exit 0. `coqui-tts==0.27.1` is therefore synthesis-validated on this host and
the `git+sha` fallback is **not** needed. (On this PowerShell checkout the body
must be passed as a file: `curl.exe -d '{"text":"…"}'` loses the inner quotes and
returns 422.)

---

## 4. Model volume and startup (T2)

Volume contract implemented in `compose.yaml`: `tts-models:/models`,
`TTS_HOME=/models`, `HF_HOME=/models/hf`, `XDG_CACHE_HOME=/models/cache`,
`COQUI_TOS_AGREED=1` (plus the unchanged `./output:/app/output` and port 8000).

| What | Result | Command |
|---|---|---|
| Volume exists | `peter-griffin_tts-models` (compose project `peter-griffin`) | `docker volume ls` |
| Volume size after first run | **1.9G** total (`/m/tts` 1.7G, `/m/cache` 138.6M) | `docker run --rm -v peter-griffin_tts-models:/m alpine du -sh /m` |
| XTTS weights in the volume | `model.pth` 1,867,929,118 B, `speakers_xtts.pth` 7,754,818 B, `vocab.json` 361,219 B, `config.json` 4,368 B, `hash.md5` 32 B under `/m/tts/tts_models--multilingual--multi-dataset--xtts_v2/` | `docker run --rm -v …:/m alpine sh -c 'ls -la /m/tts/tts_models--multilingual--multi-dataset--xtts_v2'` |
| Whisper weights in the volume | `/m/cache/whisper/base.pt` (138.6M, openai-whisper → `$XDG_CACHE_HOME`; becomes `$HF_HOME` after T4) | same `du`/`ls` |
| `/models/hf` after a full first run | **absent** | `docker run --rm -v …:/m alpine sh -c 'ls -d /m/hf 2>/dev/null \|\| echo "no /m/hf"'` |
| **First run** (empty volume) | `xtts: downloading…` → `xtts: ready in 148.3s` → `whisper model loaded: base (cpu)`; `/health` 200 reached in the same bootstrap | `docker compose up -d tts-api` (9.7 s incl. rebuild) + `docker compose logs tts-api` |
| First run, `/health` **while loading** | `503 0.003604`, `503 0.003429`, `503 0.003515`, `503 0.004649`, `503 0.003850`, `503 0.003534`, `503 0.003449`, `503 0.003972` (8 samples, 0.7 s apart) | `curl -s -o NUL -w '%{http_code} %{time_total}' http://localhost:8000/health` |
| First run, loading body | `{"status":"loading","device":"cpu","whisper":"base","xtts_loaded":false,"whisper_loaded":false,"detail":"XTTS model is still loading; whisper unavailable: model is still loading"}` | `curl -s http://localhost:8000/health` |
| First run → healthy | `{"status":"healthy","device":"cpu","whisper":"base"}` 200 | `curl -s http://localhost:8000/health` |
| First run, `POST /synthesize` while loading | `503` in 0.0033–0.0086 s | `curl.exe -s -o NUL -w '%{http_code} %{time_total}' -X POST …/synthesize --data-binary @body.json` |
| First run, `GET /?text=Hello` while loading | `503` in 0.0031–0.0152 s | `curl.exe -s -o NUL -w '%{http_code} %{time_total}' 'http://localhost:8000/?text=Hello'` |
| **Cached restart** (`docker compose restart tts-api`) | container process `08:36:42.32` → `xtts: ready in 10.0s` (`08:36:52.32`) → `whisper model loaded: base (cpu)` (`08:36:52.84`) → `/health` 200 at `08:36:53.22` = **10.9 s**; `downloading` lines in the last 5 min: **0** | `docker compose logs --timestamps tts-api`; `(docker compose logs --since 5m tts-api \| Select-String downloading \| Measure-Object).Count` |
| **Cached `down` + `up -d`** | `docker compose up -d tts-api` → no `Building`, container created `08:38:12.26`, `/health` 200 from `08:38:23.07` = **10.8 s**; `downloading` lines since 2 min: **0**; health 200 | `docker compose down; docker compose up -d tts-api; docker compose logs --since 2m tts-api \| Select-String downloading` |
| `/health` response time, ready | 0.0030–0.0036 s | `curl -s -o NUL -w '%{http_code} %{time_total}' …/health` |

Notes and deviations from `design.md` §2 worth a reviewer's attention:

1. **`HF_HOME` is not used by XTTS on `coqui-tts==0.27.1`.** The design says XTTS
   v2 is a Hub model whose weights land in the HF cache. In 0.27.1 the registry
   entry has an `hf_url` list (`model.pth`, `config.json`, `vocab.json`,
   `hash.md5`, `speakers_xtts.pth`), so `ModelManager.create_dir_and_download_model`
   → `_download_hf_model` fetches them by URL into
   `$TTS_HOME/tts/tts_models--multilingual--multi-dataset--xtts_v2/`; `/models/hf`
   is never created (row above). The volume still holds everything because
   `TTS_HOME` is also inside `/models`. No code or compose change implied — but
   `docs/PROJECT_MAP.md` / `RELEASE.md` (T7) must describe `$TTS_HOME` for XTTS,
   not the HF cache.
2. **`COQUI_TOS_AGREED=1` is load-bearing.** No `tos_agreed.txt` is written into
   the volume (the env var short-circuits `tos_agreed()`), so the file the design
   predicts under `$TTS_HOME/tts/…/tos_agreed.txt` does not appear. Removing the
   env var would make the container block on `input()`.
3. **Loading-time 503 window.** `xtts: downloading…` is logged only when the four
   XTTS files above are missing, so the marker means "this start downloads", not
   "this start loads" — that is what makes the restart/`down`+`up` checks show 0.
   Request paths (`/health`, `POST /synthesize`, `GET /?text=`) return 503 in
   milliseconds for the whole XTTS window. For the ~0.4 s between "XTTS ready"
   and "whisper loaded", `/health` reported `loading` but a synthesis request that
   landed in that sliver waited on `aligner`'s whisper lock and then succeeded
   (observed once: 6.5 s, 200) instead of 503 — `aligner.py` was T4's file, so that
   gate was not moved in T2. **Fixed after the review:** `_synthesize()` now
   raises the 503 before taking any lock whenever Whisper is not loaded; the
   measurement is in §9.5 (3–15 ms, including a request logged after
   `xtts: ready in 11.2s` and before `whisper model loaded`).
4. First-run **total** time to `/health` 200 is only known coarsely: XTTS `ready
   in 148.3s`, whisper loads immediately after, first 200 seen by the 15 s poll
   loop — `not measured` to the second — `docker compose logs --timestamps
   tts-api` on the first container — the container was removed by the later
   `docker compose down` before its timestamps were captured.

---

## 5. `ref.wav` trim (T3)

**Status: size/format/plumbing measured and passing. Voice fidelity: `pending
human review` — not claimed as passed.**

### 5.1 Source

`docker run --rm -v <repo>/voice_service:/work -w /work --entrypoint ffprobe pg-tts:local -hide_banner ref.wav`

- `Duration: 00:08:09.15` (489.15 s), `pcm_s16le, 44100 Hz, 2 channels`, 86,286,594 B
- tags: title `literally just peter griffin talking for 8 minutes with almost no
  background noise`, `artist Natieboi`,
  `comment https://www.youtube.com/watch?v=Ey8JT7M9sIs` (source URL as stored in
  the file's metadata; `-map_metadata -1` drops it from the trimmed clip — the
  ffprobe report above was re-run against the recovered `ref.orig.wav`)
- `git hash-object voice_service/ref.wav` = `git rev-parse
  d1f6c8b:voice_service/ref.wav` = `a961568604ef9b9a23c3c192d47cd92eaea72ae7`
  → the pre-trim file on disk was byte-identical to the committed one.

### 5.2 Window selection (silence scan)

```
docker run --rm -v <repo>/voice_service:/work -w /work --entrypoint ffmpeg \
  pg-tts:local -hide_banner -i ref.wav \
  -af silencedetect=noise=-35dB:d=0.35 -f null -
```

What the scan showed:

- **The file loops.** Every `silence_start` repeats exactly **163.033 s** later
  (17.5288 → 180.5617 → 343.5948) and again at 163 s intervals, i.e. 489.15 s ≈
  3 × 163.03 s of the same material. Any window therefore has two identical twins;
  `32.96` ⇒ `195.99` ⇒ `359.02`.
- At `-35 dB / 0.35 s` the longest gap-free run in the whole file is
  **28.04 → 52.21 s (24.17 s)**.
- Re-scanned that neighbourhood at `-28 dB / 0.20 s` (same command with `-ss 20
  -t 40`): gaps go down to word/sentence level; **32.36 → 52.20 s has no gap at
  all**, and the only silence inside the chosen window is 52.21 → 52.96 s
  (0.75 s).
- Loudness of the window (`-af volumedetect`): mean **−13.8 dB**, max 0.0 dB, vs
  mean −12.3 dB / max 0.0 dB for the whole file — a 1.5 dB quieter stretch, not a
  level ramp and nowhere near the file's start.
- Content check without listening (openai-whisper `base`, the same model the
  service aligns with, run in a one-off `pg-tts:local` container against
  `/models/cache/whisper/base.pt`): the 24 s window transcribes to **66 words of
  continuous dialogue** (`He was my neighbor, and he violated me. … Here, hold
  this.`), last word ends at 23.66 s — no music, no laughter-only stretch, no long
  internal pause.

Chosen window: **`-ss 32.96 -t 24`** → 32.96 s … 56.96 s (not the first 20 s; the
0.75 s gap at 52.21 s is the only internal silence).

### 5.3 Command and before/after

```
# temp file first, then move over ref.wav (never in-place)
docker run --rm -v <repo>/voice_service:/src:ro -v %TEMP%/pg-tts-t3:/out \
  --entrypoint ffmpeg pg-tts:local -y -hide_banner -ss 32.96 -t 24 \
  -i /src/ref.wav -ac 1 -ar 24000 -c:a pcm_s16le -map_metadata -1 /out/ref.trim.wav
Move-Item -Force %TEMP%/pg-tts-t3/ref.trim.wav voice_service/ref.wav
```

| | Before | After | Command |
|---|---|---|---|
| bytes | 86,286,594 | **1,152,078** | `ls -l voice_service/ref.wav` / `Get-Item` |
| duration | 489.15 s | **24.00 s** | `ffprobe -hide_banner ref.wav` |
| channels / rate / codec | 2 / 44100 / `pcm_s16le` | **1 / 24000 / `pcm_s16le` 16-bit** | same |
| header assertion | — | `bytes 1152078 sec 24.00 ch 1 rate 24000` | `node -e "const b=require('fs').readFileSync('voice_service/ref.wav');const r=b.readUInt32LE(24),ch=b.readUInt16LE(22);console.log('bytes',b.length,'sec',((b.length-44)/(r*ch*2)).toFixed(2),'ch',ch,'rate',r)"` |
| sha256 | `1f3fb157e97d7082607378f5623853b98b259c69f532f6e29e5da40c0e6b2784` | `40a507891d22125e800932ce9975d0433ffa9c864d9cfbe1af874fd2e1f445a8` | `node -e "…createHash('sha256')…"` |
| `COPY ref.wav` layer | 86.3 MB | **1.16 MB** (−85.1 MB) | `docker history pg-tts:local \| Select-String ref.wav` → `docker history peter-griffin-tts-api:latest` |

24 s × 24,000 Hz × 2 B = 1,152,000 B + a 78 B `ffmpeg` WAV header = 1,152,078 B, as
predicted in `design.md` §3 (≈1.15 MB).

### 5.4 Image/container carry the trimmed file

```
docker compose build tts-api          # stage-1 [8/8] COPY ref.wav DONE, layers above CACHED, export 0.2 s
docker compose up -d tts-api          # container recreated
docker run --rm --entrypoint sh peter-griffin-tts-api -c 'ls -l ref.wav && sha256sum ref.wav'
  -> -rwxr-xr-x 1 root root 1152078 … /app/ref.wav
     40a507891d22125e800932ce9975d0433ffa9c864d9cfbe1af874fd2e1f445a8  ref.wav   # = host trimmed sha256
docker compose logs tts-api           # xtts: ready in 13.0s / whisper model loaded: base (cpu), 0 downloading
curl -s http://localhost:8000/health  # {"status":"healthy","device":"cpu","whisper":"base"} 200
```

Image size context (T1 owns the AC 3 number; `pg-tts:local` is the T1 tag and
`peter-griffin-tts-api:latest` the compose tag): `docker image inspect -f
'{{.Size}}'` → `4,199,067,558` B (compose) / `4,355,550,650` B (`pg-tts:local`,
still the pre-trim build). The ≈156 MB separation is **not** attributable to the
trim alone (85 MB); the two tags were built at different points in T1/T2. Only the
85 MB layer delta above is measured for T3.

### 5.5 Fixed-sentence synthesis (live)

```
curl.exe -s -X POST http://localhost:8000/synthesize -H 'Content-Type: application/json' \
  --data-binary @body.json -o synth.json -w 'http=%{http_code} time=%{time_total}'
# body.json = {"text":"Hey Lois, this is a voice fidelity check."}
```

| Run | ref.wav | Result |
|---|---|---|
| before swap (16:47, image with the 86 MB ref) | original | `http=200 time=91.201241`; `media audio/wav dur 3.2007 words 8 head RIFF bytes 153676` |
| after swap (16:52, rebuilt image) | trimmed | `http=200 time=14.472714`; `media audio/wav dur 4.406 words 8 head RIFF bytes 211532`, `wordsOK OK` (all `start<end`, stripped, non-empty) |

The word list from the trimmed run:
`[{"word":"Hey,","start":0,"end":0.2},{"word":"Lois!","start":0.32,"end":0.6},{"word":"This","start":1.42,"end":1.84}, … {"word":"check.","start":3.12,"end":3.76}]`.

`words` non-empty and monotonic → the alignment half of the check passes.

**Latency note, deliberately weak evidence:** those are two single samples taken
~5 min apart on a laptop, not a benchmark — 91.2 s vs 14.5 s. It is consistent
with XTTS re-reading/resampling an 86 MB stereo 44.1 kHz speaker clip on every
request, but T3 does not claim that as measured. Only T4's timed 5 × 3 loop may
report a synthesis-latency number.

### 5.6 A/B material for the human — **accepted 2026-12-14**

Nothing below is committed; all files live in `%TEMP%\pg-tts-t3-ab\`
(`C:\Users\sinlm\AppData\Local\Temp\pg-tts-t3-ab\`) and are untracked by
construction. `voice_service/output/` was **not** written to.

| File | What | sha256 |
|---|---|---|
| `ref.orig.wav` | pre-trim reference, `cmd /c "git show d1f6c8b:voice_service/ref.wav > %TEMP%\pg-tts-t3-ab\ref.orig.wav"` (86,286,594 B; `git hash-object` = `a961568…72ae7`, i.e. the exact committed blob) | `1f3fb157e97d7082607378f5623853b98b259c69f532f6e29e5da40c0e6b2784` |
| `ab-original.wav` | same fixed sentence rendered while the service still used the original 86 MB ref | `2530b49525b5583abbe2b31909011780562e10b6041f1d6f57b8567044d1a753` |
| `ab-trimmed.wav` | the same sentence rendered by the rebuilt image with the trimmed ref | `538593a889d5660f5dd50bb470d8e6c8eee40d5f9860bd6d51a5942346414477` |
| `long-trimmed.wav` | longer (~18 s) sample from the trimmed ref, generated after the human requested a longer listen; used for the acceptance decision | `095370774bc65737b9d8bd50e96f7ba71871a8d2c9be5fffd7a1d111302ff7ff` |

Listen to `ab-original.wav` vs `ab-trimmed.wav` (same text, same speaker, XTTS is
not seeded so pacing differs by design). Rubric: 5 = indistinguishable from the
current reel, 3 = intelligible but a different character, 1 = wrong
character/robotic.

**A/B status: `accepted 2026-12-14` — the human listened to `ab-original.wav`,
`ab-trimmed.wav`, and the longer `long-trimmed.wav` and accepted the trimmed 24 s
reference.** Rollback if this is ever reverted:
`git checkout d1f6c8b -- voice_service/ref.wav` (then rebuild).

---

## 6. Alignment: `triton` out, `faster-whisper` in (T4)

`requirements.txt` diff: `triton==3.4.0 ; …`, `openai-whisper==20240930` and
`tiktoken==0.8.0` out; `faster-whisper==1.2.1` in with four pinned transitives —
`ctranslate2==4.8.5`, `onnxruntime==1.28.0`, `av==16.0.1`,
`flatbuffers==25.9.23`. Nothing else changed; `torch==2.8.0`,
`torchaudio==2.8.0`, `huggingface-hub==0.34.4` and `tokenizers==0.22.0` are the
same pins as before (faster-whisper wants `huggingface-hub>=0.21` and
`tokenizers<1,>=0.13`, so no bump was needed). `python-crfsuite` was already a
wheel, so the builder's `setuptools<81` PIP_CONSTRAINT was dropped and the build
still succeeds (`#11 [builder 5/7] RUN printf 'torch==2.8.0+cpu\ntorchaudio==2.8.0+cpu\n' > /tmp/build-constraints.txt` → DONE).

Pin choice, from the PyPI metadata for `cp311`/`manylinux_2_28` wheels and the
build's own resolution log (no unplanned package appeared — the install line
lists exactly the previous set plus the five new names, and no `nvidia*`):

| Pin | Why this version |
|---|---|
| `faster-whisper==1.2.1` | the version named by `design.md` §4 and `tasks.md` T4 |
| `ctranslate2==4.8.5` | satisfies `>=4.0,<5`; 4.9.x ships cp314/cp315 wheels, 4.8.5 is the closer pairing to faster-whisper 1.2.1. No extra deps (`numpy`, `pyyaml<7` already pinned) |
| `onnxruntime==1.28.0` | VAD dependency of faster-whisper (`vad_filter=False` is used, so it is never loaded); needs only `flatbuffers`, `numpy`, `packaging`, `protobuf` — all already present. Older 1.23.x would additionally pull `coloredlogs`/`humanfriendly` |
| `av==16.0.1` | PyAV, used to decode audio; bundled FFmpeg in `av.libs` |
| `flatbuffers==25.9.23` | new transitive of onnxruntime; pin kept in the sorted list like every other entry |

### 6.1 Image size (T4)

| What | Before T4 | **After T4** | Command | Status |
|---|---|---|---|---|
| `inspect .Size`, `peter-griffin-tts-api:latest` (trimmed `ref.wav` on both sides) | 4,199,067,558 B (T3 §5.4) | **3,906,770,789 B** | `docker image inspect -f '{{.Size}}' peter-griffin-tts-api:latest` | measured |
| `inspect .Size`, `pg-tts:local` | 4,355,550,650 B (T1, pre-trim) | **3,906,770,657 B** | `docker image inspect -f '{{.Size}}' pg-tts:local` | measured |
| site-packages total | 2.5 GB (T1 §1.3) | **2.3 GB** | `docker run --rm --entrypoint sh pg-tts:local -c 'du -sh /usr/local/lib/python3.11/site-packages'` | measured |

T4's own delta, like-for-like on the compose tag (both carry the trimmed
`ref.wav`): **−292,296,769 B (−6.96 %)**. Composition, measured inside the image:

| Package dir | Size | Change |
|---|---|---|
| `triton` | **gone** (`du` → no such dir, `ls site-packages \| grep -i triton` → nothing) | −542 MB (T1 §1.3 for the old size) |
| `ctranslate2` + `ctranslate2.libs` | 66 MB + 80 MB | +146 MB |
| `onnxruntime` | 58 MB | +58 MB |
| `av` + `av.libs` | 34 MB + 81 MB | +115 MB |
| `flatbuffers`, `faster_whisper` | 280 KB + 1.5 MB | +1.8 MB |
| `openai_whisper`, `tiktoken` | gone (pure-python, < 5 MB together) | −small |

So the swap costs ≈ **+321 MB** and `triton`'s removal returns **−542 MB**; the
net is the ≈ −0.22 GB seen in site-packages. This matches `design.md` §4's honest
conclusion (**faster-whisper is a latency/RAM win, not an image-size win**), with
one correction: `av` + `onnxruntime` are ~203 MB, well above the "50–90 MB"
estimate, and `av.libs` alone (81 MB, bundled FFmpeg) is 20× the "~4 MB" guess.

AC 3 target `≤ 1.5e9` is **still not met** (3.91 GB on `inspect .Size`); T4b and
the §1.4 decision own that.

Also unchanged from T1: no weights in the image. The faster-whisper checkpoint is
downloaded to the volume at first use (`/m/hf`, see 6.4), never baked in.

### 6.2 Alignment model, time and RAM

All three rows use the **same five clips**: the five fixed sentences of 6.3
rendered once by XTTS through `POST /synthesize`, saved as `s1..s5.wav`, then
aligned three times each by a one-off script in the same image
(`python /work/bench_align.py /work/s1.wav … /work/s5.wav`, model loaded once
outside the timed loop). The `openai-whisper` column is the pre-T4 path, measured
in a throwaway container of the same image with
`pip install --no-deps openai-whisper==20240930 tiktoken==0.8.0` (that install
needs the old `PIP_CONSTRAINT=setuptools<81`, which is exactly why T4 can drop it)
and the still-cached `/m/cache/whisper/base.pt`.

| Metric | **`base.en` (default)** | `tiny.en` | `openai-whisper` `base` (pre-T4) |
|---|---|---|---|
| Alignment time per line, mean (n = 5 clips × 3) | **0.699 s** | 0.393 s | 7.598 s |
| … max of the five per-clip means | **0.929 s** | 0.463 s | 8.207 s |
| Model file on disk | **141.0 MB** | 74.5 MB | 138.6 MB (`base.pt`) |
| Model load, weights cached | 0.99–1.28 s | 0.64 s | 0.95 s |
| Load including first download | 141 MB inside the 35 s first-run bootstrap | 7.37 s (74.5 MB) | n/a (cached) |
| Process RSS, fresh interpreter | 59 MiB (no torch import) | 59 MiB | 261 MiB (`import torch` alone) |
| Process RSS after model load | 335 MiB | 246 MiB | 688 MiB |
| Process RSS while aligning | **370 MiB** | 273 MiB | 848 MiB |
| Command | `docker run --rm -v <tmp>:/work:ro -v peter-griffin_tts-models:/models -e HF_HOME=/models/hf -e PYTHONPATH=/app -e WHISPER_MODEL=base.en pg-tts:local python /work/bench_align.py …` | same, `WHISPER_MODEL=tiny.en` | `… pip install --no-deps openai-whisper==20240930 tiktoken==0.8.0; python /work/bench_openai.py` |

**faster-whisper `base.en` is 10.9× faster per line than the pre-T4 model
(0.699 s vs 7.598 s) and needs 478 MiB less RSS while aligning (370 vs 848 MiB).**
The design's "~1–3 s per line on CPU" estimate was optimistic: this laptop spent
7.6 s per line with `openai-whisper` on 2.3–4.4 s clips.

Container-level memory (`docker stats --no-stream --format '{{.MemUsage}}'`), fresh
container, 60 s after `/health` = 200:

| Sample | Value |
|---|---|
| idle, 60 s after healthy | **2.707 GiB** |
| idle, long-lived container after ~25 requests | 3.708 GiB (allocator retention, not a leak signal) |
| during one 5-line synthesis pass (5 samples) | 2.784 → 2.946 GiB (**peak +0.24 GiB** over idle) |
| `/sys/fs/cgroup/memory.peak` since container start (includes both model loads) | 5,038,419,968 B (4.69 GiB) |
| pre-T4 container baseline | **not measured** — `docker stats` was not sampled in T2/T3, and the pre-T4 image no longer exists on this host — the row stays empty rather than estimated |

### 6.3 End-to-end `POST /synthesize`, 5 fixed sentences × 3

The five sentences (identical to the clips used in 6.2):

1. `Question one, what is photosynthesis?`
2. `Photosynthesis converts light into chemical energy.`
3. `Hey Lois, this is a voice fidelity check.`
4. `The mitochondria is the powerhouse of the cell.`
5. `Petah, I don't think that's how gravity works.`

`curl.exe -s -X POST http://localhost:8000/synthesize -H 'Content-Type: application/json' --data-binary @sN.body.json -o sN-rR.json -w '%{http_code} %{time_total}'`
(the body is passed as a file because `curl.exe -d '{"text":…}'` loses the inner
quotes on this PowerShell checkout — same note as §3).

| Line | r1 | r2 | r3 | words |
|---|---|---|---|---|
| 1 | 9.895 s | 7.652 s | 9.858 s | 5 / 5 / 5 |
| 2 | 10.734 s | 11.566 s | 10.444 s | 6 / 6 / 6 |
| 3 | 8.011 s | 8.434 s | 9.202 s | 8 / 8 / 8 |
| 4 | 9.513 s | 8.296 s | 8.799 s | 8 / 8 / 8 |
| 5 | 8.003 s | 9.371 s | 13.553 s | 8 / 8 / 8 (third run: 7) |

All 15 requests: **HTTP 200**. Mean **9.56 s**, max **13.55 s**; the whole
request is XTTS synthesis on CPU — the alignment part is the 0.699 s in 6.2, so
this table is not an alignment number and is reported only as the AC 9 harness.
A second 5-line pass on a recreated container measured 15.12 / 16.14 / 11.25 /
10.88 / 14.73 s (mean 13.63 s) — host load varies by more than the difference
being claimed here, which is why the isolated 6.2 table is the evidence.

### 6.4 Accuracy on the five sentences, and the default

Transcripts from the alignment runs above (`base.en` / `tiny.en`), against what
XTTS actually said:

| # | Expected | `base.en` / `tiny.en` | Pre-T4 `openai-whisper base` |
|---|---|---|---|
| 1 | Question one, what is photosynthesis? | `Question 1. What is photosynthesis?` — "one" → "1." (same as pre-T4) | same |
| 2 | Photosynthesis converts light into chemical energy. | exact | exact |
| 3 | Hey Lois, this is a voice fidelity check. | exact (`tiny.en`: `Hey, Lois, …`, comma split) | exact (`Hey, Lois, …`) |
| 4 | The mitochondria is the powerhouse of the cell. | exact | **`Metocondria`** (misspelled) |
| 5 | Petah, I don't think that's how gravity works. | `Pat,` — the name is still wrong | **`Peh!`** — worse |

`base.en` is **not worse than the pre-T4 model** on these five clips; it is
slightly better (it spells *mitochondria* correctly and gets closer on *Petah*),
so the revert clause in `tasks.md` T4 was not triggered. The one remaining
caption defect (numbers/names) is inherited from the old model and is an XTTS
pronunciation issue, not a faster-whisper regression.

**Chosen default: `base.en`** (as `design.md` §4 / `tasks.md` T4 prescribe), for
one reason: it already matches or beats the pre-T4 model while cutting per-line
alignment from 7.6 s to 0.7 s, and `tiny.en`'s only measurable gain over it
(0.31 s/line, 66 MB of checkpoint) is not worth the accuracy risk on the word
timings, where five clips is thin evidence either way.

### 6.5 Runtime wiring

| Check | Result | Command |
|---|---|---|
| `pip show openai-whisper` | `WARNING: Package(s) not found: openai-whisper` | `docker run --rm pg-tts:local pip show openai-whisper` |
| `pip show triton` | `WARNING: Package(s) not found: triton` | `docker run --rm pg-tts:local pip show triton` |
| `pip show faster-whisper` | `Version: 1.2.1` | `docker run --rm pg-tts:local pip show faster-whisper` |
| one load marker per process | `whisper model loaded: base.en (cpu)` ×**1** | `docker compose up -d --force-recreate tts-api; (docker compose logs tts-api \| Select-String 'whisper model loaded' \| Measure-Object).Count` |
| `/health` after it | `{"status":"healthy","device":"cpu","whisper":"base.en"}` 200 (key set unchanged) | `curl -s http://localhost:8000/health` |
| first run downloads the checkpoint once | `models--Systran--faster-whisper-base.en` = 141.0 MB in the volume, `downloading` lines after a restart = **0** | `docker run --rm -v peter-griffin_tts-models:/m alpine du -sh /m/hf/hub/models--Systran--faster-whisper-base.en`; `docker compose logs --since 5m tts-api \| Select-String downloading` |
| volume now | `/m` = 2.0G (was 1.9G): XTTS 1.7G + `hf` 141 MB | `docker run --rm -v peter-griffin_tts-models:/m alpine du -sh /m` |
| T4 synth assertion | `RIFF audio/wav 5 OK`, node exit **0** (`http=200 time=12.100440`) | the `node -e` block in `tasks.md` T4, fed from a saved response file |
| cached restart → healthy | 27 s (`up -d` recreate: 75 s under host load) | `docker compose restart tts-api` + `/health` poll |

Deviations and leftovers worth a reviewer's attention:

1. **`/m/cache/whisper/base.pt` (138.6 MB) is now dead weight** in the
   `tts-models` volume: nothing reads it after T4. It was *not* deleted — it is
   generated cache, and deleting things in the volume is a manual/`down -v`
   decision, not a code change. It can be reclaimed with
   `docker run --rm -v peter-griffin_tts-models:/m alpine rm -rf /m/cache/whisper`.
2. **`faster-whisper` downloads at first `get_whisper()`, silently.** Unlike
   XTTS there is no `whisper: downloading…` marker in `main.py` (out of T4's
   file scope), so the first-run log shows `xtts: ready in 11.5s` immediately
   followed by `whisper model loaded: base.en (cpu)` after the ~10 s fetch. The
   `/health` `loading` state covers it.
3. The `.en` suffix means the model is English-only, matching the fixed
   `language="en"` transcribe call; `WHISPER_MODEL` still accepts an explicit
   HF repo id (anything containing `/`) for other cases.
4. `setuptools` remains in the image (base image 79.0.1 + `tensorboard`'s
   `setuptools>=41` requirement). It is not a Pip constraint and not new.

---

## 7. Dependency pruning (T4b)

**Result: no line was removed from `requirements.txt`.** Every candidate below is
an unconditional `Requires-Dist` of a package that stays in the image, so deleting
its pin would not delete the package: `pip install -r requirements.txt` re-installs
it as a dependency (unpinned), the image keeps the bytes, and the file stops being
a faithful freeze of what ships. The uninstall tests still ran, because the task
requires the *evidence* before the decision — five of the eleven candidates fail
hard when removed, six pass, and the gruut language packs pass, but none of them
can be removed *by editing the requirements file*. Two layer-level savings that the
file cannot express were then proven and implemented in the Dockerfile — see 7.7.

### 7.1 Method

Probe harness `%TEMP%\pg-tts-t4b\probe.py` (not committed), run in an ephemeral
container of the T4 image against the real model volume:

```
docker run --rm -v "<tmp>:/work" -v peter-griffin_tts-models:/models \
  -e TTS_HOME=/models -e HF_HOME=/models/hf -e XDG_CACHE_HOME=/models/cache \
  -e COQUI_TOS_AGREED=1 --entrypoint sh pg-tts:local -c \
  'pip uninstall -y <pkgs> > /work/<run>-uninstall.log 2>&1; \
   python /work/probe.py > /work/<run>-probe.log 2>&1; echo "probe_exit=$?" >> /work/<run>-probe.log'
```

`probe.py` does exactly the production path: `from TTS.api import TTS` →
`TTS("tts_models/multilingual/multi-dataset/xtts_v2")` → `tts_to_file` of one fixed
sentence (`Hey Lois, this is a dependency check.`) with `/app/ref.wav` to
`/tmp/test.wav` → `sys.path.insert(0, "/app")` + `aligner.align('/tmp/test.wav')`,
asserting non-empty words with `start < end`, stripped and non-empty (same rules as
`aligner.align()`). With `PROBE_LANG=de,es,fr` it additionally synthesizes one line in each
language. `probe_exit=0` means the whole path passed.

**Baseline (no uninstall), same command without the `pip uninstall`** — proves the
harness itself is not the failure:

```
xtts load ok in 28.0s
synth ok in 8.8s bytes=164428
duration 3.42s
whisper model loaded: base.en (cpu)
align ok in 1.4s words=7
PROBE PASS
```

### 7.2 Per-dependency table

Sizes: `docker run --rm --entrypoint sh pg-tts:local -c 'cd …/site-packages && du -sh <dirs>'`
(measured in the T4 image). "Pulled in by" is the installed `METADATA` line —
`grep -rn -i "Requires-Dist: .*<name>" --include=METADATA …/site-packages`.

| Package (pin) | On-disk size | Pulled in by (installed METADATA) | Uninstall test | Verdict | Evidence |
|---|---|---|---|---|---|
| `Cython==3.1.3` | 16 MB | `coqui_tts-0.27.1`: `Requires-Dist: cython>=3.0.0` (unconditional) | batch with scikit-learn: `PROBE PASS`, `probe_exit=0` | **kept** | test passes, but `pip install coqui-tts==0.27.1` re-adds Cython; dry-run (7.3) resolves `Cython-3.3.2`, so the pin is the only thing deleted |
| `scikit-learn==1.7.2` | 52 MB | `librosa-0.11.0`: `Requires-Dist: scikit-learn>=1.1.0` | same batch: `PROBE PASS`, `probe_exit=0` | **kept** | same reason; dry-run resolves `scikit-learn-1.9.1` |
| `gruut-lang-de==2.0.1` | 72 MB | `coqui_tts-0.27.1`: `Requires-Dist: gruut[de,es,fr]>=2.4.0` → `gruut` extras | uninstall de+es+fr, then English + `de`/`es`/`fr` synthesis: `PROBE PASS`, `probe_exit=0` (`lang de synth ok bytes=209484`, `es 122444`, `fr 247372`) | **kept** | runtime does not need them, but the resolver re-installs all three from the `coqui-tts` extra (7.3); 7.4 records the build-time alternative |
| `gruut-lang-es==2.0.1` | 129 MB | same | same run | **kept** | same |
| `gruut-lang-fr==2.0.2` | 28 MB | same | same run | **kept** | same |
| `audioread==3.0.1` | 164 KB | `librosa-0.11.0`: `Requires-Dist: audioread>=2.1.9` | uninstall → **FAIL** | **kept** | `librosa/core/audio.py:11: import audioread` → `ModuleNotFoundError: No module named 'audioread'`, reached from `TTS.utils.audio.numpy_transforms` (`from librosa import magphase, pyin`) |
| `soxr==1.0.0` | 540 KB | `librosa-0.11.0`: `Requires-Dist: soxr>=0.3.2` | uninstall → **FAIL** | **kept** | `librosa/core/audio.py:15: import soxr` → `ModuleNotFoundError: No module named 'soxr'` |
| `pooch==1.8.2` | 684 KB | `librosa-0.11.0`: `Requires-Dist: pooch>=1.1` | uninstall → **FAIL** | **kept** | `librosa/util/files.py:16: import pooch` → `ModuleNotFoundError: No module named 'pooch'` |
| `docopt==0.6.2` | 20 KB (`docopt.py`) | `num2words-0.5.14`: `Requires-Dist: docopt>=0.6.2` | uninstall → `PROBE PASS`, `probe_exit=0` | **kept** | test passes, but the resolver re-adds it (dry-run: `docopt-0.6.2`); nothing imports it on our path |
| `jsonlines==1.2.0` | 44 KB | `gruut-2.4.0`: `Requires-Dist: jsonlines~=1.2.0` | uninstall → **FAIL** | **kept** | `gruut/pos.py:40: import jsonlines` → `ModuleNotFoundError: No module named 'jsonlines'`, reached from `TTS.tts.utils.text.phonemizers.gruut_wrapper` |
| `typeguard==4.4.4` | 340 KB | `inflect-7.5.0`: `Requires-Dist: typeguard>=4.0.1` | uninstall → **FAIL** | **kept** | `inflect/__init__.py:81: from typeguard import typechecked` → `ModuleNotFoundError: No module named 'typeguard'`, reached from `english/number_norm.py` → `cleaners.py` |

Candidate total: **≈ 298 MB** (16 + 52 + 72 + 129 + 28 MB + ≈1.8 MB of small
packages). Zero of it is recoverable by editing `requirements.txt`.

Batch bisect actually run (each line is one container, `pip uninstall` list → result):

| # | Uninstalled | Result |
|---|---|---|
| 1 | audioread, soxr, pooch, docopt, jsonlines, typeguard | FAIL — `pooch` (librosa) |
| 2 | audioread, soxr, docopt, jsonlines, typeguard | FAIL — `audioread` (librosa) |
| 3 | soxr, docopt, jsonlines, typeguard | FAIL — `soxr` (librosa) |
| 4 | docopt, jsonlines, typeguard | FAIL — `typeguard` (inflect) |
| 5 | docopt, jsonlines | FAIL — `jsonlines` (gruut) |
| 6 | docopt | **PASS** |
| 7 | Cython, scikit-learn | **PASS** |
| 8 | gruut-lang-de, gruut-lang-es, gruut-lang-fr (+ de/es/fr synthesis) | **PASS** |

### 7.3 Why "passes the test" is not enough here (resolver evidence)

`pip install --dry-run --ignore-installed` inside the T4 image, with the network on
and no image modification (pip 24.0):

```
docker run --rm --entrypoint pip pg-tts:local install --dry-run --ignore-installed \
  --no-cache-dir --progress-bar off coqui-tts==0.27.1
→ Would install Cython-3.3.2 … audioread-3.1.0 … docopt-0.6.2 … gruut_lang_de-2.0.1 …
  gruut_lang_en-2.0.1 gruut_lang_es-2.0.1 gruut_lang_fr-2.0.2 … jsonlines-1.2.0 …
  pooch-1.9.0 … scikit-learn-1.9.1 … soxr-1.2.0 … typeguard-4.7.0 …
```

and the narrower run:

```
docker run --rm --entrypoint pip pg-tts:local install --dry-run --ignore-installed \
  --no-cache-dir --progress-bar off num2words==0.5.14 gruut==2.4.0 inflect==7.5.0 \
  librosa==0.11.0 scikit-learn==1.7.2
→ Would install … audioread-3.1.0 … docopt-0.6.2 … gruut_lang_en-2.0.1 … jsonlines-1.2.0 …
  pooch-1.9.0 … soxr-1.2.0 … typeguard-4.7.0 …   (no gruut_lang_de/es/fr: that is the coqui-tts extra)
```

So each of the six "PASS" candidates would come back **at a newer, unpinned
version** the moment the image is rebuilt without its line. That is a pin regression
with no byte saved, which is why they stay in `requirements.txt`. `pip show` in the
rebuilt image confirms the pins survived T4b: `Cython 3.1.3`, `scikit-learn 1.7.2`,
`gruut_lang_de/es 2.0.1`, `gruut_lang_fr 2.0.2`, `audioread 3.0.1`, `soxr 1.0.0`,
`pooch 1.8.2`, `docopt 0.6.2`, `jsonlines 1.2.0`, `typeguard 4.4.4`.

### 7.4 The one real saving, not taken (needs a Dockerfile change, not this task)

The three gruut language packs (229 MB unpacked) can be dropped **at image build
time** — `RUN pip uninstall -y gruut-lang-de gruut-lang-es gruut-lang-fr` after the
requirements install, or an equivalent prune — because row 8 shows the whole English
+ de/es/fr synthesis path passes without them (XTTS tokenizes its 17 languages
itself; `gruut` is only on the import graph). That is an image-build change, not a
`requirements.txt` edit, so it was **not implemented inside T4b's own file list**
(`requirements.txt` + this file only). **It has since been approved and implemented
in the Dockerfile — see §7.7**, which also records the measured size effect.

### 7.5 Image size and live checks after T4b

`requirements.txt` is unchanged by T4b, so the rebuild is fully cached and the size
is identical on both sides — recorded because `tasks.md` asks for before/after.
**These are the pre-prune numbers; the shipped image after the §7.7 Dockerfile prune
is in 7.7.3.**

| What | Before T4b | After T4b | Command |
|---|---|---|---|
| `inspect .Size`, `pg-tts:local` | 3,906,770,657 B | **3,906,770,657 B (Δ 0)** | `docker image inspect -f '{{.Size}}' pg-tts:local` |
| `inspect .Size`, `peter-griffin-tts-api:latest` | 3,906,770,789 B | **3,906,770,789 B (Δ 0)** | `docker image inspect -f '{{.Size}}' peter-griffin-tts-api:latest` |
| site-packages | 2.3 GB | **2.3 GB** | `docker run --rm --entrypoint sh pg-tts:local -c 'du -sh /usr/local/lib/python3.11/site-packages'` |
| build | — | exit 0, all layers `CACHED`, export 0.1 s | `docker build -t pg-tts:local voice_service` |

Live path after `docker compose build tts-api && docker compose up -d tts-api`:

```
curl -s http://localhost:8000/health
  → {"status":"healthy","device":"cpu","whisper":"base.en"}   (200, polled until ready)

curl.exe -s -X POST http://localhost:8000/synthesize -H 'Content-Type: application/json' \
  --data-binary @body.json -o synth.json -w 'http=%{http_code} time=%{time_total}'
  body.json = {"text":"Question one, what is photosynthesis?"}
  → http=200 time=9.428967
node -e "<the T4 assertion: RIFF header, media_type, words non-empty, start<end, stripped>"
  → RIFF audio/wav 5 OK   (node exit 0)
```

`python -m compileall -q voice_service` → exit 0; `npm run check` → 4 PASS lines,
`check passed.`, exit 0.

### 7.6 Not measured

- Whether a *future* `coqui-tts` version drops the `gruut[de,es,fr]` extra (which
  would make 229 MB removable from `requirements.txt` for real) — **not measured** —
  `pip install --dry-run coqui-tts==<next>` — only 0.27.1 was in scope.
- Ordered before/after for `docker image ls --tree` and `du -sh /` across the
  layer-level prune: the pre-prune image was replaced by the rebuild before those
  two commands ran on it — **not measured** — `docker image ls --tree pg-tts:local`
  / `docker run --rm --entrypoint sh pg-tts:local -c 'du -sh /'` — the layer deltas
  and `inspect .Size` in §7.7 are the measured comparison instead.

### 7.7 Layer-level pruning implemented in the Dockerfile

Two savings that `requirements.txt` cannot express, both proven before being
implemented (human-approved follow-up to T4b). `requirements.txt` is **unchanged**:
all pins stay, including `ffmpeg`'s consumers and the `gruut` chain.

```
voice_service/Dockerfile, runtime stage:

-     && apt-get install -y --no-install-recommends libsndfile1 ffmpeg \
+     && apt-get install -y --no-install-recommends libsndfile1 \

 RUN --mount=from=builder,source=/wheels,target=/wheels \
-    pip install --no-cache-dir --no-index --find-links=/wheels -r requirements.txt
+    pip install --no-cache-dir --no-index --find-links=/wheels -r requirements.txt \
+    && pip uninstall -y gruut-lang-de gruut-lang-es gruut-lang-fr
```

The uninstall runs in the same `RUN` as the install, so the files never reach a
committed layer (deleting them in a later layer would leave the bytes behind — the
same trap T1 hit with the wheelhouse).

#### 7.7.1 apt `ffmpeg` — scratch proof first

```
docker run --rm -v "<tmp>:/work" -v peter-griffin_tts-models:/models \
  -e TTS_HOME=/models -e HF_HOME=/models/hf -e XDG_CACHE_HOME=/models/cache \
  -e COQUI_TOS_AGREED=1 -e PROBE_LANG=de --entrypoint sh pg-tts:local \
  -c 'sh /work/no-ffmpeg.sh > /work/no-ffmpeg.log 2>&1'
# no-ffmpeg.sh: apt-get update; apt-get remove -y ffmpeg; apt-get autoremove -y;
#               command -v ffmpeg; ls libsndfile; python /work/probe.py
```

`remove` + `autoremove` also deletes ffmpeg's whole autoremovable closure, which is
exactly the set a build that never installs ffmpeg would not have: ~200 packages,
including `libavcodec61`, `libavformat61`, `libavfilter10`, `libsdl2-2.0-0`,
`libllvm19`, `mesa-libgallium`, `libx11-6`, `libglib2.0-0t64`, `libpng16-16t64`.
Result:

```
Removing ffmpeg (7:7.1.6-0+deb13u1) … (~200 packages removed)
ffmpeg: none
lrwxrwxrwx … /usr/lib/x86_64-linux-gnu/libsndfile.so.1 -> libsndfile.so.1.0.37
== probe
xtts load ok in 29.0s / synth ok in 7.2s bytes=151116 / align ok in 1.2s words=7
lang de synth ok bytes=153676 dur=3.20s
PROBE PASS   probe_exit=0
```

So: PyAV's bundled FFmpeg decodes Whisper input, soundfile writes XTTS WAV, and the
`ffmpeg` CLI is never used. Implemented.

#### 7.7.2 Built image — the pruned image itself

```
docker build --progress=plain -t pg-tts:local voice_service
  #16 [stage-1 3/8] RUN apt-get update && apt-get install … libsndfile1      DONE 4.2s
  #18 [stage-1 5/8] RUN … pip install … && pip uninstall -y gruut-lang-…    DONE 40.7s
  #22 exporting to image                                                    DONE 67.7s
build exit 0

docker run --rm --entrypoint sh pg-tts:local -c 'sh /work/image-state.sh'
  [1] which ffmpeg:            none
  [2] dpkg -l | grep -Ec '^ii  (ffmpeg|libav)':  0
  [3] libsndfile.so.1 -> libsndfile.so.1.0.37   present
  [4] gruut_lang_*:            gruut_lang_en (+ dist-info) only — de/es/fr gone
  [5] imports: pyexpat, xml.etree.ElementTree, ssl, sqlite3, soundfile, av,
      faster_whisper, TTS, torch, torchaudio, fastapi, uvicorn → all ok, none failed

docker run --rm --entrypoint sh pg-tts:local -c 'sh /work/image-audit.sh'
  weights in /root /models:    (empty)
  command -v git gcc cc make g++: none
  /root/.cache:                no-root-cache
  pip check:                   No broken requirements found.
  (gruut's de/es/fr requirements are extras, so `pip check` stays clean)

# full runtime path on the pruned image, model volume mounted:
python /work/probe.py  (PROBE_LANG=de,es,fr)
  xtts load ok in 27.3s / synth ok in 8.7s bytes=184908 / align ok in 1.4s words=7
  lang de synth ok bytes=209484 dur=4.36s
  lang es synth ok bytes=131148 dur=2.73s
  lang fr synth ok bytes=151116 dur=3.15s
  PROBE PASS   probe_exit=0
```

#### 7.7.3 Size, before → after

| What | Before (T4) | **After (T4b layer prune)** | Command | Status |
|---|---|---|---|---|
| `inspect .Size`, `pg-tts:local` | 3,906,770,657 B | **2,988,254,567 B** (−918,516,090 B, **−23.5 %**) | `docker image inspect -f '{{.Size}}' pg-tts:local` | measured |
| `inspect .Size`, `peter-griffin-tts-api:latest` | 3,906,770,789 B | **2,988,254,699 B** (same Δ) | `docker image inspect -f '{{.Size}}' peter-griffin-tts-api:latest` | measured |
| `docker image ls --tree` | not measured on the pre-prune image (replaced by the rebuild) | **DISK 2.99 GB / CONTENT 670 MB** | `docker image ls --tree pg-tts:local` | after measured |
| apt layer (runtime) | 457 MB (`libsndfile1 ffmpeg`) | **6.94 MB** (`libsndfile1`) | `docker history --no-trunc pg-tts:local` | measured, −450 MB |
| pip layer (runtime) | 2.65 GB (T1 §1.3; ≈2.43 GB after T4's triton/faster-whisper swap, derived) | **2.17 GB** (install + gruut prune in one layer) | `docker history --no-trunc pg-tts:local` | measured, ≈−229 MB from T4b |
| site-packages | 2.3 GB | **2.1 GB** | `docker run --rm --entrypoint sh pg-tts:local -c 'du -sh …/site-packages'` | measured |
| `du -sh /` in-container | not measured on the pre-prune image; 3.1 GB on the T1 image | **2.2 GB** | `docker run --rm --entrypoint sh pg-tts:local -c 'du -sh /'` | after measured |
| build context | 12.56 kB | 12.56 kB | `docker build --progress=plain` | unchanged |

Composition of the −918.5 MB: **−450 MB** apt layer (ffmpeg + its Debian closure) and
**−468 MB** pip layer, of which the gruut language packs are the measured 229 MB
(`du -sh` of the three directories in §7.2) and the remainder is T4's
triton/faster-whisper swap folded into that layer — derived from `docker history`,
not separately measured.

AC 3's literal target `inspect .Size ≤ 1.5e9` is **still not met** (2.99 GB, 1.99×);
the compressed CONTENT SIZE is now **670 MB**, which is inside the target for the
number that is actually pushed and pulled. §1.4 records the human's decision of
2026-12-14 on exactly that pair: **this 2.99 GB / 670 MB state is approved with
XTTS kept**, and §7.8 is the per-dependency justification AC 3 requires alongside
that approval.

#### 7.7.4 Live service after `docker compose build tts-api && docker compose up -d tts-api`

```
curl -s http://localhost:8000/health
  → {"status":"healthy","device":"cpu","whisper":"base.en"}   200

# node assertion: RIFF header, media_type audio/wav, words non-empty,
# every start<end, stripped and non-empty
POST /synthesize {"text":"Question one, what is photosynthesis?"}
  → http 200 8.125 s   en: RIFF audio/wav dur 3.339 words 5 OK   (node exit 0)
POST /synthesize {"text":"Hallo, das ist ein kurzer Test.","language":"de"}
  → http 200 8.805 s   de: RIFF audio/wav dur 3.798 words 5 OK   (node exit 0)
POST /synthesize {"text":"Hola, esta es una prueba corta.","language":"es"}
  → http 200 6.972 s   es: RIFF audio/wav dur 2.870 words 5 OK   (node exit 0)
```

Note on the non-English rows (the state as measured during T4b — since fixed):
at that point `aligner.align()` hard-coded `language="en"`, so the `words` for
German/Spanish audio were the English model's transcript of it (`"Hello,",
"Darcy", …`). That was T4's contract, not a T4b regression, and the assertion T4b
asks for (non-empty words, `start < end`) held. The review flagged it as a silent
change in `/synthesize` semantics for a documented request field; the fix is in
§9 — `align(audio_path, language=None)` takes the language and `main.py` passes the
request's `language` through.

`python -m compileall -q voice_service` → exit 0, no output. `npm run check` → 4 PASS
lines, `check passed.`, exit 0.

#### 7.7.5 Rollback

Both halves are independent and revert cleanly by editing the runtime stage back:
re-add `ffmpeg` to the `apt-get install` list, and/or drop the
`&& pip uninstall -y gruut-lang-de gruut-lang-es gruut-lang-fr` clause — then
`docker compose build tts-api && docker compose up -d tts-api`. Keeping either one
alone is proven to work (that is what 7.2/7.7.1 tested independently: the gruut packs
alone, and ffmpeg alone, each passed).

### 7.8 Per-dependency justification for the > 50 MB survivors (AC 3)

§7.2 justifies the eleven T4b pruning *candidates* (`Cython` 16 MB … `typeguard`
340 KB). AC 3 asks for the same for every large package the shipped image still
**carries** (≈ > 50 MB): name, size, why it cannot be removed without breaking XTTS
inference, and the test that proved it. This section is that table; §1.4 is the
human approval it is filed with.

Sizes: `docker run --rm --entrypoint sh petergriffin/tts-api:local -c
'cd /usr/local/lib/python3.11/site-packages && du -sh * | sort -hr'` (the shipped
2.99 GB image, 2026-12-14). `*.libs` directories belong to their sibling package and
are listed with it. "Pulled in by" is `pip show <pkg>` → `Required-by`.

Removal test, run once per package in an ephemeral container of the **shipped**
image with the `tts-models` volume mounted (`-e TTS_HOME=/models -e HF_HOME=/models/hf
-e XDG_CACHE_HOME=/models/cache -e COQUI_TOS_AGREED=1`):

```
pip uninstall -y <pkg> && python probe.py      # probe = the T4b production path:
                                               # TTS.api → XTTS v2 → tts_to_file(ref.wav)
                                               # → aligner.align(), asserting non-empty
                                               # stripped words with start < end
```

Baseline without an uninstall, same command: `xtts load ok in 74.6s / synth ok in
8.5s bytes=133708 / whisper model loaded: base.en (cpu) / align ok in 1.8s words=7
/ PROBE PASS`.

| Package (pin) | On-disk size | Pulled in by | Why it cannot be removed | Removal test (probe result) and failing import |
|---|---|---|---|---|
| `torch==2.8.0+cpu` | **722 MB** | `coqui-tts`, `coqui-tts-trainer`, `encodec`, `torchaudio` | It *is* XTTS's inference engine; no XTTS path exists without it. | **FAIL** — `TTS/utils/generic_utils.py:12: import torch` → `ModuleNotFoundError: No module named 'torch'` |
| `ctranslate2==4.8.5` + `ctranslate2.libs` | **146 MB** (66 + 80) | `faster-whisper` | Runs the Whisper weights for `align()`; the word timings are the `/synthesize` contract. | **FAIL** — `faster_whisper/transcribe.py:13: import ctranslate2` → `ModuleNotFoundError: No module named 'ctranslate2'` |
| `llvmlite==0.44.0` | **129 MB** | `numba` | `numba` JIT-compiles librosa's `pyin`/`magphase`, which the XTTS audio preprocessor imports at load time. | **FAIL** — `numba/core/config.py:17: import llvmlite.binding` → `ModuleNotFoundError: No module named 'llvmlite'` (chain: `TTS.utils.audio.numpy_transforms` → `librosa` → `numba`) |
| `scipy==1.15.3` (+ `scipy.libs` 27 MB) | **119 MB** (146 MB with `.libs`) | `coqui-tts`, `librosa`, `scikit-learn` | Imported during `from TTS.api import TTS`, before any model is loaded. | **FAIL** — `TTS/tts/utils/helpers.py:3: from scipy.stats import betabinom` → `ModuleNotFoundError: No module named 'scipy'` |
| `transformers==4.56.1` | **115 MB** | `coqui-tts` | The XTTS GPT-2 backbone class comes from `transformers`; import-time dependency. | **FAIL** — `TTS/tts/layers/xtts/gpt.py:8: from transformers import GPT2Config` → `ModuleNotFoundError: No module named 'transformers'` |
| `av==16.0.1` + `av.libs` | **115 MB** (34 + 81) | `faster-whisper` | PyAV decodes the WAV that Whisper transcribes; this is the FFmpeg replacement §7.7.1 relies on. | **FAIL** — XTTS loads and synthesizes (`synth ok in 10.4s`), then `faster_whisper/audio.py:15: import av` → `ModuleNotFoundError: No module named 'av'` |
| `sympy==1.14.0` | **80 MB** | `torch` | `torch.fx` imports it during `transformers`' `GenerationMixin`, which XTTS's GPT imports at load time. | **FAIL** — `torch/fx/experimental/symbolic_shapes.py:3: import sympy` → `ModuleNotFoundError: No module named 'sympy'`, re-raised by `transformers` as `Could not import module 'GenerationMixin'` |
| `onnxruntime==1.28.0` | **58 MB** | `faster-whisper` | **Not required by our path** (see below): kept because `faster-whisper` declares it unconditionally, so deleting the pin only re-installs it newer, and an image-layer prune is a follow-up outside this round. | **PASS** — `align ok in 1.7s words=7 / PROBE PASS / probe_exit=0`. With `vad_filter=False` faster-whisper never imports it (onnxruntime serves the Silero VAD); the real removal would be `pip uninstall -y onnxruntime` inside the install `RUN`, i.e. the §7.7 technique, not a `requirements.txt` edit. **Deferred nit, measured and recorded rather than silently omitted.** |
| `scikit-learn==1.7.2` | **52 MB** | `librosa` | Cross-referenced from §7.2 (candidate #2): the probe **passes** without it, but `librosa` declares it and `pip install` re-resolves `scikit-learn-1.9.1`, so no byte is saved by deleting the pin. | **PASS** — batch #7 in §7.2 (`Cython` + `scikit-learn`): `PROBE PASS`, `probe_exit=0`; dry-run in §7.3 re-installs `scikit-learn-1.9.1` |

Everything else in site-packages is below the AC's ~50 MB line and is out of this
table's scope (`numpy` 47 MB, `gruut_lang_en` 38 MB, `numba` 36 MB, `babel` 33 MB,
`matplotlib` 32 MB, …; `sklearn` at 52 MB is included above even though §7.2 already
covers it). The T4b candidates between 340 KB and 16 MB are in §7.2.

**Honest summary for the AC:** seven of the nine packages above fail the production
path when uninstalled, with the failing import recorded; `scikit-learn` and
`onnxruntime` do not, and are justified by the resolver (they would come back) plus
"a layer-level prune is a follow-up, not this round". No large package is left with
"could not be bothered".

---

## 8. Daily startup: compose surface (T5)

Implemented in `compose.yaml` on `tts-api` only: `image: petergriffin/tts-api:local`
alongside the existing `build:`, `restart: unless-stopped`, and a stdlib-only
healthcheck. Ports, the `tts-models` volume, every env line, and `./output` are
unchanged; no `depends_on: condition: service_healthy` was added anywhere (the
backend keeps its plain `depends_on: [tts-api]`).

### 8.1 Config and the one explicit build

| Check | Result | Command |
|---|---|---|
| config valid | **exit 0**, 3 services (`tts-api`, `backend`, `web`); only the pre-existing warnings (`GITHUB_TOKEN`/`OPENROUTER_TOKEN` unset, `version` obsolete) | `docker compose config -q` |
| healthcheck as applied | `{"Test":["CMD","python","-c","import urllib.request; urllib.request.urlopen('http://127.0.0.1:8000/health', timeout=4)"],"Interval":30000000000,"Timeout":5000000000,"StartPeriod":600000000000,"Retries":3}` → 30 s / 5 s / 600 s / 3 | `docker inspect -f '{{json .Config.Healthcheck}}' peter-griffin-tts-api-1` |
| explicit build | exit 0, **3.9 s**, every step `CACHED`, `#23 naming to docker.io/petergriffin/tts-api:local` | `docker compose build tts-api` |
| tag after the build | `petergriffin/tts-api:local`, image id `sha256:f9e3ebffa89d…` | `docker image inspect petergriffin/tts-api:local` |
| image size after the build | **2,988,254,699 B** — byte-identical to the T4b `peter-griffin-tts-api:latest` (§7.7.3), i.e. T5 added no layer | `docker image inspect -f '{{.Size}}' petergriffin/tts-api:local` |

### 8.2 Cached starts (`tts-models` volume already populated, §4/§6.5)

Timings are wall clock on this host. "container start" is `.State.StartedAt`;
`xtts: ready in …` and `whisper model loaded: …` are the app's own log lines with
`docker compose logs --timestamps`.

| Run | `up -d` wall clock | `Building` lines | container start → uvicorn up | → `xtts: ready` | → `whisper model loaded` | container start → `/health` 200 |
|---|---|---|---|---|---|---|
| **A** — first run after the compose change (tts-api recreated; backend image did not exist yet, see 8.4) | **52.7 s**, of which the backend build is 12.1 s (base image) + 32.4 s (gradle) | 1 — `peter-griffin-backend`, **never `tts-api`** | 10:05:12.62 → 10:05:31.86 (**19.2 s** of Python imports) | 10:05:42.55 (10.7 s) | 10:05:43.08 | ≈ **30.5 s** |
| **B** — `docker compose down` then `up -d` | **1.1 s** | **0** | 10:06:08.29 → 10:06:26.22 (17.9 s) | 10:06:36.95 (10.7 s) | 10:06:37.46 | ≈ **29 s** |
| **C** — second `down` + `up -d`, polled to the second | **1.02 s** | **0** | — | — | — | **32.1 s** from container start / **32.4 s** from the `up -d` invocation (`10:07:36.959Z` → `10:08:09.035Z`) |

Commands:

```
docker compose down; docker compose up -d          # timed with [Diagnostics.Stopwatch] / `time`
curl.exe -s -o NUL -w '%{http_code}' http://localhost:8000/health     # polled every ~1 s until 200
docker compose ps --format '{{.Name}}\t{{.Image}}\t{{.Status}}'
docker compose logs --since 3m tts-api | Select-String 'downloading' | Measure-Object
```

| Check | Result |
|---|---|
| no weights re-downloaded | `downloading` lines since the last 3 min: **0** in runs A, B and C |
| `ps` after models are cached | `peter-griffin-tts-api-1  petergriffin/tts-api:local  Up 56 seconds (healthy)`; backend/web plain `Up` |
| healthcheck transition (`docker inspect … .State.Health.Log`) | `10:07:52.28` exit 1 `ConnectionRefusedError` (uvicorn not bound yet) → `10:07:57.37`, `10:08:02.48`, `10:08:07.58` exit 1 `HTTP Error 503: Service Unavailable` (XTTS still loading) → `10:08:12.69` **exit 0** → `Status: healthy`, `FailingStreak: 0` |
| `/health` body when healthy | `{"status":"healthy","device":"cpu","whisper":"base.en"}` 200 |
| `npm run check` after the change | 4 PASS lines, `check passed.`, exit 0 |

Two details a reviewer should not have to rediscover:

1. **The 30 s interval is not what the log shows during `start_period`.** The probes
   above are ~5 s apart, not 30 s: Docker (25+) uses its `--health-start-interval`
   default of **5 s** inside `start_period`, so a start that becomes ready in ~30 s
   is detected on the first minute instead of waiting a full interval. After
   `start_period` ends the configured `interval: 30s` applies. Nothing in compose
   needs to change; `docker inspect` above is the authority.
2. **`start_period: 600s` is cosmetic-but-honest**, as `design.md` §6 says: compose
   does not restart on `unhealthy` and there is no health-gated `depends_on`, so the
   503s logged during the ~30 s cached load are never surfaced as a restart.

### 8.3 First run (empty volume) — not re-run here

T5 did **not** delete the volume to time a from-scratch start: `docker compose down -v`
destroys `tts-models` (≈2.0 GB, §6.5) and forces the full download, which is T2's
measurement, not a change T5 makes. The first-run figures stay as measured there:

| What | Value | Source |
|---|---|---|
| first run, empty volume → ready | `xtts: downloading…` → `xtts: ready in 148.3s` → whisper loaded; `/health` 200 in the same bootstrap | §4 |
| faster-whisper checkpoint on a first `get_whisper()` | +141 MB fetched once into the volume (§6.5), silently | §6.5 |
| `ps` during that window | `health: starting` for up to `start_period` (600 s), never `unhealthy` while the ~2 GB download is in progress | `design.md` §6, applied in 8.1 |

`not measured` for T5 specifically — `docker compose down -v && docker compose up -d`
— deliberately not run: destructive to the 2.0 GB model volume and already covered by
T2 §4.

### 8.4 Deviation worth the reviewer's attention

Run A's `docker compose up -d` printed **one `Building` line — for
`peter-griffin-backend`, not `tts-api`.** Cause: this host had no
`peter-griffin-backend` image (only `petergriffin/tts-api:local`, `pg-tts:local`,
`peter-griffin-web:latest`), and `backend:` still has `build:` **without** an
`image:`, so compose builds it whenever the image is absent. `tts-api` was
**never** rebuilt: it went `Recreate` → `Recreated` → `Started` against
`petergriffin/tts-api:local`, and runs B and C (after that one backend image
existed) show **0** `Building` lines in **1.1 s / 1.0 s**.

So the T5 criterion ("`up -d` output has no `Building`") holds for the daily-start
case — every run from the second one on — and the once-per-host backend build is
pre-existing compose behaviour outside T5's file list (`tasks.md` T5 forbids other
edits; adding `image: petergriffin/backend:local` to `backend:` is the same trick
and would be a follow-up decision, not a drive-by change here).

### 8.5 `down -v` warning

**`docker compose down -v` deletes the `tts-models` volume** (`peter-griffin_tts-models`,
≈2.0 GB: XTTS v2 1.7 GB + faster-whisper `base.en` 141 MB). The next `up -d` is a
first run again: ~2.5 min of download before `/health` turns 200, with
`health: starting` (not `unhealthy`) for up to the 600 s `start_period`. Use plain
`docker compose down` / `up -d` for daily stops and starts — that is what the
timings in 8.2 measure (1–2 s up, ~32 s to healthy, zero downloads).

### 8.6 Rollback for T5

Revert `compose.yaml` to the T4b version (drop `image:`, `restart:`, `healthcheck:`):
`git checkout -- compose.yaml` would also drop T2's volume/env lines, so revert the
three blocks by hand. Nothing else reads the new keys; the existing
`peter-griffin-tts-api:latest` tag keeps working, and `docker compose build tts-api`
re-creates `petergriffin/tts-api:local`.

---

## 9. Review fixes and final verification (2026-12-14)

The review (`review.md`) returned "request changes" on the evidence layer plus the
code/record findings 1–3, 5–6 and 10–12. This section is the evidence for that
round. Findings 4 (commit the feature folder), 7–9 (deferred nits, §9.7), 13
(informational) and 14 (a verifier reading) are handled where they belong, not in
code. No backend or frontend file is touched; `scripts/deploy.mjs`,
`_xtts_cached()` and the builder torch double-fetch are explicitly deferred (see
the end of this section).

### 9.1 What changed

| File | Change |
|---|---|
| `voice_service/main.py` | `_synthesize()` raises the designed **fast 503** when Whisper is not loaded (loading → `models are still loading`, failed → `whisper unavailable: <reason>`) **before** `get_tts()` and before any lock; `align(audio_path, language=language or "en")`; `_health_body()` reports `"provider": "xtts_v2"` in the healthy **and** the loading/degraded body. |
| `voice_service/aligner.py` | `align(audio_path, language=None)` passes the language to `model.transcribe`; `None`/empty means auto-detect (English-only checkpoints resolve to `en` themselves). Exports and the bare-name → `Systran/faster-whisper-<name>` mapping unchanged. |
| `compose.yaml` | `tts-api` env gains `WHISPER_MODEL=base.en` (design §6's contract; behaviour identical to the code default). |
| `docs/PROJECT_MAP.md` | Log marker corrected to `whisper model loaded: …`; `/health`'s `provider` field, the `language` pass-through, the English-only alignment limitation and "compose sets `WHISPER_MODEL`" documented. |
| `docs/specs/tts-image-slimming/*` | §1.4 records the AC 3 approval, §7.8 the > 50 MB justification, §7.7.4's stale `language="en"` note corrected, `progress.md` reconciled to T1–T9. |

### 9.2 Static checks

```
python -m compileall -q voice_service          # exit 0, no output
npm run check                                  # 4 PASS lines, check passed., exit 0
  PASS frontend lint / frontend build /
       backend test (9 test(s), 0 failure(s), 0 error(s), 0 skipped) / python syntax
docker compose config -q                       # exit 0 (only the pre-existing
                                               # unset-token + obsolete `version` warnings)
```

### 9.3 Build, image size, `/health`

```
docker compose build tts-api
  → #23 naming to docker.io/petergriffin/tts-api:local done / DONE 0.3s / Image built
docker image inspect -f '{{.Size}}' petergriffin/tts-api:local
  → 2,988,259,100 B
docker image ls --tree petergriffin/tts-api:local
  → DISK 2.99 GB / CONTENT 670 MB
```

The re-measured size is **+401 B** over the approved 2,988,254,699 B — the new
source lines in `main.py`/`aligner.py` — and is the same **2.99 GB / 670 MB** state
§1.4 approves. `docker compose up -d tts-api` reached healthy in **39.9 s** and:

```
GET /health → 200
{"status":"healthy","provider":"xtts_v2","device":"cpu","whisper":"base.en"}
```

### 9.4 `/synthesize`, English and German (node assertion = RIFF header,
`media_type audio/wav`, `words` non-empty, every `start < end`, stripped)

```
POST /synthesize {"text":"Question one, what is photosynthesis?"}
  → http=200 time=9.597930
  → RIFF audio/wav dur 3.755 words 5 Question|1.|What|is|photosynthesis? OK   (node exit 0)

POST /synthesize {"text":"Hallo, das ist ein Test.","language":"de"}
  → http=200 time=7.277096 (re-run after restart: 7.989605)
  → RIFF audio/wav dur 2.923 words 5 Hello,|that's|his|time|test. OK          (node exit 0)
```

**Honest limitation:** the language now reaches `align()`, but `base.en` is an
English-only checkpoint, so faster-whisper itself overrides it and says so in the
log:

```
The current model is English-only but the language parameter is set to 'de'; using 'en' instead.
```

So the German row's `words` are English text (before the fix they were too, but
*unconditionally*). A German transcript needs a multilingual checkpoint
(`WHISPER_MODEL=base`, a ~141 MB fetch into the volume), which is not this round;
the product path never sends a language, so no reel is affected. Recorded here so
the code's `language` plumbing is not read as "German words are German".

### 9.5 The Whisper-loading window returns 503 fast (review finding 6)

Live, after `docker compose restart tts-api`, POSTing the fixed sentence every
250 ms (`curl -m 2`):

```
 0.03 s → (connection refused: uvicorn not bound yet)
 7.69 s → 503 0.009535 s
 7.98 s → 503 0.003817 s
 …        every 503 during loading is 3–15 ms
21.38 s → curl exit 28 (2.0 s limit): both models ready, real inference started
```

And the window the review named is visible in the log between those 503s:

```
2026-12-14T11:20:27.8279002Z POST /synthesize 503
2026-12-14T11:20:27.8333004Z xtts: ready in 11.2s
2026-12-14T11:20:28.1171166Z POST /synthesize 503     ← XTTS ready, Whisper not yet
2026-12-14T11:20:28.3195392Z whisper model loaded: base.en (cpu)
```

Deterministic in-process proof (fresh container, XTTS stubbed ready, Whisper
unloaded):

```
docker run --rm -v "<tmp>:/work" --entrypoint python petergriffin/tts-api:local /work/gate.py
  loading: HTTPException status=503 detail='models are still loading' elapsed=0.0000s
  failed:  HTTPException status=503 detail='whisper unavailable: simulated load failure' elapsed=0.0000s
  GATE PASS
```

Before the fix the same state took `_inference_lock` and blocked inside `align()`
on the aligner's load lock (~1 s cached, up to ~35 s on a cold volume; measured 6.5 s
once in the original T2 run).

### 9.6 Differential/clean-tree checks

```
git status --porcelain --untracked-files=all
  → modified: AGENTS.md, compose.yaml, docs/PROJECT_MAP.md, docs/RELEASE.md,
    voice_service/{Dockerfile,aligner.py,main.py,ref.wav,requirements.txt}
  → untracked: voice_service/.dockerignore, docs/specs/tts-image-slimming/*
git diff --stat -- backend frontend          → empty
```

Only the feature's allowlisted files; no backend/frontend edit, no commit. The
feature folder is still untracked in this working tree — it must be added with the
feature commit (`review.md` finding 4); that is a human/git step, not a code one.

### 9.7 Deferred nits (measured, not fixed in this round)

- `scripts/deploy.mjs`'s 300 s health wait leaves ~2 minutes of slack on a cold
  first run (`review.md` finding 7) — `scripts/` is outside the task allowlist; a
  longer `timeoutMs` for the TTS probe is a follow-up.
- `_xtts_cached()` does not include `hash.md5` and mirrors Coqui's cache path by
  hand (`review.md` finding 8) — marker-level only; follow-up.
- The builder's redundant `pip download torch==2.8.0+cpu` and the comment that
  credits the requirements filter instead of `PIP_CONSTRAINT`
  (`review.md` finding 9) — documentation/cost nit; follow-up.
- `onnxruntime` 58 MB passes the full probe when uninstalled (§7.8); pruning it
  would be a §7.7-style image-layer change and is left for the same follow-up as
  the two nits above, so the approved 2.99 GB number stays the shipped one.

