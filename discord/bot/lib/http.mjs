// 共享 HTTP 限流退避与超时工具：供 model.mjs、gateway.mjs 与 provision.mjs 复用。
export const MAX_RATE_LIMIT_WAIT_SECONDS = 60;
export const MAX_RATE_LIMIT_WAIT_MS = MAX_RATE_LIMIT_WAIT_SECONDS * 1000;

export const defaultSleep = (ms) => new Promise((r) => setTimeout(r, Math.max(0, ms)));
export function safeJsonParse(text) {
  try { return JSON.parse(text); } catch { return null; }
}

const toFiniteSeconds = (raw) => {
  if (raw == null || (typeof raw === 'string' && raw.trim() === '')) return Number.NaN;
  const v = Number(raw);
  return Number.isFinite(v) ? v : Number.NaN;
};

export function clampRetryAfterMs(rawSeconds) {
  const s = toFiniteSeconds(rawSeconds);
  return !Number.isFinite(s) || s < 0 ? 1000 : Math.min(Math.round(s * 1000), MAX_RATE_LIMIT_WAIT_MS);
}

export async function readRetryAfterMs(response, parsedBody = undefined) {
  let raw = Number.NaN;
  if (parsedBody !== undefined) raw = toFiniteSeconds(parsedBody?.retry_after);
  else try { raw = toFiniteSeconds((await response.json())?.retry_after); } catch {}
  if (!Number.isFinite(raw)) raw = toFiniteSeconds(response?.headers?.get?.('retry-after'));
  return clampRetryAfterMs(raw);
}

export async function fetchWithRetry({ url, init, fetchImpl, sleep = defaultSleep, timeoutMs = 20000, maxAttempts = 2, readText = false, onRateLimit = null }) {
  const attempts = Math.max(1, Math.trunc(maxAttempts));
  for (let attempt = 1; attempt <= attempts; attempt += 1) {
    const signal = typeof AbortSignal?.timeout === 'function' ? AbortSignal.timeout(timeoutMs) : undefined;
    const response = await fetchImpl(url, signal === undefined ? init : { ...init, signal });
    const text = readText ? await response.text() : undefined;
    if (response.status === 429) {
      const waitMs = await readRetryAfterMs(response, readText ? safeJsonParse(text) : undefined);
      const last = attempt >= attempts;
      if (onRateLimit) onRateLimit({ attempt, maxAttempts: attempts, last, waitMs });
      if (last) return { rateLimited: true, response, text };
      await sleep(waitMs);
      continue;
    }
    return { rateLimited: false, response, text };
  }
  return { rateLimited: true, response: null, text: undefined };
}
