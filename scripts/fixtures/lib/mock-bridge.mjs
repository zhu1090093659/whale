/**
 * Shared RFC 6455 WebSocket + Protocol v1 mock bridge harness for scripts/fixtures/*.mjs.
 * Zero dependencies: node >= 22.
 */
import { createHash } from 'node:crypto'
import { createServer } from 'node:http'

const WS_GUID = '258EAFA5-E914-47DA-95CA-C5AB0DC85B11'

export function acceptKey(key) {
  return createHash('sha1').update(key + WS_GUID).digest('base64')
}

/** One unmasked text frame; the server never masks, per RFC 6455 §5.1. */
export function textFrame(text) {
  const payload = Buffer.from(text, 'utf8')
  const length = payload.length
  let header
  if (length < 126) {
    header = Buffer.from([0x81, length])
  } else if (length < 65536) {
    header = Buffer.alloc(4)
    header[0] = 0x81
    header[1] = 126
    header.writeUInt16BE(length, 2)
  } else {
    header = Buffer.alloc(10)
    header[0] = 0x81
    header[1] = 127
    header.writeBigUInt64BE(BigInt(length), 2)
  }
  return Buffer.concat([header, payload])
}

export function controlFrame(opcode, payload = Buffer.alloc(0)) {
  return Buffer.concat([Buffer.from([0x80 | opcode, payload.length]), payload])
}

export function ok(r) {
  return { ok: true, r }
}

export function unsupported(msg) {
  return { ok: false, e: { code: 'unsupported', msg } }
}

/** Build one standard completed turn entry block in the shape the transcript parser reads. */
export function makeTurn({ seq, time, prompt, reply, turnIndex, promptDelta = 1000, replyDelta = 2000, endDelta = 12000 }) {
  const assistantData = { content: [{ type: 'text', text: reply }] }
  if (turnIndex !== undefined) assistantData.turn = turnIndex
  return {
    seq,
    time,
    endSeq: seq + 3,
    endTime: time + endDelta,
    reason: 'completed',
    entries: [
      { seq, time, type: 'turn/start', data: {} },
      { seq: seq + 1, time: time + promptDelta, type: 'user/message', data: { content: [{ type: 'text', text: prompt }] } },
      { seq: seq + 2, time: time + replyDelta, type: 'assistant/message', data: assistantData },
      { seq: seq + 3, time: time + endDelta, type: 'turn/end', data: { reason: { kind: 'completed' } } },
    ],
  }
}

export class MockConnection {
  #socket
  #pending = Buffer.alloc(0)
  #fragments = []
  #closed = false
  #nextSeq
  #prefix
  #options
  #state

  constructor(socket, options) {
    this.#socket = socket
    this.#options = options
    this.#nextSeq = options.initialSeq ?? 1
    this.#prefix = options.label ? `[${options.label}] ` : ''
    this.#state = options.createState ? options.createState(this) : {}
    socket.on('data', chunk => this.#read(chunk))
    socket.on('error', error => {
      if (!this.#closed) process.stdout.write(`${this.#prefix}SOCKET error: ${error.message}\n`)
    })
    socket.on('close', () => {
      this.#closed = true
      options.onClose?.(this, this.#state)
      process.stdout.write(`${this.#prefix}SOCKET closed\n`)
    })
  }

  get state() { return this.#state }
  get closed() { return this.#closed }
  get lastSeq() { return this.#nextSeq - 1 }

  nextSeq() { return this.#nextSeq++ }

  emit(method, payload) {
    this.send({ t: 'ev', seq: this.#nextSeq++, m: method, p: payload })
  }

  send(frame) {
    if (this.#closed) return
    this.#socket.write(textFrame(JSON.stringify(frame)))
  }

  close() {
    if (this.#closed) return
    this.#closed = true
    this.#options.onClose?.(this, this.#state)
    this.#socket.end(controlFrame(0x8))
  }

  #read(chunk) {
    this.#pending = Buffer.concat([this.#pending, chunk])
    for (;;) {
      const buffer = this.#pending
      if (buffer.length < 2) return
      const fin = (buffer[0] & 0x80) !== 0
      const opcode = buffer[0] & 0x0f
      const masked = (buffer[1] & 0x80) !== 0
      let length = buffer[1] & 0x7f
      let offset = 2
      if (length === 126) {
        if (buffer.length < offset + 2) return
        length = buffer.readUInt16BE(offset)
        offset += 2
      } else if (length === 127) {
        if (buffer.length < offset + 8) return
        length = Number(buffer.readBigUInt64BE(offset))
        offset += 8
      }
      const maskBytes = masked ? 4 : 0
      if (buffer.length < offset + maskBytes + length) return
      const mask = masked ? buffer.subarray(offset, offset + 4) : null
      offset += maskBytes
      const payload = Buffer.from(buffer.subarray(offset, offset + length))
      if (mask) for (let i = 0; i < payload.length; i += 1) payload[i] ^= mask[i % 4]
      this.#pending = buffer.subarray(offset + length)
      if (opcode === 0x8) { this.close(); return }
      if (opcode === 0x9) { this.#socket.write(controlFrame(0xa, payload)); continue }
      if (opcode === 0xa) continue
      if (opcode === 0x1 || opcode === 0x0) {
        this.#fragments.push(payload)
        if (!fin) continue
        const text = Buffer.concat(this.#fragments).toString('utf8')
        this.#fragments = []
        this.#frame(text)
      }
    }
  }

  #defaultAnswer(method) {
    const o = this.#options
    switch (method) {
      case 'hello':
        return ok({
          proto: 1,
          minor: o.minor ?? 0,
          server: o.serverName,
          resume: 'snapshot',
          auth: 'paired',
          capabilities: o.capabilities ?? ['session.stream.v1'],
        })
      case 'pair.begin':
        return ok({
          nonce: Buffer.from(o.nonce ?? `${o.serverName}-nonce`).toString('base64url'),
          expiresAt: Date.now() + 60000,
        })
      case 'pair.finish':
        return ok({ deviceToken: o.deviceToken, deviceId: o.deviceId ?? 'fixture-device' })
      default:
        return unsupported(o.unsupportedMessage ? o.unsupportedMessage(method) : `${o.serverName} serves no ${method}`)
    }
  }

  #frame(text) {
    let frame
    try { frame = JSON.parse(text) } catch { return }
    if (frame.t === 'ping') { this.send({ t: 'pong', ts: frame.ts }); return }
    if (frame.t === 'pong') return
    if (frame.t !== 'req') return
    const params = frame.p ?? {}
    const o = this.#options
    const answer = o.answer?.(frame.m, params, this, this.#state) ?? this.#defaultAnswer(frame.m)
    o.beforeResponse?.(frame.m, params, answer, this, this.#state)
    const logLine = o.logRequest?.(frame.m, params, answer, this, this.#state)
    if (logLine) process.stdout.write(`${this.#prefix}${logLine}\n`)
    this.send({ t: 'res', id: frame.id, ...answer })
    o.afterResponse?.(frame.m, params, answer, this, this.#state)
  }
}

export function startMockBridge(options) {
  const {
    host = '0.0.0.0',
    port,
    serverName,
    label,
    pairToken = null,
    numberConnections = false,
    notFoundMessage = pairToken !== null
      ? `${serverName}: only /remote-bridge/pair/token and /ios/v1\n`
      : `${serverName}: only /ios/v1\n`,
    listenMessage,
  } = options
  const prefix = label ? `[${label}] ` : ''
  let connections = 0

  const server = createServer((request, response) => {
    if (pairToken !== null && request.url?.startsWith('/remote-bridge/pair/token') === true) {
      response.writeHead(200, { 'content-type': 'application/json' })
      response.end(JSON.stringify({ token: pairToken, expiresAt: Date.now() + 30000 }))
      return
    }
    response.writeHead(404, { 'content-type': 'text/plain' })
    response.end(notFoundMessage)
  })

  server.on('upgrade', (request, socket) => {
    const key = request.headers['sec-websocket-key']
    if (key === undefined) { socket.end('HTTP/1.1 400 Bad Request\r\n\r\n'); return }
    socket.write(
      'HTTP/1.1 101 Switching Protocols\r\n' +
        'Upgrade: websocket\r\n' +
        'Connection: Upgrade\r\n' +
        `Sec-WebSocket-Accept: ${acceptKey(key)}\r\n\r\n`,
    )
    connections += 1
    new MockConnection(socket, options)
    const tag = numberConnections ? `#${connections} ` : ''
    process.stdout.write(`${prefix}SOCKET open ${tag}${request.url ?? ''}\n`)
  })

  server.listen(port, host, () => {
    const addr = server.address()
    const boundPort = typeof addr === 'object' && addr ? addr.port : port
    const msg = typeof listenMessage === 'function'
      ? listenMessage(boundPort)
      : (listenMessage ?? `${serverName} listening on ${host}:${boundPort}`)
    process.stdout.write(`${prefix}${msg}\n`)
  })

  return server
}
