---
status: draft
owner: planner
depends_on: [spec.md]
---

# Design: tts-image-slimming

Companion to `spec.md` (approved with two clarifications: Phase 3 stays a
measured gate, and the image-size target is flexible). This document chooses the
architecture; it does not order the work (that is `tasks.md`) and it is not
implemented yet.

## Decisions at a glance

| # | Question | Decision |
|---|---|---|
| 1 | Build layout | Two stages. `builder` installs from pinned requirements with BuildKit pip cache; `runtime` installs only from a wheelhouse and carries no git, compiler, headers, or pip cache. |
| 2 | The `-e git+…coqui-ai-TTS` pin | Replace it with the PyPI release `coqui-tts==0.27.1` (validated by a synthesis test). That removes the need for git and a VCS checkout anywhere in the image. Fallback: non-editable `git+https://…@<sha>` in the builder only, so the runtime still has no git. |
| 3 | Model storage | One named volume `tts-models` mounted at `/models`; `TTS_HOME=/models`, `HF_HOME=/models/hf`, `XDG_CACHE_HOME=/models/cache`, `COQUI_TOS_AGREED=1`. Weights never enter an image layer. |
| 4 | Startup | XTTS moves off import-time loading into a background bootstrap thread; `/health` answers 503 `status:"loading"` immediately, then 200 `healthy` or 503 `degraded`. Retry = restart the container. |
| 5 | `ref.wav` | Reproducible `ffmpeg` trim to mono 24 kHz 16-bit, 20–30 s, ≈1.2 MB. Pre-trim audio is recovered from git history, not committed again. |
| 6 | Alignment | `faster-whisper` (`base.en`, int8) plus removal of the `triton` pin. `align()` keeps its signature and output shape; word text is stripped. |
| 7 | Phase 3 | Measured gate only: scratch Piper image and a scratch hosted-TTS probe, same five sentences, one decision record, one recommendation, follow-up boundary. Default provider stays XTTS. |
| 8 | Compose | `image: petergriffin/tts-api:local` + `build:` fallback, named volume, `restart: unless-stopped`, healthcheck with `start_period: 600s`. `up -d` never rebuilds once the image exists. |
| 9 | Wire contract | `POST /synthesize` byte-for-byte the same JSON; backend and frontend untouched. |
| 10 | Size tolerance | ≤ 1.5 GB target; 1.5–2.0 GB accepted with per-dependency justification; > 2.0 GB needs human approval (spec AC 3). |

Port contract unchanged: backend **8080**, TTS **8000**, web **3000**.

---

## 1. Build architecture

### Current problems, concretely

`voice_service/Dockerfile` is single-stage `python:3.11-slim`, installs `git`
and (implicitly) a compiler into the runtime, predownloads XTTS at line 38 and
Whisper at line 44 *into image layers*, copies an 86 MB `ref.wav`, and has no
`.dockerignore`, so `__pycache__/` and a 62 KB `output.wav` are in the build
context. The 2.02 GB of weights are therefore exported, compressed, and stored
three times over (layer, cache, container) — that export is what stalls Docker
Desktop on a 16 GB laptop.

### Target shape

```
stage builder: python:3.11-slim
  apt: build-essential (compilers, only here)
  pip (cache mount /root/.cache/pip):
    - torch==2.8.0+cpu torchaudio==2.8.0+cpu from https://download.pytorch.org/whl/cpu
    - pip wheel --wheel-dir /wheels -r requirements.txt
stage runtime: python:3.11-slim
  apt: libsndfile1, ffmpeg            (no git, no curl, no compilers)
  pip install --no-index --find-links=/wheels -r requirements.txt
  COPY main.py aligner.py ref.wav
```

Requirements for this section:

1. **CPU torch first, from the CPU index.** The plain PyPI `torch==2.8.0` Linux
   wheel depends on the `nvidia-*` CUDA set and `triton`; the `+cpu` wheel does
   not. `==2.8.0` matches `2.8.0+cpu` under PEP 440 (a version specifier without
   a local segment matches any local version of that release), so the later
   `-r requirements.txt` pass keeps the CPU wheel instead of replacing it. Keep
   this ordering in the builder and assert it in the runtime with
   `pip list | grep -c nvidia` = 0.
2. **Wheelhouse, not a second install.** `pip wheel` in the builder resolves
   once and produces wheels in `/wheels`; the runtime stage installs from them
   with `--no-index`. Consequences: no compiler in the runtime, no resolution
   differences between stages, and a runtime `pip` that never touches the
   network. The BuildKit pip cache mount keeps a rebuild after a single pin
   change from re-downloading 200 MB.
3. **No git and no VCS checkout at runtime.** Today both exist only because
   `requirements.txt` pins `-e git+https://github.com/idiap/coqui-ai-TTS@ccc75ae…`.
   Verified facts that make replacement viable: `coqui-tts` is published on
   PyPI by the same maintainers (MPL-2.0), the pinned dependency set matches the
   0.27.x era (`coqui-tts-trainer==0.3.1`, `torch==2.8.0`), and 0.27.1's metadata
   requires `coqui-tts-trainer<0.4,>=0.3` and `transformers>=4.52.1` with no
   upper bound — compatible with the current pins. Do **not** jump to 0.28.0: it
   requires `coqui-tts-trainer>=0.4`, `huggingface-hub>=0.36`, and
   `transformers>=4.57`, which forces three unrelated upgrades.
   - Primary: `coqui-tts==0.27.1` (pure-Python manylinux wheel, no build step).
   - Validation is mandatory, not assumed: a fixed sentence must synthesize
     successfully with the XTTS v2 checkpoint, `words` must be non-empty, and
     the human A/B listen (AC 5) compares against the pre-change audio. Record
     the chosen version and the observed behaviour in the feature folder.
   - Fallback if 0.27.1 misbehaves: keep the commit pin but install it
     **non-editable** in the builder (`pip wheel git+https://…@ccc75ae`), which
     copies the package into site-packages and needs git only in the discarded
     stage. AC 6 then still holds for the runtime; say so explicitly in the
     verification notes.
4. **`setuptools<81` constraint disappears with the Whisper swap.** That
   constraint exists because `openai-whisper` ships only an sdist whose
   `setup.py` imports `pkg_resources`. Removing `openai-whisper` (Phase 2)
   removes the constraint and the compiler requirement from the builder as well.
   If Phase 2 keeps `openai-whisper`, keep the constraint.
5. **No `curl` in the image.** The healthcheck is implemented in compose with
   the stdlib: `python -c "import urllib.request; urllib.request.urlopen('http://127.0.0.1:8000/health', timeout=4)"`,
   which exits non-zero on a 503 or a timeout. `curl` leaves the apt list.
6. **`.dockerignore` for `voice_service/`** (new file):
   `__pycache__/`, `*.pyc`, `output/`, `output.wav`, `.git/`, `.env*`,
   `.venv/`, `.tts_cache/`, `*.log`, `Dockerfile`, `.dockerignore`.
   Never excluded: `main.py`, `aligner.py`, `ref.wav`, `requirements.txt`.
   Expected effect: build context drops from ~87 MB to <5 MB and the log's
   `transferring context` line becomes the cheap check for AC 6.

Risks specific to this section are in §9 (editable pin, torch index, AC 6
narrowing).

---

## 2. Model volume and startup

### Where Coqui actually writes (verified against upstream source)

- `ModelManager.__init__` sets `output_prefix = get_user_data_dir("tts")`, and
  `trainer.io.get_user_data_dir` returns `$TTS_HOME` when set, else
  `$XDG_DATA_HOME`, else `~/.local/share` — so models land in `$TTS_HOME/tts`.
- XTTS v2 is a **Hub** model: `.models.json` says
  `repo_id: tts-hub/XTTS-v2`, `tos_required: true`, `ignore: [samples/*, dvae.pth]`.
  The weights therefore arrive through `huggingface_hub.snapshot_download` into
  the **HF cache**, not into `TTS_HOME`. `dvae.pth` is already excluded upstream.
- `tos_agreed()` returns true when `COQUI_TOS_AGREED == "1"`, which is exactly
  the non-interactive replacement for today's `echo "y" |` pipe.
- Whisper caches under `$XDG_CACHE_HOME/whisper` (openai) or the HF cache
  (faster-whisper).

### Volume contract

```
volume tts-models -> /models
  TTS_HOME=/models            -> /models/tts/tts_models--…--xtts_v2/tos_agreed.txt
  HF_HOME=/models/hf          -> /models/hf/hub/models--tts-hub--XTTS-v2/…
                                 /models/hf/hub/models--Systran--faster-whisper-base.en/…
  XDG_CACHE_HOME=/models/cache-> torch hub, matplotlib, numba, (whisper if kept)
  COQUI_TOS_AGREED=1
```

One volume, one reset lever (`docker compose down -v`), and the volume name is
stable so `docker volume ls` is the AC 2 proof.

### First-run bootstrap

`main.py` currently constructs `TTS(...)` at import time (line 38), so uvicorn
does not start listening until the model is on disk. With weights moved into a
volume, the first start would be minutes of silent "container starting". Replace
that with a state machine:

| State | `/health` | `/synthesize`, `GET /?text=` |
|---|---|---|
| `loading` | 503 `{"status": "loading", "detail": "downloading XTTS v2 <n>%", "whisper": …, "device": "cpu"}` | 503 "models are still loading" |
| `ready` | 200 `{"status": "healthy", "device": "cpu", "whisper": "base.en"}` | normal |
| `failed` | 503 `{"status": "degraded", "detail": "<reason>"}` | 503 with the reason |

Implementation shape (pseudocode, not final code):

```python
_state = {"xtts": "loading", "whisper": "loading", "error": None}
_bootstrap_lock = threading.Lock()

def _bootstrap():
    # runs in a daemon thread started from the startup handler
    try:    load_xtts()        # writes to /models/hf, logs one line when ready
    except Exception as exc: _state["xtts"] = "failed"; _state["error"] = str(exc)
    try:    get_whisper()      # same singleton as today, one load marker
    except Exception as exc: _state["whisper"] = "failed"

@app.on_event("startup")
def start():
    Thread(target=_bootstrap, daemon=True).start()
```

Rules that fall out of this:

1. `get_tts()` raises `503` while `loading`/`failed` and never blocks on the
   bootstrap lock; `_inference_lock` is taken only around actual inference, so a
   request arriving during the download gets a fast 503 instead of a hold.
2. Log markers are one line per event, greppable and stable (the existing
   `whisper model loaded: <name> (<device>)` marker is kept; XTTS gets sibling
   markers `xtts: downloading…`, `xtts: ready in <s>`).
3. Retry is "restart the container" (spec AC 2/limits). No in-process retry
   loop: a partially downloaded HF tree plus a retry loop is a good way to
   produce a half-populated cache and a confusing failure.
4. The startup stale-output sweep (`_sweep_stale_outputs`) stays where it is and
   still runs immediately, not behind the bootstrap thread.

`GET /` with no `text` keeps its healthy body. While loading it returns the same
503 shape as `/health` (existing behaviour, unchanged code path).

---

## 3. `ref.wav` trim

Measured today: 86,286,594 bytes, 489.15 s, 2 channels, 44,100 Hz, 16-bit PCM.
XTTS resamples the speaker clip internally, so stereo 44.1 kHz buys nothing but
bytes.

Reproducible command (run from `voice_service/`, output replaces `ref.wav`):

```bash
ffmpeg -y -ss <start> -t <length> -i ref.wav \
  -ac 1 -ar 24000 -c:a pcm_s16le -map_metadata -1 ref.trim.wav
```

- `<length>` = 24 s, `<start>` = the first offset of continuous speech found by
  scanning for a low-silence window (a few candidate offsets, listen, pick one).
  24 s × 24,000 Hz × 2 B = **≈1.15 MB**, comfortably inside the 20–30 s / <10 MB
  bound.
- Constraints on the window: continuous speech from the same speaker, no music,
  no laughter-only segment, no long pause, and not the very start of the
  recording (clips often begin with a breath or a level ramp).
- Record the chosen `<start>` and `<length>` in the feature folder so the trim is
  reproducible, and note the command next to the `COPY ref.wav` line.

**A/B without bloating the repo or the image.** Do not commit new audio
(AGENTS.md forbids WAV artifacts, and a second copy would grow every clone):

1. Pre-change audio: the current `ref.wav` is already in git history, so
   `git show d1f6c8b:voice_service/ref.wav > /tmp/ref.orig.wav` recovers it with
   no new blob.
2. Generate the same fixed sentence twice — once against `/tmp/ref.orig.wav`,
   once against the trimmed file — into a scratch directory that is already
   ignored (e.g. `voice_service/output/`, gitignored) or
   `$env:TEMP`/`/tmp`.
3. Store only the *paths, checksums, and the human verdict* in the feature
   folder. The audio itself stays uncommitted.

Same trim applies to the image; the Dockerfile copies the trimmed file.

---

## 4. Alignment (Phase 2)

### Option A: `faster-whisper` (chosen)

- CTranslate2 int8 Whisper. Model ids: `Systran/faster-whisper-base.en` (~74 MB
  int8) or `…-tiny.en` (~39 MB), fetched through `huggingface_hub` into
  `HF_HOME`, i.e. the same volume as XTTS.
- Package cost: `ctranslate2` 27 MB, `onnxruntime` ~16 MB, `av` ~4 MB wheel
  (bundles its own FFmpeg libs) — call it **+50–90 MB installed**.
- Package saving: `openai-whisper` (0.8 MB sdist) + `tiktoken` (1.1 MB) leave,
  and the model file halves (145 MB → ~74 MB in the volume).
- Honest conclusion: **faster-whisper is a latency and RAM win, not an image-size
  win.** Its justification is that alignment currently costs ~1–3 s per line on
  CPU with openai-whisper and the reel makes one alignment call per line. Report
  it that way in the decision notes; do not claim a size win.

### Option B: `openai-whisper` minus `triton`

- The `triton==3.4.0` line is explicit in `requirements.txt`; the CPU torch wheel
  does not need it and nothing in this code path imports it (`torch.compile` is
  never used). Removing the line drops a **148 MB wheel** — the single largest
  removable package in the image.
- Cost: keeps `openai-whisper` (sdist build, `setuptools<81` constraint) and its
  slower CPU path.

### Decision

Do **both**, in this order, because they are independent:

1. Remove the `triton` pin. This is the size win and it is low risk (validate
   with one synthesis + one alignment run).
2. Swap `openai-whisper` → `faster-whisper`, because per-line alignment latency
   is a product-visible cost (each reel line waits on it) and it also halves the
   cached model. If the measured latency gain is not real (§ measurement plan),
   keep `openai-whisper` and record that the swap was rejected on evidence.

### `align()` contract (unchanged outside, new inside)

```python
WHISPER_MODEL = os.environ.get("WHISPER_MODEL", "base.en")  # "base.en" | "tiny.en" | full HF id

class WhisperUnavailable(RuntimeError): ...     # kept, same name and role
def is_loaded() -> bool: ...                    # for /health
def load_error() -> str | None: ...             # for /health
def get_whisper() -> WhisperModel: ...          # singleton, lock, one load marker
def align(audio_path) -> list[dict]: ...        # [{"word": str, "start": float, "end": float}]
```

`align()` rules:

- `model.transcribe(str(path), word_timestamps=True, language="en", vad_filter=False)`
  and iterate `segment.words`.
- `word.strip()`; skip empties. **This is load-bearing**: the player renders
  `word` verbatim inside a `<span>` plus a literal space, so a leading space from
  Whisper would render as a double gap.
- Skip entries where `start`/`end` are missing, or `end <= start` (keep the
  invariant the backend and the spec assertion rely on).
- Timings stay clip-relative (one clip in, one clip out — no offset arithmetic).
- Name mapping: a bare `base.en`/`tiny.en` maps to `Systran/faster-whisper-<name>`;
  anything containing `/` is treated as an explicit HF repo id.
- The load failure is cached (`_whisper_error`) exactly as today, so a broken
  download is attempted once, not once per line.
- `main.py` imports stay the same names, so its call sites do not change.

### Measurement plan (AC 9)

| Metric | Command |
|---|---|
| Image size before/after | `docker image inspect -f '{{.Size}}' <tag>` and `docker history --no-trunc <tag>` |
| Idle RAM | `docker stats --no-stream tts-api` 60 s after `/health` = 200 |
| RAM while aligning | `docker stats --no-stream` polled during a 5-line loop |
| Per-line alignment time | timed `POST /synthesize` over **5 fixed sentences × 3 runs**, reporting mean/max; also isolate with a one-off script timing only `align()` |
| Model size on disk | `docker run --rm -v tts-models:/m alpine du -sh /m/hf/hub/models--Systran--*` |

Benchmark both `base.en` and `tiny.en` once, then pick the default and record
why (accuracy on the five fixed sentences is part of the evidence, not just
speed). Any metric that cannot be produced is marked **not measured** with the
command that would have produced it.

---

## 5. Phase 3 decision gate

Nothing here changes the default provider. It is an experiment plus a record.

### Setup

- **XTTS (baseline)** — the image this feature produces; fixed sentences rendered
  through `POST /synthesize`.
- **Piper (ONNX)** — a scratch image under `.deploy/scratch/piper/Dockerfile`
  (`.deploy/` is gitignored, so no scratch artifact can be committed): `piper-tts`
  + `onnxruntime` + one downloaded voice from `rhasspy/piper-voices`. Rendered by
  a one-off script that writes a WAV per sentence. No changes to `voice_service/`.
- **Hosted** — one documented provider via a scratch `curl`/script. The provider
  and key come from the human (`TTS_PROVIDER_URL`-style env); if no key is
  supplied, the row is **not measured** and says so rather than being dropped.

### Fixed inputs

Five sentences reused across all three engines, covering: a short question, a
long sentence with punctuation and a comma clause, numbers and an abbreviation,
a hyphenated compound, and an all-caps exclamation. Same five for every run,
stored in the decision record.

### Measurement table (template)

| Metric | XTTS v2 | Piper (voice: …) | Hosted (provider: …) | How measured |
|---|---|---|---|---|
| Runtime image size | | | n/a (client only) | `docker image inspect -f '{{.Size}}'` |
| Resident RAM idle / peak | | | n/a | `docker stats --no-stream` |
| Startup to `/health` 200 (cached models) | | | n/a | `time docker compose up -d tts-api` |
| Per-line latency mean / max (5 lines × 3) | | | | wall clock around each request |
| On-disk model size | | | n/a | `du -sh` inside the volume / image |
| Licence | CPML (non-commercial) | per-voice model card | provider ToS + data processing | read the licence text |
| Human fidelity rating (1–5, anchored) | | | | blind A/B, see below |

Fidelity is a human judgement with a stated scale (1 = wrong character/robotic,
3 = intelligible but different character, 5 = indistinguishable from the current
reel). Audio files for the rating live in the untracked scratch directory; only
the ratings and the file names go into the record.

### Record contents

`docs/specs/tts-image-slimming/decision-tts-provider.md`:

1. Method and exact commands.
2. The table above, with `not measured` + reason where applicable.
3. **Licensing** — XTTS/Coqui CPML is non-commercial (a commercial deployment
   needs a Coqui licence); Piper's engine is permissive but each voice carries
   its own model-card terms and a Peter Griffin voice does not exist in the
   public catalogue; a hosted provider means user text leaves the machine plus
   per-character pricing. State the human's decision or `pending`.
4. **One recommendation**, with the reasoning tied to the numbers.
5. **Boundary**: if the recommendation is not XTTS, it is a follow-up feature
   (working name `tts-provider-swap`), not part of this one. This feature only
   implements the gate. That keeps AC 11 ("the voice does not change silently")
   satisfiable.

---

## 6. Daily startup (compose)

```yaml
services:
  tts-api:
    image: petergriffin/tts-api:local
    build: { context: ./voice_service, dockerfile: Dockerfile }
    ports: ["8000:8000"]
    volumes:
      - tts-models:/models
      - ./output:/app/output
    environment:
      - PYTHONUNBUFFERED=1
      - TTS_HOME=/models
      - HF_HOME=/models/hf
      - XDG_CACHE_HOME=/models/cache
      - COQUI_TOS_AGREED=1
      - WHISPER_MODEL=base.en
    restart: unless-stopped
    healthcheck:
      test: ["CMD", "python", "-c", "import urllib.request; urllib.request.urlopen('http://127.0.0.1:8000/health', timeout=4)"]
      interval: 30s
      timeout: 5s
      retries: 3
      start_period: 600s

volumes:
  tts-models:
```

- **Why `up -d` will not rebuild:** compose only builds when the image named by
  `image:` is absent (or `--build`/`--force-recreate` is passed). With
  `image:` + `build:` both present, `docker compose up -d` on a machine that has
  the image starts containers and skips the build entirely. Rebuilds remain
  explicit: `docker compose up -d --build tts-api` or `npm run deploy`.
  This is exactly the daily-start behaviour AC 4 wants, and it is also why
  `docs/RELEASE.md` must say "`npm run deploy` rebuilds, `up -d` reuses".
- **`restart: unless-stopped`** covers a crash of the uvicorn process and a host
  reboot, so a laptop wake does not silently leave TTS dead.
- **`start_period: 600s`**: the first run may spend minutes downloading ~2 GB.
  During that window the container is *starting*, not *unhealthy*, and a
  healthcheck failure would otherwise be noise in `docker compose ps`.
  After 10 minutes a genuinely broken start does report unhealthy.
- **Do not add `depends_on: condition: service_healthy`** anywhere. Compose does
  not restart a container just because it is unhealthy, so health-gated
  dependencies would turn a long first-run download into a stack that never
  starts. The existing plain `depends_on: [tts-api]` on the backend stays.
- **Healthcheck without curl:** the SDK-only one-liner above needs nothing added
  to the image (and removes `curl` from the apt list).
- `./output:/app/output` stays a bind mount so a stuck temp WAV is visible on the
  host; it is scratch, not model state, and must not be confused with the volume.
- **`down -v` is destructive** (spec AC 2, RELEASE.md): it deletes `tts-models`
  and the next `up` re-downloads ~2 GB. Add it to the AGENTS.md destructive list
  and to `docs/RELEASE.md` rollback notes.

---

## 7. Slimming dependencies

Ground truth found in the pinned dependency metadata (verify each line again
before acting; metadata changes):

- `coqui-tts-trainer` **requires `tensorboard`**, and `TTS.utils.manage` does
  `from trainer.io import get_user_data_dir`. So tensorboard, its data server,
  `absl-py`, `grpcio`, `Markdown`, `Werkzeug`, and `protobuf` are **required at
  import time**; they are not removable. Do not try.
- `coqui-tts` itself requires `matplotlib`, `librosa`, `numba`, `scipy`,
  `soundfile`, `anyascii`, `einops`, `pysbd`, `monotonic-alignment-search`,
  `fsspec`, `huggingface-hub`, `transformers`, `inflect`, `num2words`,
  `pyyaml`, `tqdm`. Removable only if the import graph proves otherwise.

Removal candidates, each proven by test (never by inspection alone):

| Candidate | Why it looks removable | How to prove |
|---|---|---|
| `triton==3.4.0` (148 MB wheel) | Explicit pin; CPU torch does not need it; `torch.compile` is never used | remove the line → build → one `/synthesize` + one alignment run |
| `Cython==3.1.3` | Build-time only for sdists | remove → build from the wheelhouse → import success |
| `scikit-learn==1.7.2` | Not in `coqui-tts`'s requires list; likely inherited from an older pin | `pip uninstall -y scikit-learn` in a scratch runtime → synthesize |
| `gruut-lang-de/es/fr` | XTTS tokenizes its 17 languages itself; these serve older multi-language models | uninstall the three → synthesize English + one non-English line |
| `matplotlib` | Required by `coqui-tts` metadata, but maybe only imported by plotting paths | uninstall → synthesize (expect failure; keep if so) |
| `ffmpeg` (apt) | Our inputs are WAV; `av` bundles FFmpeg libs (if faster-whisper lands) | uninstall apt package → synthesize + align |
| `audioread`, `soxr`, `pooch`, `docopt`, `jsonlines`, `typeguard` | Small; likely incidental | batch-uninstall, import, synthesize |

Rules:

1. **No line leaves `requirements.txt` without a passing synthesis run** (audio
   non-empty, `words` non-empty, `start < end`) and a passing alignment run.
2. Experiment in a **scratch stage/container**, not by editing the shipped
   Dockerfile line by line and rebuilding from scratch each time. Record each
   attempt's result: removed / kept, package size, and the failing import when
   kept.
3. Prefer "uninstall in a scratch runtime and test" over "delete from
   requirements and hope": it distinguishes *installed but unused* from *required
   transitively*.
4. Every kept-but-large package (>50 MB) goes into the AC 3 per-dependency
   justification table with its size and the reason.
5. Expected landing zone: ~1.1–1.4 GB runtime. If the measurement lands in
   1.5–2.0 GB, that is acceptable under the amended AC 3 **with** the table.

---

## 8. Wire contract

Unchanged on purpose; this is the seam that makes the whole feature safe.

- `POST /synthesize` → `{audio_base64, media_type: "audio/wav", duration, words}`,
  same keys, same semantics, `words` clip-relative. Only *quality* differs:
  `word` is stripped, `start < end` is guaranteed.
- `GET /` (no `text`) → `{"message": "TTS API is running", "status": "healthy"}`
  when ready; 503 with the loading/degraded body otherwise.
- `GET /?text=…` and `POST /get_voice` keep delegating to the same function.
- `GET /health` → `{"status", "device", "whisper"}` when healthy; 503 with
  `status: "loading"|"degraded"` and a `detail` otherwise. `whisper` now reports
  the faster-whisper model name (e.g. `base.en`).
- Backend (`VoiceService`, 120 s read timeout, 502 `stage:"voice"`) and frontend
  (`ReelPlayer`) need **no changes**; a request during loading gets a fast 502
  from the backend instead of hanging.

No Java data-model change, no DB, no new endpoint.

---

## 9. Risks and failure modes

| Risk | Impact | Mitigation |
|---|---|---|
| Docker Desktop / WSL2 memory cap (~50% of 16 GB) | build OOM, image export stalls | multi-stage + wheelhouse removes the double-copy of weights; record WSL settings in the baseline; raising the cap is a human decision (spec limits) |
| First-run download fails (proxy, metered link, HF outage) | container up but unusable | bootstrap failure is a 503 `degraded` with the reason, restart retries; HF download is resumable; document it as expected, not a build failure |
| `coqui-tts==0.27.1` differs from commit `ccc75ae` | voice/behaviour drift | pin, then prove with the fixed-sentence synthesis + human A/B; fallback is the non-editable `git+sha` install in the builder |
| Editable VCS pin resists removal | AC 6 half-fails | fallback above keeps git out of the runtime; if even that fails, narrow AC 6 in writing (spec limits) |
| Coqui CPML is non-commercial | legal exposure if ever sold | stated in the decision record's licensing section; the human decides; no code change implied |
| Trimmed `ref.wav` changes the voice | product regression | same speaker, continuous speech, human A/B against the pre-trim clip (recovered from git history); `git revert` restores the 86 MB file |
| faster-whisper mishears more than `base` | captions drift | default `base.en` (not `tiny.en`), measure accuracy on the five fixed sentences, keep `openai-whisper` as the fallback if quality drops |
| Image lands > 2.0 GB | AC 3 gate trips | per-dependency table; if a required dep is huge, the Phase 3 gate is where the real fix lives (a different engine), and the human approves the overrun in the meantime |
| `docker compose up -d` rebuilds anyway (image tag removed by `docker system prune`) | slow daily start | documented: `prune` is destructive here; the recovery is one `--build` |
| Two concurrent reels still queue behind one semaphore | slow but correct | unchanged from `deployment-readiness`; unchanged by this feature |
| Healthcheck reads `503 loading` as unhealthy after 10 min | confusing `ps` output | intentional and documented; `start_period` covers the ordinary download |

### Rollback

- No schema, no wire change: `git revert` of the feature commit restores the old
  Dockerfile/requirements/`ref.wav`; the old image is still buildable in
  principle but was never built here, so rollback means "back to blocked", which
  is the current state.
- Model volume is additive: deleting the volume returns to a clean first run;
  keeping it after a revert is harmless because the old code used
  `~/cache`-style paths inside the container and simply ignores `/models`.
- If only the alignment swap is at fault: revert `aligner.py` +
  `requirements.txt` to `openai-whisper` and keep everything else (volume,
  multi-stage, trimmed ref). That is the smallest good state.
- If the trim is at fault: `git checkout d1f6c8b -- voice_service/ref.wav`.

---

## 10. Test plan → acceptance criteria

| AC | Proof |
|---|---|
| 1 (no weights in image) | `docker build --progress=plain` has no weight download; `docker run --rm --entrypoint sh <img> -c "du -sh /root/.cache /models 2>/dev/null; find /root /models -name '*.bin' -o -name 'model.pth' 2>/dev/null"` is empty. **Do not use the spec's `find / -size +50M`**: it matches `torch/lib/libtorch_cpu.so`, which is a library, not a weight. Report the narrowed command and why. |
| 2 (volume reuse) | `docker volume ls` + `docker run --rm -v tts-models:/m alpine du -sh /m` after run 1 and run 2; `docker compose logs tts-api` shows download lines only in run 1; `down`/`up -d` keeps `/health` 200 without downloads |
| 3 (size, with tolerance) | `docker image inspect -f '{{.Size}}'` before/after (baseline estimated if the old image cannot build) + the per-dependency table if 1.5–2.0 GB |
| 4 (daily start) | timed `docker compose up -d` after `down`; output has no `Building`; `/health` 200 ≤ 120 s with cached models; `/health` answers 503 `loading` within 2 s while bootstrapping |
| 5 (`ref.wav`) | `ls -l` + WAV-header duration 20–30 s; fixed-sentence synthesis; human A/B (pre-trim clip from `git show d1f6c8b:voice_service/ref.wav`) recorded in the feature folder |
| 6 (no tooling, clean context) | `docker run --rm <img> sh -c 'command -v git gcc cc make g++ || echo none'` → `none`; `docker history --no-trunc` has no git/compiler `apt-get` layer; build log `transferring context` < 50 MB; `.dockerignore` present |
| 7 (buildable here) | successful build on the 16 GB laptop with BuildKit; wall time + WSL memory setting recorded |
| 8 (alignment + contract) | fixed-sentence `POST /synthesize` 200, keys exact, `words` non-empty, `start < end`, `word == word.strip()`; `pip show openai-whisper` empty and `pip show faster-whisper` present (or the triton-only variant recorded) |
| 9 (Phase 2 measured) | the §4 measurement table with commands and `not measured` markers |
| 10 (decision record) | `decision-tts-provider.md` exists: method, table, licensing, one recommendation, follow-up boundary |
| 11 (no silent voice change) | default stack renders XTTS; `/health`/logs report the provider; record shows human approval or `pending` and no switch implemented |
| 12 (licensing flagged) | licensing section names CPML, Piper per-voice terms, hosted ToS/data processing |
| 13 (wire + services untouched) | `git diff --stat -- backend frontend` empty; AC 8 assertion + live reel pass without edits |
| 14 (`npm run check`) | `npm run check` exit 0, four PASS lines, 9 backend tests still execute; `python -m compileall -q voice_service` exit 0 |
| 15 (live reel) | `POST http://localhost:3000/api/v1/reel/generate_reel` + the `deployment-readiness` AC 1 assertion + browser playback; skipped-with-command if Docker/`OPENROUTER_TOKEN` is missing |
| 16 (docs) | AGENTS.md / PROJECT_MAP / RELEASE.md match observed behaviour (volume, first run, trim, alignment model, `down -v` destructive); `npm run doctor` no new errors |

Also re-run the `deployment-readiness` criteria this unblocks (AC 1, 2, 5, 6, 10,
and AC 8's playback half) and record them in this feature's verification, so the
earlier feature can finally be closed.

---

## 11. Patterns followed / deliberately untouched

Followed: the repo's existing multi-stage style (`frontend/Dockerfile`), compose
service shape and port contract, `python -m compileall` as the only Python gate
(`scripts/check.mjs` unchanged — no test framework added), module-level singleton
+ `threading.Lock` for models (as `aligner.py` already does), `print(..., flush=True)`
markers because that is what the verification greps, and untracked scratch dirs
(`.deploy/`, `voice_service/output/`) for experiment artifacts.

Untouched on purpose: backend and frontend code, `DialogueService` defects, MP4
and SRT output, auth/rate limiting, compose hardening beyond the healthcheck,
registry publishing, repo media history, and the alignment boundary itself (the
TTS service still owns `/synthesize`, per `deployment-readiness` design §1).
