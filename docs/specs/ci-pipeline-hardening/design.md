---
status: draft
owner: planner
depends_on: [spec.md]
---

# Design: ci-pipeline-hardening

## Data model

None. This project has no database and this change adds no persisted state. The only
new artifacts are build outputs under `backend/backend/build/` (gitignored) and the
Docker image layers built on the runner.

## Approach in one paragraph

Make the existing pipeline honest rather than add a new one: broaden the trigger,
run the existing `check` job on Linux with real tools (Node 22, Temurin 17, Python
3.11), make `scripts/check.mjs` prove that backend tests executed and that the
aligner compiles, fix the one case-sensitivity defect that has been masked by NTFS,
and add a second `docker` job that validates compose, lints both Dockerfiles, builds
the backend image from a maintained base, and starts it once. Application code is
untouched apart from one import specifier and the Gradle test wiring.

## Interfaces

### `.github/workflows/ci.yml`

```yaml
name: CI

on:
  push:                     # every branch and tag; no branches filter
  pull_request:
  workflow_dispatch:
    inputs:
      build_tts_image:
        description: "Build the full TTS image (downloads XTTS; slow)"
        type: boolean
        default: false

permissions:
  contents: read

concurrency:
  group: ci-${{ github.ref }}
  cancel-in-progress: true

jobs:
  check:
    runs-on: ubuntu-latest
    timeout-minutes: 20
    steps:
      - uses: actions/checkout@v4
      - uses: actions/setup-node@v4
        with:
          node-version: "22"
          cache: npm
          cache-dependency-path: frontend/package-lock.json
      - uses: actions/setup-java@v4
        with:
          distribution: temurin
          java-version: "17"
          cache: gradle            # allowed alternative: gradle/actions/setup-gradle@v4
      - uses: actions/setup-python@v5
        with:
          python-version: "3.11"
      - run: npm ci --prefix frontend
      - run: chmod +x backend/backend/gradlew
      - run: npm run check
      - run: npm run doctor

  docker:
    runs-on: ubuntu-latest
    timeout-minutes: 30
    needs: check
    steps:
      - uses: actions/checkout@v4
      - uses: docker/setup-buildx-action@v3
      - name: Assert Dockerfiles
        run: |
          set -euo pipefail
          test -f backend/backend/Dockerfile
          test -f voice_service/Dockerfile
          ! grep -qi '^FROM *openjdk:' backend/backend/Dockerfile
          grep -q 'eclipse-temurin:17-jdk' backend/backend/Dockerfile
          grep -q 'FROM eclipse-temurin:17-jre' backend/backend/Dockerfile
          grep -q 'EXPOSE 8080' backend/backend/Dockerfile
          grep -q 'CMD \[' backend/backend/Dockerfile
          grep -q 'python:3.11-slim' voice_service/Dockerfile
          grep -q 'EXPOSE 8000' voice_service/Dockerfile
      - name: Compose config
        run: OPENROUTER_TOKEN=ci-dummy GITHUB_TOKEN=ci-dummy docker compose config -q
      - name: Dockerfile lint
        run: |
          docker build --check backend/backend
          docker build --check voice_service
      - name: TTS base image exists
        run: docker buildx imagetools inspect python:3.11-slim > /dev/null
      - uses: docker/build-push-action@v6
        with:
          context: backend/backend
          push: false
          load: true
          tags: pg-backend:ci
          cache-from: type=gha
          cache-to: type=gha,mode=max
      - name: Backend image starts
        run: |
          set -euo pipefail
          docker run -d --name pg-backend-ci \
            -e OPENROUTER_TOKEN=ci-dummy \
            -e VOICE_URL=http://localhost:8000 \
            -e VOICE_STORAGE=/tmp/vs pg-backend:ci
          for i in $(seq 1 45); do
            if docker logs pg-backend-ci 2>&1 | grep -q 'Started BackendApplication'; then
              test "$(docker inspect -f '{{.State.Running}}' pg-backend-ci)" = "true"
              exit 0
            fi
            sleep 2
          done
          docker logs pg-backend-ci
          exit 1
      - name: Stop backend container
        if: always()
        run: docker rm -f pg-backend-ci || true
      - name: TTS image (manual only)
        if: github.event_name == 'workflow_dispatch' && inputs.build_tts_image
        run: docker build -t pg-tts:ci voice_service
```

Notes:

- `push` with no `branches`/`tags` filter is intentional; that is the exact fix for
  the zero-run problem. Pull requests are covered by `pull_request`.
- `secrets.*` is deliberately absent. The dummy env values are literals and are never
  echoed; the compose file only needs the variables to be non-empty to validate.
- `docker compose config -q` tolerates the obsolete `version: '3.8'` key with a
  warning; it exits 0, so it is not a failure signal.
- The TTS full build never runs on push or pull_request. It runs only through
  `workflow_dispatch` with `build_tts_image=true`, because it downloads the XTTS
  model and dominates runner cost. PR coverage of that image is limited to its
  Dockerfile lint plus the `imagetools inspect` base-image check.
- The backend startup probe publishes no host port: it asserts the log line
  `Started BackendApplication` and then `docker inspect -f '{{.State.Running}}'` is
  `true`, which proves the JVM is up without risking a `8080` collision on the
  runner. Teardown is a separate `if: always()` step so a failed probe still removes
  the container.
- `npm ci` before the build is required; `check.mjs` fails fast if
  `frontend/node_modules` is missing.
- Gradle caching: `cache: gradle` on `actions/setup-java` is the primary mechanism;
  `gradle/actions/setup-gradle@v4` is an acceptable substitute. Do not add both.
  Separately, the Docker build caches Gradle via a BuildKit cache mount (below) and
  the image layers via `type=gha`.

### `scripts/check.mjs`

CLI surface is unchanged: same four recorded steps (`frontend lint`, `frontend
build`, `backend test`, `python syntax`), same `--skip=`/`--only=`, same exit codes.
Two behaviours change.

**Backend test counting (AC 4, 5).** Replace `gradlew --no-daemon test` with
`gradlew --no-daemon cleanTest test` and parse the JUnit XML afterwards.

```js
const resultsDir = path.join(backendDir, "build", "test-results", "test");

function readTestCounts(dir) {
  const total = { tests: 0, failures: 0, errors: 0, skipped: 0 };
  if (!fs.existsSync(dir)) return total;
  for (const file of fs.readdirSync(dir).filter((f) => /^TEST-.*\.xml$/.test(f))) {
    const xml = fs.readFileSync(path.join(dir, file), "utf8");
    const num = (name) => Number((xml.match(new RegExp(`${name}="(\\d+)"`)) || [])[1] ?? 0);
    total.tests += num("tests");
    total.failures += num("failures");
    total.errors += num("errors");
    total.skipped += num("skipped");
  }
  return total;   // one <testsuite> element per test class, Gradle's own format
}
```

Decision logic:

1. Gradle exits non-zero → `record("backend test", "fail", firstLine(stderr || stdout))`
   (unchanged).
2. Gradle exits 0 but `counts.tests === 0` → fail with
   `"0 tests executed — JUnit Platform is likely disabled; enable
   useJUnitPlatform() for the test task in backend/backend/build.gradle"`.
   Exit code becomes 1 through the existing `failed.length` check.
3. Otherwise pass with
   `` `${counts.tests} test(s), ${counts.failures} failure(s), ${counts.errors} error(s)` ``
   as the detail so every local and CI log states the count.

Why `cleanTest` and not `test --rerun-tasks`: `--rerun-tasks` forces execution but
does not guarantee that `build/test-results/test` is empty of earlier output. If a
stale `TEST-*.xml` exists (from a previous green run, a task that failed before
writing, or a Gradle cache restore), a naive parser reads non-zero counts and reports
a false pass — which is precisely the failure mode being fixed. `cleanTest` deletes
the `Test` task's registered outputs (`test-results/`, `reports/tests/`) before
`test` runs, so the directory can only contain XML produced by this invocation. If
Gradle ever changes its result layout the count reads 0 and the check fails closed,
which is the safe direction.

**Python syntax (AC 6).** Run each target separately and name it in the failure
detail; keep a single `python syntax` record so the output stays four steps.

```js
const pythonTargets = [
  { label: "voice_service", args: ["-m", "compileall", "-q", "voice_service"] },
  { label: "whisper_aligner.py", args: ["-m", "py_compile",
      "backend/backend/src/main/python/whisper_aligner.py"] },
];
```

Iterate, stop at the first failure, and record
`` `${label}: ${firstLine(res.stderr || res.stdout)}` ``. `py_compile` tracebacks
include the source path, and the explicit label guarantees the aligner is named even
if the traceback is truncated. `py_compile` writes `__pycache__` beside the file,
which `.gitignore` already covers (`__pycache__/`), so the tree stays clean. If no
Python interpreter is found the step still records `skip` as today.

### `build.gradle` (JUnit Platform)

Replace the commented block with:

```groovy
tasks.named('test') {
	useJUnitPlatform()
}
```

No other build change. `spring-boot-starter-test` and
`junit-platform-launcher` are already declared, so this adds no dependency.

### `BackendApplicationTests` deterministic config

`application.properties` maps `app.api.openrouter-token = ${OPENROUTER_TOKEN}`,
`app.api.voice-url = ${VOICE_URL}`, and
`app.api.voice-storage-path = ${VOICE_STORAGE}`. `VoiceService`, `ReelService`, and
`DialogueService` inject all three, so an unresolvable placeholder aborts the
`@SpringBootTest` context. `app.api.github-token = ${GITHUB_TOKEN}` exists but no
bean injects it, so it does not need a value.

Use an annotation-scoped property source on the single test:

```java
@SpringBootTest(properties = {
    "app.api.openrouter-token=test-token",
    "app.api.voice-url=http://localhost:8000",
    "app.api.voice-storage-path=build/test-voice-storage"
})
```

Why this over a `test` profile: a profile needs a new
`src/test/resources/application-test.properties`, must be activated explicitly (or
via `@ActiveProfiles`), duplicates the mapping it is meant to satisfy, and is one
mistake away from being picked up outside tests. `@SpringBootTest(properties=...)` is
scoped to one class, invisible to production, and its property source outranks
`application.properties`, so the `${…}` placeholders for those keys are never
resolved. The storage path points inside `build/` and is never created at startup, so
no artifact appears. No application class changes.

### Backend Dockerfile

```dockerfile
# syntax=docker/dockerfile:1
FROM eclipse-temurin:17-jdk-jammy AS build
WORKDIR /app
COPY gradlew gradlew.bat ./
COPY gradle ./gradle
COPY build.gradle settings.gradle ./
RUN chmod +x gradlew
COPY src ./src
RUN --mount=type=cache,target=/root/.gradle ./gradlew --no-daemon bootJar -x test

FROM eclipse-temurin:17-jre-jammy
WORKDIR /app
COPY --from=build /app/build/libs/backend-0.0.1-SNAPSHOT.jar ./backend-0.0.1-SNAPSHOT.jar
EXPOSE 8080
CMD ["java", "-jar", "/app/backend-0.0.1-SNAPSHOT.jar"]
```

- Base images are the maintained Eclipse Temurin 17 tags; the retired `openjdk:`
  family is gone.
- Artifact name `backend-0.0.1-SNAPSHOT.jar` is preserved (from
  `rootProject.name = 'backend'` + `version = '0.0.1-SNAPSHOT'`), and the jar is
  still what `java -jar` runs, so behavior is identical.
- `bootJar -x test` keeps the previous "no tests in the image build" behavior; tests
  belong to the `check` job, not the image.
- Runtime image stays root. Compose bind-mounts `./voice_storage` to
  `/app/voice_storage` and the app writes mp3/WAV files there; a non-root UID would
  need matching ownership on the host directory, which would change runtime behavior
  or force a compose change. Non-root is therefore rejected for this change and
  noted as future work, not silently applied.
- `OPENROUTER_TOKEN` is required at runtime (`DialogueService`), supplied by compose
  or `-e`; nothing is baked into the image. `GITHUB_TOKEN` is unused at startup.

### Compose

Unchanged. The compose `backend.context` is `./backend/backend`, which matches the
Dockerfile above; `docker compose config -q` is only a syntax/merge check and is run
with dummy env variables so interpolation does not warn.

## Main flow

1. A human pushes any branch. GitHub starts one workflow run (`event: push`) because
   the trigger has no branch filter.
2. `check` runs: Node 22 installs frontend deps, Java 17 runs the Gradle wrapper,
   Python 3.11 is available. `npm run check` runs lint, `vite build` on Linux (the
   corrected `./Results` import resolves), `cleanTest test` plus XML counting (at
   least one test must run), and both Python syntax targets. `npm run doctor` then
   runs its consistency checks.
3. `docker` starts only after `check` succeeds: Dockerfile assertions, compose config
   with dummy env, `docker build --check` on both Dockerfiles, TTS base inspection,
   backend image build with gha cache, and a single container start that must log
   `Started BackendApplication` within 90 s.
4. The human reads the run in the Actions UI (no `gh` required); the red/green
   result is the signal for AC 1, 2, 7, 9, and 10.

## Negative tests (never committed)

Both run on a scratch copy so the working tree is never left broken.

- **AC 5 (zero tests).** Copy `backend/backend/build.gradle` to a temp file, replace
  the `useJUnitPlatform()` block with the commented version, run
  `node scripts/check.mjs --only=backend`. Expect `[FAIL] backend test` with a detail
  containing `0 tests executed` and `useJUnitPlatform()`, and exit code 1. Then run it
  a second time without changes — the failure must repeat (this is the stale-XML
  guard). Restore from the temp file, run again, expect the real count and exit 0.
- **AC 6 (aligner coverage).** Append `def (` to
  `backend/backend/src/main/python/whisper_aligner.py`, run
  `node scripts/check.mjs --only=python`, expect `[FAIL] python syntax` with
  `whisper_aligner.py` in the detail, then `git checkout --
  backend/backend/src/main/python/whisper_aligner.py` and confirm PASS. Deleted
  `__pycache__` directories need no cleanup (gitignored).

Both are recorded in the verification output, including the reverted state, because a
negative test that is not reverted is worse than no test.

## Documentation updates

- `AGENTS.md` line 17 (Commands, `check:`): change to
  "`npm run check` — frontend lint+build (Linux-safe), backend tests (fails if 0
  execute), python syntax incl. `whisper_aligner.py`". Add one line under Commands:
  "ci: push any branch — `.github/workflows/ci.yml` runs `check` + `docker`". Keep
  the file under 70 lines (doctor warns above that).
- `docs/PROJECT_MAP.md` Commands table, `npm run check` row: same wording as above.
  Gotchas: add "backend tests need `useJUnitPlatform()`; `check` fails when zero tests
  run", "CI runs on every branch and only a human push can confirm it; Actions must
  be enabled in repo settings", and "backend image uses `eclipse-temurin:17-*`; the
  old `openjdk:` tags no longer exist". Replace the stale "Docker is not on PATH"
  note: Docker Desktop is installed, but existing shells may need a restart or the
  full path
  `C:\Users\<user>\AppData\Local\Programs\DockerDesktop\resources\bin\docker.exe`
  until PATH refreshes. Keep the Java 8 default `java` note; it is still true.
- `docs/RELEASE.md` Preconditions, first bullet: append "and the CI run for the
  pushed commit is green (`check` + `docker` jobs)". Steps and rollback sections are
  unchanged; no deploy automation is introduced.

## Rollback

- Workflow: `git checkout <previous-commit> -- .github/workflows/ci.yml`. This stops
  branch runs and restores the old trigger; nothing else depends on the file.
- Import fix: revert the single `Quiz.jsx` line. This reintroduces the Linux build
  break, so only do it if the change itself caused a Windows regression.
- Dockerfile: `git checkout <previous-commit> -- backend/backend/Dockerfile` restores
  the broken `openjdk` base. Do it only to unblock an emergency deploy of the previous
  commit; the image is stateless, so no data migration is involved.
- JUnit: re-commenting `useJUnitPlatform()` hides the tests again and makes the new
  zero-test guard fail. Treat it as a last resort and document why in the handoff.
- No database, no persistent state, no data migration in any direction.

## Risks and failure modes

| Risk | Impact | Mitigation |
|---|---|---|
| First pushed run is red for environmental reasons (cache paths, action versions) | Blocks merge until triaged | Local proxies (AC 3 container, AC 5/6 scratch runs, Docker commands when available) catch most of it; fix on the branch, no hotfix on `main` |
| `BackendApplicationTests` fails beyond the three properties (e.g. a bean that touches the filesystem) | JUnit enablement cannot be green | The only permitted fix is test-scoped config. If it exposes an app defect, stop and report rather than change production code — AC 11 |
| Backend image build is slow (cold Gradle deps) | 4–8 min first run, longer on cold cache | `type=gha` layer cache + BuildKit Gradle cache mount; 30 min job timeout |
| Docker Hub rate limits or another retired base tag | Docker job red without a code regression | Pin known-good Temurin tags, assert the base lines, `imagetools inspect` catches removal early |
| GitHub Actions disabled at repo/org level | Zero runs persist even after the trigger fix | Out of code's reach: verify in Settings → Actions; the run itself or the public API is the only proof |
| Windows-vs-Linux drift (exec bit, case, line endings) | A change green locally is red in CI | `chmod +x gradlew` in CI; case fix verified in a Linux container; CRLF-safe `check.mjs` regexes |
| `check.mjs` XML parsing assumption breaks on a Gradle upgrade | Backend step fails closed with 0 tests | Intended fail-closed behavior; update the parser when Gradle changes its result format |
| TTS image never built in CI | Silent rot of `voice_service/Dockerfile` | Dockerfile lint + base inspection on every PR; full build available via manual dispatch |
| Docker daemon not running, or PATH not yet refreshed in the current shell | Local AC 7/8 checks are skipped | Restart the shell or invoke `docker.exe` by its full path; report any step still skipped — CI is the authoritative check |

## Test plan (acceptance criterion → verification)

| AC | Verification |
|---|---|
| 1 | Read `on:` block (no branch filter, has `workflow_dispatch`); after push, Actions UI or `api.github.com/.../actions/runs?branch=...` |
| 2 | CI `check` job passes; build log has no `Could not resolve` |
| 3 | `git ls-files` shows `Results.jsx`; `grep -rn './results' frontend/src` empty; Linux container build with `-v …:/src:ro` exits 0 (and fails with `Could not resolve "./results"` on the old tree) |
| 4 | `gradlew test --rerun-tasks`; `build/test-results/test/*.xml` has `tests>=1`, `failures=0`, `errors=0`; console shows `BackendApplicationTests` |
| 5 | Scratch copy with JUnit reverted: `node scripts/check.mjs --only=backend` fails with `0 tests executed` + `useJUnitPlatform()`, repeat run also fails; restored tree reports a real count twice |
| 6 | `node scripts/check.mjs --only=python` passes; scratch copy with broken aligner fails naming `whisper_aligner.py` |
| 7 | Workflow diff shows the `docker` job, compose config, both `--check` calls, backend build; PR run log has no TTS build |
| 8 | `docker build -t pg-backend:ci backend/backend`; run with `-e OPENROUTER_TOKEN=test -e VOICE_URL=… -e VOICE_STORAGE=/tmp/vs`; logs contain `Started BackendApplication`; image `EXPOSE 8080`, same jar name |
| 9 | grep workflow for `timeout-minutes` (both jobs), `concurrency`, `cancel-in-progress`, `permissions:`, `python-version: "3.11"`, and `cache: gradle` or `gradle/actions/setup-gradle` |
| 10 | `grep -n 'secrets\.'` on the workflow empty; dependency files unchanged in `git diff`; run logs contain no token |
| 11 | `git diff --stat` limited to `Quiz.jsx`, `build.gradle`, Dockerfile, `scripts/check.mjs`, `ci.yml`, docs; `npm run doctor` unchanged error count |
| 12 | `npm run check` and `npm run doctor` on Windows; report real output and any skipped step |
| 13 | Read the three docs; every command description matches observed behavior; doctor's AGENTS length check passes |

## Out of scope

Mirrors the spec: reel pipeline defects, frontend API wiring, release/deploy/rollback
script and deployment automation changes, history rewrite/tagging/branch protection,
TTS model/licensing/image-size decisions, extra test coverage or framework swaps, and
un-tracking `voice_storage/`. Non-root container images and `.dockerignore` files are
also deferred: both would widen the diff beyond the approved file list without
advancing any acceptance criterion.
