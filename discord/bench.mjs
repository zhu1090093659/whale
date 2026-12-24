#!/usr/bin/env node
// 零依赖性能基准：对比优化前后在状态去重、落盘序列化、模型 JSON 提取与 provision 并发上的表现。
import { performance } from 'node:perf_hooks';
import { mkdtempSync, rmSync } from 'node:fs';
import { mkdir, rename, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import path from 'node:path';

import { extractJson } from './bot/lib/model.mjs';
import { StateStore, decideReply, emptyState, recordReply } from './bot/lib/state.mjs';
import { DEFAULT_STRUCTURE as structure, runProvision } from './provision.mjs';

const SILENT = Object.freeze({ log() {}, warn() {}, error() {}, debug() {}, info() {} });

// ---- 基准线（优化前算法对照，保证同机同负载可控对比） ----

function legacyMatchBrace(source, start) {
  let depth = 0, inString = false, escaped = false;
  for (let i = start; i < source.length; i += 1) {
    const ch = source[i];
    if (inString) { if (escaped) escaped = false; else if (ch === '\\') escaped = true; else if (ch === '"') inString = false; continue; }
    if (ch === '"') { inString = true; continue; }
    if (ch === '{') depth += 1;
    else if (ch === '}' && (depth -= 1) === 0) return i;
  }
  return -1;
}

function legacyExtractJson(text) {
  if (typeof text !== 'string') return null;
  const source = text.trim();
  if (!source) return null;
  const parse = (s) => { try { const v = JSON.parse(s); return v && typeof v === 'object' && !Array.isArray(v) ? v : null; } catch { return null; } };
  const direct = parse(source);
  if (direct) return direct;
  const pattern = /```[a-zA-Z0-9_-]*\s*\n?([\s\S]*?)```/g;
  for (let m = pattern.exec(source); m !== null; m = pattern.exec(source)) {
    const body = (m[1] ?? '').trim();
    if (body) { const p = parse(body); if (p) return p; }
  }
  for (let start = 0; start < source.length; start += 1) {
    if (source[start] !== '{') continue;
    const end = legacyMatchBrace(source, start);
    if (end > start) { const p = parse(source.slice(start, end + 1)); if (p) return p; }
  }
  return null;
}

class LegacyStateStore {
  constructor(file) { this.file = file; this.value = emptyState(); }
  decide(opts) { return decideReply({ state: this.value, ...opts }); }
  async record(opts) {
    this.value = recordReply({ state: this.value, ...opts });
    await mkdir(path.dirname(this.file), { recursive: true });
    const tmp = `${this.file}.tmp`;
    await writeFile(tmp, `${JSON.stringify(this.value, null, 2)}\n`, 'utf8');
    await rename(tmp, this.file);
    return this.value;
  }
}

async function legacyProvisionSequential(fetchImpl, s) {
  const req = async (method, apiPath, body) => (await fetchImpl('https://discord.com/api/v10' + apiPath, {
    method, headers: { Authorization: 'Bot tok', 'Content-Type': 'application/json' },
    body: body === undefined ? undefined : JSON.stringify(body),
  })).json();
  const channels = await req('GET', '/guilds/' + s.guildId + '/channels');
  await req('GET', '/guilds/' + s.guildId);
  await req('GET', '/users/@me');
  for (const ch of channels.filter((c) => c.type !== 4 && c.type !== 2)) await req('PATCH', '/channels/' + ch.id, { topic: 'updated' });
  for (const ch of channels.filter((c) => c.type === 15)) {
    await req('GET', '/guilds/' + s.guildId + '/threads/active');
    await req('GET', '/channels/' + ch.id + '/threads/archived/public?limit=100');
    const created = await req('POST', '/channels/' + ch.id + '/threads', { name: 't', message: { content: 'b' } });
    await req('PATCH', '/channels/' + created.id, { flags: 2 });
  }
}

function benchSync(fn, iters) {
  for (let i = 0; i < Math.min(30, iters); i += 1) fn();
  const t0 = performance.now();
  for (let i = 0; i < iters; i += 1) fn();
  return ((performance.now() - t0) * 1000) / iters;
}

async function benchAsync(fn, iters) {
  for (let i = 0; i < Math.min(5, iters); i += 1) await fn(i);
  const t0 = performance.now();
  for (let i = 0; i < iters; i += 1) await fn(i);
  return ((performance.now() - t0) * 1000) / iters;
}

function makeMockGuild(s, rttMs) {
  const mockChannels = [
    ['1565903263457611776', 'FEEDBACK', 4, 0, null], ['1565903271078527126', 'COMMUNITY', 4, 4, null], ['1565894383126188187', 'VOICE', 4, 9, null],
    ['c-bug', 'bug-reports', 15, 1, '1565903263457611776'], ['c-feat', 'feature-requests', 15, 2, '1565903263457611776'], ['c-help', 'help', 15, 3, '1565903263457611776'],
    ['c-ann', 'announcements', 0, 5, '1565903271078527126'], ['c-chg', 'changelog', 0, 6, '1565903271078527126'], ['1565894383126188188', 'general', 0, 7, '1565903271078527126'],
    ['c-ops', 'bot-ops', 0, 8, '1565903271078527126'], ['1565894383126188189', 'Voice Lounge', 2, 10, '1565894383126188187'],
  ].map(([id, name, type, position, parent_id]) => ({ id, name, type, position, parent_id, permission_overwrites: [], ...(type === 15 ? { topic: 'old', available_tags: [] } : type === 0 ? { topic: 'old' } : {}) }));
  const stats = { requests: 0, sequentialRounds: 0, maxConcurrency: 0 };
  let active = 0, roundOpen = false;
  const resp = (body) => ({ ok: true, status: 200, headers: { get: () => null }, text: async () => JSON.stringify(body), json: async () => body });
  const fetchImpl = async (url, init) => {
    stats.requests += 1; active += 1;
    if (active > stats.maxConcurrency) stats.maxConcurrency = active;
    if (!roundOpen) { roundOpen = true; stats.sequentialRounds += 1; }
    await new Promise((r) => setTimeout(r, rttMs));
    if ((active -= 1) === 0) roundOpen = false;
    const p = new URL(url).pathname.replace('/api/v10', ''), m = init?.method ?? 'GET';
    if (m === 'GET' && p.endsWith('/channels')) return resp(mockChannels);
    if (m === 'GET' && p === '/guilds/' + s.guildId) return resp({ id: s.guildId, owner_id: 'owner-1' });
    if (m === 'GET' && p === '/users/@me') return resp({ id: 'bot-1' });
    if (m === 'GET' && p.includes('/threads/active')) return resp({ threads: [] });
    if (m === 'GET' && p.includes('/threads/archived')) return resp({ threads: [], has_more: false });
    if (m === 'POST' && p.endsWith('/threads')) return resp({ id: 'th-' + stats.requests, name: 't', flags: 0 });
    return resp({ id: 'id-' + stats.requests });
  };
  return { fetchImpl, stats };
}

async function main() {
  const dir = mkdtempSync(path.join(tmpdir(), 'discord-bench-'));
  try {
    const rows = [];
    const addRow = (benchmark, before, after, unit = 'us/op', note = '') => rows.push({
      benchmark, before: `${before.toFixed(2)} ${unit}`, after: `${after.toFixed(2)} ${unit}`,
      speedup: `${(before / Math.max(after, 1e-6)).toFixed(1)}x`, note,
    });

    const seedState = emptyState();
    for (let i = 0; i < 5000; i += 1) { seedState.processedMessageIds.push('msg-' + i); seedState.threads['t-' + (i % 200)] = { count: 1, lastReplyAt: 1000000 + i }; }
    const legacyStore = new LegacyStateStore(path.join(dir, 'legacy.json')); legacyStore.value = structuredClone(seedState);
    const fastStore = new StateStore({ file: path.join(dir, 'fast.json') }); fastStore.value = structuredClone(seedState);

    addRow('state-decide-5k (miss)', benchSync(() => legacyStore.decide({ messageId: 'msg-999999', threadId: 't-new', now: 99999999 }), 10000), benchSync(() => fastStore.decide({ messageId: 'msg-999999', threadId: 't-new', now: 99999999 }), 10000));
    addRow('state-decide-5k (hit-end)', benchSync(() => legacyStore.decide({ messageId: 'msg-4999', threadId: 't-new', now: 99999999 }), 10000), benchSync(() => fastStore.decide({ messageId: 'msg-4999', threadId: 't-new', now: 99999999 }), 10000));
    addRow('state-record-serialize-5k (CPU)',
      benchSync(() => JSON.stringify(recordReply({ state: legacyStore.value, messageId: 'sb-1', threadId: 'ts-1', now: 99999999 }), null, 2), 500),
      benchSync(() => { fastStore.value.processedMessageIds.push('sa-1'); fastStore.value.processedMessageIds.shift(); return JSON.stringify(fastStore.value); }, 500),
      'us/op', 'incremental + compact JSON (no pretty-print)');
    addRow('state-record-and-save-5k (disk)',
      await benchAsync((i) => legacyStore.record({ messageId: 'lb-' + i, threadId: 'tb-' + i, now: 99999999 + i }), 80),
      await benchAsync((i) => fastStore.record({ messageId: 'fa-' + i, threadId: 'ta-' + i, now: 99999999 + i }), 80),
      'us/op', 'includes APFS unique tmpfile atomic rename');

    const bare = JSON.stringify({ category: 'bug', severity: 'medium', escalate: false, fields: { device_os: 'iOS 27' }, missing: [], reply: 'Try restarting.' });
    const cases = [
      ['model-extract-json (bare)', bare, 5000],
      ['model-extract-json (fenced)', `Sure, here is the result:\n\`\`\`json\n${bare}\n\`\`\`\nHope that helps!`, 5000],
      ['model-extract-json (4KB noisy)', 'Here is some {broken chatter and } ' + 'x'.repeat(3800) + ' ' + bare + ' trailing text', 1000],
      ['model-extract-json (500 nested)', '{'.repeat(500) + 'not valid' + '}'.repeat(500) + ' ' + bare, 200],
    ];
    for (const [name, sample, iters] of cases) addRow(name, benchSync(() => legacyExtractJson(sample), iters), benchSync(() => extractJson(sample), iters));

    const RTT = 50;
    const mockBefore = makeMockGuild(structure, RTT);
    const t0 = performance.now(); await legacyProvisionSequential(mockBefore.fetchImpl, structure); const wallBefore = performance.now() - t0;
    const mockAfter = makeMockGuild(structure, RTT);
    const t1 = performance.now(); await runProvision({ structure, mode: 'apply', token: 'tok', fetchImpl: mockAfter.fetchImpl, logger: SILENT, sleep: async () => {} }); const wallAfter = performance.now() - t1;
    addRow('provision-plan-mock (50ms RTT)', wallBefore, wallAfter, 'ms', `RTT hops ${Math.round(wallBefore / RTT)}->${Math.round(wallAfter / RTT)}, reqs ${mockBefore.stats.requests}->${mockAfter.stats.requests}, maxConc=${mockAfter.stats.maxConcurrency}`);

    console.log('\n=== Discord Performance Benchmark (Node ' + process.version + ') ===');
    console.table(rows);
  } finally { rmSync(dir, { recursive: true, force: true }); }
}

await main();
