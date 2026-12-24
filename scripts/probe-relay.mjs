// 协议测量通道（relay lane）：对可配置 origin 采样协议面，打印一张测量卡。
//
// 用法：node scripts/probe-relay.mjs [origin]
//   PROBE_ORIGIN       被测 origin，默认中继 https://8957f5eb13560cdc.dsh-market.com
//   PROBE_TOKEN_ORIGIN mint 一次性令牌的 origin，默认 http://127.0.0.1:49443
//                      （中继不代理 /remote-bridge/pair/token：实测返回 403，
//                        所以令牌在 loopback 上取，socket 仍连被测 origin）
//   PROBE_N            每个指标的样本数，默认 5（1..50）
//   PROBE_CAP          在 hello 里声明的能力，逗号分隔，默认两个基线能力 + frame.deflate.v1
//
// 声明 frame.deflate.v1 之后宿主可能把大帧压成 binary 帧发来（payload 是 RFC 1951
// 裸 DEFLATE），所以脚本按 text/binary 分别记帧数，并把 wire 字节与解压后文本字节
// 分开报——两者的比值就是压缩后的占比。
//
// 卡片只有耗时、字节数、帧数与 id：令牌、会话标题、提示词、帧体一律不打印。
// 配对代码与 scripts/ios-probe.mjs 相同：mint 令牌 → pair.begin → 签 nonce → pair.finish。

import { generateKeyPairSync, sign, verify as verifySignature } from 'node:crypto'
import tls from 'node:tls'
import { inflateRawSync } from 'node:zlib'

const DEFAULT_ORIGIN = 'https://8957f5eb13560cdc.dsh-market.com'
const DEFAULT_TOKEN_ORIGIN = 'http://127.0.0.1:49443'
const DEFAULT_CAPS = 'session.snapshot.trim.v1,session.snapshot.page.v1,frame.deflate.v1'
const TITLE_IDS = 20
const SNAPSHOT_SESSIONS = 3
const MAX_SAMPLES = 50
const OPEN_TIMEOUT_MS = 30000
const PREFLIGHT_TIMEOUT_MS = 10000
const CALL_TIMEOUT_MS = 120000

const originArg = process.argv[2]
const origin = normalizeOrigin(originArg ?? process.env.PROBE_ORIGIN ?? DEFAULT_ORIGIN)
const originSource = originArg !== undefined
  ? '命令行参数'
  : (process.env.PROBE_ORIGIN ? 'PROBE_ORIGIN' : '默认值（PROBE_ORIGIN 未设置）')
const tokenOrigin = normalizeOrigin(process.env.PROBE_TOKEN_ORIGIN ?? DEFAULT_TOKEN_ORIGIN)
const CAPS = (process.env.PROBE_CAP ?? DEFAULT_CAPS).split(',').map((cap) => cap.trim()).filter(Boolean)
const sampleCount = readSamples(process.env.PROBE_N ?? '5')

const traffic = {
  bytesSent: 0, framesSent: 0, bytesRecv: 0, framesRecv: 0,
  textFrames: 0, binaryFrames: 0, bytesInflated: 0, inflateFailures: 0,
  nonText: 0, unparsable: 0, orphan: 0,
}
const keys = keypair()

function normalizeOrigin(value) {
  let text = String(value).trim().replace(/\/+$/, '')
  if (/^wss:\/\//.test(text)) text = 'https://' + text.slice(6)
  if (/^ws:\/\//.test(text)) text = 'http://' + text.slice(5)
  if (!/^https?:\/\//.test(text)) fail('bad-origin', `origin 必须以 http:// 或 https:// 开头：${text}`)
  try { new URL(text) } catch { fail('bad-origin', `origin 不是合法 URL：${text}`) }
  return text
}

function readSamples(raw) {
  const value = Number(raw)
  if (!Number.isInteger(value) || value < 1 || value > MAX_SAMPLES) {
    fail('bad-sample-count', `PROBE_N 需要 1..${MAX_SAMPLES} 的整数，实得 ${JSON.stringify(raw)}`)
  }
  return value
}

function fail(code, message) {
  console.error(`测量失败（${code}）：${message}`)
  process.exit(1)
}

const codeOf = (frame) => (typeof frame?.e?.code === 'string' ? frame.e.code : 'unknown')

function keypair() {
  const { publicKey, privateKey } = generateKeyPairSync('ec', { namedCurve: 'prime256v1' })
  const spkiDer = publicKey.export({ type: 'spki', format: 'der' })
  return {
    // 配对字段一律 UNPADDED BASE64URL，与 host 的 base64UrlDecode 一致。
    spki: spkiDer.toString('base64url'),
    sign(bytes) {
      const raw = sign('sha256', bytes, { key: privateKey, dsaEncoding: 'ieee-p1363' })
      if (!verifySignature('sha256', bytes, { key: publicKey, dsaEncoding: 'ieee-p1363' }, raw)) {
        throw new Error('本地 ES256 自检失败')
      }
      return raw.toString('base64url')
    },
  }
}

function describeError(event) {
  const error = event?.error
  const parts = [error?.code, error?.message, event?.message]
    .filter((value) => typeof value === 'string' && value !== '')
  return parts.length > 0 ? parts.join(' / ') : (error?.name ?? 'error')
}

function frameBytes(data) {
  if (typeof data === 'string') return Buffer.byteLength(data)
  if (data instanceof ArrayBuffer) return data.byteLength
  if (ArrayBuffer.isView(data)) return data.byteLength
  if (typeof data?.size === 'number') return data.size
  return 0
}

// frame.deflate.v1：binary 帧的 payload 是 deflateRaw(原本的 JSON 文本)，即 RFC 1951
// 裸 DEFLATE，与宿主侧的 deflateRawSync 同一种字节流。解不开返回 null：不猜内容、
// 不拿半个帧继续解析，只记一次解压失败。
function inflateFrame(data) {
  try {
    if (data instanceof ArrayBuffer) return inflateRawSync(Buffer.from(data)).toString('utf8')
    if (ArrayBuffer.isView(data)) {
      return inflateRawSync(Buffer.from(data.buffer, data.byteOffset, data.byteLength)).toString('utf8')
    }
    return null
  } catch {
    return null
  }
}

function connectSocket(base) {
  const url = base.replace(/^http/, 'ws') + '/ios/v1'
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(url)
    // 定成 arraybuffer：解压要的是同步字节，Blob 会把整条消息处理改成异步。
    ws.binaryType = 'arraybuffer'
    const pending = new Map()
    let nextId = 0
    let opened = false
    let closedReason = null
    const startedAt = performance.now()
    const rejectPending = (error) => {
      for (const entry of pending.values()) { clearTimeout(entry.timer); entry.reject(error) }
      pending.clear()
    }
    const openTimer = setTimeout(() => {
      closedReason = `连接超时 ${OPEN_TIMEOUT_MS}ms`
      try { ws.close() } catch {}
      reject(new Error(closedReason))
    }, OPEN_TIMEOUT_MS)

    ws.addEventListener('open', () => {
      clearTimeout(openTimer)
      if (opened) return
      opened = true
      resolve({
        dialMs: performance.now() - startedAt,
        call(method, payload = {}) {
          const id = ++nextId
          const text = JSON.stringify({ t: 'req', id, m: method, p: payload })
          const reqBytes = Buffer.byteLength(text)
          const sentAt = performance.now()
          return new Promise((res, rej) => {
            const timer = setTimeout(() => {
              pending.delete(id)
              rej(new Error(`${method} 超时 ${CALL_TIMEOUT_MS}ms`))
            }, CALL_TIMEOUT_MS)
            pending.set(id, { resolve: res, reject: rej, timer, sentAt, reqBytes })
            ws.send(text)
            traffic.bytesSent += reqBytes
            traffic.framesSent += 1
          })
        },
        close() {
          return new Promise((done) => {
            let settled = false
            const finish = () => { if (settled) return; settled = true; clearTimeout(grace); done() }
            const grace = setTimeout(finish, 2000)
            ws.addEventListener('close', finish, { once: true })
            try { ws.close() } catch { finish() }
          })
        },
      })
    }, { once: true })

    ws.addEventListener('message', (event) => {
      const data = event.data
      const wireBytes = frameBytes(data)
      traffic.bytesRecv += wireBytes
      traffic.framesRecv += 1
      const binary = typeof data !== 'string'
      let text = data
      if (binary) {
        traffic.nonText += 1
        traffic.binaryFrames += 1
        text = inflateFrame(data)
        if (text === null) { traffic.inflateFailures += 1; return }
      } else {
        traffic.textFrames += 1
      }
      const inflatedBytes = Buffer.byteLength(text)
      traffic.bytesInflated += inflatedBytes
      let frame
      try { frame = JSON.parse(text) } catch { traffic.unparsable += 1; return }
      if (frame.t === 'ping') {
        const pong = JSON.stringify({ t: 'pong', ts: frame.ts })
        ws.send(pong)
        traffic.bytesSent += Buffer.byteLength(pong)
        traffic.framesSent += 1
        return
      }
      if (frame.t !== 'res') return
      const entry = pending.get(frame.id)
      if (!entry) { traffic.orphan += 1; return }
      pending.delete(frame.id)
      clearTimeout(entry.timer)
      entry.resolve({
        frame,
        rttMs: performance.now() - entry.sentAt,
        reqBytes: entry.reqBytes,
        resBytes: wireBytes,
        inflatedBytes,
        binary,
      })
    })

    // 握手失败时 undici 的错误对象常常没有消息，所以这里同时记错误名和 close code。
    let preOpenError = null
    ws.addEventListener('error', (event) => {
      const reason = describeError(event)
      if (!opened) preOpenError = reason
      else rejectPending(new Error(reason))
    })

    ws.addEventListener('close', (event) => {
      const detail = [preOpenError, `close code=${event.code ?? '?'}`].filter(Boolean).join('，')
      if (!opened) { clearTimeout(openTimer); reject(new Error(closedReason ?? `握手未完成（${detail}）`)) }
      else rejectPending(new Error(closedReason ?? `socket 关闭（${detail}）`))
    })
  })
}

// 传输协议只作证据：平台 WebSocket 只做 HTTP/1.1 Upgrade，这里先看服务端在
// h2 与 http/1.1 之间选什么，卡片据此说明「没走 HTTP/2」不是靠假设。
async function alpnPreflight(base) {
  const url = new URL(base)
  if (url.protocol !== 'https:') return { kind: 'plaintext', detail: `${url.protocol}// 明文连接，无 TLS/ALPN` }
  return await new Promise((resolve) => {
    let settled = false
    let socket = null
    const finish = (value) => {
      if (settled) return
      settled = true
      try { socket?.destroy() } catch {}
      resolve(value)
    }
    socket = tls.connect({
      host: url.hostname,
      port: Number(url.port || 443),
      servername: url.hostname,
      ALPNProtocols: ['h2', 'http/1.1'],
    }, () => finish({ kind: 'tls', alpn: socket.alpnProtocol || '(none)' }))
    socket.setTimeout(PREFLIGHT_TIMEOUT_MS, () => finish({ kind: 'error', detail: `TLS 预检超时 ${PREFLIGHT_TIMEOUT_MS}ms` }))
    socket.on('error', (error) => finish({ kind: 'error', detail: `TLS 预检失败：${error.code ?? error.message}` }))
  })
}

async function openSocket(base, label) {
  const attempts = []
  for (let attempt = 1; attempt <= 2; attempt += 1) {
    try {
      const socket = await connectSocket(base)
      return { socket, attempts }
    } catch (error) {
      attempts.push(`第 ${attempt} 次：${String(error?.message ?? error)}`)
      if (attempt === 2) fail('transport-open-failed', `${label} 连不上 ${base}/ios/v1 — ${attempts.join('；')}`)
    }
  }
}

async function tryMint(base) {
  try {
    const res = await fetch(`${base}/remote-bridge/pair/token`)
    if (!res.ok) return { ok: false, status: `HTTP ${res.status}` }
    const body = await res.json()
    if (typeof body?.token !== 'string' || body.token === '') return { ok: false, status: '应答里没有 token' }
    return { ok: true, token: body.token }
  } catch (error) {
    return { ok: false, status: `请求失败：${error?.message ?? error}` }
  }
}

async function mintToken() {
  const route = '/remote-bridge/pair/token'
  const direct = await tryMint(origin)
  if (direct.ok) return { token: direct.token, source: origin + route, rejected: null }
  if (tokenOrigin === origin) fail('token-mint-failed', `${origin}${route} 失败：${direct.status}`)
  const fallback = await tryMint(tokenOrigin)
  if (!fallback.ok) {
    fail('token-mint-failed', `${origin}${route} 失败（${direct.status}），回退的 ${tokenOrigin}${route} 也失败（${fallback.status}）`)
  }
  return { token: fallback.token, source: tokenOrigin + route, rejected: direct.status }
}

function helloRequest() {
  return { proto: 1, minor: 0, client: 'probe-relay', cap: CAPS }
}

async function pairDevice(socket) {
  let minted = 0
  let firstMint = null
  const attempt = async (label, signer) => {
    const mint = await mintToken()
    minted += 1
    if (firstMint === null) firstMint = mint
    const begin = await socket.call('pair.begin', { token: mint.token })
    if (begin.frame.ok !== true) return { ok: false, why: `pair.begin 被拒：${codeOf(begin.frame)}` }
    const nonce = begin.frame.r?.nonce
    if (typeof nonce !== 'string' || nonce === '') return { ok: false, why: 'pair.begin 应答缺 nonce' }
    const finish = await socket.call('pair.finish', { devicePubKey: keys.spki, signature: signer(nonce) })
    if (finish.frame.ok !== true) return { ok: false, why: `pair.finish（${label}）被拒：${codeOf(finish.frame)}` }
    return { ok: true, used: label }
  }
  // host 接受 nonce 原始字节这一种读法；先把非法的读法也试一遍，与 ios-probe 一致，
  // 免得换个 host 版本时整条通道直接死掉。每次 finish 都烧掉一个 nonce，所以要重新 mint。
  let done = await attempt('raw-bytes', (nonce) => keys.sign(Buffer.from(nonce, 'base64url')))
  if (!done.ok) done = await attempt('base64url-text', (nonce) => keys.sign(Buffer.from(nonce, 'utf8')))
  if (!done.ok) fail('pairing-failed', `${done.why}（本次共 mint ${minted} 枚一次性令牌，均未回显）`)
  return { pairings: 1, minted, mint: firstMint, used: done.used }
}

async function callOk(socket, label, method, payload, fatalCode) {
  const result = await socket.call(method, payload).catch((error) => error)
  if (result instanceof Error) fail(fatalCode, `${label} 请求失败：${result.message}`)
  return result
}

function median(values) {
  const ordered = [...values].sort((a, b) => a - b)
  const n = ordered.length
  return n % 2 ? ordered[(n - 1) / 2] : (ordered[n / 2 - 1] + ordered[n / 2]) / 2
}

function p90(values) {
  const ordered = [...values].sort((a, b) => a - b)
  const k = Math.floor((9 * ordered.length + 9) / 10)
  return ordered[Math.max(k, 1) - 1]
}

function number(value) {
  const rounded = Math.round(value * 10) / 10
  return Number.isInteger(rounded) ? String(rounded) : rounded.toFixed(1)
}

const numeric = (value) => (Number.isFinite(value) ? value : -Infinity)

// wire 字节占解压后文本的百分比：100% 就是没压缩，越小越省。
function ratio(wire, text) {
  if (!(text > 0)) return '?'
  return `${number((wire / text) * 100)}%`
}

// 每个方法都要同时给出 wire 字节与解压后文本字节，比值即压缩后的占比；
// binary 帧为 0 时两个数相等，卡片也就是改动前的那张。
function byteLines(samples, indent) {
  const wire = median(samples.map((sample) => sample.resBytes))
  const text = median(samples.map((sample) => sample.inflatedBytes))
  const binary = samples.filter((sample) => sample.binary).length
  return [
    `${indent}响应字节: 中位数 ${Math.round(wire)} B`,
    `${indent}解压后文本: 中位数 ${Math.round(text)} B（wire/文本 = ${ratio(wire, text)}，binary 帧 ${binary}/${samples.length}）`,
  ]
}

function rttLines(samples, name) {
  const out = []
  const values = samples.map((sample) => sample.rttMs)
  out.push(`  中位数: ${name}=${number(median(values))}ms`)
  out.push(`  p90: ${number(p90(values))}ms（nearest-rank，${values.length} 个样本）`)
  out.push(...byteLines(samples, '  '))
  return out
}

// ------------------------------------------------------------------ 测量

const alpn = await alpnPreflight(origin)

// 1+2. 传输建立与 hello：每个样本一条一次性 socket，量完即关，不配对。
const transport = []
const hello = []
let helloAuth = 'unknown'
let helloServed = null
let openRetries = []
for (let index = 1; index <= sampleCount; index += 1) {
  const opened = await openSocket(origin, `传输样本 #${index}`)
  if (opened.attempts.length > 0) openRetries = openRetries.concat(opened.attempts)
  transport.push(opened.socket.dialMs)
  const answer = await callOk(opened.socket, `hello #${index}`, 'hello', helloRequest(), 'hello-failed')
  if (answer.frame.ok !== true) fail('hello-rejected', `第 ${index} 个 hello 被拒：${codeOf(answer.frame)}`)
  helloAuth = answer.frame.r?.auth ?? 'unknown'
  helloServed = {
    server: answer.frame.r?.server ?? '?',
    minor: answer.frame.r?.minor ?? -1,
    capabilities: Array.isArray(answer.frame.r?.capabilities) ? answer.frame.r.capabilities : [],
  }
  hello.push(answer)
  await opened.socket.close()
}

// 3. 测量 socket：配对一次，之后的全部方法都在它上面跑。
const measurement = await openSocket(origin, '测量 socket')
if (measurement.attempts.length > 0) openRetries = openRetries.concat(measurement.attempts)
const socket = measurement.socket
const setupHello = await callOk(socket, '测量 socket hello', 'hello', helloRequest(), 'hello-failed')
if (setupHello.frame.ok !== true) fail('hello-rejected', `测量 socket 的 hello 被拒：${codeOf(setupHello.frame)}`)
const pairing = await pairDevice(socket)

// 4. session.list
const listSamples = []
let roster = null
for (let index = 1; index <= sampleCount; index += 1) {
  const answer = await callOk(socket, `session.list #${index}`, 'session.list', {}, 'session-list-failed')
  if (answer.frame.ok !== true) fail('session-list-refused', `session.list #${index} 被拒：${codeOf(answer.frame)}`)
  const sessions = answer.frame.r?.sessions
  if (!Array.isArray(sessions)) fail('missing-session-list', 'session.list 应答里没有 sessions 数组')
  roster = roster ?? sessions
  listSamples.push(answer)
}
if (roster.length === 0) fail('no-sessions', 'session.list 返回 0 行，无法继续测量名册')

// 5. session.titles：前 20 个 id
const titleIds = roster.slice(0, TITLE_IDS).map((row) => row.id).filter((id) => typeof id === 'string' && id !== '')
if (titleIds.length === 0) fail('missing-session-ids', '名册里的行没有 id，无法调 session.titles')
const titleSamples = []
let titlesNamed = 0
let titlesAnswered = 0
for (let index = 1; index <= sampleCount; index += 1) {
  const answer = await callOk(socket, `session.titles #${index}`, 'session.titles', { ids: titleIds }, 'session-titles-failed')
  if (answer.frame.ok !== true) fail('session-titles-refused', `session.titles #${index} 被拒：${codeOf(answer.frame)}`)
  const titles = answer.frame.r?.titles
  if (titles === null || typeof titles !== 'object') fail('missing-titles', 'session.titles 应答里没有 titles 对象')
  titlesAnswered = Object.keys(titles).length
  // 只看「有没有标题」，标题文本一律不进卡片。
  titlesNamed = Object.values(titles).filter((value) => typeof value === 'string' && value !== '').length
  titleSamples.push(answer)
}

// 6. session.snapshot：最近更新的 3 场会话，每场 N 个样本
const ranked = [...roster]
  .map((row) => ({ id: row.id, updatedAt: row.updatedAt, at: numeric(row.updatedAt) }))
  .filter((row) => typeof row.id === 'string' && row.id !== '')
if (ranked.filter((row) => row.at > -Infinity).length < SNAPSHOT_SESSIONS) {
  fail('missing-updatedAt', `名册里带 updatedAt 的行只有 ${ranked.filter((row) => row.at > -Infinity).length} 行，` +
    `排不出最近更新的 ${SNAPSHOT_SESSIONS} 场会话`)
}
const targets = ranked.sort((a, b) => b.at - a.at).slice(0, SNAPSHOT_SESSIONS)
const snapshots = []
const problems = []
for (const target of targets) {
  const samples = []
  for (let index = 1; index <= sampleCount; index += 1) {
    const answer = await callOk(socket, `session.snapshot ${target.id} #${index}`, 'session.snapshot',
      { sessionId: target.id }, 'snapshot-request-failed')
    if (answer.frame.ok !== true) {
      const code = codeOf(answer.frame)
      problems.push(`session.snapshot ${target.id} 第 ${index} 个样本被拒：${code}`)
      samples.push({ refused: code, rttMs: answer.rttMs, reqBytes: answer.reqBytes, resBytes: answer.resBytes,
        inflatedBytes: answer.inflatedBytes, binary: answer.binary })
      continue
    }
    const turns = Array.isArray(answer.frame.r?.turns) ? answer.frame.r.turns.length : null
    if (turns === null) {
      problems.push(`session.snapshot ${target.id} 第 ${index} 个样本的应答没有 turns 数组`)
      samples.push({ turns: null, rttMs: answer.rttMs, reqBytes: answer.reqBytes, resBytes: answer.resBytes,
        inflatedBytes: answer.inflatedBytes, binary: answer.binary })
      continue
    }
    samples.push({ turns, rttMs: answer.rttMs, reqBytes: answer.reqBytes, resBytes: answer.resBytes,
      inflatedBytes: answer.inflatedBytes, binary: answer.binary })
  }
  snapshots.push({ target, samples })
}
await socket.close()

// ------------------------------------------------------------------ 卡片

const out = []
const push = (...lines) => out.push(...lines)

push('== 协议测量卡（relay lane）==')
push(`origin: ${origin}`)
push(`origin 来源: ${originSource}`)
push(`令牌来源: ${pairing.mint.source}${pairing.mint.rejected ? `（origin 自己的 /remote-bridge/pair/token 返回 ${pairing.mint.rejected}，回退到 loopback）` : ''}`)
push(`样本数 N: ${sampleCount}（PROBE_N，默认 5）`)
push(`能力声明: ${CAPS.length > 0 ? CAPS.join(',') : '（无）'}`)
push(`传输: 平台 WebSocket（node ${process.version}，HTTP/1.1 Upgrade，未强制或降级 HTTP/2）`)
push(`ALPN 预检: ${alpn.kind === 'tls'
  ? `服务端在 h2 与 http/1.1 之间选择 ${alpn.alpn}；Upgrade 握手只能走 HTTP/1.1，本次连接成功即证明走的是 HTTP/1.1`
  : alpn.detail}`)
if (openRetries.length > 0) push(`传输重试: ${openRetries.length} 次 — ${openRetries.join('；')}`)
push(`新配对: ${pairing.pairings} 次（pair.finish 成功；本次共 mint ${pairing.minted} 枚一次性令牌，令牌不进卡片）`)
const served = helloServed ?? { server: '?', minor: -1, capabilities: [] }
// The host's own answer is the only honest way to tell a patched bridge from an
// old one: minor moves with a capability addition and the name list is explicit.
push(`hello 返回: server=${served.server} minor=${served.minor} auth=${helloAuth} capabilities=${served.capabilities.length} 项（frame.deflate.v1 ${served.capabilities.includes('frame.deflate.v1') ? '在册' : '不在册'}）`)
push('')

push('传输建立（dial：DNS/TCP/TLS/Upgrade 合成一个数）')
for (const [index, value] of transport.entries()) push(`  #${index + 1}: dial=${number(value)}ms`)
push(`  中位数: dial=${number(median(transport))}ms`)
push(`  p90: ${number(p90(transport))}ms（nearest-rank，${transport.length} 个样本）`)
push('')

push('hello 往返（hello）')
for (const [index, answer] of hello.entries()) {
  push(`  #${index + 1}: hello=${number(answer.rttMs)}ms req=${answer.reqBytes}B res=${answer.resBytes}B`)
}
push(...rttLines(hello, 'hello'))
push('')

push('session.list')
for (const [index, answer] of listSamples.entries()) {
  push(`  #${index + 1}: rtt=${number(answer.rttMs)}ms req=${answer.reqBytes}B res=${answer.resBytes}B`)
}
push(...rttLines(listSamples, 'rtt'))
push(`  名册行数: ${roster.length}`)
push('')

push(`session.titles（前 ${TITLE_IDS} 个 id，本次问 ${titleIds.length} 个）`)
for (const [index, answer] of titleSamples.entries()) {
  push(`  #${index + 1}: rtt=${number(answer.rttMs)}ms req=${answer.reqBytes}B res=${answer.resBytes}B`)
}
push(...rttLines(titleSamples, 'rtt'))
push(`  有标题的 id: ${titlesNamed}/${titlesAnswered}（只报计数，不报标题文本）`)
push('')

push(`session.snapshot（最近更新的 ${SNAPSHOT_SESSIONS} 场会话，各 ${sampleCount} 个样本）`)
for (const [index, entry] of snapshots.entries()) {
  const stamp = entry.target.at > -Infinity ? String(entry.target.updatedAt) : '?'
  push(`  #${index + 1} ${entry.target.id}（updatedAt=${stamp}）`)
  for (const [sampleIndex, sample] of entry.samples.entries()) {
    // binary 帧才追加解压后字节：text 帧上 res 本身就是文本字节，两个数相等。
    const inflated = sample.binary ? ` inflate=${sample.inflatedBytes}B` : ''
    if (sample.refused) {
      push(`    #${sampleIndex + 1}: 被拒 ${sample.refused} req=${sample.reqBytes}B res=${sample.resBytes}B turns=?${inflated}`)
      continue
    }
    push(`    #${sampleIndex + 1}: fetch=${number(sample.rttMs)}ms req=${sample.reqBytes}B res=${sample.resBytes}B turns=${sample.turns}${inflated}`)
  }
  const measured = entry.samples.filter((sample) => !sample.refused)
  if (measured.length > 0) {
    const values = measured.map((sample) => sample.rttMs)
    push(`    中位数: fetch=${number(median(values))}ms`)
    push(`    p90: ${number(p90(values))}ms（nearest-rank，${values.length} 个样本）`)
    push(...byteLines(measured, '    '))
    const turns = measured.map((sample) => sample.turns)
    const agreed = turns.every((value) => value === turns[0])
    push(`    turns: ${agreed ? String(turns[0]) : '样本不一致 ' + turns.join('/')}`)
  }
  if (measured.length < entry.samples.length) push(`    有效样本: ${measured.length}/${entry.samples.length}`)
}
push('')

push('合计（全部 socket，含传输样本用的临时连接；字节是帧文本的 UTF-8 字节，不含 WebSocket 帧头）')
push(`  SEND: ${traffic.bytesSent} B / ${traffic.framesSent} 帧`)
push(`  RECV: ${traffic.bytesRecv} B / ${traffic.framesRecv} 帧`)
push(`  合计: ${traffic.bytesSent + traffic.bytesRecv} B / ${traffic.framesSent + traffic.framesRecv} 帧`)
push(`  非文本帧: ${traffic.nonText}，无法解析的帧: ${traffic.unparsable}，无主的应答: ${traffic.orphan}`)
push(`  帧类型: text ${traffic.textFrames} / binary ${traffic.binaryFrames}（声明 frame.deflate.v1 后宿主才可能发 binary）`)
push(`  RECV 文本: wire ${traffic.bytesRecv} B / 解压后 ${traffic.bytesInflated} B` +
  `（wire/文本 = ${ratio(traffic.bytesRecv, traffic.bytesInflated)}，解压失败 ${traffic.inflateFailures} 帧）`)
push('')

if (problems.length === 0) {
  push('判定: 全部方法成功，每个 rtt/fetch 样本、中位数、p90 都是本次实测')
} else {
  push(`判定: ${problems.length} 项失败（本卡仍按实测打印，退出码 1）`)
  for (const problem of problems) push(`  - ${problem}`)
}
push(`配对计数: ${pairing.pairings} 次新设备配对`)

console.log(out.join('\n'))
process.exit(problems.length === 0 ? 0 : 1)
