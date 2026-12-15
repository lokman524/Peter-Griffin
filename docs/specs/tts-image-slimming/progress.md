---
status: done
owner: implementer
depends_on: [tasks.md]
---

# Progress: tts-image-slimming

**Recorded deviation from `tasks.md`:** `tasks.md:34-36` says "Do not create
`progress.md`". This file was created anyway and the reviewer flagged it as stale
and contradictory (review.md finding 3). On 2026-12-14 the human chose to **keep
and correct** it rather than delete it, so the feature folder has exactly one
status table and it matches `measurements.md`. That decision overrides the
`tasks.md` line for this one file; nothing else in `tasks.md` is overridden.

**Final status: T1–T9 done.** T8 is `done` with **AC 3 accepted** by explicit
human approval (`measurements.md` §1.4: 2,988,254,699 B on `inspect .Size` /
670 MB compressed, **XTTS kept**, per-dependency justification in §7.8) and
**AC 15 skipped** (needs `OPENROUTER_TOKEN`, absent on this machine).

| Task | Status | Files | Check | Notes |
|---|---|---|---|---|
| T1 | done | `voice_service/Dockerfile`, `requirements.txt`, `.dockerignore`, `measurements.md` | pass | Two-stage wheelhouse build; no weights, git or compilers in the runtime stage. At T1 the image was 4.36 GB inspect / 1.02 GB compressed; the size target stayed open until T4b/T9. |
| T2 | done | `main.py`, `compose.yaml` | pass | `tts-models` volume 1.9 GB; first run 148 s (`xtts: downloading…` → `xtts: ready in 148.3s`); cached start 10.8 s; `loading`/`ready`/`failed` states; synthesis 200. |
| T3 | done | `ref.wav` | pass | 86,286,594 B → 1,152,078 B (24 s mono 24 kHz); synthesis 200 with non-empty words; human A/B **accepted 2026-12-14**. |
| T4 | done | `requirements.txt`, `aligner.py`, `Dockerfile` | pass | `triton`, `openai-whisper`, `tiktoken` out; `faster-whisper==1.2.1` int8 on `base.en`; live `/synthesize` RIFF + words OK; image 3.91 GB. |
| T4b | done | `requirements.txt`, `Dockerfile`, `measurements.md` | pass | No `requirements.txt` line removed (resolver re-adds each candidate, §7.3); two layer-level prunes proven first: apt `ffmpeg` −450 MB, gruut de/es/fr −229 MB → **3.91 GB → 2.99 GB**. |
| T5 | done | `compose.yaml` | pass | `image:` + `build:`, `restart: unless-stopped`, stdlib healthcheck 30 s / 5 s / 3 / 600 s, no `depends_on: service_healthy`; cached `up -d` 1.0–1.1 s, healthy 29–32 s; `down` + `up -d` keeps the volume. |
| T6 | done | `decision-tts-provider.md` | pass | Measured XTTS vs Piper vs hosted comparison, licensing section, one recommendation, follow-up boundary; default provider provably unchanged (XTTS v2) and no product code touched. |
| T7 | done | `AGENTS.md`, `docs/PROJECT_MAP.md`, `docs/RELEASE.md` | pass | Docs describe the volume, first-run download, loading states, `base.en`, the trimmed `ref.wav` and `down -v`. Review fix corrected the invented `Whisper loaded:` marker to `whisper model loaded:`. |
| T8 | done | none | pass / skipped | AC 1–14 and 16 pass with output. **AC 3 accepted** 2026-12-14 (2.99 GB / 670 MB, XTTS kept — §1.4 + §7.8). **AC 15 skipped** — no `OPENROUTER_TOKEN`; command in `verify.md`. |
| T9 | done | none | pass | Diff audit: allowlisted files only, `git diff --stat -- backend frontend` empty, exactly one binary changed (smaller `ref.wav`), every `requirements.txt` line accounted for. |

## Log

- 2026-12-14 — Spec/design/tasks approved; auto-approval enabled for this feature.
- 2026-12-14 — T1 started: multi-stage wheelhouse, `coqui-tts==0.27.1`, no model
  pre-download. v2 wheelhouse mount fixed the 636 MB `COPY` layer.
- 2026-12-14 — T1 done: 4.36 GB inspect / 1.02 GB compressed; no weights, git,
  compilers or pip cache in the runtime stage.
- 2026-12-14 — T2 done: models live in the `tts-models` volume; first run 148 s,
  cached start 10.8 s; uvicorn listens while models load.
- 2026-12-14 — T3 done: `ref.wav` 86.3 MB → 1.15 MB, 24 s mono 24 kHz; human A/B
  accepted.
- 2026-12-14 — T4 done: `triton`/`openai-whisper`/`tiktoken` out, `faster-whisper`
  1.2.1 with `base.en` in; live `POST /synthesize` unchanged.
- 2026-12-14 — T4b done: nothing removable via `requirements.txt`; the `ffmpeg`
  and gruut layer prunes were proven first, then implemented → 2.99 GB.
- 2026-12-14 — T5 done: compose owns image/restart/healthcheck; 1 s `up -d`,
  29–32 s to healthy, zero builds on the daily path.
- 2026-12-14 — T6 done: decision record written; default stays XTTS v2; Phase 3
  implementation is a named follow-up, not this feature.
- 2026-12-14 — T7 done: `AGENTS.md`, `docs/PROJECT_MAP.md`, `docs/RELEASE.md`
  match the observed behaviour.
- 2026-12-14 — T8 done: AC 1–14/16 pass with output; AC 3 accepted by the human
  (2,988,254,699 B disk / 670 MB compressed, XTTS kept); AC 15 skipped
  (`OPENROUTER_TOKEN`).
- 2026-12-14 — T9 done: diff audit clean, allowlist only, one smaller binary.
- 2026-12-14 — Review returned "request changes" on the evidence layer. Fixes
  applied: AC 3 approval and the > 50 MB per-dependency table (review 1–2),
  this file corrected instead of deleted (review 3), `align()` now takes the
  request language (review 5), the Whisper-loading window returns the designed
  fast 503 (review 6), `WHISPER_MODEL` added to compose (review 10), `/health`
  reports `provider: "xtts_v2"` (review 12), `PROJECT_MAP.md` marker fixed
  (review 11). Deferred as noted nits: `scripts/deploy.mjs` timeout (review 7),
  `_xtts_cached()`'s `hash.md5` gap (review 8), the builder torch double-fetch
  and its comment (review 9).
