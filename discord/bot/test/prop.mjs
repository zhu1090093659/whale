// 零依赖确定性种子属性测试框架（SplitMix32 + Mulberry32 + 通用缩减器）。
export const DEFAULT_SEED = (() => {
  const raw = Number(globalThis.process?.env?.PROP_SEED);
  return Number.isFinite(raw) ? (raw >>> 0) : 0x5eeda11;
})();

export function splitmix32(seed) {
  let s = seed >>> 0;
  return () => {
    s = (s + 0x9e3779b9) >>> 0;
    let z = Math.imul(s ^ (s >>> 16), 0x85ebca6b) >>> 0;
    z = Math.imul(z ^ (z >>> 13), 0xc2b2ae35) >>> 0;
    return (z ^ (z >>> 16)) >>> 0;
  };
}

export function mulberry32(seed) {
  let s = seed >>> 0;
  return () => {
    s = (s + 0x6d2b79f5) >>> 0;
    let t = Math.imul(s ^ (s >>> 15), 1 | s);
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

export function createRng(seed = DEFAULT_SEED) {
  const next = mulberry32(splitmix32(seed)());
  const rng = {
    next,
    int: (min, max) => { const lo = Math.trunc(min), hi = Math.trunc(max); return hi <= lo ? lo : lo + Math.floor(next() * (hi - lo + 1)); },
    bool: (prob = 0.5) => next() < prob,
    pick: (list) => list[rng.int(0, list.length - 1)],
    shuffle: (list) => {
      const copy = list.slice();
      for (let i = copy.length - 1; i > 0; i -= 1) { const j = rng.int(0, i); [copy[i], copy[j]] = [copy[j], copy[i]]; }
      return copy;
    },
    string: (minLen, maxLen, alphabet = 'abcdefghijklmnopqrstuvwxyz0123456789_- ') => {
      const len = rng.int(minLen, maxLen);
      let out = '';
      for (let i = 0; i < len; i += 1) out += alphabet[rng.int(0, alphabet.length - 1)];
      return out;
    },
    array: (genItem, minLen, maxLen) => Array.from({ length: rng.int(minLen, maxLen) }, (_, i) => genItem(rng, i)),
  };
  return rng;
}

export function shrinkValue(value) {
  const out = [];
  if (typeof value === 'number' && Number.isFinite(value)) {
    if (value !== 0) out.push(0);
    if (Math.abs(value) > 1) out.push(Math.trunc(value / 2));
  } else if (typeof value === 'string' && value.length > 0) {
    out.push('');
    if (value.length > 1) { const h = value.length >> 1; out.push(value.slice(0, h), value.slice(h)); }
  } else if (Array.isArray(value) && value.length > 0) {
    out.push([]);
    if (value.length > 1) {
      const h = value.length >> 1;
      out.push(value.slice(0, h), value.slice(h));
      for (let i = 0; i < Math.min(value.length, 6); i += 1) out.push([...value.slice(0, i), ...value.slice(i + 1)]);
    }
  } else if (value && typeof value === 'object') {
    for (const [k, v] of Object.entries(value)) for (const s of shrinkValue(v)) out.push({ ...value, [k]: s });
  }
  return out;
}

const wrapFail = (label, run, seed, best, bestErr) => Object.assign(new Error(`[${label}] failed at run=${run} seed=${seed} shrunk=${JSON.stringify(best)}: ${bestErr?.message ?? bestErr}`), { cause: bestErr });

export async function forallAsync(label, { seed = DEFAULT_SEED, runs = 100, gen, shrink = shrinkValue }, predicate) {
  const rng = createRng(seed);
  for (let run = 0; run < runs; run += 1) {
    const sample = gen(rng, run);
    try { await predicate(sample, run); } catch (error) {
      let best = sample, bestErr = error;
      for (let round = 0; round < 20; round += 1) {
        let improved = false;
        for (const cand of shrink(best)) {
          try { await predicate(cand, run); } catch (e) { best = cand; bestErr = e; improved = true; break; }
        }
        if (!improved) break;
      }
      throw wrapFail(label, run, seed, best, bestErr);
    }
  }
}

export function forall(label, { seed = DEFAULT_SEED, runs = 100, gen, shrink = shrinkValue }, predicate) {
  const rng = createRng(seed);
  for (let run = 0; run < runs; run += 1) {
    const sample = gen(rng, run);
    try { predicate(sample, run); } catch (error) {
      let best = sample, bestErr = error;
      for (let round = 0; round < 20; round += 1) {
        let improved = false;
        for (const cand of shrink(best)) {
          try { predicate(cand, run); } catch (e) { best = cand; bestErr = e; improved = true; break; }
        }
        if (!improved) break;
      }
      throw wrapFail(label, run, seed, best, bestErr);
    }
  }
}
