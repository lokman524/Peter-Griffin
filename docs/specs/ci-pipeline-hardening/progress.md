---
status: in_progress
owner: implementer
depends_on: [tasks.md]
---

# Progress: ci-pipeline-hardening

| Task | Status | Files | Check | Notes |
|---|---|---|---|---|
| T1 | done | `frontend/src/components/Quiz.jsx` | pass | Linux container: old tree fails `Could not resolve "./results"`, fixed tree exits 0 |
| T2 | done | `backend/backend/build.gradle`, `BackendApplicationTests.java` | pass | `cleanTest test` ran 1 test, 0 failures/errors; `npm run check` passes |
| T3 | done | `scripts/check.mjs` | pass | Counts 1 test; zero-test negative fails twice; aligner negative named; full check passes |
| T4 | done | `backend/backend/Dockerfile` | pass | Temurin multi-stage build 415 MB; `--check` clean; app starts and stays running; compose config OK |
| T5 | done | `.github/workflows/ci.yml` | pass | Triggers, permissions, concurrency, check job; actionlint clean; check passes |
| T6 | done | `.github/workflows/ci.yml` | pass | Docker job added; actionlint clean; assertions and probe simulation verified |
| T7 | done | `AGENTS.md`, `docs/PROJECT_MAP.md`, `docs/RELEASE.md` | pass | CI/test/Docker notes updated; doctor 0 errors (2 pre-existing warnings) |
| T8 | done | none (verification) | pass | check/doctor pass; Linux +/-, zero-test and aligner negatives pass; Docker probes pass |
| T9 | done | none (diff audit) | pass | 10/10 allowed files; no dependency changes; no secrets; `git diff --check` clean |

## Log

- 2026-12-13 — Spec approved with two corrections (Linux proxy command, startup env).
- 2026-12-13 — Design approved with three corrections (AC 11 allowlist, running-container probe, Docker PATH note).
- 2026-12-13 — Tasks approved with three corrections (T2 Java 17 command, T4/T6 bounded probe, T8 scratch copy).
- 2026-12-13 — T1 done: `./results` → `./Results` in `Quiz.jsx`. Linux container proved the old tree fails and the fixed tree builds. `npm run check` passes; backend still reports zero tests (T2/T3).
- 2026-12-13 — T2 done: `useJUnitPlatform()` enabled; context test scoped with three `app.api.*` properties. `cleanTest test` ran 1 test, 0 failures/errors; no production code changed.
- 2026-12-13 — T3 done: `check.mjs` uses `cleanTest test` + XML counts, fails on zero tests; aligner compiled separately. Both negative tests reproduced and restored. `npm run check` shows `1 test(s), 0 failure(s), 0 error(s)`.
- 2026-12-13 — T4 done: backend image rebuilt on `eclipse-temurin:17-jdk-jammy` → `17-jre-jammy`; 415 MB, `--check` clean, startup probe logged `Started BackendApplication` and `State.Running=true`.
- 2026-12-13 — T5 done: CI triggers broadened (push all branches, PR, dispatch), least-privilege permissions, concurrency, 20 min check job with Node 22 / Temurin 17 cache / Python 3.11. actionlint clean; `npm run check` passes.
- 2026-12-13 — T6 done: Docker job added (compose config, Dockerfile assertions/lint, imagetools, backend build with gha cache, startup probe, always-teardown, manual-only TTS). actionlint clean after SC2251/SC2034 fixes.
- 2026-12-13 — T7 done: AGENTS/PROJECT_MAP/RELEASE updated for CI, zero-test guard, aligner, Temurin, Docker PATH. Doctor 0 errors.
- 2026-12-13 — T8 done: full verification on temp copies. Linux old tree fails / fixed tree passes; zero-test negative fails twice; aligner negative named; backend image starts; compose/--check pass. No tracked edits.
- 2026-12-13 — T9 done: diff audit 10/10 allowlisted files, no dependency changes, no secrets, `git diff --check` clean. Ready for review.
- 2026-12-13 — Review round 1: approve with nits, no blockers. Fixed findings 1–5 (voice-service CMD assertion, `tests - skipped` guard, Docker PATH advice, XML testsuite anchor, explicit JAVA_HOME preference). Findings 6–7 deferred to verify.md.
- 2026-12-13 — Review round 2: approved. Findings 1–5 verified fixed; no regressions. Findings 6–7 handed to verifier. Proceeding to verify.
- 2026-12-13 — Verify done: local pass for AC 3, 4, 5, 6, 8, 9, 11, 12, 13; AC 1, 2, 7, 10 are pending post-push because no CI run exists. Blockers: work is uncommitted, the repo has zero workflow runs, and `gh` is unavailable. No push/deploy performed.
