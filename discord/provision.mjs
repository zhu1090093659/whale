#!/usr/bin/env node
// Discord 频道与权限的幂等开通脚本（--dry-run 只读规划 / --apply REST v10 下发）。
import { readFileSync } from 'node:fs';
import { readFile } from 'node:fs/promises';
import { fileURLToPath } from 'node:url';
import path from 'node:path';
import { MAX_RATE_LIMIT_WAIT_SECONDS, defaultSleep, fetchWithRetry, safeJsonParse } from './bot/lib/http.mjs';

export { MAX_RATE_LIMIT_WAIT_SECONDS };
export const DEFAULT_STRUCTURE = Object.freeze(JSON.parse(readFileSync(new URL('./structure.json', import.meta.url), 'utf8')));

const API_BASE = 'https://discord.com/api/v10';
const MAX_RATE_LIMIT_RETRIES = 2;
const BODY_SNIPPET_LIMIT = 500;
export const REQUEST_TIMEOUT_MS = 20000;
export const THREAD_FLAGS_PINNED = 2;
const MESSAGE_CONTENT_LIMIT = 2000;
const ARCHIVED_PAGE_LIMIT = 100;
const ARCHIVED_MAX_PAGES = 3;

export const CHANNEL_TYPE = { text: 0, voice: 2, category: 4, forum: 15 };
const TYPE_LABEL = { 0: 'text', 2: 'voice', 4: 'category', 15: 'forum' };
const OVERWRITE_TYPE_ROLE = 0;
const OVERWRITE_TYPE_MEMBER = 1;
const ACTION_LABEL = {
  create: '新建', update: '更新', unchanged: '不变', 'template-plan': '模板帖计划', 'template-create': '模板帖新建',
  'template-update': '模板帖校正', 'template-unchanged': '模板帖不变', 'template-blocked': '模板帖受阻', prune: '删除空分类', 'prune-skip': '保留分类',
};
const ACTION_ORDER = Object.keys(ACTION_LABEL);

export const PERMISSION = { VIEW_CHANNEL: 1024, SEND_MESSAGES: 2048, READ_MESSAGE_HISTORY: 65536 };
const READ_ONLY_ALLOW = PERMISSION.VIEW_CHANNEL | PERMISSION.READ_MESSAGE_HISTORY;
const STAFF_ALLOW = PERMISSION.VIEW_CHANNEL | PERMISSION.SEND_MESSAGES | PERMISSION.READ_MESSAGE_HISTORY;
const READ_ONLY_CHANNELS = new Set(['announcements', 'changelog']);

export const LEGACY_GENERAL_CHANNEL_ID = '1565894383126188188';
const DEFAULT_TEXT_CATEGORY_ID = '1565894383126188185';
const DEFAULT_VOICE_CATEGORY_ID = '1565894383126188187';
const DEFAULT_VOICE_CHANNEL_ID = '1565894383126188189';

export class ProvisionError extends Error {
  constructor(message) { super(message); this.name = 'ProvisionError'; }
}

const toInt = (v) => (v === undefined || v === null || v === '' ? 0 : (Number.isFinite(Number(v)) ? Number(v) : 0));
const normalizeId = (v) => { if (v == null) return null; const t = String(v).trim(); return t === '' ? null : t; };
const hasOwn = (obj, k) => Object.prototype.hasOwnProperty.call(obj, k);
const errMsg = (e) => String(e?.message ?? e);
const shortError = (e) => errMsg(e).slice(0, 300);
const allowsTopic = (entry) => entry.kind === 'channel' && entry.type !== CHANNEL_TYPE.voice;
const tagNames = (list) => (Array.isArray(list) ? list.map((t) => (t?.name ? t.name : '')) : []);

function normalizeOverwrites(list) {
  if (!Array.isArray(list)) return [];
  return list
    .map((item) => ({ id: String(item.id), type: toInt(item.type ?? OVERWRITE_TYPE_ROLE), allow: toInt(item.allow), deny: toInt(item.deny) }))
    .sort((a, b) => (a.id !== b.id ? (a.id < b.id ? -1 : 1) : (a.type - b.type || a.allow - b.allow || a.deny - b.deny)));
}

export const sameOverwrites = (current, desired) => JSON.stringify(normalizeOverwrites(current)) === JSON.stringify(normalizeOverwrites(desired));
export function sameTagNames(current, desired) {
  const names = tagNames(current);
  return names.length === desired.length && desired.every((name, i) => names[i] === name);
}

function buildTagsPayload(desiredNames, currentTags) {
  const byName = new Map();
  for (const tag of Array.isArray(currentTags) ? currentTags : []) if (tag?.name) byName.set(tag.name, tag);
  return desiredNames.map((name) => {
    const found = byName.get(name);
    return found?.id ? { id: String(found.id), name } : { name };
  });
}

export const defaultStructurePath = () => fileURLToPath(new URL('./structure.json', import.meta.url));
const fencedBlock = (text) => '```\n' + String(text ?? '').replace(/\s+$/, '') + '\n```';
const describeField = (f) => `- ${f.name} (${f.required ? 'required' : 'optional'})${typeof f.hint === 'string' && f.hint ? ': ' + f.hint : ''}`;

export function buildTemplateBody(format) {
  return [
    '## ' + format.title, '',
    'Post in the format below. If the required fields are missing, all I can do is ask again.', '',
    '**Fields**', ...format.fields.map(describeField), '',
    '**Copy this block**', fencedBlock(format.template), '',
    '**A filled-in example**', fencedBlock(format.example),
  ].join('\n');
}

function validatePostFormat(key, format) {
  const label = 'postFormats.' + key;
  const fail = (msg) => { throw new ProvisionError(label + msg); };
  if (!format || typeof format !== 'object' || Array.isArray(format)) fail(' 必须是对象。');
  if (typeof format.title !== 'string' || !format.title) fail(' 缺少 title。');
  if (!Array.isArray(format.fields) || format.fields.length === 0) fail(' 的 fields 必须是非空数组。');
  for (const f of format.fields) {
    if (!f || typeof f !== 'object') fail(' 的 fields 里有一项不是对象。');
    if (typeof f.key !== 'string' || !f.key) fail(' 的字段缺少 key。');
    if (typeof f.name !== 'string' || !f.name) fail(` 的字段「${f.key}」缺少 name。`);
    if (typeof f.required !== 'boolean') fail(` 的字段「${f.key}」的 required 必须是布尔值。`);
    if (f.hint !== undefined && typeof f.hint !== 'string') fail(` 的字段「${f.key}」的 hint 必须是字符串。`);
  }
  if (typeof format.template !== 'string' || !format.template) fail(' 缺少 template。');
  if (typeof format.example !== 'string' || !format.example) fail(' 缺少 example。');
  const len = buildTemplateBody(format).length;
  if (len > MESSAGE_CONTENT_LIMIT) fail(` 生成的模板帖正文有 ${len} 字，超过 Discord 单条消息上限 ${MESSAGE_CONTENT_LIMIT} 字。`);
}

export function validateStructure(structure) {
  const fail = (msg) => { throw new ProvisionError(msg); };
  if (!structure || typeof structure !== 'object') fail('structure.json 的顶层必须是对象。');
  if (!structure.guildId) fail('structure.json 缺少 guildId。');
  if (!Array.isArray(structure.categories) || structure.categories.length === 0) fail('structure.json 缺少 categories。');
  if (structure.postFormats !== undefined && (!structure.postFormats || typeof structure.postFormats !== 'object' || Array.isArray(structure.postFormats))) {
    fail('structure.json 的 postFormats 必须是对象。');
  }
  const postFormats = structure.postFormats ?? {};
  for (const [key, format] of Object.entries(postFormats)) validatePostFormat(key, format);
  const textChannelNames = new Set();
  for (const cat of structure.categories) {
    if (!cat || typeof cat.name !== 'string' || !cat.name) fail('structure.json 里有分类缺少 name。');
    if (!Array.isArray(cat.channels)) fail(`分类「${cat.name}」缺少 channels 数组。`);
    for (const ch of cat.channels) {
      if (!ch || typeof ch.name !== 'string' || !ch.name) fail(`分类「${cat.name}」下有频道缺少 name。`);
      if (!hasOwn(CHANNEL_TYPE, ch.type) || ch.type === 'category') fail(`频道「${ch.name}」的 type 只能是 text / voice / forum。`);
      if (ch.type === 'forum' && ch.tags !== undefined && !Array.isArray(ch.tags)) fail(`论坛频道「${ch.name}」的 tags 必须是数组。`);
      if (ch.type === 'voice' && ch.tags !== undefined) fail(`语音频道「${ch.name}」不支持 tags。`);
      if (ch.type === 'text') textChannelNames.add(ch.name);
      if (ch.format !== undefined) {
        if (ch.type !== 'forum') fail(`频道「${ch.name}」的 format 只能用在论坛频道上。`);
        if (!hasOwn(postFormats, ch.format)) fail(`频道「${ch.name}」的 format「${ch.format}」在 postFormats 里不存在。`);
      }
    }
  }
  for (const name of READ_ONLY_CHANNELS) {
    if (!textChannelNames.has(name)) {
      fail(`只读频道「${name}」必须以原名作为文本频道存在：这个名字写死在 provision.mjs 的 READ_ONLY_CHANNELS 里，改名会让整表校正抹掉 @everyone 的 SEND_MESSAGES 拒绝位。`);
    }
  }
  if (!structure.botOpsChannel) fail('structure.json 缺少 botOpsChannel。');
  if (structure.pruneEmptyCategories !== undefined && !Array.isArray(structure.pruneEmptyCategories)) fail('structure.json 的 pruneEmptyCategories 必须是数组。');
  return structure;
}

export async function loadStructure(structurePath) {
  const target = structurePath ?? defaultStructurePath();
  let raw;
  try { raw = await readFile(target, 'utf8'); } catch (e) { throw new ProvisionError(`无法读取 ${target}：${errMsg(e)}`); }
  let parsed;
  try { parsed = JSON.parse(raw); } catch (e) { throw new ProvisionError(`structure.json 不是合法 JSON：${errMsg(e)}`); }
  return validateStructure(parsed);
}

export function describeStructure(structure) {
  const entries = [];
  let position = 0;
  for (const cat of structure.categories) {
    entries.push({ key: 'category:' + cat.name, kind: 'category', name: cat.name, type: CHANNEL_TYPE.category, existingId: normalizeId(cat.existingId), parentName: null, topic: null, tags: null, position: position++ });
    for (const ch of cat.channels) {
      entries.push({
        key: 'channel:' + ch.name, kind: 'channel', name: ch.name, type: CHANNEL_TYPE[ch.type], existingId: normalizeId(ch.existingId),
        parentName: cat.name, topic: ch.topic === undefined ? null : ch.topic,
        tags: ch.type === 'forum' ? (ch.tags ?? []) : null, format: ch.type === 'forum' ? (ch.format ?? null) : null, position: position++,
      });
    }
  }
  return entries;
}

export function defaultServerSnapshot() {
  return [
    { id: DEFAULT_TEXT_CATEGORY_ID, name: '文字频道', type: CHANNEL_TYPE.category, position: 0, parent_id: null, permission_overwrites: [] },
    { id: LEGACY_GENERAL_CHANNEL_ID, name: '常规', type: CHANNEL_TYPE.text, position: 1, topic: null, parent_id: DEFAULT_TEXT_CATEGORY_ID, permission_overwrites: [] },
    { id: DEFAULT_VOICE_CATEGORY_ID, name: '语音频道', type: CHANNEL_TYPE.category, position: 2, parent_id: null, permission_overwrites: [] },
    { id: DEFAULT_VOICE_CHANNEL_ID, name: '常规', type: CHANNEL_TYPE.voice, position: 3, parent_id: DEFAULT_VOICE_CATEGORY_ID, permission_overwrites: [] },
  ];
}

export function buildOverwrites(structure, entry, context) {
  const everyoneId = String(context.guildId);
  if (READ_ONLY_CHANNELS.has(entry.name)) return [{ id: everyoneId, type: OVERWRITE_TYPE_ROLE, allow: READ_ONLY_ALLOW, deny: PERMISSION.SEND_MESSAGES }];
  if (entry.name === structure.botOpsChannel) {
    return [
      { id: everyoneId, type: OVERWRITE_TYPE_ROLE, allow: 0, deny: PERMISSION.VIEW_CHANNEL },
      ...[context.ownerId, context.botId].filter((id) => typeof id === 'string' && id !== '').map((id) => ({ id: String(id), type: OVERWRITE_TYPE_MEMBER, allow: STAFF_ALLOW, deny: 0 })),
    ];
  }
  return [];
}

export function buildSteps(options) {
  const { structure, guildId, ownerId = null, botId = null } = options;
  const existingChannels = Array.isArray(options.existingChannels) ? options.existingChannels : [];
  const claimed = new Set();
  return describeStructure(structure).map((entry) => {
    const match = (entry.existingId && existingChannels.find((c) => String(c.id) === entry.existingId))
      || existingChannels.find((c) => !claimed.has(c.id) && c.name === entry.name && c.type === entry.type) || null;
    if (match) claimed.add(String(match.id));
    return {
      ...entry, parentKey: entry.parentName ? 'category:' + entry.parentName : null,
      overwrites: buildOverwrites(structure, entry, { guildId, ownerId, botId }), existing: match,
    };
  });
}

function buildCreatePayload(step, { parentId }) {
  const payload = { name: step.name, type: step.type, position: step.position, permission_overwrites: step.overwrites };
  if (step.kind !== 'category') {
    payload.parent_id = parentId ?? null;
    if (allowsTopic(step)) payload.topic = step.topic ?? null;
  }
  if (step.tags) payload.available_tags = step.tags.map((name) => ({ name }));
  return payload;
}

function buildPatch(step, { parentId, existing: current }) {
  const patch = {};
  const changes = [];
  if (current.name !== step.name) { patch.name = step.name; changes.push(`name：${current.name} -> ${step.name}`); }
  if (step.kind !== 'category') {
    if (allowsTopic(step)) {
      const cur = typeof current.topic === 'string' && current.topic.length > 0 ? current.topic : null;
      const des = step.topic && step.topic.length > 0 ? step.topic : null;
      if (cur !== des) { patch.topic = des; changes.push(`topic：${cur ?? '（空）'} -> ${des ?? '（空）'}`); }
    }
    const curP = current.parent_id ?? null;
    const desP = parentId ?? null;
    if (String(curP) !== String(desP)) { patch.parent_id = desP; changes.push(`parent_id：${curP ?? '（顶级）'} -> ${desP ?? '（顶级）'}`); }
  }
  if (Number(current.position) !== step.position) { patch.position = step.position; changes.push(`position：${current.position} -> ${step.position}`); }
  if (!sameOverwrites(current.permission_overwrites, step.overwrites)) { patch.permission_overwrites = step.overwrites; changes.push('permission_overwrites：按契约校正'); }
  if (step.tags && !sameTagNames(current.available_tags, step.tags)) {
    patch.available_tags = buildTagsPayload(step.tags, current.available_tags);
    const before = tagNames(current.available_tags).filter(Boolean).join('/');
    changes.push(`available_tags：${before || '（空）'} -> ${step.tags.join('/')}`);
  }
  return { patch, changes };
}

function describeStep(step, action, changes) {
  const head = `[${action}] ${step.kind === 'category' ? '分类' : '频道'}「${step.name}」${step.existing ? ' id=' + step.existing.id : ''}`;
  if (changes.length > 0) return head + '：' + changes.join('；');
  if (action !== 'create') return head;
  const bits = ['type=' + (TYPE_LABEL[step.type] ?? String(step.type))];
  if (step.parentName) bits.push('parent=' + step.parentName);
  if (step.tags) bits.push('tags=' + step.tags.join('/'));
  if (allowsTopic(step) && step.topic) bits.push('topic=' + step.topic);
  return `${head}（${bits.join('，')}）`;
}

async function listActiveThreads(request, guildId, channelId, getGuildActive = null) {
  try {
    const guildWide = getGuildActive ? await getGuildActive() : await request('GET', '/guilds/' + guildId + '/threads/active');
    return (Array.isArray(guildWide?.threads) ? guildWide.threads : []).filter((t) => Boolean(t) && String(t.parent_id ?? '') === String(channelId));
  } catch {
    const channelWide = await request('GET', '/channels/' + channelId + '/threads/active');
    return Array.isArray(channelWide?.threads) ? channelWide.threads : [];
  }
}

async function listArchivedThreads(request, channelId) {
  const collected = [];
  let before = null;
  for (let page = 0; page < ARCHIVED_MAX_PAGES; page += 1) {
    const q = '?limit=' + ARCHIVED_PAGE_LIMIT + (before === null ? '' : '&before=' + encodeURIComponent(before));
    const res = await request('GET', '/channels/' + channelId + '/threads/archived/public' + q);
    const threads = Array.isArray(res?.threads) ? res.threads : [];
    collected.push(...threads);
    if (res?.has_more !== true || threads.length === 0) break;
    const stamp = threads.at(-1)?.thread_metadata?.archive_timestamp;
    if (typeof stamp !== 'string' || !stamp) break;
    before = stamp;
  }
  return collected;
}

async function pinThread(request, logger, threadId) {
  try { await request('PATCH', '/channels/' + threadId, { flags: THREAD_FLAGS_PINNED }); return true; }
  catch (e) { logger.warn(`模板帖：置顶帖子 ${threadId} 失败，本次跳过置顶（${shortError(e)}）。`); return false; }
}

async function syncTemplatePost({ request, logger, channelId, guildId, format, getGuildActive = null }) {
  const body = buildTemplateBody(format);
  const [activeThreads, archivedThreads] = await Promise.all([
    listActiveThreads(request, guildId, channelId, getGuildActive).catch((e) => {
      logger.warn(`模板帖：频道 ${channelId} 的活跃帖子列表读不到（guild 级与频道级都失败），本次只按归档帖子判断（${shortError(e)}）。`);
      return null;
    }),
    listArchivedThreads(request, channelId).catch((e) => {
      logger.warn(`模板帖：频道 ${channelId} 的归档帖子列表读不到，本次只按活跃帖子判断（${shortError(e)}）。`);
      return null;
    }),
  ]);
  if (activeThreads === null && archivedThreads === null) {
    logger.warn(`模板帖：频道 ${channelId} 的活跃与归档列表都读不到，本次跳过以免写出第二条模板帖。`);
    return { action: 'template-blocked', detail: `频道 ${channelId} 的活跃与归档列表都读取失败，本次跳过以免写出第二条模板帖` };
  }
  const sameName = (t) => Boolean(t) && t.name === format.title;
  const found = (activeThreads ?? []).find(sameName) ?? (archivedThreads ?? []).find(sameName) ?? null;

  if (!found) {
    const created = await request('POST', '/channels/' + channelId + '/threads', { name: format.title, message: { content: body } });
    const threadId = normalizeId(created?.id);
    if (threadId === null) throw new ProvisionError(`模板帖：在频道 ${channelId} 创建「${format.title}」后没有拿到帖子 id。`);
    const pinned = await pinThread(request, logger, threadId);
    return { action: 'template-create', detail: `新建帖子 id=${threadId}${pinned ? '，已置顶 flags=' + THREAD_FLAGS_PINNED : '，置顶失败'}` };
  }

  const threadId = String(found.id);
  let current = '';
  try {
    const msg = await request('GET', `/channels/${threadId}/messages/${threadId}`);
    if (typeof msg?.content === 'string') current = msg.content;
  } catch (e) { logger.warn(`模板帖：读不到帖子 ${threadId} 的首帖，按需要校正处理（${shortError(e)}）。`); }
  const notes = [];
  let wrote = false;
  let blocked = false;
  if (current.trim() !== body.trim()) {
    try { await request('PATCH', `/channels/${threadId}/messages/${threadId}`, { content: body }); notes.push('正文已校正'); wrote = true; }
    catch (e) { logger.warn(`模板帖：编辑帖子 ${threadId} 的首帖被 Discord 拒绝，跳过正文校正（${shortError(e)}）。`); notes.push('正文校正被拒'); blocked = true; }
  }
  const flags = typeof found.flags === 'number' ? found.flags : THREAD_FLAGS_PINNED;
  if ((flags & THREAD_FLAGS_PINNED) === 0) {
    if (await pinThread(request, logger, threadId)) { notes.push('已重新置顶 flags=' + THREAD_FLAGS_PINNED); wrote = true; }
    else { notes.push('置顶失败'); blocked = true; }
  }
  if (wrote) return { action: 'template-update', detail: `已有帖子 id=${threadId}：${notes.join('；')}` };
  if (blocked) return { action: 'template-blocked', detail: `已有帖子 id=${threadId}：${notes.join('；')}` };
  return { action: 'template-unchanged', detail: `已有帖子 id=${threadId}，正文与置顶一致` };
}

export async function discordRequest(options) {
  const { fetchImpl, logger = console, sleep = defaultSleep, method, apiPath, body, token = '', timeoutMs = REQUEST_TIMEOUT_MS } = options;
  if (typeof fetchImpl !== 'function') throw new ProvisionError('缺少 fetch 实现，无法发送请求。');
  const headers = { Authorization: 'Bot ' + String(token ?? ''), 'User-Agent': 'WhaleProvision/1.0', ...(body !== undefined ? { 'Content-Type': 'application/json' } : {}) };
  const result = await fetchWithRetry({
    url: API_BASE + apiPath,
    init: { method, headers, body: body === undefined ? undefined : JSON.stringify(body) },
    fetchImpl, sleep, timeoutMs, maxAttempts: MAX_RATE_LIMIT_RETRIES + 1, readText: true,
    onRateLimit: ({ attempt, last, waitMs }) => {
      if (!last) logger.warn(`[429] ${method} ${apiPath} 被限流，等待 ${waitMs / 1000}s 后重试（第 ${attempt}/${MAX_RATE_LIMIT_RETRIES} 次）。`);
    },
  });
  if (result.rateLimited) throw new ProvisionError(`${method} ${apiPath} 连续限流：已重试 ${MAX_RATE_LIMIT_RETRIES} 次仍返回 429。`);
  const { response, text } = result;
  if (!response.ok) {
    const snippet = text.slice(0, BODY_SNIPPET_LIMIT);
    throw new ProvisionError(`${method} ${apiPath} 失败：HTTP ${response.status}。响应前 ${BODY_SNIPPET_LIMIT} 字：${snippet || '（空）'}`);
  }
  return text === '' ? null : safeJsonParse(text);
}

export async function runProvision(options) {
  const structure = validateStructure(options.structure);
  const { mode, logger = console, sleep = defaultSleep, fetchImpl = globalThis.fetch } = options;
  if (mode !== 'dry-run' && mode !== 'apply') throw new ProvisionError(`未知模式：${mode}，只能是 dry-run 或 apply。`);
  const dryRun = mode === 'dry-run';
  const token = typeof options.token === 'string' ? options.token.trim() : '';
  const guildId = String(structure.guildId);

  const request = async (method, apiPath, body) => {
    if (dryRun && method !== 'GET') throw new ProvisionError(`dry-run 期间禁止写请求：${method} ${apiPath}`);
    return discordRequest({ fetchImpl, token, method, apiPath, body, logger, sleep });
  };

  logger.log('模式：' + (dryRun ? 'dry-run（只读，不发送任何写请求）' : 'apply（真实写入 Discord）'));
  logger.log('服务器 guild：' + guildId);

  let existingChannels = [];
  let ownerId = null;
  let botId = null;
  if (token !== '') {
    const listed = await request('GET', '/guilds/' + guildId + '/channels');
    existingChannels = Array.isArray(listed) ? listed : [];
    const [guild, me] = await Promise.all([request('GET', '/guilds/' + guildId), request('GET', '/users/@me')]);
    ownerId = guild?.owner_id ? String(guild.owner_id) : null;
    botId = me?.id ? String(me.id) : null;
    logger.log(`远端现有频道 ${existingChannels.length} 个。`);
  } else {
    existingChannels = defaultServerSnapshot();
    logger.warn('未提供 DISCORD_BOT_TOKEN：按 Discord 建服默认快照推演，owner_id 与机器人 id 待 --apply 时解析。');
  }
  if (!dryRun && (ownerId === null || botId === null)) throw new ProvisionError('无法解析服务器 owner_id 或机器人自身 id，bot-ops 的权限覆盖无法生成。');

  const steps = buildSteps({ structure, existingChannels, guildId, ownerId: ownerId ?? '<owner_id 待解析>', botId: botId ?? '<bot 自身 id 待解析>' });
  const summary = { create: 0, update: 0, unchanged: 0, pruned: 0, pruneSkipped: 0 };
  const templates = { created: 0, updated: 0, unchanged: 0 };
  const records = [];
  const idByKey = new Map();
  const projected = new Map(existingChannels.map((c) => [String(c.id), { id: String(c.id), name: c.name, parent_id: c.parent_id ?? null }]));
  const emit = (action, line) => { records.push({ action, line }); if (!dryRun) logger.log(line); };

  const executeStep = async (step) => {
    const parentId = step.parentKey ? (idByKey.get(step.parentKey) ?? null) : null;
    if (step.existingId && step.existing && step.existingId !== String(step.existing.id)) {
      logger.warn(`structure.json 的 existingId ${step.existingId} 未匹配到频道，退化为按名字匹配（当前 id=${step.existing.id}）。`);
    }
    if (step.existingId && !step.existing) logger.warn(`structure.json 的 existingId ${step.existingId} 在服务器上不存在，「${step.name}」将新建。`);
    if (step.existing) {
      const { patch, changes } = buildPatch(step, { parentId, existing: step.existing });
      const action = changes.length > 0 ? 'update' : 'unchanged';
      summary[action] += 1;
      idByKey.set(step.key, String(step.existing.id));
      if (!dryRun && action === 'update') await request('PATCH', '/channels/' + step.existing.id, patch);
      if (action === 'update') {
        const entry = projected.get(String(step.existing.id));
        if (entry) { if (hasOwn(patch, 'parent_id')) entry.parent_id = patch.parent_id; if (hasOwn(patch, 'name')) entry.name = patch.name; }
      }
      return { action, line: describeStep(step, action, changes) };
    }
    summary.create += 1;
    const payload = buildCreatePayload(step, { parentId });
    const createdId = dryRun ? '<新建:' + step.name + '>' : normalizeId((await request('POST', '/guilds/' + guildId + '/channels', payload))?.id);
    idByKey.set(step.key, createdId);
    if (createdId !== null) projected.set(createdId, { id: createdId, name: step.name, parent_id: payload.parent_id ?? null });
    return { action: 'create', line: describeStep(step, 'create', []) };
  };

  if (steps.every((s) => s.kind !== 'category' || Boolean(s.existing))) {
    for (const s of steps) if (s.kind === 'category' && s.existing) idByKey.set(s.key, String(s.existing.id));
    for (const o of await Promise.all(steps.map(executeStep))) emit(o.action, o.line);
  } else {
    const groups = [];
    for (const s of steps) {
      if (s.kind === 'category' || groups.length === 0) groups.push({ category: s.kind === 'category' ? s : null, children: s.kind === 'category' ? [] : [s] });
      else groups.at(-1).children.push(s);
    }
    for (const g of groups) {
      if (g.category) { const o = await executeStep(g.category); emit(o.action, o.line); }
      if (g.children.length > 0) for (const o of await Promise.all(g.children.map(executeStep))) emit(o.action, o.line);
    }
  }

  const postFormats = structure.postFormats ?? {};
  const templateSteps = steps.filter((s) => s.kind === 'channel' && s.type === CHANNEL_TYPE.forum && s.format);
  if (dryRun) {
    for (const s of templateSteps) {
      const head = `频道「${s.name}」（format=${s.format}）模板帖「${postFormats[s.format].title}」`;
      emit('template-plan', `[template-plan] ${head}：不存在则新建并 PATCH flags=${THREAD_FLAGS_PINNED} 置顶，已存在则校正首帖正文（dry-run 不查线上帖子）`);
    }
  } else if (templateSteps.length > 0) {
    let guildActivePromise = null;
    const getGuildActive = () => (guildActivePromise ??= request('GET', '/guilds/' + guildId + '/threads/active'));
    const outcomes = await Promise.all(templateSteps.map(async (s) => {
      const format = postFormats[s.format];
      const channelId = idByKey.get(s.key) ?? null;
      const head = `频道「${s.name}」（format=${s.format}）模板帖「${format.title}」`;
      if (channelId === null || String(channelId).startsWith('<')) { logger.warn(`模板帖：${head} 对应的论坛频道本次没拿到 id，跳过。`); return null; }
      return { head, outcome: await syncTemplatePost({ request, logger, guildId, channelId: String(channelId), format, getGuildActive }) };
    }));
    const counter = { 'template-create': 'created', 'template-update': 'updated', 'template-unchanged': 'unchanged' };
    for (const item of outcomes) {
      if (!item) continue;
      if (counter[item.outcome.action]) templates[counter[item.outcome.action]] += 1;
      emit(item.outcome.action, `[${item.outcome.action}] ${item.head}：${item.outcome.detail}`);
    }
  }

  const projectedList = Array.from(projected.values());
  const pruneDeletes = [];
  for (const rawId of Array.isArray(structure.pruneEmptyCategories) ? structure.pruneEmptyCategories : []) {
    const categoryId = String(rawId);
    const present = projectedList.find((c) => c.id === categoryId) ?? null;
    const children = projectedList.filter((c) => String(c.parent_id ?? '') === categoryId);
    if (children.length > 0) {
      summary.pruneSkipped += 1;
      emit('prune-skip', `[skip prune] 分类 id=${categoryId}${present ? '「' + present.name + '」' : ''} 仍有 ${children.length} 个子频道，保留`);
    } else {
      summary.pruned += 1;
      emit('prune', !present ? `[prune] 分类 id=${categoryId} 已不存在，无需删除` : `[prune] 分类 id=${categoryId}「${present.name}」已空，删除`);
      if (present && !dryRun) pruneDeletes.push(request('DELETE', '/channels/' + categoryId));
    }
  }
  if (pruneDeletes.length > 0) await Promise.all(pruneDeletes);

  if (dryRun) {
    logger.log('');
    logger.log('Dry-run 计划（未发送任何写请求）');
    for (const action of ACTION_ORDER) {
      const group = records.filter((r) => r.action === action);
      if (group.length === 0) continue;
      logger.log(`${ACTION_LABEL[action]}（${group.length}）`);
      for (const r of group) logger.log('  ' + r.line);
    }
  }
  logger.log('');
  logger.log(`汇总：created=${summary.create} updated=${summary.update} unchanged=${summary.unchanged} pruned=${summary.pruned} skipped-prune=${summary.pruneSkipped}`);
  logger.log(`模板帖（template-posts）：created=${templates.created} updated=${templates.updated} unchanged=${templates.unchanged}`);
  return { summary, templates, records, steps };
}

export async function main(argv, env, io = {}) {
  const args = Array.isArray(argv) ? argv : [];
  const logger = io.logger ?? console;
  const hasDryRun = args.includes('--dry-run');
  const hasApply = args.includes('--apply');
  if (hasDryRun && hasApply) { logger.error('错误：--dry-run 与 --apply 只能选一个。'); return 1; }
  if (!hasDryRun && !hasApply) { logger.error('用法：node discord/provision.mjs --dry-run | --apply（必须选一个）。'); return 1; }
  const mode = hasDryRun ? 'dry-run' : 'apply';
  const token = String(env?.DISCORD_BOT_TOKEN ?? '').trim();
  if (mode === 'apply' && !token) {
    logger.error('错误：--apply 需要环境变量 DISCORD_BOT_TOKEN（Discord 机器人令牌），当前未设置。请先导出该变量，或用 --dry-run 查看计划。');
    return 1;
  }
  try {
    const structure = io.structure ?? (await loadStructure(io.structurePath));
    await runProvision({ structure, mode, token, fetchImpl: io.fetchImpl ?? globalThis.fetch, logger, sleep: io.sleep ?? defaultSleep });
    return 0;
  } catch (e) { logger.error('错误：' + errMsg(e)); return 1; }
}

const entryPath = process.argv[1] ? path.resolve(process.argv[1]) : '';
if (entryPath !== '' && entryPath === fileURLToPath(import.meta.url)) {
  process.exit(await main(process.argv.slice(2), process.env));
}
