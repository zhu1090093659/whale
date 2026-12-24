// Protocol v1 probe: pair over loopback and exercise the roster surface.
//
// Usage: node scripts/ios-probe.mjs [method ...]
//   default methods: hello session.list session.titles
//
// It mints a bootstrap token from the host's loopback-gated route, performs the
// P-256 pair handshake, then calls the requested methods on the SAME socket
// (pair.finish upgrades the connection in place — the iOS client relies on it).
// Every frame is printed, so the roster's optional keys are visible raw.

import { generateKeyPairSync, sign, verify as verifySignature } from 'node:crypto'

const ORIGIN = process.env.BRIDGE_ORIGIN ?? 'http://127.0.0.1:19387'
const WS_URL = ORIGIN.replace(/^http/, 'ws') + '/ios/v1'
// Capabilities are announced, never negotiated: a probe run can declare the
// snapshot-trim capability to see the host's trimmed baseline, or leave it out to
// see the untrimmed one.
const CAPS = (process.env.PROBE_CAP ?? 'session.stream.v1').split(',').filter(Boolean)
const METHODS = process.argv.slice(2)
if (METHODS.length === 0) METHODS.push('hello', 'session.list', 'session.titles')

const log = (...a) => console.log(...a)

async function mintToken() {
  const res = await fetch(`${ORIGIN}/remote-bridge/pair/token`)
  if (!res.ok) throw new Error(`pair/token ${res.status}`)
  const body = await res.json()
  return body.token
}

function keypair() {
  const { publicKey, privateKey } = generateKeyPairSync('ec', { namedCurve: 'prime256v1' })
  const spkiDer = publicKey.export({ type: 'spki', format: 'der' })
  return {
    // Every pairing field is UNPADDED BASE64URL — the host decodes with base64UrlDecode.
    spki: spkiDer.toString('base64url'),
    spkiBytes: spkiDer.length,
    sign(bytes) {
      const raw = sign('sha256', bytes, { key: privateKey, dsaEncoding: 'ieee-p1363' })
      // Prove the signature before spending a one-shot challenge on it.
      const selfCheck = verifySignature('sha256', bytes, { key: publicKey, dsaEncoding: 'ieee-p1363' }, raw)
      if (!selfCheck) throw new Error('local ES256 self-check failed')
      return raw.toString('base64url')
    },
  }
}

function connect() {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(WS_URL)
    const pending = new Map()
    let nextId = 0
    const events = []
    ws.addEventListener('error', () => reject(new Error('websocket error')))
    ws.addEventListener('message', (ev) => {
      let frame
      try { frame = JSON.parse(String(ev.data)) } catch { return }
      if (frame.t === 'ping') { ws.send(JSON.stringify({ t: 'pong', ts: frame.ts })); return }
      if (frame.t === 'ev') { events.push(frame); return }
      if (frame.t === 'res') {
        const settle = pending.get(frame.id)
        if (settle) { pending.delete(frame.id); settle(frame) }
      }
    })
    ws.addEventListener('open', () => resolve({
      events,
      call(method, payload = {}) {
        const id = ++nextId
        return new Promise((res) => {
          pending.set(id, res)
          ws.send(JSON.stringify({ t: 'req', id, m: method, p: payload }))
        })
      },
      close() { ws.close() },
    }))
  })
}

const show = (label, frame) => {
  const text = JSON.stringify(frame)
  log(`${label}: ${text.length > 1400 ? text.slice(0, 1400) + ` …(+${text.length - 1400} chars)` : text}`)
}

const keys = keypair()
const socket = await connect()

// 1. hello — the only method an unpaired socket may call.
const hello = await socket.call('hello', { proto: 1, minor: 0, client: 'ios-probe', cap: CAPS })
show('hello', hello)
if (hello.ok !== true) { log('FAIL: hello rejected'); process.exit(1) }

// 2. pair, unless the socket already carries a valid device token.
if (hello.r?.auth !== 'paired') {
  const attempt = async (label, signer) => {
    const token = await mintToken()
    const begin = await socket.call('pair.begin', { token })
    if (begin.ok !== true) { show(`pair.begin (${label})`, begin); return begin }
    const nonce = begin.r.nonce
    const finish = await socket.call('pair.finish', { devicePubKey: keys.spki, signature: signer(nonce) })
    show(`pair.finish ${label} (spki ${keys.spkiBytes}B)`, finish)
    return finish
  }
  // The host accepts either reading of "the nonce's raw bytes"; each attempt
  // needs its own challenge, because a failed finish burns the nonce.
  let done = await attempt('raw-bytes', (nonce) => keys.sign(Buffer.from(nonce, 'base64url')))
  if (done.ok !== true) done = await attempt('base64url-text', (nonce) => keys.sign(Buffer.from(nonce, 'utf8')))
  if (done.ok !== true) { log('FAIL: pairing did not complete'); process.exit(1) }
}

// 3. roster surface.
let ids = []
if (METHODS.includes('scan')) {
  // Find a session whose baseline fits one frame but is taller than a phone
  // screen. That is the deterministic way to reach "the status panel has
  // scrolled away" on a device: Device Hub does not forward a synthetic scroll,
  // but the detail screen pins itself to the transcript tail on its own.
  const list = await socket.call('session.list')
  const candidates = (list.r?.sessions ?? []).map((r) => r.id)
  const floor = Number(process.env.PROBE_MIN ?? 3000)
  const ceiling = Number(process.env.PROBE_MAX ?? 40000)
  let found = 0
  for (const id of candidates.slice(0, 40)) {
    const frame = await socket.call('session.snapshot', { sessionId: id })
    if (frame.ok !== true) {
      log(`snapshot ${id}: refused ${frame.e?.code ?? 'unknown'}`)
      continue
    }
    const turns = frame.r?.turns?.length ?? 0
    const bytes = Buffer.byteLength(JSON.stringify(frame.r))
    log(`snapshot ${id}: ${turns} turn(s), ${bytes} B`)
    if (bytes >= floor && bytes <= ceiling) {
      log(`PICK ${id} (${bytes} B, ${turns} turn(s))`)
      if (++found >= 3) break
    }
  }
  if (found === 0) log('PICK none in range; widen PROBE_MIN/PROBE_MAX')
  socket.close()
  process.exit(0)
}

if (METHODS.some((m) => m.startsWith('compare='))) {
  // Survey: does the failure track the session's kind, or only one unlucky id?
  const wanted = Number(METHODS.find((m) => m.startsWith('compare=')).slice('compare='.length)) || 5
  const list = await socket.call('session.list')
  const rows = list.r?.sessions ?? []
  const kind = (r) => (r.origin === 'subagent' || r.parentSessionId !== undefined ? 'subagent' : 'ordinary')
  const groups = { subagent: [], ordinary: [] }
  for (const row of rows) {
    const k = kind(row)
    if (groups[k].length < wanted) groups[k].push(row)
  }
  for (const k of ['subagent', 'ordinary']) {
    for (const row of groups[k]) {
      const frame = await socket.call('session.snapshot', { sessionId: row.id })
      const detail = frame.ok === true
        ? 'ok ' + Buffer.byteLength(JSON.stringify(frame.r)) + ' B, turns=' + (frame.r?.turns?.length ?? 0)
        : 'REFUSED ' + (frame.e?.code ?? '?')
      log(k + ' ' + row.id + ': ' + detail + ' | blank=' + row.blank + ' running=' + row.agentRunning)
    }
  }
  socket.close()
  process.exit(0)
}

if (METHODS.some((m) => m.startsWith('walk='))) {
  // Walk every history page back to the oldest one, accounting for duplicates and
  // page budget overruns, so the paging contract is checked against real data.
  const id = METHODS.find((m) => m.startsWith('walk=')).slice('walk='.length)
  let before
  let pages = 0
  let bytes = 0
  let entries = 0
  let maxPage = 0
  let duplicates = 0
  const seen = new Set()
  const types = {}
  for (;;) {
    const payload = before === undefined ? { sessionId: id } : { sessionId: id, before }
    const frame = await socket.call('session.history', payload)
    if (frame.ok !== true) {
      log('walk ' + id + ': REFUSED ' + (frame.e?.code ?? '?') + ' — ' + (frame.e?.msg ?? ''))
      break
    }
    pages += 1
    const pageBytes = Buffer.byteLength(JSON.stringify(frame.r))
    bytes += pageBytes
    maxPage = Math.max(maxPage, pageBytes)
    let pageEntries = 0
    for (const turn of frame.r?.turns ?? []) {
      for (const entry of turn.entries ?? []) {
        pageEntries += 1
        const key = String(turn.seq) + ':' + String(entry.seq)
        if (seen.has(key)) duplicates += 1
        else seen.add(key)
        types[entry.type] = (types[entry.type] ?? 0) + 1
      }
    }
    entries += pageEntries
    log('  page ' + pages + ': ' + pageBytes + ' B (' + (pageBytes / 1024).toFixed(1) + ' KiB), entries='
      + pageEntries + ', hasMore=' + String(frame.r?.hasMore) + ', nextBefore=' + (frame.r?.nextBefore ?? '-'))
    if (frame.r?.hasMore !== true) break
    before = frame.r?.nextBefore
    if (before === undefined) { log('  hasMore=true but no nextBefore; stopping'); break }
    if (pages >= 60) { log('  page budget exhausted'); break }
  }
  log('walk ' + id + ': pages=' + pages + ', entries=' + entries + ', bytes=' + bytes
    + ', maxPage=' + maxPage + ' B (' + (maxPage / 1024).toFixed(1) + ' KiB), duplicates=' + duplicates)
  log('  types: ' + JSON.stringify(types))
  socket.close()
  process.exit(0)
}

for (const method of METHODS) {
  if (method === 'hello') continue
  if (method.startsWith('page=')) {
    // page=<sessionId>:<before> — ask for exactly one page below a given watermark,
    // to probe how far back the host can actually reach.
    const [wanted, before] = method.slice('page='.length).split(':')
    const payload = before === undefined || before === '' || before === '-'
      ? { sessionId: wanted, maxBytes: Number(process.env.PROBE_PAGE_BYTES ?? 524288) }
      : { sessionId: wanted, before: Number(before), maxBytes: Number(process.env.PROBE_PAGE_BYTES ?? 524288) }
    const frame = await socket.call('session.history', payload)
    if (frame.ok !== true) { log('page ' + JSON.stringify(payload) + ': REFUSED ' + (frame.e?.code ?? '?')); continue }
    let entries = 0
    let oldest = null
    for (const turn of frame.r?.turns ?? []) for (const e of turn.entries ?? []) { entries += 1; oldest = e.seq }
    log('page ' + JSON.stringify(payload) + ': ' + Buffer.byteLength(JSON.stringify(frame.r)) + ' B, entries=' + entries
      + ', oldestSeq=' + String(oldest) + ', hasMore=' + String(frame.r?.hasMore) + ', nextBefore=' + (frame.r?.nextBefore ?? '-'))
    continue
  }
  if (method.startsWith('row=')) {
    const wanted = method.slice('row='.length)
    const list = await socket.call('session.list')
    const row = (list.r?.sessions ?? []).find((r) => r.id === wanted || r.id.endsWith(wanted))
    log('row ' + wanted + ': ' + (row ? JSON.stringify(row) : 'not in the roster'))
    continue
  }
  if (method.startsWith('titles=')) {
    const wanted = method.slice('titles='.length).split(',').filter(Boolean)
    const frame = await socket.call('session.titles', { ids: wanted })
    show('titles ' + wanted.length + ' id(s)', frame)
    if (frame.ok === true) {
      const named = Object.entries(frame.r?.titles ?? {}).filter(([, v]) => v !== '')
      log('  names found: ' + named.length + '/' + wanted.length)
      for (const [id, name] of named) log('  ' + id + ' -> ' + JSON.stringify(name))
    }
    continue
  }
  if (method.startsWith('snapshot=')) {
    const id = method.slice('snapshot='.length)
    const frame = await socket.call('session.snapshot', { sessionId: id })
    if (frame.ok !== true) {
      log(`snapshot ${id}: REFUSED ${frame.e?.code} — ${frame.e?.msg ?? ''}`)
      continue
    }
    const bytes = Buffer.byteLength(JSON.stringify(frame.r))
    const turns = frame.r?.turns ?? []
    const types = {}
    for (const turn of turns) for (const e of turn.entries ?? []) types[e.type] = (types[e.type] ?? 0) + 1
    log(`snapshot ${id}: ok, ${bytes} B, ${turns.length} turn(s), caps=[${CAPS.join(',')}], lastSeq=${frame.r?.lastSeq}, hasMore=${frame.r?.hasMore}`)
    log(`  entry types: ${JSON.stringify(types)}`)
    continue
  }
  if (method === 'session.titles') {
    const payload = ids.length > 0 ? { ids: ids.slice(0, 8) } : { ids: [] }
    show(`session.titles ${JSON.stringify(payload).slice(0, 60)}`, await socket.call('session.titles', payload))
    continue
  }
  const frame = await socket.call(method)
  if (method === 'session.list' && frame.ok === true) {
    const rows = frame.r?.sessions ?? []
    ids = rows.map((r) => r.id)
    const keys = new Set(rows.flatMap((r) => Object.keys(r)))
    log(`session.list: ${rows.length} row(s); keys present: ${[...keys].sort().join(', ')}`)
    const sample = rows.find((r) => r.cwd !== undefined) ?? rows[0]
    if (sample) log(`session.list first row: ${JSON.stringify(sample)}`)
    const withCwd = rows.filter((r) => r.cwd !== undefined).length
    log(`session.list coverage: cwd ${withCwd}/${rows.length}, blank ${rows.filter((r) => r.blank !== undefined).length}/${rows.length}, archived ${rows.filter((r) => r.archived !== undefined).length}/${rows.length}, parent ${rows.filter((r) => r.parentSessionId !== undefined).length}/${rows.length}, origin ${rows.filter((r) => r.origin !== undefined).length}/${rows.length}`)
    frame.r = { ...frame.r, sessions: `‹${rows.length} rows elided›` }
  }
  show(method, frame)
}

socket.close()
