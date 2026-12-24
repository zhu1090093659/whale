// 反馈业务编排：按频道模板抽取字段、追问、打标签、降级、跟帖闭环。
import { DEFAULT_STRUCTURE } from '../../provision.mjs';
import { truncateReply, MAX_REPLY_CHARS } from './model.mjs';
import { DEFAULT_LIMITS, decideReply } from './state.mjs';

const SILENT = Object.freeze({ debug() {}, info() {}, warn() {}, error() {} });
export const FALLBACK_REPLY = 'Thanks, I have flagged this for a human to look at.';
export const DEFAULT_PENDING_TAG = 'Pending';
export const MAX_FORUM_APPLIED_TAGS = 5;
export const DEFAULT_CACHE_LIMIT = 2000;
export const FOLLOW_UP_HISTORY = Object.freeze({ fetchLimit: 50, maxMessages: 20, perMessageChars: 800, totalChars: 4000 });
export { MAX_REPLY_CHARS };
export const DEFAULT_POST_FORMATS = Object.freeze(DEFAULT_STRUCTURE.postFormats);

const CODE_FENCE = '```';
const PLACEHOLDER_LINE = /^\d+[.、)）]?$/;
const NAME_NOISE = new Set(['a', 'an', 'the', 'i', 'you', 'my', 'your', 'and', 'or', 'vs']);

const uniqueTrimmed = (list) => [...new Set((Array.isArray(list) ? list : []).map((x) => String(x).trim()).filter(Boolean))];
const summarizeError = (e) => (typeof e?.message === 'string' && e.message ? e.message : String(e ?? 'unknown error')).replace(/\s+/g, ' ').slice(0, 200);
const signatureOf = (missing) => [...missing].sort().join(',');

function normalizeFieldList(rawFields) {
  if (!Array.isArray(rawFields)) return [];
  const fields = [];
  const seen = new Set();
  for (const f of rawFields) {
    if (!f || typeof f !== 'object') continue;
    const key = typeof f.key === 'string' ? f.key.trim() : '';
    const name = typeof f.name === 'string' ? f.name.trim() : '';
    if (!key || !name || seen.has(key)) continue;
    seen.add(key);
    fields.push({ key, name, required: f.required === true, hint: typeof f.hint === 'string' ? f.hint.trim() : '' });
  }
  return fields;
}

export function normalizePostFormats(raw) {
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return {};
  const formats = {};
  for (const [key, v] of Object.entries(raw)) {
    if (!v || typeof v !== 'object') continue;
    const fields = normalizeFieldList(v.fields);
    if (fields.length === 0) continue;
    formats[String(key)] = {
      title: typeof v.title === 'string' && v.title.trim() ? v.title.trim() : String(key),
      fields, template: typeof v.template === 'string' ? v.template : '', example: typeof v.example === 'string' ? v.example : '',
    };
  }
  return formats;
}

export function resolvePostFormats(structure) {
  const fromFile = normalizePostFormats(structure?.postFormats);
  return Object.keys(fromFile).length > 0 ? fromFile : normalizePostFormats(DEFAULT_POST_FORMATS);
}

export function resolvePostFormat({ format, postFormats } = {}) {
  const key = typeof format === 'string' ? format.trim() : '';
  const value = key ? postFormats?.[key] : null;
  return value && Array.isArray(value.fields) && value.fields.length > 0 ? value : null;
}

export const requiredKeysOf = (format) => (Array.isArray(format?.fields) ? format.fields : []).filter((f) => f.required === true).map((f) => f.key);

export function buildSystemPrompt({ format = null } = {}) {
  const lines = [
    'You are the technical support assistant for the Whale Discord community.',
    'Return exactly one JSON object. No markdown code fence, no explanation, no text outside it.',
    'JSON fields: category (bug|feature|help|other), severity (low|medium|high), escalate (true|false), fields (object keyed by the field table below; every value is text copied verbatim from the post, an empty string when the post does not say it), missing (array of strings: the keys of required fields the post does not provide), reply (the reply body, in English).',
  ];
  if (format) {
    lines.push(`This channel posts with the template "${format.title}". Field table (key | field name | required or optional | hint):`);
    for (const f of format.fields) lines.push(`- ${f.key} | ${f.name} | ${f.required ? 'required' : 'optional'} | ${f.hint || '(no hint)'}`);
    if (format.template) lines.push('Template, verbatim (when asking back, match the field name to its line so the poster can copy the block and fill it in):', format.template);
    lines.push('The ask-back body and its code block are assembled by the program from this template. When missing is not empty, reply is one sentence naming what is still missing: do not lay anything out yourself and do not paste the template. When missing is empty, reply gives the actionable next step, or says it has been handed to a human; never answer with a bare acknowledgement.');
  }
  lines.push(
    'Three hard rules: 1. never promise a fix timeframe; 2. never guess facts the user did not state; 3. fields carries only text that actually appears in the post, leave the rest empty.',
    'reply is addressed to the poster directly: concise, actionable, no restating of the post, no surrounding quotes.',
    'Every line you return is shown to Discord users, so write reply in English.',
    'escalate is true in exactly four cases: 1. every required field is present but the conclusion is still unclear; 2. account privacy is involved; 3. a service outage is suspected; 4. the user explicitly asks for a human. A missing field alone must be false: a missing field only triggers the ask-back, it never escalates and never @s anyone.',
  );
  return lines.join('\n');
}

export const SYSTEM_PROMPT = buildSystemPrompt();

export function buildUserPrompt({ forumName, title, body, authorName, format = null, followUp = null } = {}) {
  const lines = ['Channel: ' + (forumName ?? 'general')];
  if (format) lines.push('Template: ' + format.title);
  if (title) lines.push('Title: ' + title);
  if (authorName) lines.push('Poster: ' + authorName);
  lines.push('Body: ' + (String(body ?? '').slice(0, 4000) || '(the body is empty)'));
  if (followUp) lines.push('Author follow-up (thread reply): ' + String(followUp).slice(0, 2000));
  if (format) lines.push('Extract the fields from the text above using the field table; leave a field the post does not state as an empty string and put its key in missing.');
  lines.push('Answer with the JSON structure the system prompt describes.');
  return lines.join('\n');
}

function indexAvailableTags(availableTags) {
  const idByName = new Map();
  const nameById = new Map();
  for (const tag of Array.isArray(availableTags) ? availableTags : []) {
    if (!tag || typeof tag.name !== 'string' || tag.id == null) continue;
    const name = tag.name.trim();
    if (!name || idByName.has(name)) continue;
    idByName.set(name, String(tag.id));
    nameById.set(String(tag.id), name);
  }
  return { idByName, nameById };
}

export function pickTags({ wantedNames = [], availableTags = [] } = {}) {
  const { idByName } = indexAvailableTags(availableTags);
  const picked = [];
  const seen = new Set();
  for (const w of Array.isArray(wantedNames) ? wantedNames : []) {
    if (typeof w !== 'string') continue;
    const name = w.trim();
    const id = name && !seen.has(name) ? idByName.get(name) : null;
    if (!id) continue;
    seen.add(name);
    picked.push({ id, name });
  }
  return picked;
}

export function isBotMentioned(content, botUserId) {
  if (typeof content !== 'string' || !content) return false;
  const id = String(botUserId ?? '').replace(/[^0-9]/g, '');
  return id !== '' && new RegExp(`<@!?${id}>`).test(content);
}

export const stripMentions = (content) => (typeof content === 'string' ? content.replace(/<@[!&]?\d+>/g, ' ').replace(/[ \t]+/g, ' ').trim() : '');
const snowflakeKey = (v) => { try { return BigInt(String(v ?? '')); } catch { return null; } };

export function composeAuthorHistory(messages, threadOwnerId, options = {}) {
  const maxMessages = Math.max(1, Math.trunc(options.maxMessages ?? FOLLOW_UP_HISTORY.maxMessages));
  const perMessageChars = Math.max(1, Math.trunc(options.perMessageChars ?? FOLLOW_UP_HISTORY.perMessageChars));
  const totalChars = Math.max(1, Math.trunc(options.totalChars ?? FOLLOW_UP_HISTORY.totalChars));
  const owner = String(threadOwnerId ?? '');
  if (!owner) return { body: '', count: 0 };
  const ranked = (Array.isArray(messages) ? messages : []).slice().reverse()
    .filter((item) => item && !item.author?.bot && String(item.author?.id ?? '') === owner)
    .map((item, index) => ({ item, order: snowflakeKey(item.id), index }))
    .sort((a, b) => (a.order === null || b.order === null || a.order === b.order ? a.index - b.index : (a.order < b.order ? -1 : 1)));
  const cap = Math.min(perMessageChars, totalChars);
  const lines = ranked.slice(-maxMessages).map((e) => stripMentions(String(e.item.content ?? '')).slice(0, cap).trim()).filter(Boolean);
  let total = lines.reduce((sum, l) => sum + l.length, 0) + Math.max(0, lines.length - 1);
  while (lines.length > 1 && total > totalChars) total -= lines.shift().length + 1;
  return { body: lines.join('\n'), count: lines.length };
}

export function composeReply({ reply, ownerId = null, limit = MAX_REPLY_CHARS }) {
  const prefix = ownerId ? `<@${ownerId}> ` : '';
  return (prefix + truncateReply(reply, Math.max(1, limit - prefix.length))).slice(0, limit);
}

export function buildMessagePayload({ content, referenceId = null, ownerId = null, limit = MAX_REPLY_CHARS }) {
  const payload = { content: truncateReply(content, limit), allowed_mentions: { parse: [], users: ownerId ? [String(ownerId)] : [] } };
  if (referenceId) payload.message_reference = { message_id: String(referenceId), fail_if_not_exists: false };
  return payload;
}

const keywordsOf = (text) => String(text).toLowerCase().split(/[^a-z0-9]+/).filter((w) => w && !NAME_NOISE.has(w));
function labelCoversField(label, name) {
  if (!label || !name) return false;
  if (name === label || name.includes(label) || label.includes(name)) return true;
  const lw = keywordsOf(label);
  const nw = keywordsOf(name);
  return lw.length > 0 && nw.length > 0 && (lw.every((w) => nw.includes(w)) || nw.every((w) => lw.includes(w)));
}

const fieldNamesOf = (format) => {
  const map = new Map((Array.isArray(format?.fields) ? format.fields : []).map((f) => [f.key, f.name]));
  return (key) => map.get(key) || key;
};

export function composeAskLines({ format = null, missing = [] } = {}) {
  const keys = uniqueTrimmed(missing);
  const nameOf = fieldNamesOf(format);
  const template = String(format?.template ?? '').split('\n').map((l) => l.trim());
  const lines = [];
  const covered = new Set();
  for (let i = 0; i < template.length; i += 1) {
    const m = /^\[(.+)\]$/.exec(template[i]);
    const label = m ? m[1].trim() : '';
    if (!label || !keys.some((k) => labelCoversField(label, nameOf(k)))) continue;
    for (const k of keys) if (labelCoversField(label, nameOf(k))) covered.add(k);
    lines.push(template[i]);
    while (i + 1 < template.length && PLACEHOLDER_LINE.test(template[i + 1])) lines.push(template[++i]);
  }
  for (const k of keys) if (!covered.has(k)) lines.push('[' + nameOf(k) + ']');
  return lines.map((l) => String(l).replace(/`/g, ''));
}

export function composeAskReply({ format = null, missing = [], ownerId = null, limit = MAX_REPLY_CHARS } = {}) {
  const keys = uniqueTrimmed(missing);
  const nameOf = fieldNamesOf(format);
  const body = ['To pinpoint this I still need: ' + keys.map(nameOf).join(', '), 'Copy the block below, fill it in, and reply here:', CODE_FENCE, ...composeAskLines({ format, missing: keys }), CODE_FENCE].join('\n');
  return composeReply({ reply: body, ownerId, limit });
}

function missingFor(result, format) {
  if (Array.isArray(result?.missing)) return uniqueTrimmed(result.missing);
  if (Array.isArray(result?.missing_info)) return uniqueTrimmed(result.missing_info);
  const fields = result?.fields && typeof result.fields === 'object' && !Array.isArray(result.fields) ? result.fields : {};
  return requiredKeysOf(format).filter((k) => !String(fields[k] ?? '').trim());
}

export function buildTagPlan({ pending = false, escalate = false, ackTag = null, escalationTag = null, pendingTag = DEFAULT_PENDING_TAG } = {}) {
  const add = [];
  const remove = [];
  if (pending) { if (pendingTag) add.push(pendingTag); }
  else { if (typeof ackTag === 'string' && ackTag.trim()) add.push(ackTag.trim()); if (pendingTag) remove.push(pendingTag); }
  if (escalate && typeof escalationTag === 'string' && escalationTag.trim()) add.push(escalationTag.trim());
  return { add: [...new Set(add)], remove: [...new Set(remove)] };
}

export function resolveEscalate({ escalate = false, missing = [] } = {}) {
  const blocked = escalate === true && Array.isArray(missing) && missing.length > 0;
  return { escalate: escalate === true && !blocked, downgraded: blocked };
}

const lruSet = (map, k, v, limit) => { if (map.has(k)) map.delete(k); map.set(k, v); if (map.size > limit) map.delete(map.keys().next().value); };
const lruGet = (map, k) => { if (!map.has(k)) return undefined; const v = map.get(k); map.delete(k); map.set(k, v); return v; };
const lruAdd = (set, k, limit) => { if (set.has(k)) set.delete(k); set.add(k); if (set.size > limit) set.delete(set.values().next().value); };

export function mergeAppliedTags({ current = [], picked = [], removeIds = new Set(), botManagedIds = new Set(), exclusivePairs = [], maxTags = MAX_FORUM_APPLIED_TAGS } = {}) {
  const cap = Math.max(1, Math.trunc(maxTags));
  const rawCurrent = [...new Set((Array.isArray(current) ? current : []).map(String).filter(Boolean))];
  const effectiveRemove = new Set(removeIds);
  const pickedIds = new Set(picked.map((t) => String(t.id)));
  for (const [a, b] of exclusivePairs) {
    if (!a || !b) continue;
    if (pickedIds.has(a) && !pickedIds.has(b)) effectiveRemove.add(b);
    else if (pickedIds.has(b) && !pickedIds.has(a)) effectiveRemove.add(a);
  }
  const kept = rawCurrent.filter((id) => !effectiveRemove.has(id));
  const next = kept.length > cap ? [...kept.filter((id) => !botManagedIds.has(id)), ...kept.filter((id) => botManagedIds.has(id))].slice(0, cap) : [...kept];
  const seen = new Set(next);
  const added = [];
  for (const tag of picked) {
    const id = String(tag.id);
    if (seen.has(id)) continue;
    if (next.length >= cap) break;
    seen.add(id); next.push(id); added.push({ id, name: tag.name });
  }
  const removedIds = rawCurrent.filter((id) => !seen.has(id) && effectiveRemove.has(id));
  return { next, added, removedIds, unchanged: next.length === rawCurrent.length && next.every((id, i) => id === rawCurrent[i]) };
}

export function createBot(deps = {}) {
  const { config = {}, rest, model, store, logger = SILENT, now = () => Date.now() } = deps;
  if (!rest) throw new Error('反馈机器人缺少 Discord 接口客户端');
  if (!model) throw new Error('反馈机器人缺少模型客户端');
  if (!store) throw new Error('反馈机器人缺少状态存储');

  const forumById = new Map((Array.isArray(config.forums) ? config.forums : []).map((f) => [String(f.id), f]));
  const textChannelIds = new Set((config.textChannelIds ?? []).map(String));
  const postFormats = resolvePostFormats({ postFormats: config.postFormats });
  const pendingTag = typeof config.pendingTag === 'string' && config.pendingTag.trim() ? config.pendingTag.trim() : DEFAULT_PENDING_TAG;
  const followUpEnabled = config.followUpOnAuthorReply !== false;
  const cacheLimit = Number.isFinite(config.cacheLimit) && config.cacheLimit >= 1 ? Math.trunc(config.cacheLimit) : DEFAULT_CACHE_LIMIT;
  const threadForum = new Map();
  const knownNonForum = new Set();
  const channelsWithHistory = new Set();
  const lastMissingByThread = new Map();
  const threadLocks = new Map();
  let ownerId = config.ownerId ? String(config.ownerId) : null;
  let ownerPromise = null;

  const botUserId = () => String(config.botUserId ?? '');
  const formatFor = (forum) => resolvePostFormat({ format: forum?.format, postFormats });

  function withThreadLock(key, fn) {
    if (!key) return Promise.resolve().then(fn);
    const k = String(key);
    const current = (threadLocks.get(k) ?? Promise.resolve()).then(fn, fn);
    const cleanup = current.finally(() => { if (threadLocks.get(k) === cleanup) threadLocks.delete(k); });
    threadLocks.set(k, cleanup);
    return current;
  }

  function rememberMissing(threadId, missing) {
    if (!threadId) return;
    const sig = signatureOf(missing);
    if (sig) lruSet(lastMissingByThread, String(threadId), sig, cacheLimit);
    else lastMissingByThread.delete(String(threadId));
  }

  async function ensureOwnerId() {
    if (ownerId) return ownerId;
    if (!ownerPromise) {
      ownerPromise = Promise.resolve().then(() => rest.getGuild(config.guildId))
        .then((guild) => (ownerId = guild?.owner_id ? String(guild.owner_id) : null))
        .catch((e) => { ownerPromise = null; logger.warn('guild.owner-lookup-failed', { action: 'retry-next-time', message: summarizeError(e) }); return null; });
    }
    return ownerPromise;
  }

  const fetchAvailableTags = async (forum) => { const ch = await rest.getChannel(forum.id); return Array.isArray(ch?.available_tags) ? ch.available_tags : []; };
  const safeRecordState = async (messageId, threadId) => {
    try { await store.record({ messageId, threadId, now: now() }); }
    catch (e) { logger.error('feedback.state-failed', { threadId, action: 'continue', message: summarizeError(e) }); }
  };

  async function applyTagPlan({ threadId, forum, currentApplied = null, add = [], remove = [] }) {
    if (!threadId || !forum) return { added: [], removed: [] };
    let availableTags = [];
    try { availableTags = await fetchAvailableTags(forum); }
    catch (e) { logger.warn('tags.metadata-failed', { channelId: forum.id, threadId, action: 'skip', message: summarizeError(e) }); return { added: [], removed: [] }; }
    const allowed = new Set([...(forum.tags ?? []), config.ackTag, config.escalationTag, pendingTag].filter((n) => typeof n === 'string' && n));
    const wantedAdd = uniqueTrimmed(add).filter((n) => allowed.has(n));
    const picked = pickTags({ wantedNames: wantedAdd, availableTags });
    const skipped = wantedAdd.filter((n) => !picked.some((t) => t.name === n));
    if (skipped.length > 0) logger.warn('tags.skipped', { channelId: forum.id, threadId, action: 'no-match', message: skipped.join(',') });
    const { idByName, nameById } = indexAvailableTags(availableTags);
    const removeIds = new Set(uniqueTrimmed(remove).map((n) => idByName.get(n)).filter(Boolean));
    let liveApplied = null;
    try { const live = await rest.getChannel(threadId); if (Array.isArray(live?.applied_tags)) liveApplied = live.applied_tags.map(String); } catch {}
    const current = liveApplied ?? (Array.isArray(currentApplied) ? currentApplied.map(String) : []);
    const pendingId = idByName.get(pendingTag) ?? null;
    const ackId = typeof config.ackTag === 'string' ? (idByName.get(config.ackTag.trim()) ?? null) : null;
    const escalationId = typeof config.escalationTag === 'string' ? (idByName.get(config.escalationTag.trim()) ?? null) : null;
    const merged = mergeAppliedTags({
      current, picked, removeIds, botManagedIds: new Set([pendingId, ackId, escalationId].filter(Boolean)),
      exclusivePairs: pendingId && ackId ? [[pendingId, ackId]] : [], maxTags: MAX_FORUM_APPLIED_TAGS,
    });
    const removed = merged.removedIds.map((id) => ({ id, name: nameById.get(id) }));
    if (merged.unchanged) {
      if (picked.length === 0 && removed.length === 0) logger.info('tags.noop', { channelId: forum.id, threadId, action: 'skip' });
      return { added: [], removed: [] };
    }
    try { await rest.editChannel(threadId, { applied_tags: merged.next }); }
    catch (e) { logger.warn('tags.apply-failed', { channelId: forum.id, threadId, action: 'skip', message: summarizeError(e) }); return { added: [], removed: [] }; }
    if (merged.added.length > 0) logger.info('tags.applied', { channelId: forum.id, threadId, action: merged.added.map((t) => t.name).join(',') });
    if (removed.length > 0) logger.info('tags.removed', { channelId: forum.id, threadId, action: removed.map((t) => t.name).join(',') });
    return { added: merged.added, removed };
  }

  function escalationFor({ result, missing, channelId = null, threadId = null }) {
    const decision = resolveEscalate({ escalate: result?.escalate, missing });
    if (decision.downgraded) logger.info('escalate.downgraded', { channelId, threadId, action: 'ignore', message: 'missing-not-empty' });
    return decision.escalate;
  }

  const applyTags = ({ threadId, forum, escalate = false, pending = false, currentApplied = null }) => {
    const plan = buildTagPlan({ pending, escalate, ackTag: config.ackTag, escalationTag: config.escalationTag, pendingTag });
    return applyTagPlan({ threadId, forum, currentApplied, add: plan.add, remove: plan.remove });
  };

  async function degrade({ triggerMessageId, bucketId, replyChannelId, threadId, forum, appliedTags, error }) {
    const summary = summarizeError(error);
    logger.error('feedback.degraded', { channelId: replyChannelId, threadId: bucketId, action: 'fallback', message: summary });
    const owner = await ensureOwnerId();
    try { await rest.createMessage(replyChannelId, buildMessagePayload({ content: composeReply({ reply: FALLBACK_REPLY, ownerId: owner }), ownerId: owner })); }
    catch (e) { logger.error('feedback.fallback-failed', { channelId: replyChannelId, threadId: bucketId, action: 'continue', message: summarizeError(e) }); }
    await safeRecordState(triggerMessageId, bucketId);
    await applyTagPlan({ threadId, forum, currentApplied: appliedTags, add: [config.escalationTag], remove: [] });
    if (config.botOpsChannelId) {
      try { await rest.createMessage(config.botOpsChannelId, { content: `[degraded] auto-reply failed thread=${threadId ?? replyChannelId} reason=${summary}`, allowed_mentions: { parse: [] } }); }
      catch (e) { logger.error('ops.report-failed', { channelId: config.botOpsChannelId, threadId: bucketId, action: 'skip', message: summarizeError(e) }); }
    }
    return { action: 'degraded', reason: summary };
  }

  async function askModel({ forum, title, body, authorName, followUp = null }) {
    const format = formatFor(forum);
    const answer = await model.complete({
      system: buildSystemPrompt({ format }),
      user: buildUserPrompt({ forumName: forum?.name ?? 'general', title, body, authorName, format, followUp }),
      requiredKeys: requiredKeysOf(format),
    });
    return answer.result;
  }

  async function processPost({ triggerMessageId, bucketId, replyChannelId, threadId, forum, appliedTags, referenceId, title, body, authorName }) {
    const decision = store.decide({ messageId: triggerMessageId, threadId: bucketId, now: now() });
    if (!decision.ok) { logger.info('feedback.skipped', { channelId: replyChannelId, threadId: bucketId, action: decision.reason }); return { action: 'skipped', reason: decision.reason }; }
    let result;
    try { result = await askModel({ forum, title, body, authorName }); }
    catch (error) { return degrade({ triggerMessageId, bucketId, replyChannelId, threadId, forum, appliedTags, error }); }
    const format = formatFor(forum);
    const missing = missingFor(result, format);
    const pending = missing.length > 0;
    const escalate = escalationFor({ result, missing, channelId: replyChannelId, threadId });
    rememberMissing(threadId, missing);
    const owner = escalate ? await ensureOwnerId() : null;
    const content = pending ? composeAskReply({ missing, format, ownerId: owner }) : composeReply({ reply: result.reply, ownerId: owner });
    await rest.createMessage(replyChannelId, buildMessagePayload({ content, referenceId, ownerId: owner }));
    await safeRecordState(triggerMessageId, bucketId);
    const tags = await applyTags({ threadId, forum, escalate, pending, currentApplied: appliedTags });
    const action = escalate ? 'escalate' : 'reply';
    logger.info('feedback.replied', { channelId: replyChannelId, threadId: bucketId, action, missing: missing.length });
    return { action, result, tags, missing };
  }

  async function fetchStarterMessage(threadId) {
    try { const m = await rest.getMessage(threadId, threadId); if (m && String(m.id) === String(threadId)) return m; } catch {}
    try {
      const list = await rest.getMessages(threadId, { limit: 10 });
      return Array.isArray(list) ? (list.find((item) => String(item?.id) === String(threadId)) ?? list.at(-1) ?? null) : null;
    } catch { return null; }
  }

  async function resolveForumForChannel(channelId) {
    const cached = lruGet(threadForum, channelId);
    if (cached) return cached;
    if (knownNonForum.has(channelId)) return null;
    try {
      const ch = await rest.getChannel(channelId);
      const forum = ch?.type === 11 && ch.parent_id ? forumById.get(String(ch.parent_id)) : null;
      if (forum) { lruSet(threadForum, channelId, forum, cacheLimit); return forum; }
      lruAdd(knownNonForum, channelId, cacheLimit);
    } catch (e) { logger.warn('channel.lookup-failed', { channelId, action: 'skip', message: summarizeError(e) }); }
    return null;
  }

  function decideFollowUpReply({ messageId, threadId }) {
    const state = store.state && typeof store.state === 'object' ? store.state : null;
    if (!state) return store.decide({ messageId, threadId, now: now() });
    const baseLimits = store.limits && typeof store.limits === 'object' ? store.limits : DEFAULT_LIMITS;
    return decideReply({ state, messageId, threadId, now: now(), limits: { ...baseLimits, minIntervalMs: 0 }, processedSet: store.processedSet ?? null });
  }

  async function isFirstMessageOfChannel(message) {
    const channelId = String(message.channel_id);
    if (channelsWithHistory.has(channelId)) return false;
    try {
      const older = await rest.getMessages(channelId, { before: String(message.id), limit: 1 });
      const hasOlder = Array.isArray(older) && older.length > 0;
      if (hasOlder) lruAdd(channelsWithHistory, channelId, cacheLimit);
      return !hasOlder;
    } catch (e) { logger.warn('channel.history-failed', { channelId, action: 'skip', message: summarizeError(e) }); return false; }
  }

  async function handleThreadCreate(thread) {
    if (!thread || typeof thread !== 'object') return { action: 'ignored', reason: 'bad-payload' };
    if (thread.type !== 11) return { action: 'ignored', reason: 'not-forum-post' };
    const forum = thread.parent_id ? forumById.get(String(thread.parent_id)) : null;
    if (!forum) return { action: 'ignored', reason: 'forum-not-monitored' };
    const threadId = String(thread.id);
    return withThreadLock(threadId, async () => {
      const starter = await fetchStarterMessage(threadId);
      if (!starter) return { action: 'ignored', reason: 'starter-missing' };
      if (starter.author?.bot || String(starter.author?.id ?? '') === botUserId()) return { action: 'ignored', reason: 'bot-author' };
      lruSet(threadForum, threadId, forum, cacheLimit);
      return processPost({
        triggerMessageId: threadId, bucketId: threadId, replyChannelId: threadId, threadId, forum,
        appliedTags: thread.applied_tags ?? null, referenceId: null,
        title: typeof thread.name === 'string' ? thread.name : null, body: stripMentions(starter.content), authorName: starter.author?.username ?? null,
      });
    });
  }

  async function handleThreadReplyUnlocked(message, channelId) {
    if (!followUpEnabled) return { action: 'ignored', reason: 'follow-up-disabled' };
    let channel;
    try { channel = await rest.getChannel(channelId); }
    catch (e) { logger.warn('channel.lookup-failed', { channelId, action: 'skip', message: summarizeError(e) }); return { action: 'ignored', reason: 'channel-lookup-failed' }; }
    if (!channel || channel.type !== 11 || !channel.parent_id) { lruAdd(knownNonForum, channelId, cacheLimit); return { action: 'ignored', reason: 'channel-not-monitored' }; }
    const forum = forumById.get(String(channel.parent_id));
    if (!forum) { lruAdd(knownNonForum, channelId, cacheLimit); return { action: 'ignored', reason: 'forum-not-monitored' }; }
    lruSet(threadForum, channelId, forum, cacheLimit);
    if (message.webhook_id) return { action: 'ignored', reason: 'webhook-author' };
    const authorId = String(message.author?.id ?? '');
    let threadOwnerId = String(channel.owner_id ?? '');
    let starter = null;
    if (!threadOwnerId) { starter = await fetchStarterMessage(channelId); threadOwnerId = String(starter?.author?.id ?? ''); }
    if (!threadOwnerId || threadOwnerId !== authorId) return { action: 'ignored', reason: 'not-thread-author' };
    const applied = (Array.isArray(channel.applied_tags) ? channel.applied_tags : []).map(String);
    let availableTags = [];
    try { availableTags = await fetchAvailableTags(forum); }
    catch (e) { logger.warn('tags.metadata-failed', { channelId: forum.id, threadId: channelId, action: 'skip', message: summarizeError(e) }); return { action: 'ignored', reason: 'tags-metadata-failed' }; }
    const pendingId = pickTags({ wantedNames: [pendingTag], availableTags })[0]?.id ?? null;
    if (!pendingId || !applied.includes(pendingId)) return { action: 'ignored', reason: 'no-pending-tag' };
    const decision = decideFollowUpReply({ messageId: String(message.id), threadId: channelId });
    if (!decision.ok) { logger.info('feedback.skipped', { channelId, threadId: channelId, action: decision.reason }); return { action: 'skipped', reason: decision.reason }; }
    if (!starter) starter = await fetchStarterMessage(channelId);
    const fallbackBody = stripMentions(starter?.content ?? '');
    let history = { body: fallbackBody, count: 0, degraded: false };
    try {
      const h = composeAuthorHistory(await rest.getMessages(channelId, { limit: FOLLOW_UP_HISTORY.fetchLimit }), threadOwnerId);
      if (h.count) history = { body: h.body, count: h.count, degraded: false };
    } catch (e) {
      logger.warn('followup.history-failed', { channelId, threadId: channelId, action: 'fallback-starter', message: summarizeError(e) });
      history.degraded = true;
    }
    logger.info('followup.context', { channelId, threadId: channelId, action: history.degraded ? 'fallback-starter' : 'assemble', message: `authorMessages=${history.count} chars=${history.body.length}` });
    let result;
    try {
      result = await askModel({ forum, title: typeof channel.name === 'string' ? channel.name : null, body: history.body, authorName: message.author?.username ?? null, followUp: stripMentions(message.content) });
    } catch (error) {
      return degrade({ triggerMessageId: String(message.id), bucketId: channelId, replyChannelId: channelId, threadId: channelId, forum, appliedTags: applied, error });
    }
    const format = formatFor(forum);
    const missing = missingFor(result, format);
    const signature = signatureOf(missing);
    const previous = lruGet(lastMissingByThread, channelId);
    if (missing.length > 0 && previous !== undefined && previous === signature) {
      rememberMissing(channelId, missing);
      logger.info('followup.unchanged', { channelId, threadId: channelId, action: 'skip', message: signature });
      return { action: 'skipped', reason: 'missing-unchanged', missing };
    }
    const escalate = escalationFor({ result, missing, channelId, threadId: channelId });
    const owner = escalate ? await ensureOwnerId() : null;
    const content = missing.length > 0 ? composeAskReply({ missing, format, ownerId: owner }) : composeReply({ reply: result.reply, ownerId: owner });
    await rest.createMessage(channelId, buildMessagePayload({ content, referenceId: String(message.id), ownerId: owner }));
    await safeRecordState(String(message.id), channelId);
    rememberMissing(channelId, missing);
    let tags = { added: [], removed: [] };
    if (missing.length === 0) tags = await applyTags({ threadId: channelId, forum, escalate, pending: false, currentApplied: applied });
    else logger.info('tags.kept', { channelId, threadId: channelId, action: 'pending', message: signature });
    const action = missing.length > 0 ? 'ask' : (escalate ? 'escalate' : 'reply');
    logger.info('feedback.followup', { channelId, threadId: channelId, action, missing: missing.length });
    return { action, result, missing, tags };
  }

  const handleThreadReply = (message, channelId) => withThreadLock(channelId, () => handleThreadReplyUnlocked(message, channelId));

  async function handleMessageCreate(message) {
    if (!message || typeof message !== 'object') return { action: 'ignored', reason: 'bad-payload' };
    if (!message.author || message.author.bot) return { action: 'ignored', reason: 'bot-author' };
    const authorId = String(message.author.id ?? '');
    if (!authorId || authorId === botUserId()) return { action: 'ignored', reason: 'self-author' };
    const channelId = String(message.channel_id ?? '');
    if (!channelId) return { action: 'ignored', reason: 'channel-missing' };
    const mentioned = isBotMentioned(message.content, botUserId()) || (Array.isArray(message.mentions) && message.mentions.some((u) => String(u?.id ?? '') === botUserId()));
    const body = stripMentions(message.content);
    if (mentioned && body === '') {
      logger.info('feedback.ignored', { channelId, threadId: channelId, action: 'ignore', message: 'mention-without-content' });
      return { action: 'ignored', reason: 'mention-without-content' };
    }
    return withThreadLock(channelId, async () => {
      const referenceId = String(message.id);
      if (mentioned) {
        const forum = await resolveForumForChannel(channelId);
        let appliedTags = null;
        if (forum) {
          try { const ch = await rest.getChannel(channelId); appliedTags = Array.isArray(ch?.applied_tags) ? ch.applied_tags.map(String) : null; }
          catch (e) { logger.warn('channel.lookup-failed', { channelId, action: 'skip', message: summarizeError(e) }); }
        }
        return processPost({ triggerMessageId: referenceId, bucketId: channelId, replyChannelId: channelId, threadId: forum ? channelId : null, forum, appliedTags, referenceId, title: null, body, authorName: message.author.username ?? null });
      }
      if (!textChannelIds.has(channelId)) {
        return knownNonForum.has(channelId) ? { action: 'ignored', reason: 'channel-not-monitored' } : handleThreadReplyUnlocked(message, channelId);
      }
      if (!(await isFirstMessageOfChannel(message))) return { action: 'ignored', reason: 'not-first-message' };
      return processPost({ triggerMessageId: referenceId, bucketId: channelId, replyChannelId: channelId, threadId: null, forum: null, appliedTags: null, referenceId, title: null, body, authorName: message.author.username ?? null });
    });
  }

  const handleDispatch = async (type, data) => (type === 'THREAD_CREATE' ? handleThreadCreate(data) : (type === 'MESSAGE_CREATE' ? handleMessageCreate(data) : { action: 'ignored', reason: 'unhandled-type' }));

  return {
    handleThreadCreate, handleMessageCreate, handleThreadReply, handleDispatch, ensureOwnerId, applyTags,
    _caches: { threadForum, knownNonForum, channelsWithHistory, lastMissingByThread },
  };
}
