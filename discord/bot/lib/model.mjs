// magpie OpenAI 兼容客户端：严格 JSON 输出、空内容升级重试、429 退避。
import { defaultSleep, fetchWithRetry } from './http.mjs';

const SILENT = Object.freeze({ debug() {}, info() {}, warn() {}, error() {} });
export const MAX_REPLY_CHARS = 1600;
export const DEFAULT_MAX_TOKENS_LADDER = Object.freeze([1200, 2000]);
export const DEFAULT_REQUEST_ATTEMPTS = 2;

const TRUNCATE_MARK = '\n...(truncated, the reply was too long)...\n';
const CATEGORIES = new Set(['bug', 'feature', 'help', 'other']);
const SEVERITIES = new Set(['low', 'medium', 'high']);

export class ModelError extends Error {
  constructor(message, detail = null) {
    super(message);
    this.name = 'ModelError';
    this.detail = detail;
    this.rateLimited = Boolean(detail?.rateLimited);
  }
}

function tryParseObject(candidate) {
  try {
    const v = JSON.parse(candidate);
    return v && typeof v === 'object' && !Array.isArray(v) ? v : null;
  } catch { return null; }
}

// 单趟顶层平衡花括号扫描（O(N)）；存在未闭合前缀 { 时回退尝试其下直接闭合块。
function scanBalancedObject(source) {
  const openStack = [];
  const deferred = [];
  let inString = false;
  let escaped = false;
  for (let i = 0; i < source.length; i += 1) {
    if (openStack.length === 0) {
      const next = source.indexOf('{', i);
      if (next === -1) break;
      i = next;
      inString = false;
      escaped = false;
      openStack.push(i);
      continue;
    }
    const ch = source[i];
    if (inString) {
      if (escaped) escaped = false;
      else if (ch === '\\') escaped = true;
      else if (ch === '"') inString = false;
      continue;
    }
    if (ch === '"') { inString = true; continue; }
    if (ch === '{') openStack.push(i);
    else if (ch === '}') {
      const start = openStack.pop();
      if (openStack.length === 0) {
        const parsed = tryParseObject(source.slice(start, i + 1));
        if (parsed) return parsed;
        deferred.length = 0;
      } else {
        deferred.push(openStack.length, start, i + 1);
      }
    }
  }
  if (openStack.length > 0 && deferred.length > 0) {
    const depth = openStack.length;
    const after = openStack[depth - 1];
    for (let i = 0; i < deferred.length; i += 3) {
      if (deferred[i] === depth && deferred[i + 1] > after) {
        const parsed = tryParseObject(source.slice(deferred[i + 1], deferred[i + 2]));
        if (parsed) return parsed;
      }
    }
  }
  return null;
}

export function extractJson(text) {
  if (typeof text !== 'string') return null;
  const source = text.trim();
  if (!source) return null;
  if (source.charCodeAt(0) === 123 && source.charCodeAt(source.length - 1) === 125) {
    const direct = tryParseObject(source);
    if (direct) return direct;
  }
  if (source.includes('```')) {
    const pattern = /```[a-zA-Z0-9_-]*\s*\n?([\s\S]*?)```/g;
    for (let m = pattern.exec(source); m !== null; m = pattern.exec(source)) {
      const body = (m[1] ?? '').trim();
      const parsed = body ? tryParseObject(body) : null;
      if (parsed) return parsed;
    }
  }
  return source.includes('{') ? scanBalancedObject(source) : null;
}

const uniqueKeys = (list) => [...new Set(list.map((x) => String(x).trim()).filter(Boolean))];

function normalizeFields(raw) {
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return {};
  const fields = {};
  for (const [k, v] of Object.entries(raw)) {
    if (typeof k === 'string' && k) fields[k] = v == null ? '' : String(v).trim();
  }
  return fields;
}

export function parseModelResult(text, options = {}) {
  const raw = extractJson(text);
  if (!raw) return null;
  const reply = typeof raw.reply === 'string' ? raw.reply.trim() : '';
  if (!reply) return null;
  const category = String(raw.category ?? '').trim().toLowerCase();
  const severity = String(raw.severity ?? '').trim().toLowerCase();
  const fields = normalizeFields(raw.fields);
  const reqKeys = Array.isArray(options.requiredKeys) ? options.requiredKeys : [];
  const declared = Array.isArray(raw.missing) ? raw.missing : (Array.isArray(raw.missing_info) ? raw.missing_info : null);
  const missing = declared === null
    ? uniqueKeys(reqKeys.filter((k) => typeof k === 'string' && k && !fields[k]))
    : uniqueKeys(declared);
  return {
    category: CATEGORIES.has(category) ? category : 'other',
    severity: SEVERITIES.has(severity) ? severity : 'medium',
    escalate: raw.escalate === true,
    fields,
    missing,
    missing_info: missing,
    reply,
  };
}

export function truncateReply(text, limit = MAX_REPLY_CHARS) {
  const value = typeof text === 'string' ? text.trim() : '';
  const cap = Math.max(1, Math.trunc(limit));
  if (value.length <= cap) return value;
  if (cap <= TRUNCATE_MARK.length) return value.slice(0, cap);
  const tail = Math.max(0, Math.floor((cap - TRUNCATE_MARK.length) * 0.45));
  return `${value.slice(0, cap - TRUNCATE_MARK.length - tail)}${TRUNCATE_MARK}${value.slice(value.length - tail)}`;
}

export function createModelClient(options = {}) {
  const {
    baseUrl = 'http://127.0.0.1:3425', model = '', apiKey = '', fetchImpl = globalThis.fetch,
    logger = SILENT, sleep = defaultSleep, maxTokensLadder = DEFAULT_MAX_TOKENS_LADDER,
    requestAttempts = DEFAULT_REQUEST_ATTEMPTS, temperature = 0.2, timeoutMs = 120000,
  } = options;
  if (typeof fetchImpl !== 'function') throw new Error('模型客户端缺少 fetch 实现');
  const endpoint = `${String(baseUrl).replace(/\/+$/, '')}/v1/chat/completions`;
  const headers = { 'content-type': 'application/json', ...(apiKey ? { authorization: `Bearer ${apiKey}` } : {}) };

  async function requestOnce(messages, maxTokens) {
    const result = await fetchWithRetry({
      url: endpoint,
      init: { method: 'POST', headers, body: JSON.stringify({ model, messages, max_tokens: maxTokens, temperature, stream: false }) },
      fetchImpl, sleep, timeoutMs, maxAttempts: requestAttempts,
      onRateLimit: ({ attempt, last, waitMs }) => logger.warn('model.rate-limited', { action: last ? 'give-up' : 'retry', attempt, waitMs }),
    });
    if (result.rateLimited) throw new ModelError('模型服务限流，重试后仍失败', { status: 429, rateLimited: true });
    if (!result.response.ok) throw new ModelError(`模型服务返回 HTTP ${result.response.status}`, { status: result.response.status });
    const content = (await result.response.json())?.choices?.[0]?.message?.content;
    return typeof content === 'string' ? content : '';
  }

  return {
    endpoint,
    get model() { return model; },
    async complete({ system = '', user = '', requiredKeys = [] } = {}) {
      const messages = [...(system ? [{ role: 'system', content: system }] : []), { role: 'user', content: String(user ?? '') }];
      let lastReason = '未知原因';
      for (let i = 0; i < maxTokensLadder.length; i += 1) {
        const maxTokens = maxTokensLadder[i];
        const action = i + 1 < maxTokensLadder.length ? 'upgrade' : 'degrade';
        let content = '';
        try { content = await requestOnce(messages, maxTokens); } catch (error) {
          if (error?.rateLimited) throw error;
          lastReason = error?.message ?? '模型请求异常';
          logger.warn('model.request-failed', { action, maxTokens, message: lastReason });
          continue;
        }
        const result = parseModelResult(content, { requiredKeys });
        if (result) return { result, maxTokens, upgrades: i };
        lastReason = content.trim() ? '模型返回内容不是合法 JSON' : '模型返回内容为空';
        logger.warn('model.invalid-output', { action, maxTokens, reason: lastReason });
      }
      throw new ModelError(`模型输出不可用：${lastReason}`);
    },
  };
}
