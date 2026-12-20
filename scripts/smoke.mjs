#!/usr/bin/env node
/**
 * Probe the running stack. Assumes `npm run up` / `npm run deploy`.
 *
 *   npm run smoke
 */
import { probePort, httpBody } from "./lib/net.mjs";

const targets = [
  { name: "backend", port: 8080 },
  { name: "tts-api", port: 8000 },
];

const results = [];
for (const target of targets) {
  results.push({ ...target, ...(await probePort({ port: target.port })) });
}

const health = await httpBody("http://127.0.0.1:8000/");
const ttsOk = health.ok && health.body.includes("healthy");
const detail = health.ok ? health.body.replace(/\s+/g, " ").slice(0, 120) : health.error || `HTTP ${health.status}`;

console.log("");
for (const r of results) {
  console.log(`${r.ok ? "PASS" : "FAIL"}  ${r.name} :${r.port} — ${r.detail}`);
}
console.log(`${ttsOk ? "PASS" : "FAIL"}  tts-api health — ${detail}`);

const failed = results.filter((r) => !r.ok).length + (ttsOk ? 0 : 1);
if (failed) {
  console.log(`\nsmoke failed (${failed} check(s)). Start the stack with 'npm run up' (or 'npm run deploy') and retry.\n`);
  process.exit(1);
}
console.log("\nsmoke passed.\n");
