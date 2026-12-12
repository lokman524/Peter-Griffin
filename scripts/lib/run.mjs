import { spawnSync } from "node:child_process";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const here = path.dirname(fileURLToPath(import.meta.url));
export const repoRoot = path.resolve(here, "..", "..");
export const isWin = process.platform === "win32";

/**
 * Run a command without a shell where possible.
 * Windows .cmd/.bat shims need a shell, so their arguments are quoted and joined.
 */
export function exec(command, args = [], { cwd = repoRoot, capture = false, env } = {}) {
  let cmd = command;
  if (isWin && cmd === "npm") cmd = "npm.cmd";
  else if (isWin && cmd === "gradlew") cmd = "gradlew.bat";
  else if (!isWin && cmd === "gradlew") cmd = "./gradlew";

  const needsShell = isWin && /\.(cmd|bat)$/i.test(cmd);
  const finalCmd = needsShell
    ? [cmd, ...args].map((a) => (/[\s"]/.test(a) ? JSON.stringify(a) : a)).join(" ")
    : cmd;

  const started = Date.now();
  const res = spawnSync(finalCmd, needsShell ? [] : args, {
    cwd,
    shell: needsShell,
    encoding: "utf8",
    stdio: capture ? "pipe" : "inherit",
    env: env ? { ...process.env, ...env } : process.env,
  });

  return {
    ok: !res.error && res.status === 0,
    code: res.status,
    stdout: res.stdout ?? "",
    stderr: res.stderr ?? "",
    signal: res.signal,
    error: res.error,
    ms: Date.now() - started,
  };
}

/** First line of output, for compact failure messages. */
export function firstLine(text) {
  return (text || "").split(/\r?\n/).find((line) => line.trim())?.trim() ?? "";
}

/** Parse the major version from `java -version` output. */
export function javaMajorOf(javaPath) {
  if (javaPath !== "java" && !fs.existsSync(javaPath)) return null;
  const res = exec(javaPath, ["-version"], { capture: true });
  const match = `${res.stdout}\n${res.stderr}`.match(/version "(\d+)(?:\.(\d+))?/);
  if (!match) return null;
  // "1.8.0_431" reports major 1, minor 8.
  return Number(match[1]) === 1 && match[2] ? Number(match[2]) : Number(match[1]);
}

/**
 * Find the best available JDK: JAVA_HOME first, then PATH, then common install
 * roots. Prefers the highest version >= 17, because an old `java` earlier on
 * PATH should not hide a newer JDK.
 */
export function detectJava() {
  const candidates = [];
  if (process.env.JAVA_HOME) {
    candidates.push({ path: path.join(process.env.JAVA_HOME, "bin", isWin ? "java.exe" : "java"), label: "JAVA_HOME" });
  }
  candidates.push({ path: "java", label: "PATH" });

  const roots = isWin
    ? ["C:\\Program Files\\Eclipse Adoptium", "C:\\Program Files\\Java", "C:\\Program Files\\Microsoft", "C:\\Program Files\\Zulu"]
    : ["/usr/lib/jvm", "/opt/java", `${process.env.HOME || ""}/.jdks`];
  for (const root of roots) {
    let entries = [];
    try {
      entries = fs.readdirSync(root);
    } catch {
      continue;
    }
    for (const entry of entries) {
      candidates.push({
        path: path.join(root, entry, "bin", isWin ? "java.exe" : "java"),
        label: root,
      });
    }
  }

  let best = null;
  for (const candidate of candidates) {
    const major = javaMajorOf(candidate.path);
    if (major === null) continue;
    const score = major >= 17 ? 100 + major : major;
    if (!best || score > best.score) best = { major, source: candidate.path, label: candidate.label, score };
  }
  return best ? { major: best.major, source: best.source, label: best.label } : null;
}

