// 去重与冷却状态：纯函数负责判定，StateStore 负责 O(1) 索引与串行原子落盘。
import { mkdir, readFile, rename, unlink, writeFile } from 'node:fs/promises';
import path from 'node:path';

export const STATE_FILENAME = 'state.json';
export const DEFAULT_LIMITS = Object.freeze({ maxAutoRepliesPerThread: 3, minIntervalMs: 10 * 60 * 1000, maxTrackedMessageIds: 5000 });
export const emptyState = () => ({ version: 1, updatedAt: null, processedMessageIds: [], threads: {} });
const keepLimit = (limits) => Math.max(1, Math.trunc(limits?.maxTrackedMessageIds ?? DEFAULT_LIMITS.maxTrackedMessageIds));

export function normalizeState(raw, limits = DEFAULT_LIMITS) {
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return emptyState();
  const ids = Array.isArray(raw.processedMessageIds) ? raw.processedMessageIds.filter((id) => typeof id === 'string' && id.length > 0) : [];
  const threads = {};
  const rawThreads = raw.threads && typeof raw.threads === 'object' && !Array.isArray(raw.threads) ? raw.threads : {};
  for (const [k, v] of Object.entries(rawThreads)) {
    if (!k || !v || typeof v !== 'object' || Array.isArray(v)) continue;
    threads[k] = { count: Number.isFinite(v.count) ? Math.max(0, Math.trunc(v.count)) : 0, lastReplyAt: Number.isFinite(v.lastReplyAt) ? Math.trunc(v.lastReplyAt) : null };
  }
  return { version: 1, updatedAt: typeof raw.updatedAt === 'string' ? raw.updatedAt : null, processedMessageIds: ids.slice(-keepLimit(limits)), threads };
}

export function decideReply({ state, messageId, threadId, now, limits = DEFAULT_LIMITS, processedSet = null }) {
  const current = state ?? emptyState();
  if (messageId) {
    const key = String(messageId);
    const seen = processedSet ? processedSet.has(key) : (Array.isArray(current.processedMessageIds) && current.processedMessageIds.includes(key));
    if (seen) return { ok: false, reason: 'duplicate-message', count: null };
  }
  const record = (current.threads ?? {})[String(threadId)];
  const count = record?.count ?? 0;
  if (count >= (limits.maxAutoRepliesPerThread ?? DEFAULT_LIMITS.maxAutoRepliesPerThread)) return { ok: false, reason: 'thread-limit', count };
  const lastReplyAt = record?.lastReplyAt ?? null;
  const minIntervalMs = limits.minIntervalMs ?? DEFAULT_LIMITS.minIntervalMs;
  if (Number.isFinite(lastReplyAt) && Number.isFinite(now) && now - lastReplyAt < minIntervalMs) {
    return { ok: false, reason: 'thread-cooldown', count, waitMs: minIntervalMs - (now - lastReplyAt) };
  }
  return { ok: true, reason: null, count };
}

export function recordReply({ state, messageId, threadId, now, limits = DEFAULT_LIMITS }) {
  const base = normalizeState(state ?? emptyState(), limits);
  const ids = messageId ? [...base.processedMessageIds, String(messageId)].slice(-keepLimit(limits)) : base.processedMessageIds;
  const key = String(threadId);
  const prev = base.threads[key] ?? { count: 0, lastReplyAt: null };
  const stamp = Number.isFinite(now) ? now : Date.now();
  return { version: 1, updatedAt: new Date(stamp).toISOString(), processedMessageIds: ids, threads: { ...base.threads, [key]: { count: prev.count + 1, lastReplyAt: stamp } } };
}

export class StateStore {
  #value = emptyState();
  #processedCounts = new Map();
  #dirEnsured = false;
  #saveChain = Promise.resolve();
  #saveSeq = 0;

  constructor({ file, limits = DEFAULT_LIMITS, logger = null }) {
    if (!file) throw new Error('状态存储缺少文件路径');
    Object.assign(this, { file, limits, logger, recovered: false });
    this.#rebuildIndex();
  }

  get value() { return this.#value; }
  set value(next) { this.#value = next ?? emptyState(); this.#rebuildIndex(); }
  get state() { return this.#value; }
  get processedSet() { return this.#processedCounts; }

  #rebuildIndex() {
    this.#processedCounts.clear();
    for (const id of Array.isArray(this.#value?.processedMessageIds) ? this.#value.processedMessageIds : []) {
      this.#processedCounts.set(id, (this.#processedCounts.get(id) ?? 0) + 1);
    }
  }

  async load() {
    try {
      const parsed = JSON.parse(await readFile(this.file, 'utf8'));
      if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) throw new Error('状态根节点不是对象');
      this.value = normalizeState(parsed, this.limits);
      this.recovered = false;
    } catch (error) {
      const missing = error?.code === 'ENOENT';
      this.value = emptyState();
      this.recovered = !missing;
      if (!missing) this.logger?.warn('state.rebuilt', { action: 'rebuild', message: String(error?.message ?? error).slice(0, 200) });
    }
    return this.#value;
  }

  decide({ messageId, threadId, now, limits = this.limits }) {
    return decideReply({ state: this.#value, messageId, threadId, now, limits, processedSet: this.#processedCounts });
  }

  async record({ messageId, threadId, now }) {
    const keep = keepLimit(this.limits);
    const stamp = Number.isFinite(now) ? now : Date.now();
    this.#value.version = 1;
    this.#value.updatedAt = new Date(stamp).toISOString();
    if (!Array.isArray(this.#value.processedMessageIds)) { this.#value.processedMessageIds = []; this.#processedCounts.clear(); }
    if (messageId) {
      const msgKey = String(messageId);
      const ids = this.#value.processedMessageIds;
      ids.push(msgKey);
      this.#processedCounts.set(msgKey, (this.#processedCounts.get(msgKey) ?? 0) + 1);
      while (ids.length > keep) {
        const dropped = ids.shift();
        const rem = (this.#processedCounts.get(dropped) ?? 1) - 1;
        if (rem <= 0) this.#processedCounts.delete(dropped);
        else this.#processedCounts.set(dropped, rem);
      }
    }
    if (!this.#value.threads || typeof this.#value.threads !== 'object' || Array.isArray(this.#value.threads)) this.#value.threads = {};
    const key = String(threadId);
    this.#value.threads[key] = { count: (this.#value.threads[key]?.count ?? 0) + 1, lastReplyAt: stamp };
    await this.save();
    return this.#value;
  }

  save() {
    const task = this.#saveChain.then(() => this.#writeOnce());
    this.#saveChain = task.catch(() => {});
    return task;
  }

  async #writeOnce() {
    if (!this.#dirEnsured) { await mkdir(path.dirname(this.file), { recursive: true }); this.#dirEnsured = true; }
    const tmp = `${this.file}.${process.pid}.${(this.#saveSeq += 1)}.tmp`;
    try {
      await writeFile(tmp, `${JSON.stringify(this.#value)}\n`, 'utf8');
      await rename(tmp, this.file);
    } catch (error) {
      if (error?.code === 'ENOENT') this.#dirEnsured = false;
      await unlink(tmp).catch(() => {});
      throw error;
    }
  }
}
