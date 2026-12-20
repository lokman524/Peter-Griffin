#!/usr/bin/env node
/**
 * Consistency checks for the project template contract.
 * Errors fail the command; warnings only inform.
 *
 *   npm run doctor
 */
import fs from "node:fs";
import path from "node:path";
import { exec, repoRoot, detectJava } from "./lib/run.mjs";
import { inspectDocker, selectMode } from "./lib/stack.mjs";

const findings = [];
const pass = (name) => findings.push({ level: "pass", name });
const warn = (name, detail) => findings.push({ level: "warn", name, detail });
const fail = (name, detail) => findings.push({ level: "fail", name, detail });

const readJson = (p) => {
  try {
    return JSON.parse(fs.readFileSync(path.join(repoRoot, p), "utf8"));
  } catch {
    return null;
  }
};
const exists = (p) => fs.existsSync(path.join(repoRoot, p));

// --- required files -------------------------------------------------------
for (const file of [
  "AGENTS.md",
  "docs/PROJECT_MAP.md",
  "docs/RELEASE.md",
  "README.md",
  ".env.example",
  ".gitignore",
  "compose.yaml",
  "compose.gpu.yaml",
]) {
  exists(file) ? pass(`file ${file}`) : fail(`file ${file}`, "missing");
}

// --- command contract -----------------------------------------------------
const pkg = readJson("package.json");
if (!pkg) {
  fail("package.json", "missing or invalid JSON");
} else {
  for (const script of ["setup", "check", "doctor", "smoke", "deploy", "rollback", "up", "down"]) {
    pkg.scripts?.[script] ? pass(`script ${script}`) : fail(`script ${script}`, "not defined in package.json");
  }
  if (pkg.engines?.node) pass("engines.node");
  else warn("engines.node", "no Node version pinned");
}

// --- AGENTS.md contract ---------------------------------------------------
if (exists("AGENTS.md")) {
  const text = fs.readFileSync(path.join(repoRoot, "AGENTS.md"), "utf8");
  const lines = text.split(/\r?\n/).length;
  text.includes("## Commands") ? pass("AGENTS.md commands") : fail("AGENTS.md commands", "no `## Commands` section");
  if (lines > 70) warn("AGENTS.md length", `${lines} lines — keep it under ~40-70 and move detail to docs/`);
  else pass("AGENTS.md length");
}

// --- git hygiene ----------------------------------------------------------
const tracked = (pattern) => {
  const res = exec("git", ["ls-files", pattern], { capture: true });
  return res.ok ? res.stdout.split(/\r?\n/).filter(Boolean) : [];
};

const envTracked = tracked(".env").concat(tracked("*.env"));
envTracked.length ? fail("no tracked .env", envTracked.join(", ")) : pass("no tracked .env");

const mediaTracked = tracked("voice_storage/*").concat(tracked("*.wav"), tracked("*.mp3"));
mediaTracked.length
  ? warn("generated media not tracked", `${mediaTracked.length} file(s) tracked, e.g. ${mediaTracked[0]}`)
  : pass("generated media not tracked");

const buildTracked = tracked("node_modules/*").concat(tracked("frontend/dist/*"), tracked("backend/backend/build/*"));
buildTracked.length ? fail("no tracked build output", buildTracked[0]) : pass("no tracked build output");

// --- toolchains -----------------------------------------------------------
const java = detectJava();
if (!java) warn("JDK 17 for backend", "no java found; backend check will fail");
else if (java.major < 17) warn("JDK 17 for backend", "found Java " + java.major + "; install Temurin 17 or set JAVA_HOME");
else pass("JDK 17 for backend (Java " + java.major + ")");

const docker = exec("docker", ["--version"], { capture: true });
if (!docker.ok) {
  warn("docker available", "docker not on PATH; compose deploy/smoke unavailable");
} else {
  pass("docker available");
  const info = inspectDocker();
  if (!info.ok) {
    warn("docker engine reachable", `${info.error} — start Docker Desktop for deploy/up`);
  } else {
    pass("docker engine", `${info.ostype}/${info.architecture}`);
    const selection = selectMode({ info });
    pass(
      "stack mode",
      `${selection.mode === "cuda" ? "CUDA (NVIDIA)" : "CPU (portable)"} — ${selection.reason}`,
    );
  }
}

exists("frontend/node_modules") ? pass("frontend deps installed") : warn("frontend deps installed", "run `npm run setup`");

// --- report ---------------------------------------------------------------
const icon = { pass: "PASS", warn: "WARN", fail: "FAIL" };
console.log("");
for (const f of findings) {
  console.log(`${icon[f.level]}  ${f.name}${f.detail ? ` — ${f.detail}` : ""}`);
}
const errors = findings.filter((f) => f.level === "fail").length;
const warnings = findings.filter((f) => f.level === "warn").length;
console.log(`\n${errors} error(s), ${warnings} warning(s)\n`);
process.exit(errors ? 1 : 0);
