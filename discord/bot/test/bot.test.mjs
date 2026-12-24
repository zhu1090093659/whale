// 单元测试：模型 JSON 解析与重试、状态限流、标签交集、Gateway 状态机、CLI 自检。
import test from 'node:test';
import assert from 'node:assert/strict';
import path from 'node:path';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';

import { createModelClient, extractJson, parseModelResult, truncateReply, ModelError } from '../lib/model.mjs';
import { decideReply, recordReply, emptyState, normalizeState, StateStore, DEFAULT_LIMITS } from '../lib/state.mjs';
import { OP, RECONNECT, RestError, backoffDelay, createRestClient } from '../lib/gateway.mjs';
import {
  createBot, pickTags, composeReply, composeAskReply, composeAskLines, composeAuthorHistory, buildMessagePayload,
  isBotMentioned, FALLBACK_REPLY, buildSystemPrompt, buildUserPrompt, resolvePostFormats, requiredKeysOf,
  DEFAULT_POST_FORMATS, DEFAULT_PENDING_TAG, buildTagPlan, resolveEscalate,
} from '../lib/feedback.mjs';
import { runSelfcheck, createLogger, redact, describeError, loadStructure, resolveChannels, resolveChannelsOnStartup, isTransientStartupFailure, DEFAULT_STRUCTURE } from '../index.mjs';
import {
  FENCE, SILENT, DEFAULT_TAGS, jsonResponse, rateLimitResponse, completion, fakeModel, createFakeRest,
  makeBotConfig, createFakeStore, captureLogger, mkMsg, mkThread, mkGw, createTagHarness, createFollowUpHarness,
} from './helpers.mjs';

const INDEX = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..', 'index.mjs');
const authorReply = (content, authorId = 'user-1') => mkMsg('m-1', 'thread-1', content, authorId);
const threadMessage = (id, content, authorId = 'user-1', bot = false) => ({ id, content, author: { id: authorId, username: authorId === 'user-1' ? 'alice' : 'bob', bot } });
const bodyOf = (prompt) => prompt.slice(prompt.indexOf('Body: ') + 6).split('\nAuthor follow-up')[0];
const fetchFailed = (code) => Object.assign(new TypeError('fetch failed'), { cause: { code } });
const withTempDir = async (prefix, fn) => {
  const dir = mkdtempSync(path.join(tmpdir(), prefix));
  try { return await fn(dir); } finally { rmSync(dir, { recursive: true, force: true }); }
};

test('JSON 提取：代码块、裸 JSON、夹杂闲聊都能解析', () => {
  assert.deepEqual(extractJson(`好的：\n${FENCE}json\n{"category":"bug","reply":"看日志"}\n${FENCE}\n完。`), { category: 'bug', reply: '看日志' });
  assert.deepEqual(extractJson('{"category":"help","reply":"先重启"}'), { category: 'help', reply: '先重启' });
  assert.deepEqual(extractJson('前言 {"a":1} 后语'), { a: 1 });
  assert.deepEqual(extractJson('{"a":"含 } 的字符串"}'), { a: '含 } 的字符串' });
});

test('非法 JSON 兜底：返回 null，不抛异常', () => {
  for (const s of ['这不是 JSON', '', null, '{"category":"bug",', '[1,2,3]']) assert.equal(extractJson(s), null);
  assert.equal(parseModelResult('不是 JSON'), null);
  assert.equal(parseModelResult('{"category":"bug"}'), null);
});

test('模型结果归一化：非法枚举回落到 other/medium', () => {
  const p = parseModelResult('{"category":"weird","severity":"extreme","escalate":"yes","reply":"  请补充版本号  "}');
  assert.deepEqual({ c: p.category, s: p.severity, e: p.escalate, r: p.reply, m: p.missing_info }, { c: 'other', s: 'medium', e: false, r: '请补充版本号', m: [] });
});

test('空 content 升级到 2000 tokens 重试，reasoning 不当正文', async () => {
  const calls = [], sleeps = [];
  const client = createModelClient({
    baseUrl: 'http://127.0.0.1:3425/', model: 'test-model', logger: SILENT, sleep: async (ms) => sleeps.push(ms),
    fetchImpl: async (url, init) => {
      calls.push({ url, body: JSON.parse(init.body) });
      return calls.length === 1
        ? jsonResponse({ choices: [{ message: { content: '', reasoning: '{"category":"bug","reply":"猜的"}' } }] })
        : completion('{"category":"bug","severity":"high","escalate":false,"reply":"请补充复现步骤","missing_info":["设备型号"]}');
    },
  });
  const answer = await client.complete({ system: 'sys', user: 'user' });
  assert.equal(client.endpoint, 'http://127.0.0.1:3425/v1/chat/completions');
  assert.deepEqual(calls.map((c) => c.body.max_tokens), [1200, 2000]);
  assert.equal(calls[0].body.model, 'test-model');
  assert.equal(calls[0].body.stream, false);
  assert.equal(answer.result.reply, '请补充复现步骤');
  assert.equal(answer.upgrades, 1);
  assert.deepEqual(sleeps, []);
});

test('两次都拿不到合法 JSON 时抛 ModelError', async () => {
  let calls = 0;
  const client = createModelClient({ logger: SILENT, sleep: async () => {}, fetchImpl: async () => (++calls === 1 ? completion('') : completion('抱歉我无法回答')) });
  await assert.rejects(() => client.complete({ system: 's', user: 'u' }), ModelError);
  assert.equal(calls, 2);
});

test('429 读取 retry_after 等待后重试一次', async () => {
  let calls = 0;
  const sleeps = [];
  const client = createModelClient({ logger: SILENT, sleep: async (ms) => sleeps.push(ms), fetchImpl: async () => (++calls === 1 ? rateLimitResponse(0.5) : completion('{"category":"help","reply":"已修复"}')) });
  const answer = await client.complete({ system: 's', user: 'u' });
  assert.equal(calls, 2); assert.deepEqual(sleeps, [500]); assert.equal(answer.result.category, 'help');
});

test('连续 429 只请求两次就抛错', async () => {
  let calls = 0;
  const client = createModelClient({ logger: SILENT, sleep: async () => {}, fetchImpl: async () => { calls += 1; return rateLimitResponse(1); } });
  await assert.rejects(() => client.complete({ system: 's', user: 'u' }), /限流/);
  assert.equal(calls, 2);
});

test('REST 429 读 retry_after 后重试一次', async () => {
  let calls = 0;
  const sleeps = [];
  const rest = createRestClient({ token: 'dummy-token', logger: SILENT, sleep: async (ms) => sleeps.push(ms), fetchImpl: async () => (++calls === 1 ? rateLimitResponse(0.2) : jsonResponse([{ id: '1', name: 'bug-reports', type: 15 }])) });
  const channels = await rest.getGuildChannels('guild-1');
  assert.equal(calls, 2); assert.deepEqual(sleeps, [200]); assert.equal(channels[0].name, 'bug-reports');
});

test('去重：同一 message id 只处理一次', () => {
  assert.equal(decideReply({ state: emptyState(), messageId: 'm1', threadId: 't1', now: 0 }).ok, true);
  const state = recordReply({ state: emptyState(), messageId: 'm1', threadId: 't1', now: 0 });
  const again = decideReply({ state, messageId: 'm1', threadId: 't1', now: 20 * 60 * 1000 });
  assert.equal(again.ok, false); assert.equal(again.reason, 'duplicate-message');
});

test('同一帖自动回复上限 3 次', () => {
  let state = emptyState();
  assert.equal(DEFAULT_LIMITS.maxAutoRepliesPerThread, 3);
  for (let i = 0; i < 3; i += 1) {
    assert.equal(decideReply({ state, messageId: 'm' + i, threadId: 't1', now: i * 20 * 60 * 1000 }).ok, true);
    state = recordReply({ state, messageId: 'm' + i, threadId: 't1', now: i * 20 * 60 * 1000 });
  }
  const blocked = decideReply({ state, messageId: 'm9', threadId: 't1', now: 90 * 60 * 1000 });
  assert.equal(blocked.ok, false); assert.equal(blocked.reason, 'thread-limit'); assert.equal(state.threads.t1.count, 3);
});

test('同一帖两次自动回复最小间隔 10 分钟', () => {
  const state = recordReply({ state: emptyState(), messageId: 'a', threadId: 't2', now: 1000 });
  assert.equal(DEFAULT_LIMITS.minIntervalMs, 600000);
  const early = decideReply({ state, messageId: 'b', threadId: 't2', now: 1000 + 9 * 60 * 1000 });
  assert.equal(early.ok, false); assert.equal(early.reason, 'thread-cooldown'); assert.equal(early.waitMs, 60000);
  assert.equal(decideReply({ state, messageId: 'b', threadId: 't2', now: 1000 + 10 * 60 * 1000 }).ok, true);
});

test('状态文件损坏时重建且不抛异常', () => withTempDir('whale-bot-state-', async (dir) => {
  const file = path.join(dir, 'state.json');
  writeFileSync(file, '{ 这不是合法 JSON', 'utf8');
  const store = new StateStore({ file });
  assert.deepEqual((await store.load()).processedMessageIds, []);
  assert.equal(store.recovered, true);
  await store.record({ messageId: 'm1', threadId: 't1', now: 5000 });
  const reloaded = new StateStore({ file });
  await reloaded.load();
  assert.equal(reloaded.decide({ messageId: 'm1', threadId: 't1', now: 6000 }).reason, 'duplicate-message');
  assert.equal(reloaded.decide({ messageId: 'm2', threadId: 't1', now: 5000 + 600000 }).ok, true);
}));

test('状态文件缺失按空状态处理，不标记为损坏', () => withTempDir('whale-bot-empty-', async (dir) => {
  const store = new StateStore({ file: path.join(dir, 'state.json') });
  assert.deepEqual((await store.load()).processedMessageIds, []);
  assert.equal(store.recovered, false);
  assert.deepEqual(normalizeState('坏数据'), emptyState());
  assert.deepEqual(normalizeState({ threads: [] }).threads, {});
}));

test('标签交集：只用 available_tags 里真实存在的名字', () => {
  const avail = [{ id: '1', name: 'Pending' }, { id: '2', name: 'AI replied' }, { id: '5', name: 'Needs human' }];
  assert.deepEqual(pickTags({ wantedNames: ['AI replied', 'Needs human', 'Planned'], availableTags: avail }), [{ id: '2', name: 'AI replied' }, { id: '5', name: 'Needs human' }]);
  assert.deepEqual(pickTags({ wantedNames: ['AI replied'], availableTags: [{ id: '9', name: 'Planned' }] }), []);
  assert.deepEqual(pickTags({ wantedNames: [], availableTags: avail }), []);
  assert.deepEqual(pickTags({ wantedNames: [' AI replied '], availableTags: avail }), [{ id: '2', name: 'AI replied' }]);
});

test('回帖截断不超过 1600 字并保留结尾', () => {
  const cut = truncateReply('开头说明' + '很长的正文'.repeat(400) + '【结尾结论】', 1600);
  assert.ok(cut.length <= 1600 && cut.endsWith('【结尾结论】') && cut.startsWith('开头说明'));
  assert.equal(truncateReply('短回复', 1600), '短回复');
});

test('escalate 时前置 owner mention 且总长受限', () => {
  const content = composeReply({ reply: '很长的正文'.repeat(500), ownerId: 'owner-1' });
  assert.ok(content.startsWith('<@owner-1> ') && content.length <= 1600);
  const payload = buildMessagePayload({ content: '正常回复', referenceId: 'msg-9', ownerId: 'owner-1' });
  assert.deepEqual(payload.allowed_mentions, { parse: [], users: ['owner-1'] });
  assert.equal(payload.message_reference.message_id, 'msg-9');
  assert.equal(isBotMentioned('<@!123> 你好', '123'), true);
  assert.equal(isBotMentioned('你好', '123'), false);
});

const forumCases = [
  ['论坛帖触发：模型回复、回帖、打 ack 标签', { name: 'bug-reports', id: 'forum-1', tags: ['Pending', 'AI replied', 'Needs human'] }, 'thread-1', '启动闪退', [{ id: 'a', name: 'AI replied' }, { id: 'b', name: 'Needs human' }], { category: 'bug', severity: 'high', escalate: false, fields: { device_os: 'iPhone 17' }, missing: [], reply: '先升级到最新版本再试' }, 'reply', '先升级到最新版本再试', ['a'], null],
  ['escalate 走 mention + 双标签', { name: 'help', id: 'forum-2', tags: ['Pending', 'AI replied', 'Needs human'] }, 'thread-2', '账号问题', [{ id: 'a', name: 'AI replied' }, { id: 'b', name: 'Needs human' }], { category: 'help', severity: 'high', escalate: true, reply: '已记录，稍后人工跟进', missing_info: [] }, 'escalate', '<@owner-1> 已记录，稍后人工跟进', ['a', 'b'], { parse: [], users: ['owner-1'] }],
  ['标签不存在时跳过并继续，不影响回帖', { name: 'feature-requests', id: 'forum-3', tags: ['Evaluating', 'Planned', 'Implemented', 'Not planned'] }, 'thread-3', '导出功能', [{ id: 'p', name: 'Planned' }], { category: 'feature', severity: 'low', escalate: false, reply: '已收录，谢谢建议', missing_info: [] }, 'reply', '已收录，谢谢建议', null, null],
];
for (const [title, forum, tid, name, avail, modelRes, expAction, expContent, expTags, expMentions] of forumCases) {
  test(title, async () => {
    const { rest, calls } = createFakeRest({
      getMessage: async () => ({ id: tid, content: name, author: { id: 'user-1', username: 'alice', bot: false } }),
      getChannel: async () => ({ id: forum.id, type: 15, available_tags: avail }),
    });
    const store = createFakeStore();
    const bot = createBot({ config: makeBotConfig({ forums: [forum] }), rest, store, model: fakeModel(modelRes), logger: SILENT, now: () => 1000 });
    const outcome = await bot.handleThreadCreate(mkThread(tid, forum.id, name));
    assert.equal(outcome.action, expAction);
    const posted = calls.find((c) => c.name === 'createMessage');
    assert.equal(posted.args[0], tid);
    assert.equal(posted.args[1].content, expContent);
    if (expMentions) assert.deepEqual(posted.args[1].allowed_mentions, expMentions);
    const edited = calls.find((c) => c.name === 'editChannel');
    if (expTags) { assert.equal(edited.args[0], tid); assert.deepEqual(edited.args[1].applied_tags, expTags); }
    else assert.equal(edited, undefined);
    assert.equal(store.state.threads[tid].count, 1);
  });
}

test('降级：模型连续失败发固定话术、打需人工、报 bot-ops', async () => {
  const { rest, calls } = createFakeRest({
    getMessage: async () => ({ id: 'thread-4', content: '闪退', author: { id: 'user-4', username: 'dave', bot: false } }),
    getChannel: async () => ({ id: 'forum-1', type: 15, available_tags: [{ id: 'a', name: 'AI replied' }, { id: 'b', name: 'Needs human' }] }),
  });
  const store = createFakeStore();
  const bot = createBot({ config: makeBotConfig({ forums: [{ name: 'bug-reports', id: 'forum-1', tags: ['AI replied', 'Needs human'] }] }), rest, store, model: fakeModel(new ModelError('模型输出不可用：模型返回内容为空')), logger: SILENT, now: () => 4000 });
  assert.equal((await bot.handleThreadCreate(mkThread('thread-4', 'forum-1', '闪退'))).action, 'degraded');
  const posts = calls.filter((c) => c.name === 'createMessage');
  assert.equal(posts.find((c) => c.args[0] === 'thread-4').args[1].content, '<@owner-1> ' + FALLBACK_REPLY);
  const ops = posts.find((c) => c.args[0] === 'ops-1');
  assert.match(ops.args[1].content, /\[degraded\].*thread-4/);
  assert.deepEqual(ops.args[1].allowed_mentions, { parse: [] });
  assert.deepEqual(calls.find((c) => c.name === 'editChannel').args[1].applied_tags, ['b']);
  assert.equal(store.state.threads['thread-4'].count, 1);
});

test('owner 查询失败后不记忆，下一个 escalate 会重试', async () => {
  let attempts = 0;
  const { rest, calls } = createFakeRest({
    getGuild: async () => { if (++attempts === 1) throw new Error('网络抖动'); return { id: 'guild-1', owner_id: 'owner-1' }; },
    getMessage: async (id) => ({ id, content: '账号被锁', author: { id: 'user-7', username: 'frank', bot: false } }),
    getChannel: async () => ({ id: 'forum-2', type: 15, available_tags: [{ id: 'b', name: 'Needs human' }] }),
  });
  const bot = createBot({ config: makeBotConfig({ forums: [{ name: 'help', id: 'forum-2', tags: ['AI replied', 'Needs human'] }] }), rest, store: createFakeStore(), model: fakeModel({ category: 'help', severity: 'high', escalate: true, reply: '已记录', missing_info: [] }), logger: SILENT, now: () => 8000 });
  await bot.handleThreadCreate(mkThread('thread-7', 'forum-2', '账号被锁'));
  await bot.handleThreadCreate(mkThread('thread-8', 'forum-2', '账号被锁'));
  assert.deepEqual(calls.filter((c) => c.name === 'createMessage').map((c) => c.args[1].content), ['已记录', '<@owner-1> 已记录']);
  assert.equal(attempts, 2);
});

test('文本频道：首条消息触发，非首条忽略；@ 机器人总是触发', async () => {
  const { rest, calls } = createFakeRest({
    getMessages: async (_cid, p) => (p.before ? [{ id: 'old-1' }] : []),
    getChannel: async (id) => ({ id, type: 0, guild_id: 'guild-1' }),
  });
  const bot = createBot({ config: makeBotConfig({ forums: [{ name: 'bug-reports', id: 'forum-1', tags: ['AI replied'] }], textChannelIds: ['general-1'] }), rest, store: createFakeStore(), model: fakeModel({ category: 'other', severity: 'low', escalate: false, reply: '收到', missing_info: [] }), logger: SILENT, now: () => 5000 });
  const notFirst = await bot.handleMessageCreate(mkMsg('msg-2', 'general-1', '大家好'));
  assert.equal(notFirst.action, 'ignored'); assert.equal(notFirst.reason, 'not-first-message');
  assert.equal(calls.filter((c) => c.name === 'getChannel').length, 0);
  assert.equal((await bot.handleMessageCreate(mkMsg('msg-3', 'general-1', '<@999> 帮我看看'))).action, 'reply');
  const posted = calls.find((c) => c.name === 'createMessage');
  assert.equal(posted.args[0], 'general-1'); assert.equal(posted.args[1].message_reference.message_id, 'msg-3');
  assert.equal((await bot.handleMessageCreate(mkMsg('msg-4', 'general-1', '<@999> hi', 'other-bot', true))).reason, 'bot-author');
});

test('论坛帖内的普通跟帖不插话，被 @ 才处理', async () => {
  const { rest, calls } = createFakeRest({ getChannel: async (id) => ({ id, type: 11, parent_id: 'forum-2' }) });
  const bot = createBot({ config: makeBotConfig({ forums: [{ name: 'help', id: 'forum-2', tags: ['AI replied'] }] }), rest, store: createFakeStore(), model: fakeModel({ category: 'help', severity: 'low', escalate: false, reply: '再看一下', missing_info: [] }), logger: SILENT, now: () => 6000 });
  const plain = await bot.handleMessageCreate(mkMsg('msg-5', 'thread-9', '我也遇到了', 'user-2'));
  assert.equal(plain.action, 'ignored'); assert.equal(plain.reason, 'not-thread-author');
  assert.equal(calls.filter((c) => c.name === 'getChannel').length, 1);
  assert.equal(calls.filter((c) => c.name === 'createMessage').length, 0);
  assert.equal((await bot.handleMessageCreate(mkMsg('msg-6', 'thread-9', '<@999> 你怎么看', 'user-2'))).action, 'reply');
});

test('去重与冷却在业务层生效：重复消息不再回帖', async () => {
  const { rest, calls } = createFakeRest({
    getMessage: async () => ({ id: 'thread-5', content: '闪退', author: { id: 'user-5', username: 'erin', bot: false } }),
    getChannel: async () => ({ id: 'forum-1', type: 15, available_tags: [{ id: 'a', name: 'AI replied' }] }),
  });
  const bot = createBot({ config: makeBotConfig({ forums: [{ name: 'bug-reports', id: 'forum-1', tags: ['AI replied'] }] }), rest, store: createFakeStore(), model: fakeModel({ category: 'bug', severity: 'low', escalate: false, reply: '好的', missing_info: [] }), logger: SILENT, now: () => 7000 });
  assert.equal((await bot.handleThreadCreate(mkThread('thread-5', 'forum-1', '闪退'))).action, 'reply');
  const second = await bot.handleThreadCreate(mkThread('thread-5', 'forum-1', '闪退'));
  assert.equal(second.action, 'skipped'); assert.equal(second.reason, 'duplicate-message');
  assert.equal(calls.filter((c) => c.name === 'createMessage').length, 1);
});

test('Gateway：HELLO 后发 IDENTIFY，心跳带 seq', () => {
  const { client, kit, timers, dispatches } = mkGw({ logger: SILENT });
  client.connect();
  const s = kit.sockets.at(-1);
  assert.ok(s.url.startsWith('wss://'));
  s.receive({ op: OP.HELLO, d: { heartbeat_interval: 41250 } });
  assert.equal(s.sent[0].op, 2); assert.equal(s.sent[0].d.intents, 33281); assert.equal(s.sent[0].d.token, 'dummy-bot-token');
  assert.equal(s.sent.filter((f) => f.op === 2).length, 1);
  assert.equal(timers.fireInterval(), 41250);
  assert.deepEqual(s.lastSent, { op: 1, d: null });
  s.receive({ op: 0, t: 'MESSAGE_CREATE', s: 42, d: { id: 'm1', channel_id: 'c1' } });
  timers.fireInterval();
  assert.deepEqual(s.lastSent, { op: 1, d: 42 }); assert.ok(dispatches.includes('MESSAGE_CREATE'));
  s.receive({ op: OP.HEARTBEAT_ACK }); s.receive({ op: OP.HEARTBEAT });
  assert.deepEqual(s.lastSent, { op: 1, d: 42 });
  s.receive({ op: 0, t: 'READY', s: 43, d: { session_id: 'sess-1', user: { id: 'BOT' } } });
  assert.equal(client.ready, true); assert.equal(client.sessionId, 'sess-1');
});

test('Gateway：断线指数退避 1s→60s，8 次后 onFatal', () => {
  const { client, kit, timers, fatals } = mkGw({ logger: SILENT });
  client.connect();
  const delays = [];
  for (let i = 1; i <= 8; i += 1) { kit.sockets.at(-1).emit('close', { code: 4000 }); delays.push(timers.fireTimeout()); }
  assert.deepEqual(delays, [1000, 2000, 4000, 8000, 16000, 32000, 60000, 60000]);
  assert.deepEqual([1, 2, 3, 4, 5, 6, 7, 8].map((a) => backoffDelay(a)), delays);
  kit.sockets.at(-1).emit('close', { code: 4000 });
  assert.equal(fatals.length, 1); assert.match(fatals[0].message, /重连 8 次/);
  assert.equal(client.reconnectAttempts, 9); assert.equal(timers.pendingTimeouts().length, 0);
});

test('Gateway：op7 重连与 op9 无效会话都重新 identify', () => {
  const { client, kit, timers } = mkGw({ logger: SILENT });
  client.connect();
  const readyUp = (s, seq, sid) => { s.receive({ op: OP.HELLO, d: { heartbeat_interval: 41250 } }); s.receive({ op: 0, t: 'READY', s: seq, d: { session_id: sid, user: { id: 'BOT' } } }); };
  const s1 = kit.sockets.at(-1); readyUp(s1, 1, 'sess-1'); assert.equal(client.ready, true);
  s1.receive({ op: OP.RECONNECT }); assert.equal(client.ready, false); assert.equal(timers.fireTimeout(), 1000);
  const s2 = kit.sockets.at(-1); readyUp(s2, 2, 'sess-2'); assert.equal(s2.sent.filter((f) => f.op === 2).length, 1);
  s2.receive({ op: OP.INVALID_SESSION, d: false });
  assert.equal(client.seq, null); assert.equal(client.ready, false); assert.equal(timers.fireTimeout(), 1000);
  const s3 = kit.sockets.at(-1); s3.receive({ op: OP.HELLO, d: { heartbeat_interval: 41250 } });
  assert.equal(s3.sent.filter((f) => f.op === 2).length, 1);
});

test('日志：JSON 行含 ts/level/event/channelId/threadId/action 且不含令牌', () => {
  const lines = [];
  const logger = createLogger({ level: 'debug', secrets: ['super-secret-token'], stream: { write: (c) => lines.push(c) }, now: () => new Date('2026-01-01T00:00:00.000Z') });
  logger.info('feedback.replied', { channelId: 'c1', threadId: 't1', action: 'reply', message: '令牌 super-secret-token 泄露测试' });
  logger.debug('gateway.debug', {});
  assert.equal(lines.length, 2);
  const r = JSON.parse(lines[0]);
  assert.deepEqual({ ts: r.ts, level: r.level, event: r.event, channelId: r.channelId, threadId: r.threadId, action: r.action }, { ts: '2026-01-01T00:00:00.000Z', level: 'info', event: 'feedback.replied', channelId: 'c1', threadId: 't1', action: 'reply' });
  assert.equal(lines.join('').includes('super-secret-token'), false);
  assert.equal(redact('a super-secret-token b', ['super-secret-token']), 'a [redacted] b');
});

test('resolveChannels：按名字与类型解析出论坛与文本频道 id', async () => {
  const { rest } = createFakeRest({ getGuildChannels: async () => [{ id: 'c-general', name: 'general', type: 0 }, { id: 'c-ops', name: 'bot-ops', type: 0 }, { id: 'c-bug', name: 'bug-reports', type: 15 }, { id: 'c-help', name: 'help', type: 15 }, { id: 'c-cat', name: '反馈', type: 4 }] });
  const structure = { guildId: 'guild-1', categories: [{ name: '反馈', channels: [{ name: 'bug-reports', type: 'forum', tags: ['AI replied'] }, { name: 'help', type: 'forum', tags: ['AI replied'] }, { name: 'feature-requests', type: 'forum', tags: ['Evaluating'] }] }, { name: '社区', channels: [{ name: 'general', type: 'text' }, { name: 'bot-ops', type: 'text' }] }], ackTag: 'AI replied', escalationTag: 'Needs human', botOpsChannel: 'bot-ops' };
  const resolved = await resolveChannels({ rest, structure, guildId: 'guild-1' });
  assert.deepEqual(resolved.forums.map((f) => f.id), ['c-bug', 'c-help']);
  assert.deepEqual(resolved.textChannelIds, ['c-general']);
  assert.equal(resolved.botOpsChannelId, 'c-ops');
});

test('结构文件缺失时回落到内置默认值', async () => {
  const s = await loadStructure({ file: path.join(tmpdir(), `no-such-structure-${process.pid}.json`) });
  assert.deepEqual(s.categories.flatMap((c) => c.channels).filter((c) => c.type === 'forum').map((f) => f.name), ['bug-reports', 'feature-requests', 'help']);
  assert.equal(s.ackTag, 'AI replied'); assert.equal(s.escalationTag, 'Needs human');
});

test('selfcheck 不发起任何网络请求且全部通过', () => {
  const orig = globalThis.fetch;
  let touched = 0;
  globalThis.fetch = () => { touched += 1; throw new Error('selfcheck 不应发起网络请求'); };
  try {
    const report = runSelfcheck();
    assert.equal(report.failed, 0, JSON.stringify(report.checks.filter((c) => !c.ok)));
    assert.equal(report.ok, true); assert.ok(report.total >= 14); assert.equal(touched, 0);
  } finally { globalThis.fetch = orig; }
});

test('CLI：--selfcheck 退出码 0 且 stdout 有摘要行', () => {
  const r = spawnSync(process.execPath, [INDEX, '--selfcheck'], { env: { ...process.env, DISCORD_BOT_TOKEN: 'dummy' }, encoding: 'utf8', timeout: 60000 });
  assert.equal(r.status, 0, String(r.stderr));
  assert.match(r.stdout, /selfcheck ok checks=\d+\/\d+ failed=0/);
  assert.equal(r.stdout.includes('dummy'), false);
});

test('CLI：缺少 DISCORD_BOT_TOKEN 时中文报错并退出 1', () => {
  const env = { ...process.env }; delete env.DISCORD_BOT_TOKEN;
  const r = spawnSync(process.execPath, [INDEX, '--selfcheck'], { env, encoding: 'utf8', timeout: 60000 });
  assert.equal(r.status, 1); assert.match(r.stderr, /缺少环境变量 DISCORD_BOT_TOKEN/);
});

// ---- 发帖模板：字段抽取、追问话术、标签状态机、跟帖闭环 ----

for (const [title, key, checks, reqKeys, extra] of [
  ['bug 模板提示词包含「Steps to reproduce」与字段表三要素', 'bug', [/Steps to reproduce/, /- device_os \| Device \/ OS \| required \|/, /- evidence \| Screenshot or recording \| optional \|/, /never promise a fix timeframe/, /never guess facts the user did not state/, /fields carries only text that actually appears in the post/, /\[Steps to reproduce\]/], ['device_os', 'app_version', 'steps', 'expected_actual'], true],
  ['feature 模板提示词包含「Scenario」', 'feature', [/Scenario/, /- scenario \| Scenario \| required \|/, /\[Current workaround\]/], ['scenario', 'expectation', 'workaround'], false],
  ['help 模板提示词包含「Where you get stuck」', 'help', [/Where you get stuck/, /- blocker \| Where you get stuck \| required \|/, /\[Already tried\]/], ['goal', 'blocker', 'tried'], false],
]) {
  test(title, () => {
    const formats = resolvePostFormats({});
    const prompt = buildSystemPrompt({ format: formats[key] });
    for (const re of checks) assert.match(prompt, re);
    assert.deepEqual(requiredKeysOf(formats[key]), reqKeys);
    if (extra) {
      const user = buildUserPrompt({ forumName: 'bug-reports', title: 'App crashes on launch', body: 'It crashes as soon as I open it', format: formats.bug });
      assert.match(user, /Title: App crashes on launch/);
      assert.match(user, /Body: It crashes as soon as I open it/);
    }
  });
}

test('fields 与 missing 畸形输入：置空对象、按必填推导、去重', () => {
  const malformed = parseModelResult('{"reply":"请补充信息","fields":"不是对象","missing":"不是数组"}', { requiredKeys: ['steps', 'device_os'] });
  assert.deepEqual(malformed.fields, {}); assert.deepEqual(malformed.missing, ['steps', 'device_os']);
  const partial = parseModelResult('{"reply":"还差点","fields":{"steps":"1. 点开始"},"missing":null}', { requiredKeys: ['steps', 'device_os'] });
  assert.deepEqual(partial.fields, { steps: '1. 点开始' }); assert.deepEqual(partial.missing, ['device_os']);
  const declared = parseModelResult('{"reply":"嗯","missing":[" device_os ","device_os",""]}');
  assert.deepEqual(declared.missing, ['device_os']); assert.deepEqual(declared.fields, {});
  assert.equal(parseModelResult('{"fields":{},"missing":[]}'), null);
});

test('模型客户端：透传 requiredKeys，缺 missing 时按必填字段推导', async () => {
  const requests = [];
  const client = createModelClient({ model: 'test-model', logger: SILENT, sleep: async () => {}, fetchImpl: async (_e, init) => { requests.push(JSON.parse(init.body)); return completion('{"reply":"还缺版本号","fields":{"steps":"1. 点开始"}}'); } });
  const answer = await client.complete({ system: '系统', user: '用户', requiredKeys: ['steps', 'app_version'] });
  assert.equal(requests.length, 1); assert.equal(requests[0].messages[0].role, 'system');
  assert.deepEqual(answer.result.fields, { steps: '1. 点开始' }); assert.deepEqual(answer.result.missing, ['app_version']);
});

for (const [title, modelRes, avail, expAction, expTags, extraCheck] of [
  ['信息不全：missing 非空时只打待处理', { category: 'bug', severity: 'medium', escalate: false, fields: { device_os: 'iPhone 17' }, missing: ['steps', 'expected_actual'], reply: '还缺复现步骤与期望结果' }, DEFAULT_TAGS, 'reply', ['p'], ({ outcome, calls }) => { assert.deepEqual(outcome.missing, ['steps', 'expected_actual']); assert.equal(calls.filter((c) => c.name === 'createMessage').length, 1); }],
  ['信息齐全：missing 为空时打 AI已回复', { category: 'bug', severity: 'low', escalate: false, fields: { steps: '1. 点开始' }, missing: [], reply: '按版本 0.9.3 的已知问题处理即可' }, DEFAULT_TAGS, 'reply', ['a'], null],
  ['escalate 追加需人工，且只追加真实存在的标签', { category: 'bug', severity: 'high', escalate: true, missing: [], reply: '已记录，稍后人工跟进' }, [{ id: 'a', name: 'AI replied' }], 'escalate', ['a'], ({ logs }) => assert.ok(logs.some((r) => r.event === 'tags.skipped' && String(r.fields.message).includes('Needs human')))],
  ['信息不全：模型即使要求 escalate 也不 @ 人、不加需人工', { category: 'bug', severity: 'high', escalate: true, fields: { device_os: 'iPhone 17' }, missing: ['steps'], reply: '补一下复现步骤' }, DEFAULT_TAGS, 'reply', ['p'], ({ calls, logs }) => {
    const p = calls.find((c) => c.name === 'createMessage').args[1];
    assert.equal(p.content.includes('补一下复现步骤'), false); assert.equal(p.content.includes('<@owner-1>'), false);
    assert.deepEqual(p.allowed_mentions, { parse: [], users: [] });
    assert.ok(logs.some((r) => r.event === 'escalate.downgraded' && r.fields.message === 'missing-not-empty'));
  }],
  ['信息齐全：模型要求 escalate 才 @ 人并加需人工', { category: 'bug', severity: 'high', escalate: true, missing: [], reply: '已转人工' }, DEFAULT_TAGS, 'escalate', ['a', 'b'], ({ calls }) => {
    const p = calls.find((c) => c.name === 'createMessage').args[1];
    assert.equal(p.content, '<@owner-1> 已转人工'); assert.deepEqual(p.allowed_mentions, { parse: [], users: ['owner-1'] });
  }],
]) {
  test(title, async () => {
    const { bot, calls, logs } = createTagHarness({ model: fakeModel(modelRes), availableTags: avail });
    const outcome = await bot.handleThreadCreate(mkThread());
    assert.equal(outcome.action, expAction);
    assert.deepEqual(calls.filter((c) => c.name === 'editChannel')[0].args[1].applied_tags, expTags);
    if (extraCheck) extraCheck({ outcome, calls, logs });
  });
}

test('跟帖闭环：帖作者补信息后摘掉待处理、加上 AI已回复', async () => {
  const { bot, calls, state } = createFollowUpHarness({ model: fakeModel({ category: 'bug', severity: 'low', escalate: false, fields: { steps: '1. 打开 2. 点开始 3. 卡住' }, missing: [], reply: '把配对方式改成局域网再试一次' }) });
  const outcome = await bot.handleMessageCreate(authorReply('补充：1. 打开 App 2. 点开始 3. 卡住'));
  assert.equal(outcome.action, 'reply'); assert.deepEqual(outcome.missing, []);
  const posted = calls.filter((c) => c.name === 'createMessage');
  assert.equal(posted.length, 1); assert.equal(posted[0].args[0], 'thread-1');
  assert.equal(posted[0].args[1].content, '把配对方式改成局域网再试一次');
  assert.equal(posted[0].args[1].message_reference.message_id, 'm-1');
  assert.deepEqual(state.applied, ['a']);
});

test('跟帖闭环：补齐且 escalate 时同时摘待处理、加 AI已回复与需人工', async () => {
  const { bot, state } = createFollowUpHarness({ model: fakeModel({ category: 'bug', severity: 'high', escalate: true, missing: [], reply: '已升级给人工' }) });
  await bot.handleMessageCreate(authorReply('补全了：iPhone 17 / iOS 27.1，0.9.3，步骤见下'));
  assert.deepEqual(state.applied, ['a', 'b']);
});

test('论坛帖里被 @：信息补齐后同样摘掉待处理', async () => {
  const { bot, calls, logs, state } = createFollowUpHarness({ model: fakeModel({ category: 'bug', severity: 'low', escalate: false, fields: { steps: '1. 点开始' }, missing: [], reply: '换成本机 IP 再试' }) });
  const outcome = await bot.handleMessageCreate(mkMsg('msg-9', 'thread-1', '<@999> 补全了：iPhone 17 / iOS 27.1，0.9.3'));
  assert.equal(outcome.action, 'reply'); assert.deepEqual(state.applied, ['a']);
  assert.equal(calls.find((c) => c.name === 'createMessage').args[0], 'thread-1');
  assert.ok(logs.every((r) => r.level !== 'error'));
});

test('帖内纯 @：首帖字段齐全时既不追问也不加待处理，只记一行忽略日志', async () => {
  const model = fakeModel({ category: 'bug', severity: 'low', escalate: false, fields: {}, missing: ['device_os', 'app_version', 'steps'], reply: 'Please fill in the template' });
  const { bot, calls, logs, state } = createFollowUpHarness({ applied: ['a'], model });
  const outcome = await bot.handleMessageCreate(mkMsg('m-1', 'thread-1', '<@999>'));
  assert.equal(outcome.action, 'ignored'); assert.equal(outcome.reason, 'mention-without-content');
  assert.equal(model.calls.length, 0);
  for (const name of ['getMessage', 'createMessage', 'editChannel']) assert.equal(calls.filter((c) => c.name === name).length, 0);
  assert.deepEqual(state.applied, ['a']);
  const ignored = logs.filter((r) => r.event === 'feedback.ignored');
  assert.equal(ignored.length, 1); assert.equal(ignored[0].fields.message, 'mention-without-content');
});

test('新帖主路径仍是 10 分钟：61 秒时 @ 机器人被拦下、601 秒放行', async () => {
  const { bot, calls, state } = createFollowUpHarness({ applied: [], availableTags: DEFAULT_TAGS.slice(1), model: fakeModel({ category: 'bug', severity: 'low', escalate: false, missing: [], reply: '收到' }) });
  assert.equal((await bot.handleThreadCreate(mkThread('thread-9'))).action, 'reply');
  state.now = 1000 + 61 * 1000;
  const early = await bot.handleMessageCreate(mkMsg('m-2', 'thread-9', '<@999> 61 秒后再问'));
  assert.equal(early.action, 'skipped'); assert.equal(early.reason, 'thread-cooldown');
  assert.equal(calls.filter((c) => c.name === 'createMessage').length, 1);
  state.now = 1000 + 601 * 1000;
  assert.equal((await bot.handleMessageCreate(mkMsg('m-3', 'thread-9', '<@999> 十分钟后再问'))).action, 'reply');
  assert.equal(DEFAULT_LIMITS.minIntervalMs, 600000);
});

test('同一份编排：escalate 收窄与标签计划只有一套逻辑', () => {
  assert.deepEqual(resolveEscalate({ escalate: true, missing: ['steps'] }), { escalate: false, downgraded: true });
  assert.deepEqual(resolveEscalate({ escalate: true, missing: [] }), { escalate: true, downgraded: false });
  assert.deepEqual(resolveEscalate({ escalate: false, missing: ['steps'] }), { escalate: false, downgraded: false });
  const base = { ackTag: 'AI replied', escalationTag: 'Needs human', pendingTag: 'Pending' };
  assert.deepEqual(buildTagPlan({ ...base, pending: true }), { add: ['Pending'], remove: [] });
  assert.deepEqual(buildTagPlan({ ...base, pending: false, escalate: false }), { add: ['AI replied'], remove: ['Pending'] });
  assert.deepEqual(buildTagPlan({ ...base, pending: false, escalate: true }), { add: ['AI replied', 'Needs human'], remove: ['Pending'] });
});

for (const [title, opts, msg, expReason, extra] of [
  ['跟帖闭环：非作者跟帖不触发', {}, authorReply('我也遇到了', 'user-2'), 'not-thread-author', null],
  ['跟帖闭环：帖子没有待处理标签不触发', { applied: ['a'] }, authorReply('再补一句'), 'no-pending-tag', null],
  ['跟帖闭环：开关关掉后连元数据都不查', { followUpOnAuthorReply: false }, authorReply('补一句'), 'follow-up-disabled', (calls) => assert.equal(calls.filter((c) => c.name === 'getChannel').length, 0)],
]) {
  test(title, async () => {
    const { bot, calls } = createFollowUpHarness({ ...opts, model: fakeModel({ category: 'bug', severity: 'low', escalate: false, missing: [], reply: '不该出现' }) });
    const outcome = await bot.handleMessageCreate(msg);
    assert.equal(outcome.action, 'ignored'); assert.equal(outcome.reason, expReason);
    assert.equal(calls.filter((c) => c.name === 'createMessage').length, 0);
    if (extra) extra(calls);
  });
}

test('跟帖闭环：首轮回复后 41 秒的作者补帖会被评估，补齐后摘待处理打 AI已回复', async () => {
  const store = createFakeStore(recordReply({ state: emptyState(), messageId: 'thread-1', threadId: 'thread-1', now: 1000 }));
  const h = createFollowUpHarness({ store, model: fakeModel({ category: 'bug', severity: 'low', escalate: false, fields: { device_os: 'iPhone 17 / iOS 27.1', app_version: '0.9.3', steps: '1. 点开始测量', expected_actual: '期望进测量界面，实际退回首页' }, missing: [], reply: '换成本机 IP 再试' }) });
  h.state.now = 1000 + 41 * 1000;
  const outcome = await h.bot.handleMessageCreate(authorReply('设备 iPhone 17、iOS 27.1、Whale 0.9.3、点开始测量转圈十秒退回首页、期望进测量界面实际退回首页'));
  assert.equal(outcome.action, 'reply');
  assert.equal(h.logs.some((r) => r.event === 'feedback.skipped' && r.fields.action === 'thread-cooldown'), false);
  assert.equal(h.calls.filter((c) => c.name === 'createMessage').length, 1);
  assert.equal(h.calls.find((c) => c.name === 'createMessage').args[1].content, '换成本机 IP 再试');
  assert.deepEqual(h.state.applied, ['a']);
  assert.equal(store.state.threads['thread-1'].count, 2);
  assert.equal(DEFAULT_LIMITS.minIntervalMs, 600000);
});

test('跟帖闭环：缺项未变化时不回帖、不消耗 3 次配额', async () => {
  const store = createFakeStore();
  const h = createFollowUpHarness({ store, model: fakeModel({ category: 'bug', severity: 'low', escalate: false, fields: { device_os: 'iPhone 17' }, missing: ['steps'], reply: '还缺复现步骤' }) });
  assert.equal((await h.bot.handleThreadCreate(mkThread('thread-1', 'forum-1', '启动闪退', ['p']))).action, 'reply');
  assert.equal(h.calls.filter((c) => c.name === 'createMessage').length, 1);
  h.state.now = 1000 + 11 * 1000;
  const outcome = await h.bot.handleMessageCreate(authorReply('我又来补一句，但没补步骤'));
  assert.equal(outcome.action, 'skipped'); assert.equal(outcome.reason, 'missing-unchanged');
  assert.equal(h.calls.filter((c) => c.name === 'createMessage').length, 1);
  assert.ok(h.logs.some((r) => r.event === 'followup.unchanged'));
  assert.equal(store.state.threads['thread-1'].count, 1);
  assert.deepEqual(h.state.applied, ['p']);
});

test('跟帖闭环：缺项集合变化时给出更聚焦的追问', async () => {
  const answers = [
    { category: 'bug', severity: 'low', escalate: false, fields: { device_os: 'iPhone 17' }, missing: ['steps', 'expected_actual'], reply: '缺复现步骤与期望结果' },
    { category: 'bug', severity: 'low', escalate: false, fields: { device_os: 'iPhone 17', steps: '1. 点开始' }, missing: ['expected_actual'], reply: '只缺期望结果与实际结果' },
  ];
  let idx = 0;
  const h = createFollowUpHarness({ model: { complete: async () => ({ result: answers[Math.min(idx++, answers.length - 1)], maxTokens: 1200, upgrades: 0 }) } });
  await h.bot.handleThreadCreate(mkThread('thread-1', 'forum-1', '启动闪退', ['p']));
  h.state.now = 1000 + 41 * 1000;
  const outcome = await h.bot.handleMessageCreate(authorReply('补了步骤：1. 点开始'));
  assert.equal(outcome.action, 'ask'); assert.deepEqual(outcome.missing, ['expected_actual']);
  const posted = h.calls.filter((c) => c.name === 'createMessage');
  assert.equal(posted.length, 2);
  assert.equal(posted[1].args[1].content.split(FENCE)[1].trim().split('\n').join('|'), '[Expected]|[Actual]');
  assert.equal(posted[1].args[1].content.includes('[Steps to reproduce]'), false);
  assert.deepEqual(h.state.applied, ['p']);
});

test('追问话术：missing 非空时正文正好一个代码块，块内含缺项字段名、块外没有 1. 开头行', async () => {
  const { bot, calls } = createTagHarness({ model: fakeModel({ category: 'bug', severity: 'medium', escalate: false, fields: {}, missing: ['device_os', 'app_version', 'steps', 'expected_actual'], reply: '[Device / OS]\n[Whale version]' }), availableTags: [{ id: 'p', name: 'Pending' }] });
  assert.equal((await bot.handleThreadCreate(mkThread('thread-1', 'forum-1', '用不了'))).action, 'reply');
  const content = calls.find((c) => c.name === 'createMessage').args[1].content;
  const blocks = content.split(FENCE);
  assert.equal(blocks.length, 3);
  assert.match(blocks[0], /^To pinpoint this I still need: Device \/ OS, Whale version, Steps to reproduce, Expected vs actual\nCopy the block below, fill it in, and reply here:\n$/);
  for (const name of ['Device / OS', 'Whale version', 'Steps to reproduce', 'Expected', 'Actual']) assert.ok(blocks[1].includes(`[${name}]`));
  assert.equal(blocks[1].includes('`'), false);
  assert.equal((blocks[0] + blocks[2]).split('\n').some((l) => /^\d+[.、]/.test(l)), false);
  assert.equal(content.includes('[Device / OS]\n[Whale version]\n[Expected]'), false);
});

test('追问话术：steps 缺失才带 1. 2. 3.，没有 format 时退化成【key】', () => {
  const f = resolvePostFormats({});
  assert.equal(composeAskReply({ format: f.bug, missing: ['steps'] }).split(FENCE)[1].trim().split('\n').join('|'), '[Steps to reproduce]|1.|2.|3.');
  const noSteps = composeAskReply({ format: f.bug, missing: ['expected_actual'] });
  assert.equal(noSteps.split(FENCE)[1].trim().split('\n').join('|'), '[Expected]|[Actual]');
  assert.equal(noSteps.includes('1.'), false);
  assert.deepEqual(composeAskLines({ format: f.help, missing: ['blocker'] }), ['[Where I get stuck]']);
  assert.deepEqual(composeAskLines({ format: f.help, missing: ['tried'] }), ['[Already tried]']);
  assert.deepEqual(composeAskLines({ missing: ['device_os'] }), ['[device_os]']);
  assert.deepEqual(composeAskLines({ format: f.feature, missing: [] }), []);
});

test('追问话术：模板里的反引号提前剔除，正文仍受 1600 字截断', () => {
  const dirty = composeAskReply({ format: { fields: [{ key: 'steps', name: 'Steps to reproduce' }], template: '[Steps to reproduce]\n```x\n1.\n2.' }, missing: ['steps'] });
  assert.equal(dirty.split(FENCE).length, 3);
  assert.equal(dirty.split(FENCE)[1].includes('`'), false);
  assert.ok(composeAskReply({ missing: ['甲'.repeat(2000)] }).length <= 1600);
});

test('跟帖闭环：3 次上限仍在，第 4 次直接跳过', async () => {
  let state = emptyState();
  for (let i = 0; i < DEFAULT_LIMITS.maxAutoRepliesPerThread; i += 1) state = recordReply({ state, messageId: 'old-' + i, threadId: 'thread-1', now: 1000 + i });
  const h = createFollowUpHarness({ store: createFakeStore(state), model: fakeModel({ category: 'bug', severity: 'low', escalate: false, missing: [], reply: '不该出现' }) });
  h.state.now = 1000 + 41 * 1000;
  const outcome = await h.bot.handleMessageCreate(authorReply('再补一句'));
  assert.equal(outcome.action, 'skipped'); assert.equal(outcome.reason, 'thread-limit');
  assert.equal(h.calls.filter((c) => c.name === 'createMessage').length, 0);
});

test('structure.json 带 postFormats、频道 format 与跟帖开关', async () => {
  const s = await loadStructure();
  assert.deepEqual(Object.keys(s.postFormats).sort(), ['bug', 'feature', 'help']);
  assert.equal(s.followUpOnAuthorReply, true);
  const forums = s.categories.flatMap((c) => c.channels).filter((c) => c.type === 'forum');
  assert.deepEqual(forums.map((f) => f.format), ['bug', 'feature', 'help']);
  assert.deepEqual(forums.map((f) => f.name), ['bug-reports', 'feature-requests', 'help']);
  assert.ok(forums.every((f) => typeof f.topic === 'string' && f.topic.length > 0 && f.topic.length <= 1024));
  assert.deepEqual(resolvePostFormats(s).bug.fields.map((f) => f.key), ['device_os', 'app_version', 'steps', 'expected_actual', 'evidence', 'frequency', 'pair_mode']);
});

test('内置兜底结构与 structure.json 逐字段一致：丢了文件也不换语义', async () => {
  const s = await loadStructure();
  const shapeOf = (src) => src.categories.map((c) => ({ name: c.name, existingId: c.existingId ?? null, channels: c.channels.map((ch) => ({ name: ch.name, type: ch.type, format: ch.format ?? null, topic: ch.topic ?? null, tags: ch.tags ?? null, existingId: ch.existingId ?? null })) }));
  assert.deepEqual(shapeOf(DEFAULT_STRUCTURE), shapeOf(s));
  for (const k of ['guildId', 'ackTag', 'escalationTag', 'botOpsChannel', 'followUpOnAuthorReply']) assert.equal(DEFAULT_STRUCTURE[k], s[k]);
  assert.deepEqual(DEFAULT_STRUCTURE.pruneEmptyCategories, s.pruneEmptyCategories);
  assert.deepEqual(resolvePostFormats({}), resolvePostFormats(s));
  assert.equal(s.pendingTag, undefined);
  assert.equal(DEFAULT_PENDING_TAG, 'Pending');
});

test('resolveChannels：论坛频道带出 format', async () => {
  const { rest } = createFakeRest({ getGuildChannels: async () => [{ id: 'c-bug', name: 'bug-reports', type: 15 }, { id: 'c-help', name: 'help', type: 15 }, { id: 'c-ops', name: 'bot-ops', type: 0 }] });
  const resolved = await resolveChannels({ rest, structure: { categories: [{ name: '反馈', channels: [{ name: 'bug-reports', type: 'forum', format: 'bug', tags: ['Pending'] }, { name: 'help', type: 'forum', tags: ['Pending'] }] }, { name: '社区', channels: [{ name: 'bot-ops', type: 'text' }] }], botOpsChannel: 'bot-ops' }, guildId: 'guild-1' });
  assert.deepEqual(resolved.forums.map((f) => f.format), ['bug', null]);
  assert.equal(resolved.botOpsChannelId, 'c-ops');
  assert.deepEqual(resolved.textChannelIds, []);
});

test('跟帖闭环：作者分几轮补的内容都进上下文，缺项才收敛得住', async () => {
  const model = fakeModel({ category: 'bug', severity: 'low', escalate: false, fields: { device_os: 'iPhone 17 / iOS 27.1', app_version: '0.9.3', steps: '1. 点开始测量', expected_actual: '期望进测量界面，实际退回首页' }, missing: [], reply: '按 0.9.3 的已知问题处理' });
  const h = createFollowUpHarness({
    model,
    historyMessages: [
      threadMessage('m-5', '以上信息够吗'), threadMessage('m-4', '点开始测量转圈十秒退回首页，期望进测量界面实际退回首页'),
      threadMessage('m-3', 'Whale 版本 0.9.3'), threadMessage('m-x', '机器人话术', '999', true),
      threadMessage('m-2', '设备 iPhone 17、iOS 27.1'), threadMessage('m-y', '别人插话', 'user-2'), threadMessage('m-1', '用不了'),
    ],
  });
  h.state.now = 1000 + 41 * 1000;
  const outcome = await h.bot.handleMessageCreate({ ...authorReply('以上信息够吗'), id: 'm-5' });
  assert.equal(outcome.action, 'reply'); assert.deepEqual(outcome.missing, []);
  const body = bodyOf(model.calls[0].user);
  assert.deepEqual(body.split('\n'), ['用不了', '设备 iPhone 17、iOS 27.1', 'Whale 版本 0.9.3', '点开始测量转圈十秒退回首页，期望进测量界面实际退回首页', '以上信息够吗']);
  assert.equal(body.includes('机器人话术'), false); assert.equal(body.includes('别人插话'), false);
  assert.equal(body.split('用不了').length - 1, 1);
  assert.ok(model.calls[0].user.includes('Author follow-up (thread reply): 以上信息够吗'));
});

test('跟帖闭环：拉历史失败时退回「首帖 + 当前这条」并记 warn', async () => {
  const model = fakeModel({ category: 'bug', severity: 'low', escalate: false, fields: { steps: '1. 点开始' }, missing: [], reply: '换成本机 IP 再试' });
  const h = createFollowUpHarness({ model, historyError: new Error('502 Bad Gateway') });
  h.state.now = 1000 + 41 * 1000;
  assert.equal((await h.bot.handleMessageCreate(authorReply('补了一句'))).action, 'reply');
  assert.deepEqual(h.calls.find((c) => c.name === 'getMessages').args[1], { limit: 50 });
  const warn = h.logs.find((r) => r.level === 'warn' && r.event === 'followup.history-failed');
  assert.ok(warn && warn.fields.action === 'fallback-starter');
  assert.ok(model.calls[0].user.includes('Body: 一打开就闪退') && model.calls[0].user.includes('Author follow-up (thread reply): 补了一句'));
});

test('跟帖闭环：上下文预算——最多 20 条、单条 800 字、合计超 4000 字丢最早', () => {
  const many = Array.from({ length: 25 }, (_, i) => threadMessage(String(100000 + i), `第${i + 1}条`)).reverse();
  const capped = composeAuthorHistory(many, 'user-1');
  assert.equal(capped.count, 20); assert.equal(capped.body.split('\n')[0], '第6条'); assert.equal(capped.body.split('\n').at(-1), '第25条');
  assert.equal(composeAuthorHistory([threadMessage('9', '乙'.repeat(2000))], 'user-1').body.length, 800);
  const budget = composeAuthorHistory(Array.from({ length: 8 }, (_, i) => threadMessage(String(200000 + i), `MARK${i + 1}${'甲'.repeat(700)}`)).reverse(), 'user-1');
  assert.ok(budget.body.length <= 4000 && !budget.body.includes('MARK1') && budget.body.includes('MARK8'));
  assert.deepEqual(composeAuthorHistory(many, ''), { body: '', count: 0 });
});

// ---- 启动路径与网关日志 ----

test('启动解析频道：网络错误退避重试，第三次成功且日志带 cause.code', async () => {
  const sleeps = [];
  const { logs, logger } = captureLogger();
  let calls = 0;
  const { rest } = createFakeRest({ getGuildChannels: async () => { if (++calls <= 2) throw fetchFailed('ECONNREFUSED'); return [{ id: 'c-bug', name: 'bug-reports', type: 15 }]; } });
  const channels = await resolveChannelsOnStartup({ rest, structure: DEFAULT_STRUCTURE, guildId: 'guild-1', logger, sleep: async (ms) => sleeps.push(ms) });
  assert.equal(calls, 3); assert.deepEqual(sleeps, [1000, 2000]);
  assert.deepEqual(channels.forums.map((f) => f.name), ['bug-reports']);
  const retries = logs.filter((r) => r.event === 'startup.retry');
  assert.equal(retries.length, 2); assert.deepEqual(retries.map((r) => r.fields.delayMs), [1000, 2000]);
  assert.ok(retries.every((r) => String(r.fields.message).includes('ECONNREFUSED')));
});

test('启动解析频道：RestError 401 是确定性失败，只调一次、不等待、直接上抛', async () => {
  const sleeps = [];
  const { logs, logger } = captureLogger();
  let calls = 0;
  const { rest } = createFakeRest({ getGuildChannels: async () => { calls += 1; throw new RestError('Discord 接口返回 HTTP 401', { status: 401, method: 'GET', path: '/guilds/guild-1/channels' }); } });
  await assert.rejects(() => resolveChannelsOnStartup({ rest, structure: DEFAULT_STRUCTURE, guildId: 'guild-1', logger, sleep: async (ms) => sleeps.push(ms) }), (e) => e instanceof RestError && e.status === 401);
  assert.equal(calls, 1); assert.deepEqual(sleeps, []); assert.equal(logs.filter((r) => r.event === 'startup.retry').length, 0);
});

test('启动解析频道：结构文件形状不对的 TypeError 也是确定性失败，不吃八段退避', async () => {
  const sleeps = [];
  const { logger } = captureLogger();
  const { rest, calls } = createFakeRest({ getGuildChannels: async () => { throw new TypeError("Cannot read properties of undefined (reading 'channels')"); } });
  await assert.rejects(() => resolveChannelsOnStartup({ rest, structure: DEFAULT_STRUCTURE, guildId: 'guild-1', logger, sleep: async (ms) => sleeps.push(ms) }), TypeError);
  assert.equal(calls.filter((c) => c.name === 'getGuildChannels').length, 1);
  assert.deepEqual(sleeps, []);
});

test('启动重试只认运输层失败：带 cause 的 fetch 失败与超时重试，其余一律上抛', () => {
  assert.equal(isTransientStartupFailure(fetchFailed('ECONNREFUSED')), true);
  assert.equal(isTransientStartupFailure(Object.assign(new Error('timeout'), { name: 'TimeoutError' })), true);
  assert.equal(isTransientStartupFailure(new RestError('HTTP 401', { status: 401 })), false);
  assert.equal(isTransientStartupFailure(new TypeError('bad shape')), false);
  assert.equal(isTransientStartupFailure(new Error('普通错误')), false);
});

test('启动失败日志带 cause.code：Node fetch 的 fetch failed 不再丢原因', () => {
  assert.equal(describeError(fetchFailed('ECONNREFUSED')), 'fetch failed (ECONNREFUSED)');
  assert.equal(describeError(fetchFailed('ENOTFOUND')), 'fetch failed (ENOTFOUND)');
  assert.equal(describeError(new Error('普通错误')), '普通错误');
  assert.equal(describeError(new RestError('Discord 接口返回 HTTP 401', { status: 401 })), 'Discord 接口返回 HTTP 401');
});

test('Gateway：socket-closed 记 reason/wasClean/livedMs 与是否到过 READY，socket-error 不再落恒空字段', () => {
  const { client, kit, timers, logs } = mkGw();
  client.connect();
  const s1 = kit.sockets.at(-1);
  s1.emit('error', { message: '' });
  const errLine = logs.find((r) => r.event === 'gateway.socket-error');
  assert.deepEqual(Object.keys(errLine.fields), ['action']); assert.equal(errLine.fields.action, 'observe');
  s1.receive({ op: OP.HELLO, d: { heartbeat_interval: 41250 } });
  s1.receive({ op: 0, t: 'READY', s: 1, d: { session_id: 'sess-1', user: { id: 'BOT' } } });
  s1.emit('close', { code: 4000, reason: 'no-ack', wasClean: false });
  const closed = logs.filter((r) => r.event === 'gateway.socket-closed').at(-1);
  assert.equal(closed.fields.code, 4000); assert.equal(closed.fields.reason, 'no-ack'); assert.equal(closed.fields.wasClean, false);
  assert.equal(closed.fields.ready, true); assert.ok(typeof closed.fields.livedMs === 'number' && closed.fields.livedMs >= 0);
  timers.fireTimeout();
  const s2 = kit.sockets.at(-1); assert.notEqual(s2, s1);
  s2.emit('close', { code: 1006, reason: '', wasClean: false });
  const closedPre = logs.filter((r) => r.event === 'gateway.socket-closed').at(-1);
  assert.equal(closedPre.fields.ready, false); assert.equal(closedPre.fields.reason, ''); assert.ok(closedPre.fields.livedMs >= 0);
});

test('Gateway：连续两个心跳周期没有任何入站帧按 no-ack 以 4000 断开重连（含 READY 前防僵尸挂起）', () => {
  const { client, kit, timers, logs } = mkGw();
  client.connect();
  const first = kit.sockets.at(-1);
  first.receive({ op: OP.HELLO, d: { heartbeat_interval: 41250 } });
  timers.fireInterval(); assert.equal(first.sent.filter((f) => f.op === OP.HEARTBEAT).length, 1);
  timers.fireInterval(); assert.deepEqual(first.closeArgs, [4000, 'no-ack']); assert.equal(timers.fireTimeout(), 1000);
  const s = kit.sockets.at(-1);
  s.receive({ op: OP.HELLO, d: { heartbeat_interval: 41250 } });
  s.receive({ op: 0, t: 'READY', s: 1, d: { session_id: 'sess-1', user: { id: 'BOT' } } });
  assert.equal(timers.pendingTimeouts().length, 0);
  timers.fireInterval(); assert.equal(timers.pendingTimeouts().length, 0);
  timers.fireInterval(); assert.equal(timers.pendingTimeouts().length, 1);
  const sched = logs.filter((r) => r.event === 'gateway.reconnect-scheduled').at(-1);
  assert.equal(sched.fields.reason, 'no-ack'); assert.equal(sched.fields.delayMs, 1000);
  assert.deepEqual(s.closeArgs, [4000, 'no-ack']);
  assert.equal(client.ready, false); assert.equal(client.seq, null); assert.equal(client.sessionId, null);
});

test('Gateway：每拍都有 ACK 或任意入站帧时连 10 拍不重连', () => {
  const { client, kit, timers, logs } = mkGw();
  client.connect();
  const s = kit.sockets.at(-1);
  s.receive({ op: OP.HELLO, d: { heartbeat_interval: 41250 } });
  s.receive({ op: 0, t: 'READY', s: 1, d: { session_id: 'sess-1', user: { id: 'BOT' } } });
  for (let tick = 1; tick <= 10; tick += 1) {
    timers.fireInterval();
    s.receive(tick % 2 === 0 ? { op: OP.DISPATCH, t: 'TYPING_START', s: tick, d: {} } : { op: OP.HEARTBEAT_ACK });
  }
  assert.equal(timers.pendingTimeouts().length, 0); assert.equal(s.closed, false); assert.equal(client.ready, true);
  assert.equal(s.sent.filter((f) => f.op === OP.HEARTBEAT).length, 10);
  assert.equal(logs.filter((r) => r.event === 'gateway.reconnect-scheduled').length, 0);
});

test('启动解析频道：连续 8 次网络错误才上抛，退避序列走到 60s 封顶', async () => {
  const sleeps = [];
  const { logs, logger } = captureLogger();
  let calls = 0;
  const { rest } = createFakeRest({ getGuildChannels: async () => { calls += 1; throw fetchFailed('ECONNREFUSED'); } });
  await assert.rejects(() => resolveChannelsOnStartup({ rest, structure: DEFAULT_STRUCTURE, guildId: 'guild-1', logger, sleep: async (ms) => sleeps.push(ms) }), (e) => e?.cause?.code === 'ECONNREFUSED');
  assert.equal(RECONNECT.maxAttempts, 8); assert.equal(calls, 8);
  assert.deepEqual(sleeps, [1000, 2000, 4000, 8000, 16000, 32000, 60000]);
  assert.equal(logs.filter((r) => r.event === 'startup.retry').length, 7);
});
