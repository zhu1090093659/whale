#!/usr/bin/env node
// Whale DSH Discord 反馈机器人入口：启动、自检、频道解析、事件分发。
import path from 'node:path';
import { readFile } from 'node:fs/promises';
import { fileURLToPath, pathToFileURL } from 'node:url';

import { DEFAULT_STRUCTURE } from '../provision.mjs';
import { defaultSleep } from './lib/http.mjs';
import { GatewayClient, GATEWAY_INTENTS, OP, RECONNECT, RestError, backoffDelay, createRestClient } from './lib/gateway.mjs';
import { createModelClient, extractJson, parseModelResult, truncateReply } from './lib/model.mjs';
import { createBot, pickTags, isBotMentioned, FALLBACK_REPLY, SYSTEM_PROMPT, DEFAULT_PENDING_TAG, buildSystemPrompt, resolvePostFormats } from './lib/feedback.mjs';
import { StateStore, decideReply, recordReply, emptyState, normalizeState, DEFAULT_LIMITS } from './lib/state.mjs';

export { DEFAULT_STRUCTURE };
const HERE = path.dirname(fileURLToPath(import.meta.url));
export const STRUCTURE_FILE = path.resolve(HERE, '..', 'structure.json');
export const STATE_FILE = path.resolve(HERE, 'state', 'state.json');
export const DEFAULTS = Object.freeze({ magpieBaseUrl: 'http://127.0.0.1:3425', logLevel: 'info' });
export const CHANNEL_TYPE_IDS = Object.freeze({ category: 4, text: 0, forum: 15 });

const LEVELS = Object.freeze({ debug: 10, info: 20, warn: 30, error: 40 });
const FENCE = '```';

export function redact(text, secrets = []) {
  let out = String(text ?? '');
  for (const s of secrets) if (typeof s === 'string' && s.length >= 4) out = out.split(s).join('[redacted]');
  return out;
}

export function describeError(error) {
  const msg = String(error?.message ?? error);
  const code = error?.cause?.code ?? error?.code ?? null;
  return typeof code === 'string' && code && !msg.includes(code) ? `${msg} (${code})` : msg;
}

export function createLogger({ level = DEFAULTS.logLevel, stream = process.stdout, secrets = [], now = () => new Date() } = {}) {
  const threshold = LEVELS[String(level).toLowerCase()] ?? LEVELS.info;
  const write = (levelName, event, fields = {}) => {
    if ((LEVELS[levelName] ?? LEVELS.info) < threshold) return;
    const line = { ts: now().toISOString(), level: levelName, event: String(event), channelId: fields.channelId ?? null, threadId: fields.threadId ?? null, action: fields.action ?? null };
    for (const [k, v] of Object.entries(fields)) {
      if (!(k in line) && v !== undefined) line[k] = typeof v === 'string' ? redact(v, secrets) : v;
    }
    stream.write(JSON.stringify(line) + '\n');
  };
  return { level, debug: (e, f) => write('debug', e, f), info: (e, f) => write('info', e, f), warn: (e, f) => write('warn', e, f), error: (e, f) => write('error', e, f) };
}

export async function loadStructure({ file = STRUCTURE_FILE, logger = null } = {}) {
  try {
    const parsed = JSON.parse(await readFile(file, 'utf8'));
    if (!parsed || typeof parsed !== 'object' || !Array.isArray(parsed.categories)) throw new Error('结构文件缺少 categories 数组');
    return parsed;
  } catch (error) {
    logger?.warn('structure.fallback', { action: 'use-default', message: error?.code === 'ENOENT' ? '结构文件不存在，使用内置默认值' : String(error?.message ?? error).slice(0, 200) });
    return structuredClone(DEFAULT_STRUCTURE);
  }
}

export function runSelfcheck() {
  const eq = (a, b, label) => { if (a !== b) throw new Error(`${label} 期望 ${b}，实际 ${a}`); };
  const ok = (cond, label) => { if (!cond) throw new Error(`${label} 不成立`); };
  const forums = DEFAULT_STRUCTURE.categories.flatMap((c) => c.channels).filter((c) => c.type === 'forum');
  const formats = resolvePostFormats(DEFAULT_STRUCTURE);
  const cases = [
    ['intents', () => { eq(GATEWAY_INTENTS, 33281, 'intents'); return String(GATEWAY_INTENTS); }],
    ['opcodes', () => { eq([OP.HEARTBEAT, OP.IDENTIFY, OP.RECONNECT, OP.INVALID_SESSION, OP.HELLO, OP.HEARTBEAT_ACK].join('/'), '1/2/7/9/10/11', 'opcodes'); return 'op 1/2/7/9/10/11'; }],
    ['backoff', () => {
      const seq = [1, 2, 3, 4, 5, 6, 7, 8].map((a) => backoffDelay(a)).join(',');
      eq(seq, '1000,2000,4000,8000,16000,32000,60000,60000', '退避序列');
      eq(RECONNECT.maxAttempts, 8, '重连上限');
      return seq;
    }],
    ['structure-defaults', () => {
      eq(forums.map((f) => f.name).join(','), 'bug-reports,feature-requests,help', '论坛频道名');
      ok(forums.every((f) => Array.isArray(f.tags) && f.tags.length > 0), '论坛标签');
      eq(DEFAULT_STRUCTURE.ackTag + '/' + DEFAULT_STRUCTURE.escalationTag, 'AI replied/Needs human', '状态标签');
      return forums.map((f) => f.name).join(',');
    }],
    ['structure-shape', () => {
      eq(DEFAULT_STRUCTURE.guildId, '1565894382421286972', 'guildId');
      eq(DEFAULT_STRUCTURE.botOpsChannel, 'bot-ops', 'botOpsChannel');
      const types = [...new Set(DEFAULT_STRUCTURE.categories.flatMap((c) => c.channels).map((c) => c.type))].sort().join(',');
      eq(types, 'forum,text,voice', '频道类型');
      return types;
    }],
    ['json-extract', () => {
      eq(extractJson(`前\n${FENCE}json\n{"category":"bug","reply":"ok"}\n${FENCE}`)?.category, 'bug', '代码块');
      eq(extractJson('{"category":"help","reply":"ok"}')?.category, 'help', '裸 JSON');
      return 'ok';
    }],
    ['json-invalid', () => { ok(extractJson('非JSON') === null && extractJson('') === null && extractJson('{"a":') === null, '非法 JSON'); return 'null'; }],
    ['model-result', () => {
      const p = parseModelResult('{"category":"bug","severity":"high","escalate":true,"reply":"hi","fields":{"steps":"1"},"missing":["device_os"]}');
      eq(`${p?.category}:${p?.severity}:${p?.escalate}:${p?.missing.join(',')}`, 'bug:high:true:device_os', '正常解析');
      eq(parseModelResult('{"category":"weird","reply":"ok"}')?.category, 'other', '非法枚举');
      eq(parseModelResult('{"reply":"ok","fields":"x","missing":"x"}', { requiredKeys: ['steps'] })?.missing.join(','), 'steps', '必填推导');
      return 'ok';
    }],
    ['post-formats', () => {
      eq(Object.keys(formats).sort().join(','), 'bug,feature,help', '模板数');
      ok(buildSystemPrompt({ format: formats.bug }).includes('Steps to reproduce'), 'bug 模板');
      ok(buildSystemPrompt({ format: formats.feature }).includes('Scenario'), 'feature 模板');
      ok(buildSystemPrompt({ format: formats.help }).includes('Where you get stuck'), 'help 模板');
      eq(DEFAULT_STRUCTURE.followUpOnAuthorReply, true, '跟帖开关');
      return Object.keys(formats).join(',');
    }],
    ['truncate', () => { const cut = truncateReply('头' + '甲'.repeat(1800) + '尾', 1600); ok(cut.length <= 1600 && cut.endsWith('尾'), '截断'); return 'len=' + cut.length; }],
    ['tags-intersect', () => {
      const avail = [{ id: '1', name: 'Pending' }, { id: '2', name: 'AI replied' }, { id: '5', name: 'Needs human' }];
      eq(pickTags({ wantedNames: ['AI replied', 'Needs human', 'Planned'], availableTags: avail }).map((t) => t.id).join(','), '2,5', '交集');
      return '2,5';
    }],
    ['state-dedupe', () => { eq(decideReply({ state: recordReply({ state: emptyState(), messageId: 'm1', threadId: 't1', now: 1000 }), messageId: 'm1', threadId: 't1', now: 700000 }).reason, 'duplicate-message', '去重'); return 'ok'; }],
    ['state-limit', () => {
      let s = emptyState();
      for (let i = 0; i < DEFAULT_LIMITS.maxAutoRepliesPerThread; i += 1) s = recordReply({ state: s, messageId: 'm' + i, threadId: 't1', now: i * 1200000 });
      eq(decideReply({ state: s, messageId: 'm9', threadId: 't1', now: 6000000 }).reason, 'thread-limit', '上限');
      return 'max=3';
    }],
    ['state-cooldown', () => {
      const s = recordReply({ state: emptyState(), messageId: 'a', threadId: 't2', now: 0 });
      eq(decideReply({ state: s, messageId: 'b', threadId: 't2', now: 540000 }).reason, 'thread-cooldown', '冷却');
      ok(decideReply({ state: s, messageId: 'b', threadId: 't2', now: 600000 }).ok, '冷却放行');
      return '600000ms';
    }],
    ['state-corrupt', () => {
      eq(normalizeState('坏数据').processedMessageIds.length, 0, '损坏重建');
      eq(normalizeState({ processedMessageIds: ['x'], threads: { t: { count: 2, lastReplyAt: 5 } } }).threads.t.count, 2, '合法保留');
      return 'ok';
    }],
    ['redact', () => { const line = redact('token=dummy-abcdef 失败', ['dummy-abcdef']); ok(!line.includes('dummy-abcdef') && line.includes('[redacted]'), '脱敏'); return line; }],
    ['reply-shape', () => { ok(isBotMentioned('<@123> hi', '123') && !isBotMentioned('hi', '123'), 'mention'); ok(FALLBACK_REPLY.includes('flagged this for a human') && SYSTEM_PROMPT.includes('JSON'), '话术与契约'); return 'ok'; }],
  ];
  const checks = cases.map(([name, run]) => {
    try { return { name, ok: true, detail: String(run() ?? '') }; }
    catch (e) { return { name, ok: false, detail: String(e?.message ?? e) }; }
  });
  const failed = checks.filter((c) => !c.ok).length;
  return { ok: failed === 0, checks, total: checks.length, failed };
}

export async function resolveChannels({ rest, structure, guildId, logger = null }) {
  const channels = await rest.getGuildChannels(guildId);
  const byKey = new Map((Array.isArray(channels) ? channels : []).map((c) => [`${c.type}:${c.name}`, c]));
  const forums = [];
  const textChannelIds = [];
  const missing = [];
  for (const cat of structure.categories ?? []) {
    for (const def of cat.channels ?? []) {
      const typeId = CHANNEL_TYPE_IDS[def.type];
      if (typeId === undefined) continue;
      const ch = byKey.get(`${typeId}:${def.name}`);
      if (!ch) { missing.push(def.name); continue; }
      if (def.type === 'forum') forums.push({ name: def.name, id: String(ch.id), tags: Array.isArray(def.tags) ? def.tags : [], format: typeof def.format === 'string' ? def.format : null });
      else if (def.type === 'text' && def.name !== structure.botOpsChannel) textChannelIds.push(String(ch.id));
    }
  }
  const botOps = byKey.get(`${CHANNEL_TYPE_IDS.text}:${structure.botOpsChannel}`);
  if (missing.length > 0) logger?.warn('channels.missing', { action: 'skip', message: '缺少频道：' + missing.join(',') });
  return { forums, textChannelIds, botOpsChannelId: botOps ? String(botOps.id) : null };
}

export function isTransientStartupFailure(error) {
  if (error instanceof RestError) return false;
  if (error?.name === 'AbortError' || error?.name === 'TimeoutError') return true;
  return error instanceof TypeError && error?.cause != null;
}

export async function resolveChannelsOnStartup({ rest, structure, guildId, logger = null, attempts = RECONNECT.maxAttempts, sleep = defaultSleep }) {
  for (let attempt = 1; ; attempt += 1) {
    try { return await resolveChannels({ rest, structure, guildId, logger }); }
    catch (error) {
      if (!isTransientStartupFailure(error) || attempt >= attempts) throw error;
      const delayMs = backoffDelay(attempt);
      logger?.warn('startup.retry', { action: 'retry', attempt, delayMs, message: describeError(error) });
      await sleep(delayMs);
    }
  }
}

export async function main(argv = process.argv.slice(2), env = process.env) {
  const token = env.DISCORD_BOT_TOKEN ?? '';
  if (!token) { process.stderr.write('缺少环境变量 DISCORD_BOT_TOKEN：请先导出机器人令牌再启动。\n'); return 1; }
  const logger = createLogger({ level: env.LOG_LEVEL ?? DEFAULTS.logLevel, secrets: [token] });
  if (argv.includes('--selfcheck')) {
    const report = runSelfcheck();
    for (const c of report.checks) if (!c.ok) process.stderr.write(`selfcheck 失败 [${c.name}] ${c.detail}\n`);
    process.stdout.write(`selfcheck ${report.ok ? 'ok' : 'failed'} checks=${report.total - report.failed}/${report.total} failed=${report.failed}\n`);
    return report.ok ? 0 : 1;
  }
  const structure = await loadStructure({ file: STRUCTURE_FILE, logger });
  const guildId = env.DISCORD_GUILD_ID || structure.guildId || DEFAULT_STRUCTURE.guildId;
  const rest = createRestClient({ token, logger, baseUrl: env.DISCORD_API_BASE_URL || undefined });
  const store = new StateStore({ file: STATE_FILE, logger });
  await store.load();
  const model = createModelClient({ baseUrl: env.MAGPIE_BASE_URL || DEFAULTS.magpieBaseUrl, model: env.MAGPIE_MODEL ?? '', apiKey: env.MAGPIE_API_KEY ?? '', logger });
  const runtime = { botUserId: '' };
  const channels = await resolveChannelsOnStartup({ rest, structure, guildId, logger });
  const config = {
    guildId, ackTag: structure.ackTag ?? DEFAULT_STRUCTURE.ackTag, escalationTag: structure.escalationTag ?? DEFAULT_STRUCTURE.escalationTag,
    pendingTag: typeof structure.pendingTag === 'string' && structure.pendingTag ? structure.pendingTag : DEFAULT_PENDING_TAG,
    postFormats: resolvePostFormats(structure), followUpOnAuthorReply: structure.followUpOnAuthorReply !== false,
    botOpsChannelId: channels.botOpsChannelId, forums: channels.forums, textChannelIds: channels.textChannelIds,
  };
  Object.defineProperty(config, 'botUserId', { get: () => runtime.botUserId, enumerable: true });
  const bot = createBot({ config, rest, model, store, logger });
  const gateway = new GatewayClient({
    token, intents: GATEWAY_INTENTS, logger,
    onReady: (data) => { runtime.botUserId = String(data?.user?.id ?? ''); logger.info('gateway.ready', { action: 'online', message: 'botUserId=' + runtime.botUserId }); },
    onDispatch: (type, data) => {
      logger.debug('gateway.dispatch', { action: type, channelId: data?.channel_id ?? null, threadId: data?.id ?? null });
      Promise.resolve().then(() => bot.handleDispatch(type, data))
        .then((o) => { if (o?.action === 'degraded') logger.warn('feedback.outcome', { action: 'degraded', channelId: data?.channel_id ?? null }); })
        .catch((e) => logger.error('dispatch.failed', { action: 'ignore', channelId: data?.channel_id ?? null, message: String(e?.message ?? e) }));
    },
    onFatal: (e) => { logger.error('gateway.fatal', { action: 'exit', message: String(e?.message ?? e) }); gateway.disconnect(); process.exitCode = 1; },
  });
  logger.info('bot.start', { action: 'connect', message: `guild=${guildId} forums=${channels.forums.length} text=${channels.textChannelIds.length}` });
  gateway.connect();
  const stop = (signal) => {
    logger.info('bot.stop', { action: signal });
    gateway.disconnect();
    store.save().catch(() => {}).finally(() => { if (process.exitCode == null) process.exitCode = 0; });
  };
  process.once('SIGINT', () => stop('SIGINT'));
  process.once('SIGTERM', () => stop('SIGTERM'));
  return null;
}

const isEntry = (() => { try { return Boolean(process.argv[1]) && pathToFileURL(path.resolve(process.argv[1])).href === import.meta.url; } catch { return false; } })();
if (isEntry) {
  main().then((code) => { if (typeof code === 'number') process.exitCode = code; })
    .catch((e) => { process.stderr.write('启动失败：' + describeError(e) + '\n'); process.exitCode = 1; });
}
