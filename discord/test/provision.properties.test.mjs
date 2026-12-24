// 确定性种子属性测试：覆盖 PF-19（只读频道守卫、429 retry_after 钳位、超时中止、权限/标签等价性与幂等性）。
import test from 'node:test';
import assert from 'node:assert/strict';

import { forall, forallAsync } from '../bot/test/prop.mjs';
import { SILENT, jsonResponse } from '../bot/test/helpers.mjs';
import { clampRetryAfterMs, MAX_RATE_LIMIT_WAIT_MS } from '../bot/lib/http.mjs';
import { createRestClient } from '../bot/lib/gateway.mjs';
import { createModelClient } from '../bot/lib/model.mjs';
import { CHANNEL_TYPE, DEFAULT_STRUCTURE as baseStructure, ProvisionError, discordRequest, runProvision, sameOverwrites, sameTagNames, validateStructure } from '../provision.mjs';

test('PF-19：READ_ONLY_CHANNELS 改名、删除或改类型在任意变异下均零请求拒绝', async () => {
  await forallAsync('PF-19/readonly-guard', {
    runs: 60,
    gen: (rng) => ({ target: rng.pick(['announcements', 'changelog']), mutation: rng.pick(['rename', 'delete', 'type-forum', 'type-voice']), newName: 'mut-' + rng.string(3, 12, 'abcdefghijklmnopqrstuvwxyz0123456789'), mode: rng.pick(['dry-run', 'apply']) }),
  }, async ({ target, mutation, newName, mode }) => {
    const mutated = structuredClone(baseStructure);
    const chs = mutated.categories.find((c) => c.name === 'COMMUNITY').channels;
    const idx = chs.findIndex((c) => c.name === target);
    if (mutation === 'rename') chs[idx].name = newName;
    else if (mutation === 'delete') chs.splice(idx, 1);
    else if (mutation === 'type-forum') { chs[idx].type = 'forum'; chs[idx].format = 'bug'; }
    else { chs[idx].type = 'voice'; delete chs[idx].topic; }

    const isExpected = (err) => err instanceof ProvisionError && err.message.includes(target);
    assert.throws(() => validateStructure(mutated), isExpected);
    let calls = 0;
    await assert.rejects(() => runProvision({ structure: mutated, mode, token: mode === 'apply' ? 'tok' : '', fetchImpl: async () => { calls += 1; throw new Error('no fetch'); }, logger: SILENT, sleep: async () => {} }), isExpected);
    assert.equal(calls, 0);
  });
});

test('PF-19：429 retry_after 对任意对抗值严格钳位在 [0, 60000] ms（覆盖 http/provision/gateway/model）', async () => {
  const adv = [3600, 1e9, 60, 60.5, 0, 0.25, -5, -0.01, Number.NaN, Number.POSITIVE_INFINITY, Number.NEGATIVE_INFINITY, 'not-a-num', '', null, undefined];
  forall('PF-19/clampRetryAfterMs', { runs: 200, gen: (rng) => (rng.bool(0.5) ? rng.pick(adv) : rng.next() * 10000 - 2000) }, (raw) => {
    const ms = clampRetryAfterMs(raw);
    assert.ok(Number.isInteger(ms) && ms >= 0 && ms <= MAX_RATE_LIMIT_WAIT_MS);
    if (raw === 3600) assert.equal(ms, 60000);
    if (Number.isNaN(raw) || raw === -5) assert.equal(ms, 1000);
  });
  const once429 = (val, okBody) => { let c = 0; return async () => (++c === 1 ? jsonResponse({ retry_after: val }, 429) : jsonResponse(okBody)); };
  for (const val of [3600, Number.NaN, -5, 0]) {
    const expected = clampRetryAfterMs(val);
    const s1 = [], s2 = [], s3 = [];
    await discordRequest({ method: 'GET', apiPath: '/users/@me', token: 't', logger: SILENT, sleep: async (ms) => s1.push(ms), fetchImpl: once429(val, { id: 'b1' }) });
    await createRestClient({ token: 't', logger: SILENT, sleep: async (ms) => s2.push(ms), fetchImpl: once429(val, { id: 'g1' }) }).getGuild('g1');
    await createModelClient({ logger: SILENT, sleep: async (ms) => s3.push(ms), fetchImpl: once429(val, { choices: [{ message: { content: '{"reply":"ok"}' } }] }) }).complete({ user: 'hi' });
    assert.deepEqual([s1, s2, s3], [[expected], [expected], [expected]]);
  }
});

test('PF-19：超时中止（AbortSignal）在 discordRequest / createRestClient / createModelClient 上均生效', async () => {
  const hang = (_url, init) => new Promise((_r, rej) => { assert.ok(init?.signal instanceof AbortSignal); init.signal.addEventListener('abort', () => rej(init.signal.reason)); });
  await assert.rejects(() => discordRequest({ fetchImpl: hang, token: 't', method: 'GET', apiPath: '/users/@me', logger: SILENT, timeoutMs: 5 }));
  await assert.rejects(() => createRestClient({ token: 't', fetchImpl: hang, logger: SILENT, timeoutMs: 5 }).getGuild('g1'));
  await assert.rejects(() => createModelClient({ fetchImpl: hang, logger: SILENT, timeoutMs: 5, maxTokensLadder: [1200] }).complete({ user: 'hi' }));
});

test('PF-19：sameOverwrites 置换不变且兼容字符串/数字位图，sameTagNames 保序，runProvision 第二次严格幂等', async () => {
  forall('PF-19/sameOverwrites-permutation', {
    runs: 150,
    gen: (rng) => {
      const items = rng.array((_, i) => ({ id: String(rng.int(100, 999) + i * 1000), type: rng.pick([0, 1]), allow: rng.int(0, 70000), deny: rng.int(0, 70000) }), 0, 8);
      return { items, shuffled: rng.shuffle(items).map((x) => ({ id: x.id, type: rng.bool() ? String(x.type) : x.type, allow: rng.bool() ? String(x.allow) : x.allow, deny: rng.bool() ? String(x.deny) : x.deny })) };
    },
  }, ({ items, shuffled }) => {
    assert.equal(sameOverwrites(items, shuffled), true);
    assert.equal(sameOverwrites(shuffled, items), true);
  });

  forall('PF-19/sameTagNames', { runs: 100, gen: (rng) => { const names = [...new Set(rng.array((_, i) => 'tag-' + i, 2, 7))]; return { names, reversed: [...names].reverse() }; } }, ({ names, reversed }) => {
    assert.equal(sameTagNames(names.map((name, i) => ({ id: String(i), name })), names), true);
    assert.equal(sameTagNames(reversed.map((name, i) => ({ id: String(i), name })), names), false);
  });

  await forallAsync('PF-19/provision-idempotent', {
    runs: 15,
    gen: (rng) => ({ driftTopic: rng.bool(), driftPos: rng.bool(), driftTags: rng.bool() }),
  }, async ({ driftTopic, driftPos, driftTags }) => {
    const channels = [
      { id: '1565903263457611776', name: 'FEEDBACK', type: CHANNEL_TYPE.category, position: 0, parent_id: null, permission_overwrites: [] },
      { id: 'c-bug', name: 'bug-reports', type: CHANNEL_TYPE.forum, position: driftPos ? 99 : 1, parent_id: '1565903263457611776', topic: driftTopic ? 'old' : baseStructure.categories[0].channels[0].topic, available_tags: driftTags ? [{ id: '1', name: 'Wrong' }] : [], permission_overwrites: [] },
    ];
    const threads = [];
    let nextId = 100, writes = 0;
    const fetchImpl = async (url, init) => {
      const m = init?.method ?? 'GET', p = new URL(url).pathname.replace('/api/v10', ''), body = init?.body ? JSON.parse(init.body) : undefined;
      if (m !== 'GET') writes += 1;
      if (m === 'GET' && p.endsWith('/channels')) return jsonResponse(structuredClone(channels));
      if (m === 'GET' && p === '/guilds/' + baseStructure.guildId) return jsonResponse({ id: baseStructure.guildId, owner_id: 'o1' });
      if (m === 'GET' && p === '/users/@me') return jsonResponse({ id: 'b1' });
      if (m === 'GET' && p.endsWith('/threads/active')) return jsonResponse({ threads: structuredClone(threads) });
      if (m === 'GET' && p.endsWith('/threads/archived/public')) return jsonResponse({ threads: [], has_more: false });
      if (m === 'POST' && p.endsWith('/channels')) { const ch = { id: 'c-' + (++nextId), ...body, available_tags: (body.available_tags ?? []).map((t, i) => ({ id: `t-${nextId}-${i}`, name: t.name })) }; channels.push(ch); return jsonResponse(ch, 201); }
      if (m === 'POST' && p.endsWith('/threads')) { const th = { id: 'th-' + (++nextId), name: body.name, parent_id: p.split('/')[2], flags: 0, content: body.message.content }; threads.push(th); return jsonResponse(th, 201); }
      if (m === 'GET' && p.includes('/messages/')) { const id = p.split('/')[2]; return jsonResponse({ id, content: threads.find((x) => x.id === id)?.content ?? '' }); }
      if (m === 'PATCH' && p.startsWith('/channels/')) {
        const id = p.split('/')[2], th = threads.find((x) => x.id === id);
        if (th) { if (body.flags !== undefined) th.flags = body.flags; return jsonResponse(th); }
        const ch = channels.find((x) => x.id === id);
        if (ch) { Object.assign(ch, body); if (body.available_tags) ch.available_tags = body.available_tags.map((t, i) => ({ id: t.id ?? 't-' + i, name: t.name })); return jsonResponse(ch); }
      }
      return jsonResponse({});
    };
    const run = () => runProvision({ structure: baseStructure, mode: 'apply', token: 'tok', fetchImpl, logger: SILENT, sleep: async () => {} });
    await run();
    writes = 0;
    const second = await run();
    assert.equal(writes, 0);
    assert.equal(second.summary.create, 0); assert.equal(second.summary.update, 0);
    assert.deepEqual(second.templates, { created: 0, updated: 0, unchanged: 3 });
  });
});
