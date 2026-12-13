---
status: draft
owner: planner
depends_on: [design.md]
---

# Tasks: ci-pipeline-hardening

Work through these in order, one task per implementation round, each reviewed before
the next starts. Every task must leave `npm run check` green. Do not commit, push,
merge, or deploy; a human does that at the end. Do not edit `spec.md` or `design.md`
from inside a task, and do not create `progress.md` — the orchestrator owns it.

Commands below are given for PowerShell (the dev machine) with a bash equivalent
where the command is Linux/CI-specific. `$PWD` in PowerShell expands to the repo
root when run from there.

**Windows caveat, applies everywhere:** on NTFS, `npm run check` and `vite build`
pass even when an import's case is wrong, so a green local run never proves AC 2 or
AC 3. Use the Linux container proxy in T1 and T8 for that. Likewise a stale
`build/test-results` can fake a backend count; that is exactly what T3 removes.

---

## T1 — Fix the Linux import casing in `Quiz.jsx`

**Files:** `frontend/src/components/Quiz.jsx` (line 3 only).

**Change:** `import Results from "./results";` → `import Results from "./Results";`.
Nothing else in the file.

**Verify:**

1. `git ls-files frontend/src/components` → `Quiz.jsx`, `Results.jsx`, `Video.jsx`.
2. Negative first, then positive:
   ```powershell
   git stash push -- frontend/src/components/Quiz.jsx
   docker run --rm -v "${PWD}/frontend:/src:ro" -w /tmp node:22-slim sh -c "cp -r /src /w && cd /w && npm ci && npm run build"
   ```
   Expected on the old tree: exit 1, `Could not resolve "./results" from
   "src/components/Quiz.jsx"`. Then `git stash pop`.
3. Rerun the same `docker run` on the fixed tree.
   Expected: exit 0, `✓ built in …` and no `Could not resolve`.
   Bash equivalent (CI): `docker run --rm -v "$PWD/frontend:/src:ro" -w /tmp
   node:22-slim sh -c "cp -r /src /w && cd /w && npm ci && npm run build"`.
   The `/src` mount is read-only and the copy is made inside the container, so the
   host's `frontend/node_modules` is untouched.
4. `npm --prefix frontend run build` still succeeds locally (sanity, not proof).

**Expected end state:** stash list empty, only the one import line differs.
**Advances:** AC 3. **Do not:** touch `Video.jsx`, lint rules, or the component body.

---

## T2 — Enable JUnit Platform and make the context test deterministic

**Files:** `backend/backend/build.gradle`,
`backend/backend/src/test/java/org/petergriffin/backend/BackendApplicationTests.java`.

**Change:**

- Replace the commented `//tasks.named('test') { … }` block with
  `tasks.named('test') {\n\tuseJUnitPlatform()\n}`.
- Add an annotation-scoped property source to the existing test class:
  ```java
  @SpringBootTest(properties = {
      "app.api.openrouter-token=test-token",
      "app.api.voice-url=http://localhost:8000",
      "app.api.voice-storage-path=build/test-voice-storage"
  })
  ```
  This is the only permitted edit to the test; do not add assertions or new tests.

**Verify:**

```powershell
# Java 8 is the shell default on this machine, so point the wrapper at JDK 17 for
# this session. Adjust the path if this machine's JDK 17 lives elsewhere.
$env:JAVA_HOME = 'C:\Program Files\Eclipse Adoptium\jdk-17.0.21.10002-hotspot'
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
java -version   # expected: openjdk/java version "17..."
cd backend/backend
.\gradlew.bat --no-daemon cleanTest test   # --info optional; see below
cd ..\..
```
Expected: `BUILD SUCCESSFUL`. Gradle 8.13 only logs failed tests by default, so the
console will **not** contain a `BackendApplicationTests > contextLoads() PASSED`
line — do not treat its absence as a failure, and do not add
`testLogging { events "passed" }` just to produce one (out of scope). If the context
fails, the error will name an unresolved placeholder (`${OPENROUTER_TOKEN}`,
`${VOICE_URL}`, `${VOICE_STORAGE}`) — fix it in the test annotation only, never in
`application.properties` or a `@Value` site.

The authoritative evidence that tests executed is the fresh XML under
`backend/backend/build/test-results/test/` (written by this `cleanTest test` run):

- exactly one testsuite for `org.petergriffin.backend.BackendApplicationTests`,
  with `tests="1"`, `failures="0"`, `errors="0"`;
- a `testcase name="contextLoads()"` element inside it.

With `--info`, Gradle also prints `Gradle Test Executor 1 started executing tests`
and `finished executing tests`; that is useful corroboration, not the assertion.

Count the results (PowerShell, from repo root):

```powershell
node -e "const fs=require('fs'),p='backend/backend/build/test-results/test';let t=0,f=0,e=0;for(const n of fs.readdirSync(p).filter(n=>/^TEST-.*\.xml$/.test(n))){const x=fs.readFileSync(p+'/'+n,'utf8');const g=k=>Number((x.match(new RegExp(k+'=\"(\\\\d+)\"'))||[])[1]??0);t+=g('tests');f+=g('failures');e+=g('errors')}console.log({tests:t,failures:f,errors:e})"
```
Expected: `{ tests: 1, failures: 0, errors: 0 }`.

**Windows caveat:** `gradlew test` alone may report `UP-TO-DATE` and leave old XML;
always use `cleanTest test`. Without the `$env:JAVA_HOME`/`$env:Path` lines above,
the wrapper picks up Java 8 and fails the toolchain check.
**Advances:** AC 4.

---

## T3 — Make `check.mjs` prove tests ran, and cover the aligner

**Files:** `scripts/check.mjs` only.

**Change:**

1. Backend: run `gradlew --no-daemon cleanTest test`, then parse
   `backend/backend/build/test-results/test/TEST-*.xml`, summing `tests`,
   `failures`, `errors`, `skipped`. Pass detail becomes
   `N test(s), F failure(s), E error(s)`. When Gradle succeeds but `tests === 0`,
   record `fail` with the detail `0 tests executed — JUnit Platform is likely
   disabled; enable useJUnitPlatform() for the test task in
   backend/backend/build.gradle`.
2. Python: keep one `python syntax` record; run `python -m compileall -q
   voice_service` and then `python -m py_compile
   backend/backend/src/main/python/whisper_aligner.py`, stopping at the first
   failure and prefixing the detail with the target label (`voice_service` or
   `whisper_aligner.py`).
3. Keep the four record names, `--skip=`/`--only=`/`--skip-*` flags, the summary
   block, and the exit codes untouched. Use `fs`/`path` from `scripts/lib/run.mjs`
   conventions; no new dependency, no YAML/XML library.

**Verify:**

- `node scripts/check.mjs --only=backend` → `[PASS] backend test — 1 test(s), 0
  failure(s), 0 error(s)` and `check passed.` (exit 0).
- Run it twice with no source change → same non-zero count both times. This is the
  stale-XML guard.
- Zero-test negative (scratch only): re-comment `useJUnitPlatform()` in
  `build.gradle`, run `node scripts/check.mjs --only=backend`.
  Expected: `[FAIL] backend test — 0 tests executed — JUnit Platform is likely
  disabled; enable useJUnitPlatform() …`, exit code 1 (`echo $LASTEXITCODE`).
  Run it a second time and expect the same failure, not a stale pass.
  Restore the block immediately and confirm with `git diff
  backend/backend/build.gradle` (only the T2 block).
- `node scripts/check.mjs --only=python` → `[PASS] python syntax`.
  Then negative: append `def (` to
  `backend/backend/src/main/python/whisper_aligner.py`; expected `[FAIL] python
  syntax — whisper_aligner.py: …`, exit 1. Restore with
  `git checkout -- backend/backend/src/main/python/whisper_aligner.py` and confirm
  `git diff --exit-code -- backend/backend/src/main/python`.
- Full `npm run check` → four `PASS` lines, `check passed.`, exit 0.
- `git status --porcelain` shows only `scripts/check.mjs` plus T1/T2 files; no
  `__pycache__` (gitignored).

**Windows caveat:** if the zero-test path passes locally, a surviving XML file is the
cause; the implementation must not rely on `--rerun-tasks` alone.
**Advances:** AC 5, AC 6, AC 12. **Depends on:** T2 (there must be a real test to
count).

---

## T4 — Rebuild the backend image on a maintained JDK 17 base

**Files:** `backend/backend/Dockerfile`.

**Change:** Two stages per the design: `eclipse-temurin:17-jdk-jammy` builds with
`./gradlew --no-daemon bootJar -x test` (BuildKit cache mount on `/root/.gradle`),
`eclipse-temurin:17-jre-jammy` runs
`java -jar /app/backend-0.0.1-SNAPSHOT.jar`, `EXPOSE 8080`. Start with
`# syntax=docker/dockerfile:1`. Keep root; keep the jar name.

**Verify:**

```powershell
docker build -t pg-backend:ci backend/backend
docker build --check backend/backend
docker run -d --name pg-backend-local -e OPENROUTER_TOKEN=test -e VOICE_URL=http://localhost:8000 -e VOICE_STORAGE=/tmp/vs pg-backend:ci
$started = $false
for ($i = 0; $i -lt 45; $i++) {
  if ((docker logs pg-backend-local 2>&1 | Select-String -Quiet 'Started BackendApplication')) { $started = $true; break }
  Start-Sleep -Seconds 2
}
if (-not $started) { docker logs pg-backend-local; docker rm -f pg-backend-local 2>$null; throw 'Backend did not log Started BackendApplication within 90s' }
docker inspect -f '{{.State.Running}}' pg-backend-local
docker rm -f pg-backend-local || true
```
Expected: build exits 0 with no `openjdk` pull; the log line appears within 90 s
(45 attempts × 2 s) — if it never appears the command prints the container logs and
fails explicitly; inspect prints `true`; no `-p` mapping is used. In PowerShell 7 the
teardown line runs as written; in 5.1 run `docker rm -f pg-backend-local 2>$null` and
ignore the nonzero exit (a missing container must not fail the step). Then
`$env:OPENROUTER_TOKEN='ci-dummy'; $env:GITHUB_TOKEN='ci-dummy'; docker compose config -q`
→ exit 0 (compose `version:` warning is fine).

**Windows caveat:** if `docker` is not found, this shell predates the Docker Desktop
install — restart it or call
`C:\Users\<user>\AppData\Local\Programs\DockerDesktop\resources\bin\docker.exe`. If
the daemon is not running, report the skipped commands instead of claiming a pass.
**Advances:** AC 8.

---

## T5 — Rewrite the `check` job and triggers in `ci.yml`

**Files:** `.github/workflows/ci.yml`.

**Change:** Exactly the workflow header and `check` job from the design: unfiltered
`push`, `pull_request`, `workflow_dispatch` with the `build_tts_image` boolean input,
top-level `permissions: contents: read`, `concurrency` on `github.ref` with
`cancel-in-progress: true`, `check` on `ubuntu-latest` with `timeout-minutes: 20`,
Node 22 + npm cache, Temurin 17 + `cache: gradle`, Python 3.11, `npm ci`,
`chmod +x backend/backend/gradlew`, `npm run check`, `npm run doctor`. Keep the
`docker` job out of this task (T6) so the diff is reviewable.

**Verify:**

```powershell
Select-String -Path .github/workflows/ci.yml -Pattern 'workflow_dispatch','timeout-minutes','concurrency','cancel-in-progress','permissions:','python-version','cache: gradle','pull_request'
git diff -- .github/workflows/ci.yml
```
Expected: every pattern matches; the diff removes `branches: [main, master]` and adds
the new keys. Optional syntax validation with Docker:
`docker run --rm -v "${PWD}:/repo" -w /repo rhysd/actionlint:latest`.

**Windows caveat:** nothing local executes the workflow; only the YAML plus a human
push proves AC 1/2. Do not claim the CI is green.
**Advances:** AC 1, AC 2, AC 9, AC 10.

---

## T6 — Add the `docker` job

**Files:** `.github/workflows/ci.yml` (new job only).

**Change:** Per the design: `needs: check`, `timeout-minutes: 30`, checkout, buildx,
Dockerfile assertions (both files exist, no `^FROM *openjdk:`, Temurin 17 jdk+jre
stages, `EXPOSE 8080`/`8000`, a `CMD [` line, `python:3.11-slim`), compose config
with `OPENROUTER_TOKEN=ci-dummy GITHUB_TOKEN=ci-dummy`, `docker build --check` on
both Dockerfiles, `docker buildx imagetools inspect python:3.11-slim`, backend build
via `docker/build-push-action@v6` with `type=gha` cache and `load: true`.

The startup probe must be a bounded loop, not a single `docker logs` read:
`docker run -d --name pg-backend-ci` (no `-p`), then up to 45 iterations of
`docker logs pg-backend-ci 2>&1 | grep -q 'Started BackendApplication'` with
`sleep 2` between them (90 s ceiling). On timeout, print `docker logs
pg-backend-ci` and `exit 1` so the step fails explicitly. After a match, assert
`test "$(docker inspect -f '{{.State.Running}}' pg-backend-ci)" = "true"` and exit 0.
Teardown is a separate `if: always()` step running
`docker rm -f pg-backend-ci || true`, so a probe that never created the container
cannot fail teardown. TTS full build stays gated on
`github.event_name == 'workflow_dispatch' && inputs.build_tts_image`.

**Verify:**

```powershell
docker run --rm -v "${PWD}:/repo" -w /repo rhysd/actionlint:latest
Select-String -Path .github/workflows/ci.yml -Pattern 'needs: check','if: always\(\)','docker compose config -q','build-push-action','imagetools inspect','build_tts_image','--check','Started BackendApplication','rm -f pg-backend-ci'
```
Expected: actionlint reports no errors; every pattern matches; the probe step contains
the `for`/`sleep 2` loop and the `exit 1` fallback; the teardown step carries both
`if: always()` and `rm -f pg-backend-ci`; the TTS build step has the
`workflow_dispatch` guard and no `push`/`pull_request` path reaches it.
Optionally run the assertion `run:` block locally in Git Bash against the real files
to confirm each `grep` succeeds.

**Windows caveat:** same Docker PATH/daemon caveat as T4.
**Advances:** AC 7. **Depends on:** T4 and T5.

---

## T7 — Update the docs to match reality

**Files:** `AGENTS.md`, `docs/PROJECT_MAP.md`, `docs/RELEASE.md`.

**Change:**

- `AGENTS.md` Commands: `check` line → "frontend lint+build (Linux-safe), backend
  tests (fails if 0 execute), python syntax incl. `whisper_aligner.py`"; add one
  line "ci: push any branch — `.github/workflows/ci.yml` runs `check` + `docker`".
- `docs/PROJECT_MAP.md`: same wording in the Commands table; Gotchas gains the
  `useJUnitPlatform` note, the "CI runs on every branch; a human must push; Actions
  must be enabled" note, the `eclipse-temurin:17-*` note, and the revised Docker note
  (Docker Desktop is installed; older shells may need a restart or the full path
  `C:\Users\<user>\AppData\Local\Programs\DockerDesktop\resources\bin\docker.exe`
  until PATH refreshes). Keep the Java 8 default note.
- `docs/RELEASE.md` Preconditions, first bullet: append "and the CI run for the
  pushed commit is green (`check` + `docker` jobs)". No step or rollback changes.

**Verify:**

```powershell
Select-String -Path AGENTS.md,docs/PROJECT_MAP.md -Pattern 'useJUnitPlatform','eclipse-temurin','DockerDesktop'
npm run doctor
```
Expected: doctor prints `0 error(s)` and does not warn that `AGENTS.md` is too long
(≤70 lines); the Java 8 note still exists.

**Advances:** AC 13.

---

## T8 — Verification run (no repo file edits)

**Files:** none in the repo. Negative tests run on a throwaway copy; if an in-place
fallback is ever used, the touched file must be restored and proven clean before this
task is marked done.

**Steps and expected output:**

1. `npm run check` → four `PASS` lines, backend detail shows a non-zero test count,
   `check passed.`, exit 0.
2. `npm run doctor` → `0 error(s)`; note warnings verbatim.
3. Linux container proxy from T1 → exit 0 on the fixed tree, and the stashed
   `./results` tree fails with `Could not resolve "./results"` (stash popped after).
4. Zero-test negative on a temporary copy (preferred; leaves no broken tracked file):
   ```powershell
   $scratch = Join-Path $env:TEMP ('pg-ci-scratch-' + (Get-Random))
   robocopy . $scratch /MIR /XD .git node_modules build .gradle __pycache__ | Out-Null
   # in $scratch: re-comment useJUnitPlatform() in backend/backend/build.gradle
   Push-Location $scratch
   node scripts/check.mjs --only=backend
   node scripts/check.mjs --only=backend
   Pop-Location
   Remove-Item -Recurse -Force $scratch
   ```
   Expected in the copy: `[FAIL] backend test — 0 tests executed — JUnit Platform is
   likely disabled; enable useJUnitPlatform() …`, exit 1 (`$LASTEXITCODE`), and the
   same failure on the second run — not a stale pass. `check.mjs` resolves the repo
   root from its own path, so the copy is self-contained; `--only=backend` avoids the
   missing `frontend/node_modules` there. Set `$env:JAVA_HOME` as in T2 for the copy.
5. Aligner negative on the same scratch copy (create it once, do both negatives, then
   delete it): append `def (` to
   `$scratch\backend\backend\src\main\python\whisper_aligner.py`, run
   `node scripts/check.mjs --only=python` from `$scratch`.
   Expected: `[FAIL] python syntax — whisper_aligner.py: …`, exit 1.
6. In-place fallback only if copying is impossible: make the edit, run the negative,
   then restore with `git checkout -- <path>` and require `git diff --exit-code --
   <path>` to print nothing. The task cannot be marked done while
   `git status --porcelain` shows the touched file; state explicitly that the working
   tree is clean of the negative-test change.
7. Docker probes from T4/T6 where the daemon is available; otherwise record the
   exact command and mark it skipped with the reason.
8. `git status --porcelain` → only the permitted files plus
   `docs/specs/ci-pipeline-hardening/`.

Record every actual result (including failures) in the response and the handoff.
**Windows caveat:** a green `npm run check` here does not satisfy AC 2 or AC 3; state
that the Linux proxy is the evidence.
**Advances:** AC 3, AC 5, AC 6, AC 11, AC 12.

---

## T9 — Final diff audit and post-push checklist (no file edits)

**Files:** none. The verifier writes `verify.md` later; this task only reports.

**Steps:**

1. `git status --porcelain` and `git diff --stat`. Compare against the AC 11
   allowlist: `frontend/src/components/Quiz.jsx`,
   `backend/backend/build.gradle`,
   `backend/backend/src/test/java/org/petergriffin/backend/BackendApplicationTests.java`,
   `backend/backend/Dockerfile`, `scripts/check.mjs`,
   `.github/workflows/ci.yml`, `AGENTS.md`, `docs/PROJECT_MAP.md`,
   `docs/RELEASE.md`, and the spec folder. Any other file is a finding.
2. `git diff -- frontend/package.json voice_service/requirements.txt` → empty.
   `git diff -- backend/backend/build.gradle` → only the `tasks.named('test')` block
   (no dependency lines).
3. `git diff -- .github/workflows/ci.yml | Select-String 'secrets\.'` → no match.
4. Produce the human post-push checklist:
   - push the branch (human only);
   - confirm a run exists: Actions UI, or
     `https://api.github.com/repos/lokman524/Peter-Griffin/actions/runs?branch=<branch>`
     with `"event": "push"`; `gh run list --branch <branch>` only if `gh` exists;
   - `check` job green; `docker` job green; PR run log contains no TTS build;
   - job durations under the 20/30 minute timeouts;
   - no token values in the logs;
   - record the run URL for the verifier.

**Advances:** AC 1, AC 2, AC 7, AC 9, AC 10 (post-push checklist) and confirms
AC 10/11 constraints. **Do not:** tag, force-push, open the PR, or merge on the
human's behalf.
