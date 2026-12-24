// 零依赖 Discord Gateway 客户端（global WebSocket）与 REST 传输层。
import { defaultSleep, fetchWithRetry } from './http.mjs';

const SILENT = Object.freeze({ debug() {}, info() {}, warn() {}, error() {} });
export const GATEWAY_URL = 'wss://gateway.discord.gg/?v=10&encoding=json';
export const DISCORD_API_BASE = 'https://discord.com/api/v10';
export const INTENTS = Object.freeze({ GUILDS: 1, GUILD_MESSAGES: 512, MESSAGE_CONTENT: 32768 });
export const GATEWAY_INTENTS = INTENTS.GUILDS + INTENTS.GUILD_MESSAGES + INTENTS.MESSAGE_CONTENT;
export const OP = Object.freeze({ DISPATCH: 0, HEARTBEAT: 1, IDENTIFY: 2, RECONNECT: 7, INVALID_SESSION: 9, HELLO: 10, HEARTBEAT_ACK: 11 });
export const RECONNECT = Object.freeze({ baseMs: 1000, maxMs: 60000, maxAttempts: 8 });
export const DEFAULT_HANDSHAKE_TIMEOUT_MS = 30000;
export const MIN_HEARTBEAT_INTERVAL_MS = 1000;
export const UNANSWERED_TICKS_BEFORE_RECONNECT = 2;

export function backoffDelay(attempt, limits = RECONNECT) {
  return Math.min((limits.baseMs ?? RECONNECT.baseMs) * 2 ** Math.max(0, Math.trunc(attempt) - 1), limits.maxMs ?? RECONNECT.maxMs);
}

const systemTimers = () => ({
  setTimeout: (fn, ms) => setTimeout(fn, ms), clearTimeout: (h) => clearTimeout(h),
  setInterval: (fn, ms) => setInterval(fn, ms), clearInterval: (h) => clearInterval(h),
});

function defaultSocketFactory(url) {
  if (typeof globalThis.WebSocket !== 'function') throw new Error('当前运行时没有 global WebSocket');
  return new globalThis.WebSocket(url);
}

export class GatewayClient {
  #token; #intents; #url; #logger; #factory; #timers; #limits;
  #handshakeTimeoutMs; #minHeartbeatIntervalMs; #onDispatch; #onReady; #onFatal;
  #socket = null; #detach = null; #heartbeat = null; #reconnectTimer = null; #handshakeTimer = null;
  #seq = null; #sessionId = null; #attempts = 0; #ready = false; #stopped = true; #unansweredTicks = 0;

  constructor(options = {}) {
    const {
      token, intents = GATEWAY_INTENTS, url = GATEWAY_URL, logger = SILENT,
      webSocketFactory = defaultSocketFactory, timers = systemTimers(), limits = RECONNECT,
      handshakeTimeoutMs = DEFAULT_HANDSHAKE_TIMEOUT_MS, minHeartbeatIntervalMs = MIN_HEARTBEAT_INTERVAL_MS,
      onDispatch = () => {}, onReady = () => {}, onFatal = () => {},
    } = options;
    if (!token) throw new Error('Gateway 客户端缺少 DISCORD_BOT_TOKEN');
    this.#token = token; this.#intents = intents; this.#url = url; this.#logger = logger;
    this.#factory = webSocketFactory; this.#timers = timers; this.#limits = { ...RECONNECT, ...limits };
    this.#handshakeTimeoutMs = Number.isFinite(handshakeTimeoutMs) ? Math.max(0, handshakeTimeoutMs) : DEFAULT_HANDSHAKE_TIMEOUT_MS;
    this.#minHeartbeatIntervalMs = Number.isFinite(minHeartbeatIntervalMs) && minHeartbeatIntervalMs > 0 ? minHeartbeatIntervalMs : MIN_HEARTBEAT_INTERVAL_MS;
    this.#onDispatch = onDispatch; this.#onReady = onReady; this.#onFatal = onFatal;
  }

  get ready() { return this.#ready; }
  get reconnectAttempts() { return this.#attempts; }
  get seq() { return this.#seq; }
  get sessionId() { return this.#sessionId; }

  connect() {
    this.#stopped = false;
    this.#clearReconnect();
    if (this.#socket) this.#teardown();
    this.#open();
    return this;
  }

  disconnect() {
    this.#stopped = true;
    this.#clearReconnect();
    this.#teardown();
    this.#ready = false;
    this.#logger.info('gateway.disconnected', { action: 'stop' });
  }

  #clearHeartbeat() { if (this.#heartbeat !== null) { this.#timers.clearInterval(this.#heartbeat); this.#heartbeat = null; } }
  #clearHandshake() { if (this.#handshakeTimer !== null) { this.#timers.clearTimeout(this.#handshakeTimer); this.#handshakeTimer = null; } }
  #clearReconnect() { if (this.#reconnectTimer !== null) { this.#timers.clearTimeout(this.#reconnectTimer); this.#reconnectTimer = null; } }

  #open() {
    this.#clearHeartbeat();
    this.#clearHandshake();
    this.#ready = false;
    this.#unansweredTicks = 0;
    let socket;
    try { socket = this.#factory(this.#url); } catch (error) {
      this.#logger.error('gateway.open-failed', { action: 'reconnect', message: String(error?.message ?? error) });
      this.#startReconnect('open-failed');
      return;
    }
    this.#socket = socket;
    const openedAt = Date.now();
    const handlers = [
      ['message', (e) => { if (this.#socket === socket) this.#onRawFrame(e?.data ?? e); }],
      ['close', (e) => {
        if (this.#socket !== socket) return;
        this.#logger.warn('gateway.socket-closed', {
          action: 'reconnect', code: e?.code ?? null, reason: String(e?.reason ?? ''),
          wasClean: e?.wasClean === true, livedMs: Math.max(0, Date.now() - openedAt), ready: this.#ready === true,
        });
        this.#startReconnect('socket-close');
      }],
      ['error', () => { if (this.#socket === socket) this.#logger.warn('gateway.socket-error', { action: 'observe' }); }],
      ['open', () => { if (this.#socket === socket) this.#logger.debug('gateway.socket-open', { action: 'await-hello' }); }],
    ];
    for (const [ev, fn] of handlers) socket.addEventListener?.(ev, fn);
    this.#detach = () => { for (const [ev, fn] of handlers) socket.removeEventListener?.(ev, fn); };
    if (this.#handshakeTimeoutMs > 0) {
      this.#handshakeTimer = this.#timers.setTimeout(() => {
        this.#handshakeTimer = null;
        if (this.#stopped || this.#ready || this.#socket !== socket) return;
        this.#logger.warn('gateway.handshake-timeout', { action: 'reconnect', reason: 'handshake-timeout' });
        this.#startReconnect('handshake-timeout', 4000);
      }, this.#handshakeTimeoutMs);
    }
  }

  #teardown(closeCode = null, closeReason = '') {
    this.#clearHeartbeat();
    this.#clearHandshake();
    const socket = this.#socket;
    this.#socket = null;
    if (this.#detach) { try { this.#detach(); } catch {} this.#detach = null; }
    if (socket) { try { closeCode === null ? socket.close() : socket.close(closeCode, closeReason); } catch {} }
  }

  #startReconnect(reason, closeCode = null) {
    if (this.#stopped) return;
    this.#teardown(closeCode, reason);
    this.#ready = false; this.#seq = null; this.#sessionId = null;
    this.#attempts += 1;
    if (this.#attempts > this.#limits.maxAttempts) {
      this.#stopped = true;
      this.#clearReconnect();
      this.#logger.error('gateway.reconnect-exhausted', { action: 'exit', attempt: this.#attempts, reason });
      this.#onFatal(new Error(`Gateway 重连 ${this.#limits.maxAttempts} 次仍失败，进程退出`));
      return;
    }
    const delay = backoffDelay(this.#attempts, this.#limits);
    this.#logger.warn('gateway.reconnect-scheduled', { action: 'reconnect', attempt: this.#attempts, delayMs: delay, reason });
    this.#clearReconnect();
    this.#reconnectTimer = this.#timers.setTimeout(() => { this.#reconnectTimer = null; if (!this.#stopped) this.#open(); }, delay);
  }

  #send(payload) {
    if (!this.#socket) return false;
    try { this.#socket.send(JSON.stringify(payload)); return true; } catch (error) {
      this.#logger.warn('gateway.send-failed', { action: 'ignore', message: String(error?.message ?? error) });
      return false;
    }
  }

  #identify() {
    this.#logger.info('gateway.identify', { action: 'identify', intents: this.#intents });
    this.#send({ op: OP.IDENTIFY, d: { token: this.#token, intents: this.#intents, properties: { os: globalThis.process?.platform ?? 'unknown', browser: 'whale-discord-bot', device: 'whale-discord-bot' } } });
  }

  #heartbeatOnce() { this.#send({ op: OP.HEARTBEAT, d: this.#seq }); }

  #startHeartbeat(interval) {
    this.#clearHeartbeat();
    this.#unansweredTicks = 0;
    this.#logger.debug('gateway.heartbeat-start', { action: 'heartbeat', message: `${interval}ms` });
    this.#heartbeat = this.#timers.setInterval(() => {
      this.#unansweredTicks += 1;
      if (this.#unansweredTicks >= UNANSWERED_TICKS_BEFORE_RECONNECT) {
        this.#logger.warn('gateway.heartbeat-unanswered', { action: 'reconnect', ticks: this.#unansweredTicks, reason: 'no-ack' });
        this.#startReconnect('no-ack', 4000);
        return;
      }
      this.#heartbeatOnce();
    }, interval);
  }

  #onRawFrame(raw) {
    this.#unansweredTicks = 0;
    let frame;
    try { frame = JSON.parse(typeof raw === 'string' ? raw : String(raw)); } catch {
      this.#logger.warn('gateway.bad-frame', { action: 'ignore' });
      return;
    }
    if (!frame || typeof frame !== 'object') return;
    if (typeof frame.s === 'number') this.#seq = frame.s;
    if (frame.op === OP.HELLO) {
      const iv = Number(frame.d?.heartbeat_interval);
      this.#startHeartbeat(Math.max(this.#minHeartbeatIntervalMs, Number.isFinite(iv) && iv > 0 ? iv : 41250));
      this.#identify();
    } else if (frame.op === OP.HEARTBEAT) this.#heartbeatOnce();
    else if (frame.op === OP.RECONNECT) this.#startReconnect('op7');
    else if (frame.op === OP.INVALID_SESSION) { this.#logger.warn('gateway.invalid-session', { action: 're-identify' }); this.#startReconnect('op9'); }
    else if (frame.op === OP.DISPATCH) this.#onDispatchFrame(frame);
    else if (frame.op !== OP.HEARTBEAT_ACK) this.#logger.debug('gateway.unknown-op', { action: 'ignore', message: String(frame.op) });
  }

  #onDispatchFrame(frame) {
    const type = String(frame.t ?? '');
    if (!type) return;
    const data = frame.d ?? {};
    if (type === 'READY') {
      this.#ready = true; this.#attempts = 0; this.#clearHandshake();
      this.#sessionId = data?.session_id ? String(data.session_id) : null;
      try { this.#onReady(data); } catch (e) { this.#logger.error('gateway.ready-handler-failed', { action: 'ignore', message: String(e?.message ?? e) }); }
    }
    try { this.#onDispatch(type, data); } catch (e) { this.#logger.error('gateway.dispatch-failed', { action: 'ignore', message: String(e?.message ?? e) }); }
  }
}

export class RestError extends Error {
  constructor(message, detail = {}) {
    super(message);
    this.name = 'RestError';
    this.status = detail.status ?? null;
    this.method = detail.method ?? null;
    this.path = detail.path ?? null;
    this.detail = detail.detail ?? null;
  }
}

export function createRestClient(options = {}) {
  const { token, baseUrl = DISCORD_API_BASE, fetchImpl = globalThis.fetch, sleep = defaultSleep, logger = SILENT, maxAttempts = 2, timeoutMs = 20000, userAgent = 'DiscordBot (whale-dsh, 0.1.0)' } = options;
  if (!token) throw new Error('Discord 接口客户端缺少 DISCORD_BOT_TOKEN');
  if (typeof fetchImpl !== 'function') throw new Error('Discord 接口客户端缺少 fetch 实现');
  const root = String(baseUrl).replace(/\/+$/, '');
  const headers = { authorization: `Bot ${token}`, 'content-type': 'application/json', 'user-agent': userAgent };

  async function request(method, pathname, { body, attempts = maxAttempts } = {}) {
    const result = await fetchWithRetry({
      url: `${root}${pathname}`,
      init: { method, headers, body: body === undefined ? undefined : JSON.stringify(body) },
      fetchImpl, sleep, timeoutMs, maxAttempts: attempts,
      onRateLimit: ({ attempt, last, waitMs }) => logger.warn('rest.rate-limited', { action: last ? 'give-up' : 'retry', path: pathname, attempt, waitMs }),
    });
    if (result.rateLimited) throw new RestError('Discord 接口限流，重试后仍失败', { status: 429, method, path: pathname });
    if (result.response.status === 204) return null;
    if (!result.response.ok) throw new RestError(`Discord 接口返回 HTTP ${result.response.status}`, { status: result.response.status, method, path: pathname });
    return result.response.json();
  }

  const query = (params) => {
    const search = new URLSearchParams();
    for (const [k, v] of Object.entries(params)) if (v != null) search.set(k, String(v));
    const t = search.toString();
    return t ? `?${t}` : '';
  };

  return {
    request,
    getGuild: (id) => request('GET', `/guilds/${id}`),
    getGuildChannels: (id) => request('GET', `/guilds/${id}/channels`),
    getChannel: (id) => request('GET', `/channels/${id}`),
    getMessage: (cid, mid) => request('GET', `/channels/${cid}/messages/${mid}`),
    getMessages: (cid, params = {}) => request('GET', `/channels/${cid}/messages${query(params)}`),
    createMessage: (cid, payload) => request('POST', `/channels/${cid}/messages`, { body: payload }),
    editChannel: (cid, payload) => request('PATCH', `/channels/${cid}`, { body: payload }),
  };
}
