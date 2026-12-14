---
status: in_progress
owner: implementer
depends_on: [tasks.md]
---

# Progress: deployment-readiness

| Task | Status | Files | Check | Notes |
|---|---|---|---|---|
| T1 | blocked | `voice_service/main.py`, `aligner.py`, `requirements.txt`, `Dockerfile` | static pass; container smoke blocked | CUDA build crashed; CPU build stalled at XTTS download (2 failures) |
| T2 | done | backend audio path + tests | pass | 6 tests; cleanup + resolve verified; old lookup regression fails as expected |
| T3 | done | timeouts, controller errors, Prompt binding | pass | 9 tests; 502 stage tags; Prompt binding verified |
| T4 | done | dev CORS | pass | Positive 200/allow-origin; negative 403/no header; check passes |
| T5 | done | frontend API/player | pass | Lint/build/check pass; loading + real 502 banner verified; playback skipped (T1 blocked) |
| T6 | done | production `web` service | pass | Frontend image + nginx proxy verified; full stack skipped (T1 blocked) |
| T7 | done | docs | pass | AGENTS/PROJECT_MAP updated; doctor 0 errors; check passes |
| T8 | done | light verification | pass (partial) | check 9 tests, doctor 0 errors, compileall; AC 1/2/5/6/10 + AC8 playback blocked by T1/Docker |
| T9 | done | diff audit | pass | 25 modified/deleted + 20 untracked, all allowlisted; no dependency/.gitignore drift |
| T9 | todo | diff audit | pending | |

## Log

- 2026-12-13 — Spec approved with AC 4 correction (no per-line model reload).
- 2026-12-13 — Design approved with AC 12 amendment (`openai-whisper` + transitive + `ffmpeg` in `voice_service`).
- 2026-12-13 — Tasks approved with two corrections (T2 test count, T2 Windows command).
- 2026-12-13 — T1 started: TTS owns alignment behind `POST /synthesize`.
- 2026-12-13 — T1 static checks pass; full image build failed twice (CUDA crash, CPU stall at XTTS download). Container smoke blocked; code kept.
- 2026-12-13 — T2 done: backend resolves audio from `VOICE_STORAGE`, cleans up in `finally`, 6 tests pass; old filename-only lookup regression fails as expected.
- 2026-12-13 — T3 done: timeouts, stage-tagged 502/500, explicit `Prompt` binding, 9 tests pass.
- 2026-12-13 — T4 done: dev CORS only for `http://localhost:5173`; positive/negative preflights pass.
- 2026-12-13 — T5 done: frontend API/player; loading + real 502 banner verified; playback skipped (T1 blocked).
- 2026-12-13 — T6 done: `web` nginx image + 3000 proxy verified; full stack skipped (T1 blocked).
- 2026-12-13 — T7 done: docs updated; doctor 0 errors; check passes.
- 2026-12-13 — Review rounds 1–2: approved. Fixed nginx 600 s timeout, blank dialogue lines, Whisper load caching, health 503, WAV validation, voice-stage mapping, path containment, docs.
- 2026-12-13 — Verify (light): 9 tests, doctor 0 errors, compileall. AC 3/4/7/9/11/12/13/14 pass static/unit; AC 1/2/5/6/10 and AC 8 playback blocked by T1/Docker. T9 diff audit clean.
