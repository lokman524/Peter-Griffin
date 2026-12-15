---
status: draft
owner: planner
depends_on: [deployment-readiness]
---

# Spec: tts-image-slimming (buildable, startable TTS image)

## Problem and motivation

The app works locally except for one thing: the `tts-api` image cannot be built
on the target laptop. The `deployment-readiness` change (commit `d1f6c8b`) is
complete and committed, but its T1 TTS image is blocked, so the stack has never
run end to end and six of its acceptance criteria are still **pending, not
passing**. Today `voice_service/Dockerfile` bakes every weight into the image
(Coqui XTTS v2 ≈1.87 GB, Whisper `base` ≈145 MB), copies an 86 MB, 8-minute
stereo `ref.wav` (measured: 86,286,594 bytes, 489.15 s, 44.1 kHz, 16-bit PCM)
into the same layer stack, installs `git` and a compiler toolchain into the
runtime, and has no `.dockerignore` — so the build carries `__pycache__` and a
stray 62 KB `output.wav` in its context. On a 16 GB laptop the export of ~3 GB
of extra layers alone is enough to stall or crash Docker Desktop, and every
rebuild re-downloads ~2 GB that a running container could have fetched once.
The consequence is not a slow build, it is **no build**: nothing in this repo
has ever produced a working TTS container image, so the product's headline
feature has never been demonstrated end to end. This change makes the image
small enough to build on the laptop, moves the model weights out of the image
into a persistent volume that is filled on first run and reused afterwards,
shrinks the speaker reference clip without changing the character's voice,
replaces the heavyweight alignment path with a lighter one that preserves the
existing `/synthesize` contract, and ends with a measured decision record on
whether XTTS remains the right TTS engine at all.

## User stories

- As the maintainer, I want `docker build` to finish on a 16 GB laptop without
  downloading model weights, so that the image can actually be produced and
  rebuilt after a dependency change.
- As the maintainer, I want models downloaded once into a volume and reused on
  every later `docker compose up -d`, so that my daily start is seconds of
  startup, not gigabytes of download.
- As the maintainer, I want the image to contain only what the process needs at
  runtime (no git, no compilers, no build cache), so that the image stays small
  and its attack surface stays narrow.
- As the product owner, I want the same Peter Griffin voice after the reference
  clip is trimmed, so that slimming the image does not quietly change the
  product.
- As the maintainer, I want word timings to survive the alignment swap, so that
  subtitles and word highlighting keep working without backend or frontend
  changes.
- As the product owner, I want a measured comparison of XTTS against Piper and
  hosted TTS before anything is swapped, so that a cheaper engine is chosen on
  evidence and licensing, not convenience.

## Acceptance criteria

Phase 1 — slim image and daily startup.

1. **No weights in the image.** Building `tts-api` performs no XTTS, Whisper, or
   other model download, and no model weights are committed into any image
   layer. Check: `docker build --progress=plain` output contains no weight
   download line (`xtts`, `whisper`, `huggingface`, `download.pytorch.org`
   model fetch); and with the built image,
   `docker run --rm --entrypoint sh pg-tts:local -c "find /root /models -name 'model.pth' -o -name '*.pt' -o -name '*.bin' -o -name 'model.bin' 2>/dev/null"`
   prints nothing, and
   `docker run --rm --entrypoint sh pg-tts:local -c "du -sh /root/.cache 2>/dev/null || echo 'no /root/.cache'"`
   reports either "no /root/.cache" or a size small enough to be code caches, not
   weights; `docker images pg-tts:local` size does not change after a run with
   the volume mounted. The check is deliberately narrowed to `/root` and
   `/models` (the only places a cache could land) and does **not** scan `/`:
   `torch/lib/libtorch_cpu.so` is a shared library larger than 50 MB and would
   make a whole-filesystem size filter fail a correct build.
2. **First run downloads once into a persistent volume; later starts reuse it.**
   One repository-defined named volume holds every model cache the service uses,
   and it survives `docker compose down` (only `down -v` removes it, and that is
   documented as destructive). Check: (a) on a machine with no volume,
   `docker compose up -d tts-api` produces visible download progress in
   `docker compose logs tts-api` and ends with `/health` 200; (b)
   `docker compose restart tts-api` and then `docker compose down` +
   `docker compose up -d` both reach `/health` 200 with **no** download line in
   the logs, and `docker volume ls` still lists the volume; (c)
   `docker run --rm -v <volume>:/m alpine du -sh /m` reports a plausible
   multi-gigabyte cache after (a) and the same size after (b); (d)
   `docker compose down -v` is the only step that empties it.
3. **The runtime image is materially smaller, with a stated target.** The image
   that is run is **≤ 1.5 GB on disk** (`docker image inspect -f '{{.Size}}'`)
   — the target, not a hard gate. Justification: with the ~2.02 GB of weights
   removed, the remaining payload is base Python 3.11 (~130 MB), the CPU-only
   torch/torchaudio wheels (~200 MB), the Coqui/transformers/audio dependency set
   (~600–800 MB), ffmpeg and native audio libraries (~100 MB), and a trimmed
   reference clip (~1–3 MB) — roughly 1.0–1.3 GB, so 1.5 GB is achievable without
   dropping functionality and leaves slack for dependency drift. Tolerance:
   - **≤ 1.5 GB** — meets the target.
   - **1.5–2.0 GB** — accepted, not a failure, **if** the recorded measurement is
     accompanied by a per-dependency justification: for each large package the
     image still carries (~> 50 MB), name it, its size, why it cannot be removed
     without breaking XTTS inference, and the synthesis test that proved it is
     required. "Could not be bothered" is not a justification; a failed removal
     attempt with the failing import is.
   - **> 2.0 GB** — requires explicit human approval recorded in the feature
     folder before the criterion is considered met, together with the same
     per-dependency justification.
   Check: record the before and after numbers in the feature folder. If the
   pre-change image cannot be built on this machine (it currently cannot), record
   the baseline as the sum of the furthest successful `docker history` layers plus
   the documented weight sizes and mark it **estimated**; never invent a measured
   baseline.
4. **Daily start does not rebuild and is bounded.** With images already present,
   `docker compose up -d` performs no build step and reaches a healthy stack in a
   measured, documented time. Check: time `docker compose up -d` after a
   `down`; its output contains no `Building`/`npm`/`pip` lines; the measured
   time from `up -d` to `/health` 200 with models cached is recorded and is
   ≤ 120 s. That bound is chosen because the backend's TTS read timeout is 120 s:
   a warm start must be over before a queued request would time out. The first
   run also includes the ~2 GB download, so its duration is recorded with the
   observed throughput rather than asserted. While models are still loading,
   `/health` must answer promptly with a non-200 "loading/degraded" body rather
   than hanging, so no client waits on a silent container.
5. **`ref.wav` is trimmed and the voice is preserved.** The committed reference
   clip becomes **20–30 s of the same speaker, < 10 MB** (today: 86,286,594
   bytes / 489.15 s). Check: `ls -l voice_service/ref.wav` is under 10 MB and its
   duration, read from the WAV header or `ffprobe`, is between 20 and 30 s; the
   service starts and `POST /synthesize` with a fixed sentence returns non-empty
   audio and non-empty `words` inside the timeout; and a **human A/B listen**
   against one clip saved from the pre-trim reference is recorded as accepted in
   the feature folder. The trimmed clip must be cut from the existing recording
   (not a different voice actor) and must contain continuous speech, not a
   pause.
6. **The runtime image is free of build tooling, and build context is clean.**
   The stage that is tagged and run has no `git`, no compiler (`gcc`, `cc`,
   `make`, `g++`), no package build headers, and no pip cache; a multi-stage
   build with a BuildKit pip cache keeps those in the discarded builder stage.
   A `.dockerignore` exists for `voice_service/` (there is none today) and
   excludes at least `__pycache__/`, `*.pyc`, `output/`, `output.wav`,
   `.git/`, `.env*`, and local caches. Check:
   `docker run --rm pg-tts:local sh -c 'command -v git gcc cc make g++ || echo none'`
   prints only `none`; `docker history --no-trunc <image>` shows no
   `apt-get install` line containing `git`; `docker run --rm pg-tts:local pip cache dir`
   / `ls ~/.cache/pip` shows no cache; and the build log's
   `transferring context` size is small (the pre-existing 86 MB `ref.wav` plus
   ~65 KB of Python source, i.e. well under 50 MB after the trim) instead of
   carrying `__pycache__` and `output.wav`.
7. **`docker build` completes on the target laptop.** The build succeeds on the
   16 GB machine without OOM-killing Docker Desktop, using BuildKit, and its
   wall-clock time is recorded. Check: build log ends with an exported image ID;
   the recorded time and the Docker/WSL memory setting are noted. If it OOMs,
   this criterion fails even if a larger machine can build it.

Phase 2 — lighter alignment.

8. **Alignment works after the swap and `/synthesize` is unchanged.** Word
   timings still come back from `POST /synthesize` with the same shape and
   semantics: a non-empty `words` array of `{word, start, end}` with `start <
   end`, timings relative to the clip, and word text with no leading or trailing
   whitespace (the player renders `word` verbatim inside the caption, so leading
   spaces would show up as gaps). Check: with the stack up, a fixed sentence
   returns 200 and a documented assertion (same `node -e` / `jq` style as
   `deployment-readiness` AC 1) exits 0; the response keys are exactly
   `audio_base64`, `media_type`, `duration`, `words`. The heavyweight alignment
   dependency (`openai-whisper`) is replaced by a lighter one
   (`faster-whisper`, int8, `tiny.en`/`base.en`) **or** by removing the
   unnecessary `triton` if a swap is not actually smaller — and the choice is
   justified by the measurements in AC 9, not asserted. Check:
   `docker run --rm pg-tts:local pip show openai-whisper` finds nothing;
   `pip show faster-whisper` finds it (or the triton-removal variant is recorded
   with its measurement).
9. **Phase 2 is measured, before and after.** A measurement table in the feature
   folder records, for the pre-change alignment and the post-change
   alignment: image size on disk, resident RAM of `tts-api` while idle and while
   aligning, alignment time per line, and the alignment model's on-disk size.
   Check: the table cites the exact commands used (`docker stats --no-stream`,
   `docker image inspect -f '{{.Size}}'`, a timed `/synthesize` loop over ≥5
   fixed sentences × ≥3 runs) and names the default model chosen for
   `WHISPER_MODEL` with a one-line reason. Any number that could not be measured
   is marked **not measured** with the reason.

Phase 3 — TTS provider decision gate.

10. **A decision record exists and is measured.** A decision record in the
    feature folder compares XTTS v2 (current), Piper (ONNX, small) and a hosted
    TTS provider on: image size, resident RAM, startup-to-healthy, per-line
    latency (mean and max over ≥5 fixed lines × ≥3 runs), and voice fidelity
    (same fixed sentence rendered by each, with a stated human rating scale and
    the ratings). It ends with **one recommendation** and says explicitly
    whether implementing it is part of this feature or a named follow-up.
    Missing measurements are marked **not measured** with the command that would
    have produced them; a record with silent blanks or no recommendation fails
    this criterion.
11. **The voice does not change silently.** After this feature, the default
    provider and speaker are the same as before it: XTTS v2 with the trimmed
    reference clip of the same speaker. Any provider or voice change is gated on
    an explicit human approval recorded in the decision record; the default
    path must not switch engines because of an env var or a code default that
    ships enabled. Check: `/health` (or the startup log) reports the active
    provider, a fixed sentence produces XTTS output on a default stack, and the
    decision record contains the human's approval line (or `pending` — in which
    case no switch is implemented).
12. **Licensing is flagged for a human.** The decision record has a Licensing
    section that states each option's constraint in plain terms — XTTS/Coqui
    CPML is non-commercial; open Piper models carry the voice's own license and
    model-specific rights that must be checked per voice; a hosted provider
    brings terms of service plus sending user text to a third party — and
    records the human's decision or `pending`. Check: read the section; it names
    all three and does not conclude on the human's behalf.

Cross-cutting.

13. **The wire contract and the other services are untouched.**
    `POST /synthesize` keeps its request/response shape, and the backend and
    frontend need no changes: `git diff --stat -- backend frontend` is empty for
    this feature. Check: the diff is empty and the AC 8 assertion plus a live
    reel both pass without either service being edited.
14. **`npm run check` and Python syntax pass.** `npm run check` exits 0 with all
    four steps PASS (and the existing 9 backend tests still execute), and
    `python -m compileall -q voice_service` exits 0. Check: run both from the
    repo root and paste the real output, including the test count.
15. **One live reel is produced.** With the stack up, a short `POST` to
    `http://localhost:3000/api/v1/reel/generate_reel` (same-origin through the
    `web` service) returns 200 with non-empty `dialogues` and at least one voice
    element whose word timings are non-empty with `start < end`; the audio plays
    in the browser with captions tracking. This is the criterion
    `deployment-readiness` left blocked; it must now be either observed or
    reported as skipped with the exact failing command. Check: the
    `deployment-readiness` AC 1 assertion plus a manual browser step.
16. **Docs match reality.** `AGENTS.md`, `docs/PROJECT_MAP.md` and
    `docs/RELEASE.md` no longer claim that model weights are downloaded during
    the image build, and they document the named model volume, the first-run
    download, the trimmed reference clip, the alignment model choice, and how to
    reset the model cache safely. Check: read all three against observed
    behaviour; `npm run doctor` reports no new errors.

## Out of scope

- Any backend or frontend feature change, refactor, or dependency change. This
  feature must not require them (AC 13).
- Authentication, rate limiting, observability, and metrics.
- MP4 video encoding and SRT/VTT subtitle output.
- Compose hardening beyond what daily startup needs: healthchecks and resource
  limits may be added only if a criterion here demands them; pinned images,
  logging drivers, and reverse-proxy work are not in scope.
- Rewriting repo history to remove the committed media (the 86 MB `ref.wav` is
  trimmed in place; the 20 committed `.mp3` files stay untouched).
- Publishing the image to any registry, and any hosted environment. A public
  registry requires explicit human approval and is not done here.
- Building a model-server with multiple workers, batching, or GPU support.
- Changing the dialogue/prompt pipeline, and the known `DialogueService`
  defects (token logging, duplicated `role` key).
- Implementing the Phase 3 recommendation when it is not XTTS. That is a
  follow-up unless the human folds it into this feature in writing.

## Verification limits

- The Docker daemon is **not running** on this machine today
  (`docker info` → `npipe:////./pipe/dockerDesktopLinuxEngine` not found), and
  the current TTS build is exactly what is broken. Every criterion that needs a
  built image or a running container is unverified until a daemon is available;
  record the exact command that was attempted and mark it **skipped**, never
  passed. AC 7 in particular cannot be claimed on a machine that has never
  built the image.
- Environment prerequisite (human action): the laptop has ~16 GB RAM and Docker
  Desktop's WSL2 VM takes a share of it (default ~50%). The model download and
  the pip install of the CPU torch wheel are the memory and disk peaks. Record
  the WSL memory/disk settings in the baseline table; if the build OOMs, raising
  the WSL limit is a human/environment decision, not a code change.
- The first-run download (~2 GB) needs a working network and can fail behind a
  proxy or on a metered link. A failed download must leave the container up,
  report the failure on `/health`, and be retryable by restarting the container;
  it is not a build failure and must not be recorded as one.
- AC 5's and AC 10's fidelity halves are human listening judgements. An agent
  can produce the audio, the sizes, and the timings; it cannot sign off on
  "sounds like Peter Griffin". Record them as **pending human review** with the
  files to listen to.
- AC 3's baseline may be unmeasurable if the pre-change image cannot be built;
  the fallback (estimated layer sum, clearly labelled) is described in the AC.
  Do not present an estimate as a measurement.
- AC 1's no-weights check is the **accepted** command, not a whole-filesystem
  scan. It is scoped to `/root` and `/models` because a `/`-wide `-size +50M`
  filter matches `torch/lib/libtorch_cpu.so` (a shared library) and would fail a
  correct build. A verifier must use the AC's command verbatim; substituting a
  broader scan and reporting a failure is a verification bug, not a finding.
  Weight absence is additionally shown by the build log (no download line) and
  by measuring the image size before and after a run with the volume mounted.
- AC 6 rests on a fact worth stating up front: `git` is in the image today
  because `voice_service/requirements.txt` carries an **editable VCS pin**
  (`-e git+https://github.com/idiap/coqui-ai-TTS@ccc75ae...`). An editable VCS
  install may keep a source checkout that the runtime needs, so "no git, no
  compilers at runtime" is a goal that could be defeated by that one line.
  Resolve it in `design.md`'s Risk section with a measurement, and if it cannot
  be removed without changing the TTS package, narrow AC 6 to what is actually
  removable and record the reason — do not pass AC 6 by ignoring the pin.
- AC 15 depends on LLM output (`OPENROUTER_TOKEN`) and is non-deterministic; it
  is structural (non-empty, `start < end`), not golden-text.
- CI is local-only in this repo; there is no hosted run to cite. Verification is
  `npm run check`, local Docker, and manual browser steps.
- This work does not push, deploy, tag, or rewrite history.
