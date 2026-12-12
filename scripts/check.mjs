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
import { exec, repoRoot, detectJava, firstLine } from "./lib/run.mjs";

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
    const jdkHome = java.source !== "java" ? path.dirname(path.dirname(java.source)) : undefined;
    const gradle = exec("gradlew", ["--no-daemon", "test"], {
      cwd: backendDir,
      env: jdkHome ? { JAVA_HOME: jdkHome } : undefined,
    });
    record("backend test", gradle.ok ? "pass" : "fail", gradle.ok ? "" : firstLine(gradle.stderr || gradle.stdout), gradle.ms);
  }
}

// --- python ---------------------------------------------------------------
if (enabled.includes("python")) {
  const python = pickPython();
  if (!python) {
    skipStep("python syntax", "no python interpreter found");
  } else {
    const res = exec(python, ["-m", "compileall", "-q", "voice_service"], { cwd: repoRoot });
    record("python syntax", res.ok ? "pass" : "fail", res.ok ? "" : firstLine(res.stderr || res.stdout), res.ms);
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
