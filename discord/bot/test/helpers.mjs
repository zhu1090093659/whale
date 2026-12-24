// 共享测试工厂：提供 mock REST/Gateway/Timers/Store/Model/Logger 及常用帖子与消息构造器。
import { createBot, DEFAULT_POST_FORMATS } from '../lib/feedback.mjs';
import { GatewayClient } from '../lib/gateway.mjs';
import { decideReply, emptyState, recordReply } from '../lib/state.mjs';

export const FENCE = '```';
export const SILENT = Object.freeze({ log() {}, debug() {}, info() {}, warn() {}, error() {} });
export const DEFAULT_TAGS = Object.freeze([
  { id: 'p', name: 'Pending' },
  { id: 'a', name: 'AI replied' },
  { id: 'b', name: 'Needs human' },
]);

export const jsonResponse = (body, status = 200) => ({
  status, ok: status >= 200 && status < 300, headers: { get: () => null },
  json: async () => body,
  text: async () => (body === undefined ? '' : JSON.stringify(body)),
});

export const rateLimitResponse = (seconds) => jsonResponse({ retry_after: seconds, global: false }, 429);
export const completion = (content) => jsonResponse({ choices: [{ message: { role: 'assistant', content } }] });

export function fakeModel(result) {
  const calls = [];
  return {
    calls,
    async complete(request) {
      calls.push(request);
      if (result instanceof Error) throw result;
      return { result, maxTokens: 1200, upgrades: 0 };
    },
  };
}

export function createFakeRest(handlers = {}) {
  const calls = [];
  const table = {
    getGuild: async () => ({ id: 'guild-1', owner_id: 'owner-1' }),
    getGuildChannels: async () => [],
    getChannel: async (id) => ({ id, type: 15, available_tags: [] }),
    getMessage: async () => null,
    getMessages: async () => [],
    createMessage: async () => ({ id: 'posted' }),
    editChannel: async () => ({}),
    ...handlers,
  };
  const rest = {};
  for (const name of Object.keys(table)) {
    rest[name] = async (...args) => { calls.push({ name, args }); return table[name](...args); };
  }
  return { rest, calls };
}

export const makeBotConfig = (overrides = {}) => ({
  guildId: 'guild-1', botUserId: '999', ackTag: 'AI replied', escalationTag: 'Needs human',
  botOpsChannelId: 'ops-1', forums: [], textChannelIds: [], ...overrides,
});

export function createFakeStore(initial = emptyState()) {
  let state = initial;
  return {
    get state() { return state; },
    decide: ({ messageId, threadId, now }) => decideReply({ state, messageId, threadId, now }),
    record: async ({ messageId, threadId, now }) => (state = recordReply({ state, messageId, threadId, now })),
  };
}

export function captureLogger() {
  const logs = [];
  const push = (level) => (event, fields) => logs.push({ level, event, fields });
  return { logs, logger: { debug() {}, info: push('info'), warn: push('warn'), error: push('error') } };
}

export function createSocketKit() {
  const sockets = [];
  class FakeSocket {
    constructor(url) { this.url = url; this.sent = []; this.listeners = new Map(); this.closed = false; sockets.push(this); }
    addEventListener(type, fn) { const l = this.listeners.get(type) ?? []; l.push(fn); this.listeners.set(type, l); }
    removeEventListener(type, fn) { this.listeners.set(type, (this.listeners.get(type) ?? []).filter((x) => x !== fn)); }
    emit(type, payload) { for (const fn of [...(this.listeners.get(type) ?? [])]) fn(payload); }
    send(raw) { this.sent.push(JSON.parse(raw)); }
    close(...args) { this.closeArgs = args; if (this.closed) return; this.closed = true; this.emit('close', { code: args[0] ?? 1000, reason: args[1] ?? '' }); }
    receive(frame) { this.emit('message', { data: JSON.stringify(frame) }); }
    get lastSent() { return this.sent.at(-1); }
  }
  return { sockets, factory: (url) => new FakeSocket(url) };
}

export function createTimers() {
  const timeouts = [];
  const intervals = [];
  const add = (list) => (fn, ms) => { const ref = { fn, ms, cleared: false }; list.push(ref); return ref; };
  return {
    setTimeout: add(timeouts), clearTimeout: (r) => { if (r) r.cleared = true; },
    setInterval: add(intervals), clearInterval: (r) => { if (r) r.cleared = true; },
    pendingTimeouts: () => timeouts.filter((r) => !r.cleared),
    pendingIntervals: () => intervals.filter((r) => !r.cleared),
    fireTimeout: () => { const r = timeouts.find((x) => !x.cleared); if (!r) throw new Error('没有待执行的 setTimeout'); r.cleared = true; r.fn(); return r.ms; },
    fireInterval: () => { const r = intervals.find((x) => !x.cleared); if (!r) throw new Error('没有活跃的 setInterval'); r.fn(); return r.ms; },
  };
}

export const mkMsg = (id, channel_id, content, authorId = 'user-1', bot = false) => ({
  id, channel_id, content, author: { id: authorId, username: authorId === 'user-1' ? 'alice' : 'bob', bot },
});
export const mkThread = (id = 'thread-1', parent_id = 'forum-1', name = '启动闪退', applied_tags = []) => ({ id, type: 11, parent_id, name, applied_tags });
export const mkGw = (opts = {}) => {
  const kit = createSocketKit();
  const timers = createTimers();
  const { logs, logger } = captureLogger();
  const dispatches = [];
  const fatals = [];
  const client = new GatewayClient({
    token: 'dummy-bot-token', logger, webSocketFactory: kit.factory, timers,
    onDispatch: (t) => dispatches.push(t), onFatal: (e) => fatals.push(e), ...opts,
  });
  return { client, kit, timers, logs, logger, dispatches, fatals };
};

export function createTagHarness({ model, availableTags = DEFAULT_TAGS, tags = ['Pending', 'AI replied', 'Needs human'], format = 'bug' } = {}) {
  const { logger, logs } = captureLogger();
  const { rest, calls } = createFakeRest({
    getMessage: async (id) => ({ id, content: '一打开就闪退', author: { id: 'user-1', username: 'alice', bot: false } }),
    getChannel: async (id) => (id === 'forum-1' ? { id: 'forum-1', type: 15, available_tags: availableTags } : { id, type: 11, parent_id: 'forum-1', owner_id: 'user-1', name: '启动闪退', applied_tags: [] }),
  });
  const bot = createBot({ config: makeBotConfig({ pendingTag: 'Pending', postFormats: DEFAULT_POST_FORMATS, forums: [{ name: 'bug-reports', id: 'forum-1', tags, format }] }), rest, store: createFakeStore(), model, logger, now: () => 1000 });
  return { bot, calls, logs };
}

export function createFollowUpHarness({ model, applied = ['p'], availableTags = DEFAULT_TAGS, followUpOnAuthorReply = true, store = createFakeStore(), historyMessages = [], historyError = null } = {}) {
  const { logger, logs } = captureLogger();
  const state = { applied: [...applied], now: 1000 };
  const { rest, calls } = createFakeRest({
    getMessage: async (id) => ({ id, content: '一打开就闪退', author: { id: 'user-1', username: 'alice', bot: false } }),
    getMessages: async () => { if (historyError) throw historyError; return historyMessages.map((x) => ({ ...x })); },
    getChannel: async (id) => (id === 'forum-1' ? { id: 'forum-1', type: 15, available_tags: availableTags } : { id, type: 11, parent_id: 'forum-1', owner_id: 'user-1', name: '启动闪退', applied_tags: [...state.applied] }),
    editChannel: async (_id, payload) => { state.applied = [...payload.applied_tags]; return {}; },
  });
  const bot = createBot({ config: makeBotConfig({ pendingTag: 'Pending', postFormats: DEFAULT_POST_FORMATS, followUpOnAuthorReply, forums: [{ name: 'bug-reports', id: 'forum-1', tags: ['Pending', 'AI replied', 'Needs human'], format: 'bug' }] }), rest, store, model, logger, now: () => state.now });
  return { bot, calls, logs, state };
}
