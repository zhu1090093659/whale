// 确定性种子属性测试与形式化反例回归：覆盖 PF-18、PF-20 与 CE-09/CE-10/CE-11/CE-21。
import test from 'node:test';
import assert from 'node:assert/strict';
import path from 'node:path';
import { mkdtempSync, readdirSync, readFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';

import { forall, forallAsync } from './prop.mjs';
import { SILENT, DEFAULT_TAGS, createSocketKit, createTimers, makeBotConfig, mkMsg } from './helpers.mjs';
import { GatewayClient, MIN_HEARTBEAT_INTERVAL_MS, OP, RECONNECT, RestError, backoffDelay } from '../lib/gateway.mjs';
import { extractJson, parseModelResult, truncateReply } from '../lib/model.mjs';
import { DEFAULT_LIMITS, StateStore } from '../lib/state.mjs';
import { DEFAULT_POST_FORMATS, MAX_FORUM_APPLIED_TAGS, composeAuthorHistory, createBot, mergeAppliedTags, stripMentions } from '../lib/feedback.mjs';
import { DEFAULT_STRUCTURE, describeError, isTransientStartupFailure, resolveChannelsOnStartup } from '../index.mjs';

const BUG_FORUM = { id: 'f1', name: 'bug-reports', tags: ['Pending', 'AI replied', 'Needs human'], format: 'bug' };
const makeForumRest = (overrides = {}) => ({
  getGuild: async () => ({ id: 'g1', owner_id: 'owner-1' }),
  getChannel: async (id) => (id === 'f1' ? { id: 'f1', type: 15, available_tags: DEFAULT_TAGS } : { id, type: 11, parent_id: 'f1', owner_id: 'u1', name: 'Bug', applied_tags: ['p'] }),
  getMessage: async (id) => ({ id, content: 'bug body', author: { id: 'u1', username: 'alice', bot: false } }),
  getMessages: async () => [{ id: '1', content: 'bug body', author: { id: 'u1', username: 'alice', bot: false } }],
  createMessage: async () => ({ id: 'r1' }),
  editChannel: async () => ({}),
  ...overrides,
});
const okStore = () => ({ state: { processedMessageIds: [], threads: {} }, decide: () => ({ ok: true }), record: async () => {} });

// ---- PF-18: 启动重试、backoffDelay、describeError、Gateway 状态机与 CE-11 (BOT-01) ----

test('PF-18：isTransientStartupFailure 严格区分运输层错误与确定性错误', () => {
  forall('PF-18/transient', {
    runs: 150,
    gen: (rng) => ({ kind: rng.pick(['rest', 'type-cause', 'type-bare', 'abort', 'timeout', 'plain']), status: rng.int(400, 599), code: rng.pick(['ECONNREFUSED', 'ENOTFOUND', 'ECONNRESET', 'ETIMEDOUT', 'EAI_AGAIN']) }),
  }, ({ kind, status, code }) => {
    const map = {
      rest: [new RestError('http', { status }), false],
      'type-cause': [Object.assign(new TypeError('fetch failed'), { cause: { code } }), true],
      'type-bare': [new TypeError('bad shape'), false],
      abort: [Object.assign(new Error('aborted'), { name: 'AbortError' }), true],
      timeout: [Object.assign(new Error('timed out'), { name: 'TimeoutError' }), true],
      plain: [new Error('ordinary'), false],
    };
    assert.equal(isTransientStartupFailure(map[kind][0]), map[kind][1]);
  });
});

test('PF-18：backoffDelay 单调非减、有界 [baseMs, maxMs] 且无 NaN/Infinity', () => {
  forall('PF-18/backoff', {
    runs: 200,
    gen: (rng) => { const baseMs = rng.int(1, 5000), maxMs = baseMs + rng.int(0, 120000), a1 = rng.int(-5, 40); return { baseMs, maxMs, a1, a2: a1 + rng.int(0, 40) }; },
  }, ({ baseMs, maxMs, a1, a2 }) => {
    const d1 = backoffDelay(a1, { baseMs, maxMs }), d2 = backoffDelay(a2, { baseMs, maxMs });
    assert.ok(Number.isFinite(d1) && Number.isFinite(d2) && d1 >= baseMs && d1 <= maxMs && d2 >= baseMs && d2 <= maxMs && d2 >= d1);
  });
});

test('PF-18：describeError 保留 cause.code 且不重复拼接', () => {
  forall('PF-18/describeError', {
    runs: 120,
    gen: (rng) => ({ msg: rng.string(1, 30), code: rng.pick(['ECONNREFUSED', 'ENOTFOUND', 'ECONNRESET', 'ETIMEDOUT', 'EPIPE']), alreadyHas: rng.bool() }),
  }, ({ msg, code, alreadyHas }) => {
    const message = alreadyHas ? `${msg} ${code}` : msg;
    const out = describeError(Object.assign(new TypeError(message), { cause: { code } }));
    assert.ok(out.includes(code));
    assert.equal(out, alreadyHas ? message : `${message} (${code})`);
  });
});

test('PF-18：resolveChannelsOnStartup 按退避重试瞬态故障、确定性故障零重试', async () => {
  await forallAsync('PF-18/startup-retry', {
    runs: 40,
    gen: (rng) => ({ transientFails: rng.int(0, 7), deterministic: rng.bool(0.3), code: rng.pick(['ECONNREFUSED', 'ENOTFOUND', 'ETIMEDOUT']) }),
  }, async ({ transientFails, deterministic, code }) => {
    let calls = 0;
    const sleeps = [];
    const rest = {
      getGuildChannels: async () => {
        calls += 1;
        if (deterministic) throw new RestError('401', { status: 401 });
        if (calls <= transientFails) throw Object.assign(new TypeError('fetch failed'), { cause: { code } });
        return [{ id: 'f1', name: 'bug-reports', type: 15 }];
      },
    };
    const run = () => resolveChannelsOnStartup({ rest, structure: DEFAULT_STRUCTURE, guildId: 'g1', sleep: async (ms) => sleeps.push(ms) });
    if (deterministic) {
      await assert.rejects(run, RestError);
      assert.equal(calls, 1);
      assert.deepEqual(sleeps, []);
    } else {
      const res = await run();
      assert.equal(calls, transientFails + 1);
      assert.deepEqual(sleeps, Array.from({ length: transientFails }, (_, i) => backoffDelay(i + 1)));
      assert.equal(res.forums[0].id, 'f1');
    }
  });
});

test('PF-18 / CE-11 (BOT-01)：陈旧 socket 关闭保护、重复 connect 关旧连接、握手看门狗、重连清空 seq 与心跳下限钳位', () => {
  forall('PF-18/CE-11', {
    runs: 80,
    gen: (rng) => ({
      seqBefore: rng.int(1, 50000),
      trigger: rng.pick(['op7', 'close', 'no-ack-pre-ready', 'handshake-timeout']),
      rawInterval: rng.pick([-500, 0, 1, 50, 999, 1000, 41250, Number.NaN, Number.POSITIVE_INFINITY]),
    }),
  }, ({ seqBefore, trigger, rawInterval }) => {
    const kit = createSocketKit(), timers = createTimers();
    const client = new GatewayClient({ token: 'tok', logger: SILENT, webSocketFactory: kit.factory, timers, handshakeTimeoutMs: 15000, minHeartbeatIntervalMs: MIN_HEARTBEAT_INTERVAL_MS });
    client.connect(); const s0 = kit.sockets.at(-1);
    client.connect(); const s1 = kit.sockets.at(-1);
    assert.equal(s0.closed, true); assert.notEqual(s0, s1);
    s0.emit('close', { code: 1006 }); assert.equal(client.reconnectAttempts, 0);
    if (trigger !== 'handshake-timeout') {
      s1.receive({ op: OP.HELLO, d: { heartbeat_interval: rawInterval } });
      assert.ok(timers.pendingIntervals().at(-1).ms >= MIN_HEARTBEAT_INTERVAL_MS);
    }
    if (trigger === 'handshake-timeout') {
      assert.equal(timers.fireTimeout(), 15000);
      assert.equal(s1.closed, true); assert.equal(client.seq, null); assert.equal(client.reconnectAttempts, 1);
    } else if (trigger === 'no-ack-pre-ready') {
      timers.fireInterval(); timers.fireInterval();
      assert.deepEqual(s1.closeArgs, [4000, 'no-ack']); assert.equal(client.seq, null); assert.equal(client.reconnectAttempts, 1);
    } else {
      s1.receive({ op: OP.DISPATCH, t: 'READY', s: seqBefore, d: { session_id: 'sess-x', user: { id: 'B' } } });
      assert.equal(client.seq, seqBefore); assert.equal(timers.pendingTimeouts().length, 0);
      if (trigger === 'op7') s1.receive({ op: OP.RECONNECT }); else s1.emit('close', { code: 1006 });
      assert.equal(client.seq, null); assert.equal(client.sessionId, null); assert.equal(client.ready, false);
      assert.equal(timers.fireTimeout(), RECONNECT.baseMs);
      const s2 = kit.sockets.at(-1);
      s2.receive({ op: OP.HELLO, d: { heartbeat_interval: 41250 } }); timers.fireInterval();
      assert.deepEqual(s2.sent.find((f) => f.op === OP.HEARTBEAT), { op: OP.HEARTBEAT, d: null });
    }
  });
});

// ---- PF-20: Mention 剥离、并发回复上限、并发落盘、畸形 JSON、CE-09/CE-10/CE-21 ----

test('PF-20：纯 @bot / 多 mention 组合剥离为空串且绝不触发追问循环', async () => {
  await forallAsync('PF-20/mentions', {
    runs: 80,
    gen: (rng) => '<@999>' + rng.array(() => rng.pick(['<@999>', '<@!999>', '<@12345>', '<@&888>', ' ', '\t', '\n']), 1, 8).join(''),
  }, async (content) => {
    assert.equal(stripMentions(content), '');
    let modelCalls = 0, posted = 0;
    const bot = createBot({
      config: makeBotConfig({ guildId: 'g1', forums: [BUG_FORUM] }),
      rest: makeForumRest({ createMessage: async () => { posted += 1; return { id: 'm' }; } }),
      model: { complete: async () => { modelCalls += 1; return { result: { reply: 'x', missing: [] } }; } },
      store: okStore(), logger: SILENT,
    });
    const out = await bot.handleMessageCreate(mkMsg('m1', 't1', content, 'u1'));
    assert.equal(out.action, 'ignored'); assert.equal(out.reason, 'mention-without-content');
    assert.equal(modelCalls, 0); assert.equal(posted, 0);
  });
});

test('PF-20 / CE-10 (BOT-02)：并发事件对同一线程串行化，绝不超 3 次上限且不重复回复；并发 StateStore.save 无 .tmp 冲突', async () => {
  const dir = mkdtempSync(path.join(tmpdir(), 'whale-prop-ce10-'));
  try {
    const file = path.join(dir, 'state.json');
    const store = new StateStore({ file, limits: { ...DEFAULT_LIMITS, minIntervalMs: 0 } });
    let replyCount = 0;
    const seenReplies = [];
    const bot = createBot({
      config: makeBotConfig({ guildId: 'g1', pendingTag: 'Pending', postFormats: DEFAULT_POST_FORMATS, forums: [BUG_FORUM] }),
      rest: makeForumRest({ createMessage: async (_ch, p) => { replyCount += 1; seenReplies.push(p.message_reference?.message_id ?? 'starter'); return { id: 'r-' + replyCount }; } }),
      model: { async complete() { await new Promise((r) => setTimeout(r, 8)); return { result: { category: 'bug', severity: 'medium', escalate: false, fields: {}, missing: ['steps'], reply: 'need steps' }, maxTokens: 1200, upgrades: 0 }; } },
      store, logger: SILENT, now: () => 100000,
    });
    await Promise.all([
      bot.handleDispatch('THREAD_CREATE', { id: 'thread-1', type: 11, parent_id: 'f1', name: 'Crash', applied_tags: [] }),
      bot.handleDispatch('THREAD_CREATE', { id: 'thread-1', type: 11, parent_id: 'f1', name: 'Crash', applied_tags: [] }),
      ...Array.from({ length: 6 }, (_, i) => bot.handleDispatch('MESSAGE_CREATE', mkMsg('msg-' + i, 'thread-1', '<@999> extra detail ' + i, 'u1'))),
    ]);
    assert.ok(replyCount <= DEFAULT_LIMITS.maxAutoRepliesPerThread);
    assert.equal(replyCount, 3);
    assert.equal(new Set(seenReplies).size, seenReplies.length);

    await Promise.all(Array.from({ length: 20 }, (_, i) => store.record({ messageId: 'save-' + i, threadId: 't-save-' + i, now: 200000 + i })));
    assert.equal(JSON.parse(readFileSync(file, 'utf8')).version, 1);
    assert.equal(readdirSync(dir).filter((f) => f.endsWith('.tmp')).length, 0);
  } finally { rmSync(dir, { recursive: true, force: true }); }
});

test('PF-20：畸形 LLM JSON 容错、字段归一化与 truncateReply 上界', () => {
  const validCat = new Set(['bug', 'feature', 'help', 'other']), validSev = new Set(['low', 'medium', 'high']);
  forall('PF-20/malformed-json', {
    runs: 200,
    gen: (rng) => {
      const mode = rng.pick(['garbage', 'nested-braces', 'unclosed-then-valid', 'fenced', 'weird-fields', 'array']);
      if (mode === 'nested-braces') { const n = rng.int(1, 60); return { mode, text: '{'.repeat(n) + 'junk' + '}'.repeat(n) + ' {"reply":"ok","category":"bug"}', limit: rng.int(1, 300) }; }
      if (mode === 'unclosed-then-valid') return { mode, text: '{'.repeat(rng.int(1, 10)) + ' chatter {"reply":"found","category":"help"}', limit: rng.int(1, 300) };
      if (mode === 'fenced') return { mode, text: 'prefix ```json\n{"reply":"hi","category":"weird","severity":"bad","escalate":"yes"}\n``` suffix', limit: rng.int(1, 300) };
      if (mode === 'weird-fields') return { mode, text: JSON.stringify({ reply: rng.string(1, 400), category: rng.string(0, 8), severity: rng.string(0, 8), escalate: rng.pick([true, false, 'true', 1, null]), fields: rng.pick([null, 42, [], { a: 1 }]), missing: rng.pick([null, 'bad', ['steps', 'steps', '']]) }), limit: rng.int(1, 200) };
      if (mode === 'array') return { mode, text: '[1,2,3]', limit: rng.int(1, 100) };
      return { mode, text: rng.string(0, 120, '{}[]"\\:,a1 \n`'), limit: rng.int(1, 200) };
    },
  }, ({ mode, text, limit }) => {
    const ex = extractJson(text);
    assert.ok(ex === null || (typeof ex === 'object' && !Array.isArray(ex)));
    if (mode === 'nested-braces' || mode === 'unclosed-then-valid') assert.ok(ex !== null && typeof ex.reply === 'string');
    if (mode === 'array') assert.equal(ex, null);
    const p = parseModelResult(text, { requiredKeys: ['steps'] });
    if (p !== null) {
      assert.ok(validCat.has(p.category) && validSev.has(p.severity) && typeof p.escalate === 'boolean' && Array.isArray(p.missing));
      assert.ok(truncateReply(p.reply, limit).length <= Math.max(1, Math.trunc(limit)));
    }
  });
});

test('PF-20 / CE-09 (BOT-03)：即使 ownerId 已缓存，非升级跟帖回复的 allowed_mentions.users 必须恒为空数组', async () => {
  await forallAsync('PF-20/CE-09', {
    runs: 30,
    gen: (rng) => ({ cachedOwnerId: String(rng.int(100000, 999999)), hasMissing: rng.bool() }),
  }, async ({ cachedOwnerId, hasMissing }) => {
    const posted = [];
    const bot = createBot({
      config: makeBotConfig({ guildId: 'g1', ownerId: cachedOwnerId, pendingTag: 'Pending', postFormats: DEFAULT_POST_FORMATS, forums: [BUG_FORUM] }),
      rest: makeForumRest({ getGuild: async () => ({ id: 'g1', owner_id: cachedOwnerId }), createMessage: async (_ch, p) => { posted.push(p); return { id: 'r1' }; } }),
      model: { complete: async () => ({ result: { category: 'bug', severity: 'low', escalate: false, fields: {}, missing: hasMissing ? ['steps'] : [], reply: 'All good, try updating.' }, maxTokens: 1200, upgrades: 0 }) },
      store: okStore(), logger: SILENT,
    });
    await bot.handleThreadReply(mkMsg('m2', 't1', 'added details', 'u1'), 't1');
    assert.equal(posted.length, 1);
    assert.deepEqual(posted[0].allowed_mentions, { parse: [], users: [] });
    assert.equal(posted[0].content.includes(cachedOwnerId), false);
  });
});

test('PF-20 / CE-10 (BOT-04)：实时拉取合并保留版主标签、严格 <= 5 上限、Pending 与 AI replied 互斥且内存缓存有界', async () => {
  forall('PF-20/CE-10-merge', {
    runs: 200,
    gen: (rng) => {
      const mods = Array.from({ length: rng.int(0, 5) }, (_, i) => 'mod-' + i);
      const initialBot = rng.pick([[], ['p'], ['a'], ['p', 'h'], ['a', 'h']]);
      const pending = rng.bool();
      return { mods, initialBot, pending, escalate: !pending && rng.bool() };
    },
  }, ({ mods, initialBot, pending, escalate }) => {
    const picked = pending ? [{ id: 'p', name: 'Pending' }] : (escalate ? [{ id: 'a', name: 'AI replied' }, { id: 'h', name: 'Needs human' }] : [{ id: 'a', name: 'AI replied' }]);
    const { next } = mergeAppliedTags({ current: [...mods, ...initialBot], picked, removeIds: pending ? new Set() : new Set(['p']), botManagedIds: new Set(['p', 'a', 'h']), exclusivePairs: [['p', 'a']], maxTags: MAX_FORUM_APPLIED_TAGS });
    assert.ok(next.length <= MAX_FORUM_APPLIED_TAGS);
    for (const m of mods) assert.ok(next.includes(m));
    assert.equal(next.includes('p') && next.includes('a'), false);
  });

  let serverTags = ['mod-1', 'mod-2', 'mod-3', 'p'];
  const bot = createBot({
    config: makeBotConfig({ guildId: 'g1', cacheLimit: 5, pendingTag: 'Pending', postFormats: DEFAULT_POST_FORMATS, forums: [BUG_FORUM] }),
    rest: makeForumRest({
      getChannel: async (id) => (id === 'f1' ? { id: 'f1', type: 15, available_tags: [{ id: 'p', name: 'Pending' }, { id: 'a', name: 'AI replied' }, { id: 'h', name: 'Needs human' }] } : { id, type: 11, parent_id: 'f1', owner_id: 'u1', name: 'Bug', applied_tags: [...serverTags] }),
      editChannel: async (_id, payload) => { serverTags = [...payload.applied_tags]; return {}; },
    }),
    model: { async complete() { serverTags = ['mod-1', 'mod-2', 'mod-3', 'p', 'mod-4']; return { result: { category: 'bug', severity: 'high', escalate: true, fields: {}, missing: [], reply: 'escalating' }, maxTokens: 1200, upgrades: 0 }; } },
    store: okStore(), logger: SILENT,
  });
  await bot.handleThreadReply(mkMsg('m1', 't-tag', 'fixed info', 'u1'), 't-tag');
  assert.ok(serverTags.length <= 5 && serverTags.includes('mod-4') && !serverTags.includes('p') && serverTags.includes('a'));

  for (let i = 0; i < 12; i += 1) await bot.handleMessageCreate(mkMsg('x-' + i, 'non-forum-' + i, '<@999> hi', 'u1'));
  for (const c of Object.values(bot._caches)) assert.ok(c.size <= 5);
});

test('PF-20 / CE-21 (BOT-05)：composeAuthorHistory 精确预算 4000 字不差一过丢，且总长永不越界', () => {
  const exact = composeAuthorHistory([{ id: '2', content: 'b'.repeat(3998), author: { id: 'u1', bot: false } }, { id: '1', content: 'a', author: { id: 'u1', bot: false } }], 'u1', { perMessageChars: 4000, totalChars: 4000 });
  assert.equal(exact.count, 2); assert.equal(exact.body.length, 4000); assert.equal(exact.body.startsWith('a\n'), true);

  forall('PF-20/CE-21', {
    runs: 150,
    gen: (rng) => { const totalChars = rng.int(10, 4000), len1 = rng.int(1, totalChars - 2); return { totalChars, len1, len2: totalChars - 1 - len1 }; },
  }, ({ totalChars, len1, len2 }) => {
    const res = composeAuthorHistory([{ id: '20', content: 'y'.repeat(len2), author: { id: 'u1', bot: false } }, { id: '10', content: 'x'.repeat(len1), author: { id: 'u1', bot: false } }], 'u1', { perMessageChars: totalChars, totalChars });
    assert.equal(res.count, 2); assert.equal(res.body.length, totalChars);
    const single = composeAuthorHistory([{ id: '1', content: 'z'.repeat(totalChars + 50), author: { id: 'u1', bot: false } }], 'u1', { perMessageChars: totalChars + 100, totalChars });
    assert.ok(single.body.length <= totalChars);
  });
});
