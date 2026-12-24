// One native accessibility read from the physical iPhone, through poki's prebuilt helper.
//
// Usage: node scripts/device-ax.mjs [--label NAME] [--udid UDID]
//
// WHAT IT DOES
//   Sends one \`ax_tree\` request to poki's prebuilt native helper and parses the JSON reply.
//   The helper is an external AGPL-3.0-only tool: it is downloaded into the gitignored
//   .scratch/poki tree and is never committed to this repository, so the repository holds only
//   this caller. No XCTest runner and no devicectl screenshot is involved; the helper speaks the
//   RemoteXPC accessibility service over the paired device's RSD tunnel.
//
// OUTPUT CONTRACT
//   stdout: one JSON object — the summary written below. Everything a human reads goes to
//   stderr, so \`node scripts/device-ax.mjs | jq .\` stays honest.
//   Evidence: docs/evidence/2026-11-06/ receives the helper's raw stdout as ax-raw-*.json, its
//   raw stderr as ax-stderr-*.json when the helper fails, and one appended line per run in
//   ax-timings.jsonl.
//
// EXIT CODES
//   0 the tree was read and parsed; 1 otherwise. The JSON on stdout carries the diagnosis either
//   way, including which layer failed.

import { spawn } from 'node:child_process';
import { appendFile, mkdir, writeFile } from 'node:fs/promises';
import { performance } from 'node:perf_hooks';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const repoRoot = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const DEFAULT_UDID = '00008150-001C225C3EBB401C';
const HELPER = process.env.POKI_NATIVE ?? join(repoRoot, '.scratch/poki/poki-v0.1.0/build/poki-native');
const EVIDENCE_DIR = join(repoRoot, 'docs/evidence/2026-11-06');
const REQUEST = { op: 'ax_tree', include_offscreen: false };
const HELPER_BUDGET_MS = 90_000;
const KILL_AFTER_MS = HELPER_BUDGET_MS + 20_000;

// A helper error names the layer that refused, so a failed run is never mistaken for a flaky one.
const FAILURE_LAYERS = [
  [/device not found|no connected device/i, 'helper/发现层（usbmuxd 看不到这台设备）'],
  [/Native accessibility service is unavailable/i, 'DDI / UI Automation'],
  [/Cannot establish input media session|displayservice/i, 'helper/displayservice 会话'],
];

function parseArgs(argv) {
  const options = { udid: process.env.DEVICE_UDID ?? DEFAULT_UDID, label: null };
  for (let index = 0; index < argv.length; index += 1) {
    if (argv[index] === '--udid') options.udid = argv[++index];
    else if (argv[index] === '--label') options.label = argv[++index];
    else throw new Error('usage: node scripts/device-ax.mjs [--label NAME] [--udid UDID]');
  }
  if (!options.udid) throw new Error('missing UDID');
  return options;
}

function runHelper(udid) {
  return new Promise((settle) => {
    const startedAt = performance.now();
    let stdout = '';
    let stderr = '';
    let firstOutputMs = null;
    let settled = false;
    const child = spawn(HELPER, ['--udid', udid], { stdio: ['pipe', 'pipe', 'pipe'] });
    const killTimer = setTimeout(() => child.kill('SIGKILL'), KILL_AFTER_MS);
    const finish = (result) => {
      if (settled) return;
      settled = true;
      clearTimeout(killTimer);
      settle({ stdout, stderr, elapsedMs: Math.round(performance.now() - startedAt), firstOutputMs, ...result });
    };
    child.stdout.setEncoding('utf8').on('data', (chunk) => {
      if (firstOutputMs === null) firstOutputMs = Math.round(performance.now() - startedAt);
      stdout += chunk;
    });
    child.stderr.setEncoding('utf8').on('data', (chunk) => { stderr += chunk; });
    child.on('error', (error) => finish({ exitCode: null, signal: null, spawnError: error.message }));
    child.on('close', (exitCode, signal) => finish({ exitCode, signal }));
    child.stdin.end(JSON.stringify(REQUEST));
  });
}

function parseJson(text) {
  const trimmed = (text ?? '').trim();
  if (!trimmed) return null;
  try {
    return JSON.parse(trimmed);
  } catch {
    return null;
  }
}

function countRoles(elements) {
  const counts = new Map();
  for (const element of elements) {
    const role = element?.role ?? 'unknown';
    counts.set(role, (counts.get(role) ?? 0) + 1);
  }
  return [...counts.entries()].sort((left, right) => right[1] - left[1] || left[0].localeCompare(right[0]));
}

function headElements(elements, limit) {
  return elements.slice(0, limit).map((element, index) => ({
    index,
    depth: element?.depth ?? null,
    role: element?.role ?? null,
    label: element?.label ?? null,
    value: element?.value ?? null,
    identifier: element?.identifier ?? null,
    frame: element?.frame ?? null,
  }));
}

function failureLayer(message) {
  for (const [pattern, layer] of FAILURE_LAYERS) if (pattern.test(message)) return layer;
  return 'helper（未能归类，见原始错误）';
}

const stamp = new Date().toISOString().replace(/[:.]/g, '-');
const options = parseArgs(process.argv.slice(2));
const run = await runHelper(options.udid);
const tree = parseJson(run.stdout);
const failure = parseJson(run.stderr);
const ok = run.exitCode === 0 && tree !== null && Array.isArray(tree.elements);

await mkdir(EVIDENCE_DIR, { recursive: true });
const rawPath = join(EVIDENCE_DIR, `ax-raw-${stamp}.json`);
const stderrPath = join(EVIDENCE_DIR, `ax-stderr-${stamp}.json`);
const timingsPath = join(EVIDENCE_DIR, 'ax-timings.jsonl');
await writeFile(rawPath, run.stdout.length > 0 ? run.stdout : '');
if (run.stderr.length > 0) await writeFile(stderrPath, run.stderr);

const elements = Array.isArray(tree?.elements) ? tree.elements : [];
const roles = countRoles(elements);
const head = headElements(elements, 20);
const message = failure?.error ?? (run.spawnError ? `spawn failed: ${run.spawnError}` : null);

const summary = {
  ok,
  label: options.label,
  udid: options.udid,
  helper: HELPER,
  op: REQUEST.op,
  started_at: new Date().toISOString(),
  elapsed_ms: run.elapsedMs,
  first_output_ms: run.firstOutputMs,
  helper_exit_code: run.exitCode,
  helper_signal: run.signal,
  failure_layer: ok ? null : failureLayer(message ?? ''),
  error: ok ? null : (message ?? 'helper returned no parsable tree'),
  source: tree?.source ?? null,
  orientation: tree?.orientation ?? null,
  foreground_app: tree?.foreground_app ?? null,
  application_count: Array.isArray(tree?.applications) ? tree.applications.length : 0,
  applications: Array.isArray(tree?.applications) ? tree.applications : [],
  element_count: elements.length,
  role_top: roles.slice(0, 5),
  elements_head: head,
  artifacts: { raw: rawPath.replace(repoRoot + '/', ''), stderr: run.stderr.length > 0 ? stderrPath.replace(repoRoot + '/', '') : null, timings: timingsPath.replace(repoRoot + '/', '') },
};

await appendFile(timingsPath, JSON.stringify({
  at: summary.started_at,
  label: summary.label,
  udid: summary.udid,
  ok: summary.ok,
  elapsed_ms: summary.elapsed_ms,
  first_output_ms: summary.first_output_ms,
  helper_exit_code: summary.helper_exit_code,
  failure_layer: summary.failure_layer,
  element_count: summary.element_count,
  foreground_bundle_id: tree?.foreground_app?.bundle_id ?? null,
}) + '\n');

const lines = [];
if (ok) {
  const app = tree.foreground_app ?? {};
  lines.push(`ax_tree ${summary.elapsed_ms} ms (first byte ${summary.first_output_ms} ms), ${elements.length} elements, foreground ${app.bundle_id ?? app.name ?? 'unknown'}`);
  if (tree.orientation) lines.push(`orientation ${tree.orientation}`);
  lines.push(`roles: ${roles.slice(0, 5).map(([role, count]) => `${role} ${count}`).join(', ')}`);
  for (const element of head) {
    const name = element.label ?? element.value ?? element.identifier ?? '';
    const frame = element.frame ? `(${element.frame.x},${element.frame.y},${element.frame.width},${element.frame.height})` : '';
    lines.push(`${String(element.index).padStart(2)} ${String(element.role ?? '').padEnd(18)} ${JSON.stringify(name).padEnd(34)} ${frame}`);
  }
} else {
  lines.push(`ax_tree failed after ${summary.elapsed_ms} ms at ${summary.failure_layer}: ${summary.error}`);
  if (run.stderr.trim()) lines.push(run.stderr.trim());
}
lines.push(`evidence: ${summary.artifacts.raw}${summary.artifacts.stderr ? ` + ${summary.artifacts.stderr}` : ''}, timings ${summary.artifacts.timings}`);
process.stderr.write(lines.join('\n') + '\n');
process.stdout.write(JSON.stringify(summary, null, 2) + '\n');
process.exitCode = ok ? 0 : 1;
