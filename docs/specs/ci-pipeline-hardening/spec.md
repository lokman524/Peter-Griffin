---
status: draft
owner: planner
depends_on: []
---

# Spec: ci-pipeline-hardening

## Problem

The repo has a GitHub Actions workflow, but it is not a safety net: it only runs on
`main`/`master` pushes and pull requests, so work on a feature branch (confirmed with
`ci/workflow-scaffolding` on 2026-12-13) produces zero runs and cannot be triggered by
hand; it runs on Ubuntu where `vite build` fails because `Quiz.jsx` imports
`./results` while the file is `Results.jsx` (Windows passes only because NTFS is
case-insensitive); the backend test step is theatre because `useJUnitPlatform()` is
commented out, so `gradlew test --rerun-tasks` succeeds with zero tests and
`scripts/check.mjs` still reports PASS; no job ever validates Docker, which hides a
dead base image (`openjdk:17-jdk-slim` no longer exists, so the backend image cannot
build at all) even though `docker compose config -q` passes; the Python syntax step
covers only `voice_service/` and silently skips
`backend/backend/src/main/python/whisper_aligner.py`, the runtime-critical aligner;
and the workflow lacks timeouts, concurrency cancellation, explicit permissions, a
Gradle cache, and a pinned Python version. The result is a CI that is green while the
project cannot build its own backend image, does not run its own tests, and would
fail the first honest Linux build a reviewer tried.

## User stories

- As the maintainer, I want every branch push and manual dispatch to run CI, so that I
  get feedback before merging instead of discovering breakage on `main`.
- As the maintainer, I want the Linux CI run to fail for the same reasons a clean
  checkout would fail, so that "green on Windows" stops being a false signal.
- As the maintainer, I want the backend test step to prove that tests executed, so
  that a zero-test pass can never be mistaken for coverage.
- As the maintainer, I want CI to build the backend image from a maintained JDK 17
  base, so that a Docker Hub tag deletion cannot silently break `docker compose up
  --build`.
- As a reviewer, I want CI logs to be cheap, time-bounded, secret-free, and
  reproducible, so that I can trust the result without re-running the stack locally.

## Acceptance criteria

Each criterion is checkable by a command, a file inspection, or a manual step with an
expected output. Criteria marked **(post-push)** can only be confirmed after a human
pushes the branch; see Verification limits.

1. **Trigger coverage (post-push).** `.github/workflows/ci.yml` declares a `push`
   trigger with no `main`/`master`-only branch filter, plus `pull_request` and
   `workflow_dispatch`. Check: reading the file shows all three triggers and no
   restrictive `branches` list under `push`; after the human pushes
   `ci/workflow-scaffolding`, that commit has a run whose `event` is `push`. `gh` is
   not installed on the dev machine, so checking the run is optional: use
   `gh run list --branch ci/workflow-scaffolding --limit 5` if it is available,
   otherwise read the Actions UI, or query the public API
   `https://api.github.com/repos/lokman524/Peter-Griffin/actions/runs?branch=ci/workflow-scaffolding`
   and confirm a run exists for the pushed SHA with `"event": "push"`.
2. **Ubuntu `check` job is green.** The `check` job runs on `ubuntu-latest` and its
   frontend steps (`npm ci`, lint, `vite build`) pass. Check: the pushed run's job
   summary shows the check job succeeded and the build log has no
   `Could not resolve` line.
3. **Linux case-sensitivity bug is fixed.** Every relative import in
   `frontend/src/components/*.jsx` matches the on-disk filename byte-for-byte.
   Check: `git ls-files frontend/src/components` shows `Results.jsx`, and no tracked
   file imports `./results`; `npm --prefix frontend run build` succeeds in a
   case-sensitive environment (proxy: run the build inside a Linux Node container or
   the CI job). Check: `docker run --rm -v "$PWD/frontend:/src:ro" -w /tmp node:22-slim
   sh -c "cp -r /src /w && cd /w && npm ci && npm run build"` exits 0 on the fixed
   tree, and fails with `Could not resolve "./results"` when run against the old
   (uncorrected) import. The source mount is read-only and the copy is made inside the
   container, so the command cannot overwrite or delete the Windows host's
   `frontend/node_modules`.
4. **Backend tests demonstrably execute.** `backend/backend/gradlew test
   --rerun-tasks` runs the JUnit Platform, executes the existing
   `BackendApplicationTests`, and finishes with failures/errors at zero. Check: after
   the run, `backend/backend/build/test-results/test/*.xml` exists and the summed
   `tests` attribute is at least 1 while `failures` and `errors` are 0; the console
   shows `BackendApplicationTests` executed rather than `NO-SOURCE`/up-to-date.
5. **`npm run check` fails when zero tests execute, and never trusts stale results.**
   The backend step runs tests from a clean results state, prints the number of
   executed tests, and treats a count of 0 as a failure with a message naming the
   likely cause (`useJUnitPlatform()` disabled). Check (manual, on a scratch copy
   only, never committed): with the JUnit Platform enablement reverted,
   `npm run check -- --only=backend` prints `[FAIL] backend test` with a zero-test
   detail and exits 1; on the fixed tree it prints the real count and exits 0. Stale
   XML guard: running `npm run check -- --only=backend` twice in a row with no source
   change reports the real, non-zero count both times (the second run must not report
   results left behind by the first, and must not report a cached/up-to-date zero).
6. **Python syntax covers the aligner.** The python step syntax-checks both
   `voice_service/` and the backend Python (including
   `backend/backend/src/main/python/whisper_aligner.py`). Check: `npm run check --
   --only=python` prints PASS; on a scratch copy, appending a syntax error to
   `whisper_aligner.py` makes that step FAIL and the failure detail names the
   aligner, not only `voice_service`.
7. **Docker is validated in CI.** A dedicated Docker job (separate from `check`)
   exits 0 when: (a) `docker compose config -q` passes, (b) the backend image builds
   from the `backend/backend` context, and (c) both `backend/backend/Dockerfile` and
   `voice_service/Dockerfile` pass an explicit check (existence, a maintained base
   image, expected exposed port, expected start command). The full TTS image build is
   excluded from pull-request runs. Check: reading the workflow shows the job and its
   PR condition; on a local machine with Docker, the three commands run manually exit
   0; the PR run's log shows no TTS image build.
8. **Backend image builds from a maintained JDK 17 base and runs the same app.** The
   backend `Dockerfile` no longer references the retired `openjdk:` family and builds
   from a maintained Java 17 image (Temurin/Corretto-class distro), optionally
   multi-stage. Check: `docker build -t pg-backend:ci backend/backend` exits 0;
   `docker run --rm -d -e OPENROUTER_TOKEN=test -e VOICE_URL=http://localhost:8000
   -e VOICE_STORAGE=/tmp/vs -p 8080:8080 pg-backend:ci` reaches a started Spring Boot
   application — the logs contain `Started BackendApplication` and the container stays
   up (not crash-looping) — with the same entry point, port 8080, and jar artifact
   name as before. `OPENROUTER_TOKEN=test` is required because `DialogueService`
   injects `app.api.openrouter-token = ${OPENROUTER_TOKEN}`, so the context cannot
   start without a value; `GITHUB_TOKEN` is not injected by any bean and is not
   required for startup.
9. **CI hygiene is declared.** The workflow sets `timeout-minutes` on every job,
   a `concurrency` group with `cancel-in-progress: true`, a least-privilege
   `permissions` block (read-only contents), Gradle dependency caching (either
   `actions/setup-java` with `cache: gradle` or `gradle/actions/setup-gradle` — the
   spec does not mandate which), and a Python 3.11 toolchain matching
   `voice_service/Dockerfile`. Check: grep the workflow for `timeout-minutes`,
   `concurrency`, `cancel-in-progress`, `permissions:`, `python-version: "3.11"`, and
   one of `cache: gradle` / `gradle/actions/setup-gradle`; all present, and no job
   lacks a timeout.
10. **No secrets in CI and no new runtime dependency.** The workflow does not read or
    print any secret, and the change adds no runtime dependency to
    `backend/backend/build.gradle`, `frontend/package.json`, or
    `voice_service/requirements.txt`. Check: `grep -n "secrets\.\|echo.*TOKEN"`
    `.github/workflows/ci.yml` returns nothing; `git diff --stat` on the three
    dependency files is empty; a completed run's logs contain no `OPENROUTER_TOKEN`
    or `GITHUB_TOKEN` value.
11. **Application behavior is unchanged.** The only source change outside CI tooling is
    the one-line import casing fix; no controller, service, config, or frontend
    component logic changes. Check: `git diff --stat` touches `Quiz.jsx` (one import
    line), `build.gradle` (test task block),
    `backend/backend/src/test/java/org/petergriffin/backend/BackendApplicationTests.java`
    (test-scoped annotation only), Dockerfiles, `scripts/check.mjs`,
    `.github/workflows/ci.yml`, and docs only; `npm run doctor` reports no new errors
    and the same warnings as before the change.
12. **Local check parity is preserved.** On the Windows dev machine, `npm run check`
    still exits 0 (with the real backend test count printed instead of an empty pass),
    and `npm run doctor` exits 0. Check: run both and report the actual output,
    including any step skipped because Docker or JDK 17 is unavailable.
13. **Docs match reality.** `AGENTS.md` (Commands) and `docs/PROJECT_MAP.md`
    (Commands, Gotchas) describe the new CI jobs, the aligner coverage, and the
    zero-test guard; stale claims such as "check runs backend tests" that were
    previously untrue are either true now or corrected. Check: read both files and
    confirm each described command matches observed behavior; `npm run doctor` passes
    its `AGENTS.md` length check.

## Verification limits

- GitHub Actions behavior (AC 1, 2, 7, 9, 10) is only definitively provable after a
  human pushes the branch and observes the run. The agent's deliverable is a commit on
  the working branch plus the local proxies above; no push, merge, or deploy is part
  of this work.
- Case-sensitive filesystem behavior (AC 3) cannot be reproduced natively on this
  Windows checkout; the spec accepts a Linux container or the CI run as the proxy.
- Docker validation (AC 7, 8) requires a Docker daemon. Per `docs/PROJECT_MAP.md`,
  Docker is not on PATH on the dev machine today; if it is still unavailable, the
  Docker steps are reported as skipped with the exact command that would be run, not
  as passed.
- AC 5 and AC 6 are negative tests that require a deliberately broken scratch copy;
  they must be executed and reverted, and must never be committed.

## Out of scope

- Reel pipeline defects (`DialogueService` printing the OpenRouter token, the
  duplicated `role` key, `ReelController` swallowing exceptions to `null`,
  `Voice`'s Windows-only venv path).
- Frontend API wiring; `Quiz.jsx` remains a prototype beyond the import casing fix.
- Release/deploy/rollback script changes (`scripts/deploy.mjs`, `scripts/rollback.mjs`,
  `docs/RELEASE.md` steps) and any deploy automation, registry, or hosted CI target.
- Git history rewrite, force pushes, tagging, or branch-protection configuration.
- Model, licensing, and image-size decisions for the TTS service; the TTS image is
  not built on pull requests.
- Adding test coverage beyond making the existing backend test execute, and swapping
  any test framework, linter, or package manager.
- Untracking the committed `voice_storage/` media and other repo-hygiene debt.
