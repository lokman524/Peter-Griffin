import fs from "node:fs";
import path from "node:path";
import { exec, repoRoot, firstLine } from "./run.mjs";

/**
 * Decide whether the Compose stack should use the portable CPU image or the
 * NVIDIA CUDA overlay.
 *
 * Compose cannot conditionally reserve a GPU, so the base compose.yaml is the
 * portable CPU stack and compose.gpu.yaml is an opt-in CUDA overlay. This
 * helper is the single place that chooses between them. Explicit --cpu/--gpu
 * flags always win; otherwise the Docker engine's architecture and runtimes
 * decide.
 */

const MODE_FLAGS = new Map([
  ["--cpu", "cpu"],
  ["--gpu", "cuda"],
]);

export class StackModeError extends Error {}

/** Remove --cpu/--gpu from argv; everything else is left for the command. */
export function parseStackArgs(argv) {
  let requested = null;
  const rest = [];
  for (const arg of argv) {
    if (MODE_FLAGS.has(arg)) {
      const next = MODE_FLAGS.get(arg);
      if (requested && requested !== next) {
        throw new StackModeError("choose either --cpu or --gpu, not both");
      }
      requested = next;
    } else {
      rest.push(arg);
    }
  }
  return { requested, rest };
}

/** Docker reports x86_64/aarch64 on some engines; normalise to BuildKit names. */
export function normalizeArch(arch) {
  const value = String(arch || "").trim().toLowerCase();
  if (["amd64", "x86_64", "x64"].includes(value)) return "amd64";
  if (["arm64", "aarch64"].includes(value)) return "arm64";
  return value;
}

/** Ask the running Docker engine about its OS, CPU architecture and runtimes. */
export function inspectDocker() {
  const format = "{{.OSType}}|{{.Architecture}}|{{range $name, $_ := .Runtimes}}{{$name}} {{end}}";
  const res = exec("docker", ["info", "--format", format], { capture: true });
  if (!res.ok) {
    const reason = firstLine(res.stderr) || firstLine(res.stdout) || res.error?.message || "docker info failed";
    return { ok: false, error: reason };
  }
  const [ostype = "", arch = "", runtimes = ""] = res.stdout.trim().split("|");
  return {
    ok: true,
    ostype: ostype.trim(),
    architecture: normalizeArch(arch),
    rawArchitecture: arch.trim(),
    runtimes: runtimes.split(/\s+/).filter(Boolean),
  };
}

/** Pure mode selection from the optional flag and the inspected engine. */
export function selectMode({ requested = null, info } = {}) {
  if (!info?.ok) {
    const detail = info?.error || "docker info failed";
    throw new StackModeError(
      requested === "cuda"
        ? `cannot use --gpu: Docker is not reachable (${detail}). Start Docker Desktop and retry.`
        : `Docker is not reachable (${detail}). Start Docker Desktop and retry.`,
    );
  }

  if (requested === "cpu") {
    return { mode: "cpu", reason: "forced by --cpu", info };
  }

  if (requested === "cuda") {
    if (info.ostype !== "linux" || info.architecture !== "amd64") {
      throw new StackModeError(
        `cannot use --gpu: CUDA TTS requires a linux/amd64 Docker engine, but this engine is ` +
          `${info.ostype}/${info.architecture}. Use the default CPU build on macOS/ARM hosts.`,
      );
    }
    if (!info.runtimes.includes("nvidia")) {
      throw new StackModeError(
        "cannot use --gpu: the nvidia Docker runtime is not available. " +
          "Enable NVIDIA container support for Docker, or use --cpu.",
      );
    }
    return { mode: "cuda", reason: "forced by --gpu", info };
  }

  if (info.ostype === "linux" && info.architecture === "amd64" && info.runtimes.includes("nvidia")) {
    return { mode: "cuda", reason: "NVIDIA runtime detected on linux/amd64", info };
  }

  return {
    mode: "cpu",
    reason: `portable CPU build (no CUDA-capable NVIDIA runtime on ${info.ostype}/${info.architecture})`,
    info,
  };
}

/**
 * Compose file arguments for a mode. On a legacy checkout (before the GPU
 * overlay existed) compose.yaml itself was CUDA and CPU used compose.cpu.yaml;
 * keep those forms working for rollback.
 */
export function composeFileArgs(mode, { root = repoRoot } = {}) {
  const hasGpuOverlay = fs.existsSync(path.join(root, "compose.gpu.yaml"));
  const hasLegacyCpuOverlay = fs.existsSync(path.join(root, "compose.cpu.yaml"));

  if (mode === "cuda") {
    return hasGpuOverlay ? ["-f", "compose.yaml", "-f", "compose.gpu.yaml"] : ["-f", "compose.yaml"];
  }
  if (!hasGpuOverlay && hasLegacyCpuOverlay) {
    return ["-f", "compose.yaml", "-f", "compose.cpu.yaml"];
  }
  return ["-f", "compose.yaml"];
}

/** Full "docker ..." argv prefix for the selected mode. */
export function composeArgs(mode, args = [], options = {}) {
  return ["compose", ...composeFileArgs(mode, options), ...args];
}

/** Parse flags, inspect Docker, select a mode and return everything callers need. */
export function resolveStack(argv = process.argv.slice(2), options = {}) {
  const { requested, rest } = parseStackArgs(argv);
  const info = options.info ?? inspectDocker();
  const { mode, reason } = selectMode({ requested, info });
  return {
    mode,
    reason,
    info,
    rest,
    compose: composeArgs(mode, [], { root: options.root ?? repoRoot }),
  };
}
