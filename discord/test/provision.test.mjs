// provision.mjs 的单元测试：全部走注入的 mock fetch，不联网、不需要真令牌。
import test from 'node:test';
import assert from 'node:assert/strict';

import {
  CHANNEL_TYPE, DEFAULT_STRUCTURE as structure, LEGACY_GENERAL_CHANNEL_ID, MAX_RATE_LIMIT_WAIT_SECONDS,
  PERMISSION, ProvisionError, REQUEST_TIMEOUT_MS, THREAD_FLAGS_PINNED,
  buildOverwrites, buildTemplateBody, defaultServerSnapshot, discordRequest, main, runProvision, validateStructure,
} from '../provision.mjs';

const GUILD_ID = '1565894382421286972';
const OWNER_ID = 'owner-1';
const BOT_ID = 'bot-1';
const CHANNELS_PATH = '/guilds/' + GUILD_ID + '/channels';
const PRUNE_TARGET_ID = '1565894383126188185';
const FEEDBACK_CAT_ID = '1565903263457611776';
const COMMUNITY_CAT_ID = '1565903271078527126';
const VOICE_CAT_ID = '1565894383126188187';
const VOICE_CH_ID = '1565894383126188189';
const FORMAT_KEYS = ['bug', 'feature', 'help'];
const FORUM_IDS = { bug: 'forum-bug', feature: 'forum-feature', help: 'forum-help' };
const FORUM_NAMES = { bug: 'bug-reports', feature: 'feature-requests', help: 'help' };

const jsonResp = (status, payload) => {
  const text = payload === undefined ? '' : JSON.stringify(payload);
  return { ok: status >= 200 && status < 300, status, text: async () => text, json: async () => (text === '' ? null : JSON.parse(text)) };
};
const silentLogger = (lines = []) => {
  const push = (m) => lines.push(String(m));
  return { log: push, warn: push, error: push, lines };
};
const allChannelsMap = () => new Map(structure.categories.flatMap((c) => c.channels).map((ch) => [ch.name, ch]));

function createMockDiscord(config = {}) {
  const state = { channels: Array.isArray(config.channels) ? structuredClone(config.channels) : [] };
  const threads = Array.isArray(config.threads) ? structuredClone(config.threads) : null;
  const calls = [];
  const script = Array.isArray(config.script) ? config.script.slice() : [];
  let nextId = 0, nextThreadId = 0;

  const handleThreads = (method, p, body, query) => {
    const mGuildAct = p.match(/^\/guilds\/([^/]+)\/threads\/active$/);
    const mAct = p.match(/^\/channels\/([^/]+)\/threads\/active$/);
    const mArch = p.match(/^\/channels\/([^/]+)\/threads\/archived\/public$/);
    const mCreate = p.match(/^\/channels\/([^/]+)\/threads$/);
    const mMsg = p.match(/^\/channels\/([^/]+)\/messages\/([^/]+)$/);
    if (method === 'GET' && mGuildAct) return threads === null ? jsonResp(404, { message: '404: Not Found', code: 0 }) : jsonResp(200, { threads: threads.filter((t) => t.archived !== true) });
    if (method === 'GET' && mAct) return threads === null ? jsonResp(404, { message: '404: Not Found', code: 0 }) : jsonResp(200, { threads: threads.filter((t) => t.parent_id === mAct[1] && t.archived !== true) });
    if (method === 'GET' && mArch) {
      if (threads === null) return jsonResp(404, { message: 'Unknown Channel', code: 10003 });
      const archived = threads.filter((t) => t.parent_id === mArch[1] && t.archived === true);
      const rest = query?.before ? (() => { const i = archived.findIndex((t) => t.thread_metadata?.archive_timestamp === query.before); return i < 0 ? [] : archived.slice(i + 1); })() : archived;
      const page = rest.slice(0, Number(config.archivedPageSize ?? query?.limit ?? 25) || 25);
      return jsonResp(200, { threads: page, members: [], has_more: rest.length > page.length });
    }
    if (method === 'POST' && mCreate) {
      if (threads === null) return jsonResp(404, { message: 'Unknown Channel', code: 10003 });
      const t = { id: 'thread-' + (++nextThreadId), name: body.name, parent_id: mCreate[1], flags: 0, content: body.message?.content ?? '' };
      threads.push(t);
      return jsonResp(201, t);
    }
    if ((method === 'GET' || method === 'PATCH') && mMsg) {
      const t = threads?.find((x) => x.id === mMsg[1]);
      if (!t) return jsonResp(404, { message: 'Unknown Message', code: 10008 });
      if (method === 'PATCH') t.content = body.content;
      return jsonResp(200, { id: t.id, content: t.content ?? '' });
    }
    if (method === 'PATCH' && threads !== null && /^\/channels\/[^/]+$/.test(p)) {
      const t = threads.find((x) => x.id === p.slice('/channels/'.length));
      if (!t) return null;
      if (body?.flags !== undefined) t.flags = body.flags;
      return jsonResp(200, t);
    }
    return null;
  };

  const fetchImpl = async (url, init = {}) => {
    const method = init.method ?? 'GET';
    const u = new URL(String(url));
    const p = u.pathname.replace('/api/v10', '');
    const query = Object.fromEntries(u.searchParams.entries());
    const body = init.body ? JSON.parse(init.body) : undefined;
    calls.push({ method, path: p, query, body, headers: init.headers });
    const si = script.findIndex((x) => x.method === method && p.includes(x.pathIncludes));
    if (si >= 0) { const item = script.splice(si, 1)[0]; return jsonResp(item.status, item.body); }
    const tr = handleThreads(method, p, body, query);
    if (tr !== null) return tr;
    if (method === 'GET' && p === CHANNELS_PATH) return jsonResp(200, state.channels);
    if (method === 'GET' && p === '/guilds/' + GUILD_ID) return jsonResp(200, { id: GUILD_ID, owner_id: OWNER_ID });
    if (method === 'GET' && p === '/users/@me') return jsonResp(200, { id: BOT_ID });
    if (method === 'POST' && p === CHANNELS_PATH) {
      const ch = { id: 'id-' + (++nextId), name: body.name, type: body.type, position: body.position ?? 0, topic: body.topic ?? null, parent_id: body.parent_id ?? null, permission_overwrites: body.permission_overwrites ?? [] };
      if (body.available_tags) ch.available_tags = body.available_tags.map((t, i) => ({ id: 'tag-' + (i + 1), name: t.name }));
      state.channels.push(ch);
      return jsonResp(200, ch);
    }
    if (method === 'PATCH' && p.startsWith('/channels/')) {
      const ch = state.channels.find((x) => x.id === p.slice('/channels/'.length));
      if (!ch) return jsonResp(404, { message: 'Unknown Channel', code: 10003 });
      if (body.available_tags) ch.available_tags = body.available_tags.map((t, i) => ({ id: t.id ?? 'tag-new-' + (i + 1), name: t.name }));
      for (const [k, v] of Object.entries(body)) if (k !== 'available_tags') ch[k] = v;
      return jsonResp(200, ch);
    }
    if (method === 'DELETE' && p.startsWith('/channels/')) {
      const idx = state.channels.findIndex((x) => x.id === p.slice('/channels/'.length));
      return idx < 0 ? jsonResp(404, { message: 'Unknown Channel', code: 10003 }) : jsonResp(200, state.channels.splice(idx, 1)[0]);
    }
    return jsonResp(404, { message: `unhandled ${method} ${p}` });
  };

  return { state, calls, threads: () => threads ?? [], fetchImpl, writes: () => calls.filter((c) => c.method !== 'GET'), countOf: (m, name) => calls.filter((c) => c.method === m && c.body?.name === name).length };
}

const applyOn = (mock, opts = {}) => runProvision({ structure, mode: 'apply', token: 'test-token', fetchImpl: mock.fetchImpl, logger: silentLogger(), sleep: async () => {}, ...opts });
const defaultSnapshotMock = () => createMockDiscord({ channels: defaultServerSnapshot() });
const templateStructure = () => ({
  guildId: GUILD_ID,
  categories: [
    { name: 'FEEDBACK', channels: FORMAT_KEYS.map((k) => ({ name: FORUM_NAMES[k], type: 'forum', format: k, tags: [] })) },
    { name: 'COMMUNITY', channels: [{ name: 'announcements', type: 'text' }, { name: 'changelog', type: 'text' }] },
  ],
  postFormats: structuredClone(structure.postFormats),
  botOpsChannel: 'bot-ops',
});
const forumChannels = () => [
  { id: 'cat-feedback', name: 'FEEDBACK', type: CHANNEL_TYPE.category, position: 0, parent_id: null, permission_overwrites: [] },
  ...FORMAT_KEYS.map((k, i) => ({ id: FORUM_IDS[k], name: FORUM_NAMES[k], type: CHANNEL_TYPE.forum, position: i + 1, parent_id: 'cat-feedback', permission_overwrites: [], available_tags: [] })),
  { id: 'cat-community', name: 'COMMUNITY', type: CHANNEL_TYPE.category, position: 4, parent_id: null, permission_overwrites: [] },
  ...['announcements', 'changelog'].map((name, i) => ({ id: 'text-' + name, name, type: CHANNEL_TYPE.text, position: 5 + i, parent_id: 'cat-community', permission_overwrites: [{ id: GUILD_ID, type: 0, allow: 66560, deny: PERMISSION.SEND_MESSAGES }] })),
];
const existingTemplateThreads = (content = null) => FORMAT_KEYS.map((k) => ({ id: 'thread-' + k, name: structure.postFormats[k].title, parent_id: FORUM_IDS[k], flags: THREAD_FLAGS_PINNED, content: content === null ? buildTemplateBody(structure.postFormats[k]) : content }));
const applyWithTemplates = async (mock) => {
  const lines = [];
  const result = await applyOn(mock, { structure: templateStructure(), logger: silentLogger(lines) });
  return { result, lines };
};

test('structure.json 与最终契约一致（三段分类、voice、existingId、pruneEmptyCategories）', () => {
  const chs = allChannelsMap();
  assert.equal(structure.guildId, GUILD_ID);
  assert.deepEqual(structure.categories.map((c) => c.name), ['FEEDBACK', 'COMMUNITY', 'VOICE']);
  assert.deepEqual(structure.categories.map((c) => c.existingId), [FEEDBACK_CAT_ID, COMMUNITY_CAT_ID, VOICE_CAT_ID]);
  assert.deepEqual(structure.categories[0].channels.map((c) => c.name), ['bug-reports', 'feature-requests', 'help']);
  assert.deepEqual(structure.categories[1].channels.map((c) => c.name), ['announcements', 'changelog', 'general', 'bot-ops']);
  assert.deepEqual(structure.categories[2].channels, [{ name: 'Voice Lounge', type: 'voice', existingId: VOICE_CH_ID }]);
  assert.equal(chs.get('general').existingId, LEGACY_GENERAL_CHANNEL_ID);
  assert.equal(chs.get('general').type, 'text');
  assert.deepEqual(chs.get('bug-reports').tags, ['Pending', 'AI replied', 'Needs human', 'Fixed', 'Cannot reproduce']);
  assert.deepEqual(structure.pruneEmptyCategories, [PRUNE_TARGET_ID]);
  assert.equal(structure.ackTag, 'AI replied'); assert.equal(structure.escalationTag, 'Needs human'); assert.equal(structure.botOpsChannel, 'bot-ops');
  assert.deepEqual(CHANNEL_TYPE, { text: 0, voice: 2, category: 4, forum: 15 });
});

test('建服默认状态：按 existingId 复用「常规」与语音频道，分类先行、子频道挂对 parent', async () => {
  const mock = defaultSnapshotMock();
  const result = await applyOn(mock);
  assert.deepEqual(result.summary, { create: 8, update: 3, unchanged: 0, pruned: 1, pruneSkipped: 0 });
  const posts = mock.calls.filter((c) => c.method === 'POST' && c.path === CHANNELS_PATH);
  assert.deepEqual(posts.map((c) => c.body.name), ['FEEDBACK', 'bug-reports', 'feature-requests', 'help', 'COMMUNITY', 'announcements', 'changelog', 'bot-ops']);
  const byId = (id) => mock.state.channels.find((c) => c.id === id);
  assert.equal(byId(LEGACY_GENERAL_CHANNEL_ID).name, 'general');
  assert.equal(byId(LEGACY_GENERAL_CHANNEL_ID).parent_id, byId('id-5').id);
  assert.equal(byId(VOICE_CAT_ID).name, 'VOICE');
  assert.equal(byId(VOICE_CH_ID).name, 'Voice Lounge'); assert.equal(byId(VOICE_CH_ID).parent_id, VOICE_CAT_ID); assert.equal(byId(VOICE_CH_ID).type, CHANNEL_TYPE.voice);
  const feedbackId = mock.state.channels.find((c) => c.name === 'FEEDBACK').id;
  const communityId = mock.state.channels.find((c) => c.name === 'COMMUNITY').id;
  for (const c of posts) {
    if (c.body.type === CHANNEL_TYPE.category) assert.equal(c.body.parent_id, undefined);
    else assert.equal(c.body.parent_id, ['bug-reports', 'feature-requests', 'help'].includes(c.body.name) ? feedbackId : communityId);
  }
  assert.deepEqual(posts.find((c) => c.body.name === 'bug-reports').body.available_tags, ['Pending', 'AI replied', 'Needs human', 'Fixed', 'Cannot reproduce'].map((name) => ({ name })));
});

test('existingId 优先于名字：绝不新建 general，也不新建第二个语音频道', async () => {
  const mock = defaultSnapshotMock();
  await applyOn(mock);
  for (const n of ['general', 'Voice Lounge', 'VOICE']) assert.equal(mock.countOf('POST', n), 0);
  const patches = mock.calls.filter((c) => c.method === 'PATCH');
  const gp = patches.find((c) => c.path === '/channels/' + LEGACY_GENERAL_CHANNEL_ID);
  assert.equal(gp.body.name, 'general');
  assert.equal(gp.body.topic, 'Anything goes here. Bugs and feature requests belong in the FEEDBACK channels.');
  assert.equal(patches.find((c) => c.path === '/channels/' + VOICE_CH_ID).body.name, 'Voice Lounge');
  assert.equal(mock.state.channels.filter((c) => c.name === 'general').length, 1);
});

test('@everyone 权限位：只读频道 deny SEND_MESSAGES，bot-ops 对 @everyone 关闭可见', async () => {
  const mock = createMockDiscord({ channels: [] });
  await applyOn(mock);
  const ow = (name) => mock.calls.find((c) => c.method === 'POST' && c.body.name === name).body.permission_overwrites;
  assert.deepEqual(ow('announcements'), [{ id: GUILD_ID, type: 0, allow: 66560, deny: PERMISSION.SEND_MESSAGES }]);
  assert.deepEqual(ow('changelog'), [{ id: GUILD_ID, type: 0, allow: 66560, deny: 2048 }]);
  assert.deepEqual(ow('bot-ops'), [{ id: GUILD_ID, type: 0, allow: 0, deny: PERMISSION.VIEW_CHANNEL }, { id: OWNER_ID, type: 1, allow: 68608, deny: 0 }, { id: BOT_ID, type: 1, allow: 68608, deny: 0 }]);
  assert.deepEqual(ow('general'), []); assert.deepEqual(ow('help'), []);
});

test('bot-ops 的 owner 与机器人条目必须是成员类型 1（用户 id 用角色类型会被静默丢弃）', () => {
  const ow = buildOverwrites(structure, { kind: 'channel', name: 'bot-ops', type: CHANNEL_TYPE.text }, { guildId: GUILD_ID, ownerId: '1005862327775662162', botId: '1565900726763520040' });
  assert.deepEqual(ow, [{ id: GUILD_ID, type: 0, allow: 0, deny: 1024 }, { id: '1005862327775662162', type: 1, allow: 68608, deny: 0 }, { id: '1565900726763520040', type: 1, allow: 68608, deny: 0 }]);
  assert.equal(ow.find((e) => e.id === GUILD_ID).type, 0);
  assert.ok(ow.filter((e) => e.id !== GUILD_ID).every((e) => e.type === 1));
});

test('线上残缺的 bot-ops 覆盖（staff 被存成 type 0）会被 PATCH 纠正为成员类型', async () => {
  const mock = createMockDiscord({ channels: [{ id: 'c-botops', name: 'bot-ops', type: CHANNEL_TYPE.text, position: 0, topic: 'old', parent_id: null, permission_overwrites: [{ id: GUILD_ID, type: 0, allow: '0', deny: '1024' }, { id: OWNER_ID, type: 0, allow: '68608', deny: '0' }] }] });
  await applyOn(mock);
  const patch = mock.calls.find((c) => c.method === 'PATCH' && c.path === '/channels/c-botops');
  const expected = [{ id: GUILD_ID, type: 0, allow: 0, deny: 1024 }, { id: OWNER_ID, type: 1, allow: 68608, deny: 0 }, { id: BOT_ID, type: 1, allow: 68608, deny: 0 }];
  assert.deepEqual(patch.body.permission_overwrites, expected);
  assert.deepEqual(mock.state.channels.find((c) => c.id === 'c-botops').permission_overwrites, expected);
});

test('语音频道（type 2）不带 topic 字段', async () => {
  const fresh = createMockDiscord({ channels: [] });
  await applyOn(fresh);
  const vp = fresh.calls.find((c) => c.method === 'POST' && c.body.name === 'Voice Lounge');
  assert.equal(vp.body.type, CHANNEL_TYPE.voice); assert.equal('topic' in vp.body, false);
  const drift = createMockDiscord({ channels: [{ id: VOICE_CAT_ID, name: '语音频道', type: CHANNEL_TYPE.category, position: 2, parent_id: null, permission_overwrites: [] }, { id: VOICE_CH_ID, name: '常规', type: CHANNEL_TYPE.voice, position: 3, topic: '旧主题', parent_id: VOICE_CAT_ID, permission_overwrites: [] }] });
  await applyOn(drift);
  const vpatch = drift.calls.find((c) => c.method === 'PATCH' && c.path === '/channels/' + VOICE_CH_ID);
  assert.equal('topic' in vpatch.body, false);
  assert.equal(drift.state.channels.find((c) => c.id === VOICE_CH_ID).topic, '旧主题');
});

test('空分类被 DELETE，且路径指向该分类', async () => {
  const mock = defaultSnapshotMock();
  await applyOn(mock);
  const dels = mock.calls.filter((c) => c.method === 'DELETE');
  assert.equal(dels.length, 1); assert.equal(dels[0].path, '/channels/' + PRUNE_TARGET_ID);
  assert.equal(mock.state.channels.some((c) => c.id === PRUNE_TARGET_ID), false);
});

test('待清理分类仍有子频道时保留并打印 skip prune', async () => {
  const mock = defaultSnapshotMock(), lines = [];
  const res = await applyOn(mock, { structure: { ...structuredClone(structure), pruneEmptyCategories: [PRUNE_TARGET_ID, VOICE_CAT_ID] }, logger: silentLogger(lines) });
  assert.deepEqual(res.summary, { create: 8, update: 3, unchanged: 0, pruned: 1, pruneSkipped: 1 });
  assert.equal(mock.calls.filter((c) => c.method === 'DELETE').length, 1);
  assert.equal(mock.state.channels.some((c) => c.id === VOICE_CAT_ID), true);
  assert.ok(lines.some((l) => l.includes('[skip prune]') && l.includes(VOICE_CAT_ID) && l.includes('仍有 1 个子频道')));
});

test('幂等：第二次执行全部 unchanged，写请求数为 0', async () => {
  const mock = defaultSnapshotMock();
  assert.deepEqual((await applyOn(mock)).summary, { create: 8, update: 3, unchanged: 0, pruned: 1, pruneSkipped: 0 });
  const writes1 = mock.writes().length;
  assert.equal(writes1, 12);
  assert.deepEqual((await applyOn(mock)).summary, { create: 0, update: 0, unchanged: 11, pruned: 1, pruneSkipped: 0 });
  assert.equal(mock.writes().length, writes1);
  assert.equal(mock.state.channels.length, 11);
  assert.equal(mock.state.channels.filter((c) => c.name === 'general').length, 1);
  assert.equal(mock.state.channels.filter((c) => c.type === CHANNEL_TYPE.category).length, 3);
});

test('已存在但内容漂移：PATCH 校正 topic / position / parent_id / 权限 / 标签', async () => {
  const mock = createMockDiscord({ channels: [{ id: 'c-cat', name: 'FEEDBACK', type: CHANNEL_TYPE.category, position: 99, permission_overwrites: [] }, { id: 'c-help', name: 'help', type: CHANNEL_TYPE.forum, position: 5, topic: '旧说明', parent_id: null, permission_overwrites: [{ id: GUILD_ID, type: 0, allow: '2048', deny: '0' }], available_tags: [{ id: 'tag-x', name: 'Pending' }] }] });
  assert.ok((await applyOn(mock)).summary.update >= 1);
  const p = mock.calls.find((c) => c.method === 'PATCH' && c.path === '/channels/c-help').body;
  assert.equal(p.topic, 'Post with the template: what you are trying to do, exactly where you get stuck (paste the error text), and what you already tried. Those three usually get you an answer in one round.');
  assert.equal(p.parent_id, 'c-cat'); assert.deepEqual(p.permission_overwrites, []);
  assert.deepEqual(p.available_tags, [{ id: 'tag-x', name: 'Pending' }, { name: 'AI replied' }, { name: 'Needs human' }, { name: 'Resolved' }]);
});

test('429 限流：按 retry_after 等待后重试同一请求', async () => {
  const sleeps = [];
  const mock = createMockDiscord({ channels: [], script: [{ method: 'GET', pathIncludes: '/channels', status: 429, body: { retry_after: 0.5, global: false } }] });
  const res = await applyOn(mock, { sleep: async (ms) => sleeps.push(ms) });
  assert.deepEqual(sleeps, [500]); assert.equal(res.summary.create, 11);
  assert.equal(mock.calls.filter((c) => c.method === 'GET' && c.path === CHANNELS_PATH).length, 2);
});

test('429 超过 2 次重试后报错', async () => {
  const mock = createMockDiscord({ channels: [], script: [0, 1, 2].map(() => ({ method: 'GET', pathIncludes: '/channels', status: 429, body: { retry_after: 0 } })) });
  await assert.rejects(() => applyOn(mock), (e) => e instanceof ProvisionError && /429/.test(e.message));
  assert.equal(mock.calls.length, 3);
});

test('非 429 的 4xx：直接报错并打印响应 body 前 500 字，退出码 1', async () => {
  const mock = createMockDiscord({ channels: [], script: [{ method: 'GET', pathIncludes: '/channels', status: 403, body: { message: 'Missing Access', code: 50001 } }] });
  const lines = [];
  assert.equal(await main(['--apply'], { DISCORD_BOT_TOKEN: 'test-token' }, { structure, fetchImpl: mock.fetchImpl, logger: silentLogger(lines), sleep: async () => {} }), 1);
  const f = lines.find((l) => l.includes('HTTP 403'));
  assert.ok(f && f.includes('Missing Access') && f.length < 700);
});

test('dry-run：带令牌也只发 GET，写请求 0 次', async () => {
  const mock = createMockDiscord({ channels: [] });
  const res = await applyOn(mock, { mode: 'dry-run' });
  assert.equal(mock.writes().length, 0);
  assert.deepEqual(mock.calls.map((c) => c.method), ['GET', 'GET', 'GET']);
  assert.deepEqual(res.summary, { create: 11, update: 0, unchanged: 0, pruned: 1, pruneSkipped: 0 });
});

test('dry-run 无令牌：一次请求都不发，按建服默认快照给出计划', async () => {
  let called = 0;
  const res = await runProvision({ structure, mode: 'dry-run', token: '', fetchImpl: async () => { called += 1; throw new Error('no fetch'); }, logger: silentLogger(), sleep: async () => {} });
  assert.equal(called, 0);
  assert.deepEqual(res.summary, { create: 8, update: 3, unchanged: 0, pruned: 1, pruneSkipped: 0 });
});

test('--apply 无令牌：中文报错并返回退出码 1', async () => {
  const lines = [];
  let called = 0;
  assert.equal(await main(['--apply'], {}, { structure, fetchImpl: async () => { called += 1; throw new Error('no fetch'); }, logger: silentLogger(lines) }), 1);
  assert.equal(called, 0);
  const f = lines.find((l) => l.includes('DISCORD_BOT_TOKEN'));
  assert.ok(f && f.startsWith('错误：'));
});

test('main --dry-run 无令牌返回 0 且打印汇总', async () => {
  const logger = silentLogger();
  assert.equal(await main(['--dry-run'], {}, { structure, fetchImpl: async () => { throw new Error('no fetch'); }, logger }), 0);
  assert.ok(logger.lines.includes('汇总：created=8 updated=3 unchanged=0 pruned=1 skipped-prune=0'));
  assert.ok(logger.lines.some((l) => l.includes('Dry-run 计划')));
});

test('main 缺少模式或同时给出两个模式时返回 1', async () => {
  const noFetch = async () => { throw new Error('no fetch'); };
  assert.equal(await main([], { DISCORD_BOT_TOKEN: 't' }, { structure, fetchImpl: noFetch, logger: silentLogger() }), 1);
  assert.equal(await main(['--dry-run', '--apply'], { DISCORD_BOT_TOKEN: 't' }, { structure, fetchImpl: noFetch, logger: silentLogger() }), 1);
});

// ---- 发帖模板：structure 契约 / 正文生成 / 模板帖幂等维护 ----

test('发帖模板：三个论坛频道的 format / topic 与 postFormats 字段表符合契约', () => {
  const forums = allChannelsMap();
  for (const k of FORMAT_KEYS) {
    const ch = forums.get(FORUM_NAMES[k]);
    assert.equal(ch.format, k); assert.ok(ch.topic.length <= 1024);
  }
  assert.equal(forums.get('bug-reports').topic, 'Post with the template: device and OS, Whale version, steps to reproduce, expected vs actual. With those I can usually pinpoint it on the first pass; a one-liner or a bare screenshot always costs three rounds of questions.');
  assert.equal(forums.get('feature-requests').topic, "Post with the template: the scenario, the shape of the feature you want, and how you work around it today. 'Please add X' alone gives me nothing to judge.");
  assert.equal(forums.get('help').topic, 'Post with the template: what you are trying to do, exactly where you get stuck (paste the error text), and what you already tried. Those three usually get you an answer in one round.');
  assert.deepEqual(Object.keys(structure.postFormats), FORMAT_KEYS);
  assert.deepEqual(structure.postFormats.bug.fields.map((f) => f.key), ['device_os', 'app_version', 'steps', 'expected_actual', 'evidence', 'frequency', 'pair_mode']);
  const req = (k) => structure.postFormats[k].fields.filter((f) => f.required).map((f) => f.key);
  assert.deepEqual(req('bug'), ['device_os', 'app_version', 'steps', 'expected_actual']);
  assert.deepEqual(req('feature'), ['scenario', 'expectation', 'workaround']);
  assert.deepEqual(req('help'), ['goal', 'blocker', 'tried']);
});

test('模板帖正文：标题行 + Fields 列表 + 两个 markdown 代码块，全英文 ASCII 方括号', () => {
  for (const k of FORMAT_KEYS) {
    const fmt = structure.postFormats[k], body = buildTemplateBody(fmt);
    assert.ok(body.startsWith('## ' + fmt.title) && body.includes('Post in the format below.'));
    assert.ok(body.indexOf('**Fields**') > 0 && body.indexOf('**Fields**') < body.indexOf('**Copy this block**') && body.indexOf('**Copy this block**') < body.indexOf('**A filled-in example**'));
    for (const f of fmt.fields) assert.ok(body.includes(f.name) && body.includes(f.hint));
    assert.equal((body.match(/```/g) ?? []).length, 4);
    assert.ok(body.includes('```\n' + fmt.template + '\n```') && body.includes('```\n' + fmt.example + '\n```'));
    assert.equal(body.includes('\u3010') || body.includes('\u3011') || /[\u4e00-\u9fff]/.test(body), false);
    assert.ok(body.length <= 2000);
    for (const line of (fmt.template + '\n' + fmt.example).split('\n')) assert.ok(line.startsWith('[') || /^\d+\.( |$)/.test(line));
  }
  const bugBody = buildTemplateBody(structure.postFormats.bug);
  assert.ok(bugBody.includes('- Device / OS (required): e.g. iPhone 17 / iOS 27.1') && bugBody.includes('- Pairing mode (optional): Local network or Tailscale'));
  assert.ok(buildTemplateBody(structure.postFormats.help).includes('- Where you get stuck (required): The exact step, plus the error text verbatim'));
});

test('模板帖：已存在且正文一致时不重复创建，也不发任何写请求', async () => {
  const mock = createMockDiscord({ channels: forumChannels(), threads: existingTemplateThreads() });
  const { result } = await applyWithTemplates(mock);
  assert.deepEqual(result.templates, { created: 0, updated: 0, unchanged: 3 });
  assert.equal(mock.writes().length, 0); assert.equal(mock.threads().length, 3);
  assert.equal(result.records.filter((r) => r.action === 'template-unchanged').length, 3);
});

test('模板帖：已存在但正文不同则 PATCH 首帖，不新建', async () => {
  const mock = createMockDiscord({ channels: forumChannels(), threads: existingTemplateThreads('旧正文') });
  const { result } = await applyWithTemplates(mock);
  assert.deepEqual(result.templates, { created: 0, updated: 3, unchanged: 0 });
  const patches = mock.calls.filter((c) => c.method === 'PATCH');
  assert.equal(patches.length, 3);
  assert.equal(patches.find((c) => c.path === '/channels/thread-bug/messages/thread-bug').body.content, buildTemplateBody(structure.postFormats.bug));
  assert.equal(mock.calls.filter((c) => c.method === 'POST').length, 0); assert.equal(mock.threads().length, 3);
});

test('模板帖：找不到时创建并 PATCH flags=2 置顶，绝不 PUT pins', async () => {
  const mock = createMockDiscord({ channels: forumChannels(), threads: [] });
  const { result } = await applyWithTemplates(mock);
  assert.deepEqual(result.templates, { created: 3, updated: 0, unchanged: 0 });
  const post = mock.calls.find((c) => c.method === 'POST' && c.path === '/channels/forum-bug/threads');
  assert.equal(post.body.name, structure.postFormats.bug.title);
  assert.equal(post.body.message.content, buildTemplateBody(structure.postFormats.bug));
  const pins = mock.calls.filter((c) => c.method === 'PATCH' && /^\/channels\/thread-[0-9]+$/.test(c.path));
  assert.equal(pins.length, 3); assert.equal(THREAD_FLAGS_PINNED, 2);
  for (const pin of pins) assert.deepEqual(pin.body, { flags: 2 });
  assert.equal(mock.calls.some((c) => c.method === 'PUT' || c.path.includes('/pins/')), false);
  assert.equal(mock.threads().filter((t) => t.flags === 2).length, 3);
});

test('模板帖：active 里没有就去查 archived，命中则不再新建', async () => {
  const threads = existingTemplateThreads().map((t) => ({ ...t, archived: true }));
  const mock = createMockDiscord({ channels: forumChannels(), threads });
  const { result } = await applyWithTemplates(mock);
  assert.deepEqual(result.templates, { created: 0, updated: 0, unchanged: 3 });
  assert.ok(mock.calls.some((c) => c.method === 'GET' && c.path === '/channels/forum-bug/threads/archived/public'));
  assert.equal(mock.calls.filter((c) => c.method === 'POST').length, 0); assert.equal(mock.threads().length, 3);
});

test('模板帖：帖子列表读不到时保守跳过，不创建', async () => {
  const mock = createMockDiscord({ channels: forumChannels() });
  const { result, lines } = await applyWithTemplates(mock);
  assert.deepEqual(result.templates, { created: 0, updated: 0, unchanged: 0 });
  assert.equal(mock.calls.filter((c) => c.method === 'POST').length, 0);
  assert.ok(lines.some((l) => l.includes('模板帖') && l.includes('跳过')));
  assert.equal(result.records.filter((r) => r.action === 'template-blocked').length, 3);
});

test('模板帖：编辑被 Discord 拒绝时打一行 warn 并跳过，其它频道照旧校正', async () => {
  const mock = createMockDiscord({ channels: forumChannels(), threads: existingTemplateThreads('旧正文'), script: [{ method: 'PATCH', pathIncludes: '/messages/thread-bug', status: 403, body: { message: 'Cannot edit a message authored by another user', code: 50005 } }] });
  const { result, lines } = await applyWithTemplates(mock);
  assert.ok(lines.some((l) => l.includes('跳过正文校正') && l.includes('50005')));
  assert.equal(mock.threads().find((t) => t.id === 'thread-bug').content, '旧正文');
  assert.equal(mock.threads().find((t) => t.id === 'thread-feature').content, buildTemplateBody(structure.postFormats.feature));
  assert.deepEqual(result.templates, { created: 0, updated: 2, unchanged: 0 });
  assert.equal(result.records.filter((r) => r.action === 'template-blocked').length, 1);
});

test('structure 校验：format 指向不存在的 postFormats、用在非论坛频道、缺 title 都中文报错', () => {
  const mut = (fn) => { const s = structuredClone(structure); fn(s); return s; };
  assert.throws(() => validateStructure(mut((s) => { s.categories[0].channels[0].format = 'nope'; })), /postFormats/);
  assert.throws(() => validateStructure(mut((s) => { s.categories[1].channels[0].format = 'bug'; })), /只能用在论坛频道上/);
  assert.throws(() => validateStructure(mut((s) => { delete s.postFormats.help.title; })), /缺少 title/);
});

test('dry-run 无令牌：计划里能看到三条模板帖', async () => {
  const logger = silentLogger();
  assert.equal(await main(['--dry-run'], {}, { structure, fetchImpl: async () => { throw new Error('no fetch'); }, logger }), 0);
  const plans = logger.lines.filter((l) => l.includes('[template-plan]'));
  assert.equal(plans.length, 3);
  for (const k of FORMAT_KEYS) assert.ok(plans.some((l) => l.includes(FORUM_NAMES[k]) && l.includes(structure.postFormats[k].title)));
  assert.ok(logger.lines.some((l) => l.includes('模板帖（template-posts）：created=0 updated=0 unchanged=0')));
});

test('模板帖：guild 级 active 命中已有模板帖时不创建', async () => {
  const mock = createMockDiscord({ channels: forumChannels(), threads: existingTemplateThreads() });
  const { result } = await applyWithTemplates(mock);
  assert.deepEqual(result.templates, { created: 0, updated: 0, unchanged: 3 });
  assert.ok(mock.calls.some((c) => c.method === 'GET' && c.path === '/guilds/' + GUILD_ID + '/threads/active'));
  assert.equal(mock.calls.filter((c) => c.method === 'POST').length, 0);
});

test('模板帖：guild 级 active 为空时照常创建，且不再打频道级 /threads/active', async () => {
  const mock = createMockDiscord({ channels: forumChannels(), threads: [] });
  const { result } = await applyWithTemplates(mock);
  assert.deepEqual(result.templates, { created: 3, updated: 0, unchanged: 0 });
  assert.ok(mock.calls.some((c) => c.path === '/guilds/' + GUILD_ID + '/threads/active'));
  assert.equal(mock.calls.some((c) => c.path.startsWith('/channels/') && c.path.endsWith('/threads/active')), false);
});

test('模板帖：guild 级 active 失败但 archived 成功时不跳过', async () => {
  const mock = createMockDiscord({ channels: forumChannels(), threads: [], script: [1, 2, 3].map(() => ({ method: 'GET', pathIncludes: '/guilds/' + GUILD_ID + '/threads/active', status: 404, body: { message: '404: Not Found', code: 0 } })) });
  const { result, lines } = await applyWithTemplates(mock);
  assert.deepEqual(result.templates, { created: 3, updated: 0, unchanged: 0 });
  assert.ok(mock.calls.some((c) => c.path === '/channels/forum-bug/threads/active'));
  assert.equal(lines.some((l) => l.includes('活跃与归档列表都读不到')), false);
});

test('模板帖：archived 有 has_more 时翻第二页，命中则不新建', async () => {
  const other = { id: 'thread-other', name: '别人的帖子', parent_id: 'forum-bug', flags: 0, archived: true, thread_metadata: { archive_timestamp: '2026-02-01T00:00:00.000000+00:00' }, content: '与本模板无关' };
  const tpl = { id: 'thread-bug', name: structure.postFormats.bug.title, parent_id: 'forum-bug', flags: THREAD_FLAGS_PINNED, archived: true, thread_metadata: { archive_timestamp: '2026-01-01T00:00:00.000000+00:00' }, content: buildTemplateBody(structure.postFormats.bug) };
  const mock = createMockDiscord({ channels: forumChannels(), threads: [other, tpl], archivedPageSize: 1 });
  const { result } = await applyWithTemplates(mock);
  const arch = mock.calls.filter((c) => c.path === '/channels/forum-bug/threads/archived/public');
  assert.equal(arch.length, 2); assert.equal(arch[0].query.limit, '100'); assert.equal(arch[1].query.before, other.thread_metadata.archive_timestamp);
  assert.equal(mock.calls.filter((c) => c.method === 'POST' && c.path === '/channels/forum-bug/threads').length, 0);
  assert.deepEqual(result.templates, { created: 2, updated: 0, unchanged: 1 });
});

test('structure.json：feature-requests 的标签与另两个论坛共用 Pending / AI replied / Needs human 状态位', () => {
  const chs = allChannelsMap();
  assert.deepEqual(chs.get('feature-requests').tags, ['Pending', 'AI replied', 'Needs human', 'Evaluating', 'Planned', 'Implemented', 'Not planned']);
  assert.deepEqual(chs.get('bug-reports').tags, ['Pending', 'AI replied', 'Needs human', 'Fixed', 'Cannot reproduce']);
  assert.deepEqual(chs.get('help').tags, ['Pending', 'AI replied', 'Needs human', 'Resolved']);
  for (const name of ['bug-reports', 'feature-requests', 'help']) assert.deepEqual(chs.get(name).tags.slice(0, 3), ['Pending', 'AI replied', 'Needs human']);
  assert.equal(structure.ackTag, 'AI replied'); assert.equal(structure.escalationTag, 'Needs human');
  assert.notEqual(structure.ackTag, chs.get('help').tags[0]);
});

test('structure.json：COMMUNITY 下四个频道的 topic 全英文，语音频道不带 topic', () => {
  const chs = allChannelsMap();
  assert.equal(chs.get('announcements').topic, 'Read-only announcements.');
  assert.equal(chs.get('changelog').topic, 'Release notes, read-only.');
  assert.equal(chs.get('general').topic, 'Anything goes here. Bugs and feature requests belong in the FEEDBACK channels.');
  assert.equal(chs.get('bot-ops').topic, 'Bot runtime logs and failures. Visible to the bot and server admins only.');
  for (const ch of chs.values()) if (typeof ch.topic === 'string') assert.equal(/[\u3000-\u303f\u4e00-\u9fff\uff00-\uffef]/.test(ch.topic), false);
  assert.equal('topic' in chs.get('Voice Lounge'), false);
});

test('只读频道改名即拒绝执行：dry-run 与 apply 都在发请求之前报错', async () => {
  const mut = (fn) => { const s = structuredClone(structure); fn(s.categories[1].channels); return s; };
  const renAnn = mut((chs) => { chs.find((c) => c.name === 'announcements').name = 'news'; });
  assert.throws(() => validateStructure(renAnn), /announcements/);
  const mock = createMockDiscord({ channels: [] });
  for (const mode of ['dry-run', 'apply']) {
    await assert.rejects(() => runProvision({ structure: renAnn, mode, token: mode === 'apply' ? 'test-token' : '', fetchImpl: mock.fetchImpl, logger: silentLogger(), sleep: async () => {} }), (e) => e instanceof ProvisionError && /announcements/.test(e.message));
  }
  assert.equal(mock.calls.length, 0);
  assert.throws(() => validateStructure(mut((chs) => { chs.find((c) => c.name === 'changelog').name = 'release-notes'; })), /changelog/);
  assert.throws(() => validateStructure(mut((chs) => { const a = chs.find((c) => c.name === 'announcements'); a.type = 'forum'; a.format = 'bug'; })), /announcements/);
});

test('只读频道仍在原名时守卫不误伤：@everyone 的 SEND_MESSAGES 拒绝位照旧整表校正', async () => {
  const mock = createMockDiscord({ channels: [] });
  assert.equal((await applyOn(mock)).summary.create, 11);
  assert.deepEqual(mock.calls.find((c) => c.method === 'POST' && c.body.name === 'announcements').body.permission_overwrites, [{ id: GUILD_ID, type: 0, allow: 66560, deny: PERMISSION.SEND_MESSAGES }]);
  assert.equal((await applyOn(mock)).summary.update, 0);
  assert.equal(mock.calls.filter((c) => c.method === 'PATCH' && c.body.permission_overwrites !== undefined).length, 0);
});

test('429 的 retry_after 封顶 60 秒：给 3600 也只等 60s，重试次数不变', async () => {
  const sleeps = [];
  const mock = createMockDiscord({ channels: [], script: [{ method: 'GET', pathIncludes: '/channels', status: 429, body: { retry_after: 3600, global: false } }] });
  const res = await applyOn(mock, { sleep: async (ms) => sleeps.push(ms) });
  assert.deepEqual(sleeps, [60000]); assert.equal(MAX_RATE_LIMIT_WAIT_SECONDS, 60); assert.equal(res.summary.create, 11);
});

test('每个 REST 请求都带 signal：默认 20 秒超时', async () => {
  const signals = [];
  const mock = createMockDiscord({ channels: [] });
  await applyOn(mock, { fetchImpl: (url, init) => { signals.push(init?.signal); return mock.fetchImpl(url, init); } });
  assert.ok(signals.length > 0 && REQUEST_TIMEOUT_MS === 20000);
  for (const s of signals) assert.ok(s instanceof AbortSignal);
});

test('请求超时后用 signal 取消，不再无限挂住', async () => {
  let seen = null;
  const fetchImpl = (_url, init) => new Promise((_r, reject) => { seen = init; init.signal.addEventListener('abort', () => reject(init.signal.reason)); });
  await assert.rejects(() => discordRequest({ fetchImpl, token: 'test-token', method: 'GET', apiPath: CHANNELS_PATH, logger: silentLogger(), sleep: async () => {}, timeoutMs: 5 }));
  assert.equal(seen.signal.aborted, true);
});
