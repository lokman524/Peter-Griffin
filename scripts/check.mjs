#!/usr/bin/env node
/**
 * One verification command for the whole repo.
 *
 *   npm run check
 *   npm run check -- --skip=backend
 *   npm run check -- --only=frontend
 */
import fs from "node:fs";
import path from "node:path";
import { exec, repoRoot, detectJava, firstLine, javaMajorOf, isWin } from "./lib/run.mjs";

const ALL = ["frontend", "backend", "python"];
const argv = process.argv.slice(2);
const skipArg = argv.find((a) => a.startsWith("--skip="));
const onlyArg = argv.find((a) => a.startsWith("--only="));

const skip = new Set(skipArg ? skipArg.slice("--skip=".length).split(",").filter(Boolean) : []);
if (argv.includes("--skip-frontend")) skip.add("frontend");
if (argv.includes("--skip-backend")) skip.add("backend");
if (argv.includes("--skip-python")) skip.add("python");

const only = onlyArg ? new Set(onlyArg.slice("--only=".length).split(",").filter(Boolean)) : null;
const enabled = ALL.filter((s) => !skip.has(s) && (!only || only.has(s)));

const results = [];

function record(name, status, detail = "", ms = 0) {
  results.push({ name, status, detail, ms });
  const label = status === "pass" ? "PASS" : status === "skip" ? "SKIP" : "FAIL";
  const time = ms ? ` (${(ms / 1000).toFixed(1)}s)` : "";
  console.log(`\n[${label}] ${name}${time}${detail ? ` — ${detail}` : ""}`);
}

function skipStep(name, why) {
  record(name, "skip", why);
}

function detectedJavaMajor() {
  const java = detectJava();
  return java ? { major: java.major, source: java.source, label: java.label } : null;
}

function pickPython() {
  for (const candidate of ["python", "python3"]) {
    const res = exec(candidate, ["--version"], { capture: true });
    if (res.ok) return candidate;
  }
  return null;
}

/**
 * Sum the JUnit XML Gradle writes under build/test-results/test.
 * `cleanTest` guarantees the directory only holds this invocation's output;
 * a missing directory therefore reads as zero tests and fails closed.
 */
function readTestCounts(dir) {
  const total = { tests: 0, failures: 0, errors: 0, skipped: 0 };
  if (!fs.existsSync(dir)) return total;
  for (const file of fs.readdirSync(dir).filter((f) => /^TEST-.*\.xml$/.test(f))) {
    const xml = fs.readFileSync(path.join(dir, file), "utf8");
    // Anchor to the opening <testsuite> tag: the test JVM's stdout lives in
    // <system-out> CDATA and could otherwise fake a count.
    const suite = xml.match(/<testsuite\b[^>]*>/)?.[0] ?? "";
    const num = (name) => Number((suite.match(new RegExp(`${name}="(\\d+)"`)) || [])[1] ?? 0);
    total.tests += num("tests");
    total.failures += num("failures");
    total.errors += num("errors");
    total.skipped += num("skipped");
  }
  return total;
}

// --- frontend -------------------------------------------------------------
if (enabled.includes("frontend")) {
  const dir = path.join(repoRoot, "frontend");
  if (!fs.existsSync(path.join(dir, "node_modules"))) {
    record("frontend deps", "fail", "frontend/node_modules missing — run `npm run setup`");
  } else {
    const lint = exec("npm", ["--prefix", "frontend", "run", "lint"]);
    record("frontend lint", lint.ok ? "pass" : "fail", lint.ok ? "" : firstLine(lint.stderr || lint.stdout), lint.ms);

    const build = exec("npm", ["--prefix", "frontend", "run", "build"]);
    record("frontend build", build.ok ? "pass" : "fail", build.ok ? "" : firstLine(build.stderr || build.stdout), build.ms);
  }
}

// --- backend --------------------------------------------------------------
if (enabled.includes("backend")) {
  const java = detectedJavaMajor();
  if (!java) {
    record("backend test", "fail", "no `java` found; install JDK 17");
  } else if (java.major < 17) {
    record(
      "backend test",
      "fail",
      `found Java ${java.major} (${java.label}); the Gradle toolchain requires 17 — install Temurin 17 or set JAVA_HOME`,
    );
  } else {
    const backendDir = path.join(repoRoot, "backend", "backend");
    // On CI, actions/setup-java sets JAVA_HOME to 17; honour it instead of
    // forcing detectJava()'s highest JDK (which may be 21 from /usr/lib/jvm).
    const explicitHome = process.env.JAVA_HOME;
    const explicitMajor = explicitHome
      ? javaMajorOf(path.join(explicitHome, "bin", isWin ? "java.exe" : "java"))
      : null;
    const explicitUsable = explicitMajor !== null && explicitMajor >= 17;
    const jdkHome =
      !explicitUsable && java.source !== "java" ? path.dirname(path.dirname(java.source)) : undefined;
    const gradle = exec("gradlew", ["--no-daemon", "cleanTest", "test"], {
      cwd: backendDir,
      env: jdkHome ? { JAVA_HOME: jdkHome } : undefined,
    });
    if (!gradle.ok) {
      record("backend test", "fail", firstLine(gradle.stderr || gradle.stdout), gradle.ms);
    } else {
      // Gradle exited 0; prove tests actually ran instead of trusting the exit code.
      const counts = readTestCounts(path.join(backendDir, "build", "test-results", "test"));
      if (counts.tests - counts.skipped === 0) {
        record(
          "backend test",
          "fail",
          `0 tests executed (${counts.skipped} skipped) — JUnit Platform is likely disabled; enable useJUnitPlatform() for the test task in backend/backend/build.gradle`,
          gradle.ms,
        );
      } else {
        record(
          "backend test",
          "pass",
          `${counts.tests} test(s), ${counts.failures} failure(s), ${counts.errors} error(s), ${counts.skipped} skipped`,
          gradle.ms,
        );
      }
    }
  }
}

// --- python ---------------------------------------------------------------
if (enabled.includes("python")) {
  const python = pickPython();
  if (!python) {
    skipStep("python syntax", "no python interpreter found");
  } else {
    const pythonTargets = [
      { label: "voice_service", args: ["-m", "compileall", "-q", "voice_service"] },
      {
        label: "whisper_aligner.py",
        args: ["-m", "py_compile", "backend/backend/src/main/python/whisper_aligner.py"],
      },
    ];
    let failure = null;
    let pythonMs = 0;
    for (const target of pythonTargets) {
      // Capture so a syntax error can be named in the record; the output is
      // echoed verbatim on failure below.
      const res = exec(python, target.args, { cwd: repoRoot, capture: true });
      pythonMs += res.ms;
      if (!res.ok) {
        failure = { label: target.label, output: res.stderr || res.stdout, first: firstLine(res.stderr || res.stdout) };
        break;
      }
    }
    if (failure) {
      if (failure.output.trim()) console.log(failure.output.trimEnd());
      record("python syntax", "fail", `${failure.label}: ${failure.first}`, pythonMs);
    } else record("python syntax", "pass", "", pythonMs);
  }
}

// --- summary --------------------------------------------------------------
const failed = results.filter((r) => r.status === "fail");
console.log("\n" + "-".repeat(56));
for (const r of results) {
  console.log(`${r.status.toUpperCase().padEnd(5)} ${r.name}`);
}
console.log("-".repeat(56));

if (failed.length) {
  console.log(`check failed: ${failed.length} step(s). Fix the failures above.\n`);
  process.exit(1);
}
console.log("check passed.\n");
