// Real loopback sockets. Each inside endpoint gets an independent, source-filtered NAT mapping.
import { createSocket } from 'node:dgram'
import { createConnection, createServer } from 'node:net'
import { spawn } from 'node:child_process'
import { randomBytes } from 'node:crypto'
import { once } from 'node:events'
import { join } from 'node:path'
import { createInterface } from 'node:readline'

const host = '127.0.0.1'
async function udp() {
  const socket = createSocket('udp4')
  socket.bind(0, host)
  await once(socket, 'listening')
  return socket
}

// A controlled gateway forwards only after BOTH dialers reuse their observed source ports.
// It models port-preserving forwarding; it does not prove kernel SYN crossing on a carrier.
async function tcpGateway(service) {
  const observed = [], peers = [], listeners = [], connections = new Set()
  let frames = 0
  const watch = connection => {
    connections.add(connection)
    connection.on('close', () => connections.delete(connection))
    connection.on('error', () => connection.destroy())
    return connection
  }
  const forward = (client, index) => {
    watch(client)
    if (client.remotePort !== observed[1 - index]?.source) { client.destroy(); return }
    peers[index] = client
    if (!peers[0] || !peers[1]) return
    for (const [i, socket] of peers.entries()) {
      socket.setNoDelay()
      socket.on('data', data => { if (data.includes('W1.d.')) frames++ })
      socket.pipe(peers[1 - i])
    }
  }
  const control = createServer(client => {
    watch(client)
    const destination = watch(createConnection({ host, port: service() }))
    client.pipe(destination)
    let reply = ''
    destination.on('data', data => { reply += data })
    destination.once('connect', () => {
      const mapped = destination.localPort
      destination.once('close', () => {
        if (!reply.startsWith('WA1.')) { client.end(); return }
        const id = listeners.length
        const listener = createServer(socket => forward(socket, id))
        listeners.push(listener)
        listener.on('error', () => client.destroy())
        listener.listen(mapped, host, () => {
          observed[id] = { source: client.remotePort, client, reply }
          if (observed[0] && observed[1]) for (const path of observed) path.client.end(path.reply)
        })
      })
    })
  })
  control.listen(0, host); await once(control, 'listening')
  return { port: control.address().port, stats: () => [peers.filter(Boolean).length, frames].join(' '),
    stop() { control.close(); for (const s of listeners) s.close(); for (const c of connections) c.destroy() },
  }
}

export async function fixture(dir) {
  const traffic = {}
  let currentRegion
  function count(id, dir, packet) {
    if (!/^W1[.][apdr][.]/.test(packet)) return
    const key = `${id}${dir}${packet[3]}`
    traffic[key] = (traffic[key] || 0) + 1
    if (dir === 'up' && packet.startsWith('W1.d.')) currentRegion = id
  }
  const Native = globalThis.WebSocket
  globalThis.WebSocket = class extends Native {
    constructor(url, ...rest) {
      super(url, ...rest)
      this.id = new URL(url).port
      this.addEventListener('message', e => count(this.id, 'up', e.data))
    }
    send(data) { count(this.id, 'down', data); super.send(data) }
  }
  const children = [], exits = [], mappings = new Map(), rules = new Set()
  let dropAfterWrite = false, block = false, data = 0, dropped = 0, duplicated = 0
  const inside = await udp()
  let service
  const tcp = process.argv.includes('--tcp') ? await tcpGateway(() => service) : undefined
  const port = tcp?.port ?? inside.address().port
  const stop = async () => {
    globalThis.WebSocket = Native
    tcp?.stop()
    for (const child of children) child.kill()
    await Promise.all(exits)
    for (const socket of mappings.values()) (await socket).close()
    inside.close()
  }
  const start = async (match) => {
    const secret = randomBytes(32).toString('base64url')
    const child = spawn(join(dir, process.env.WHALE_EDGE_BIN || 'edge.exe'), [], {
      env: { ...process.env, WHALE_EDGE_SECRET: secret, WHALE_EDGE_ADDR: host + ':0',
        WHALE_EDGE_MATCH: match ? host + ':0' : '', WHALE_EDGE_CERT: join(dir, 'ca.crt'), WHALE_EDGE_KEY: join(dir, 'test.key') },
      stdio: ['ignore', 'ignore', 'pipe'],
    })
    children.push(child); exits.push(once(child, 'exit'))
    const log = createInterface({ input: child.stderr })
    const [ready] = await once(log, 'line', { signal: AbortSignal.timeout(5000) })
    const [, assigned, rendezvous] = /:(\d+) match=(\d+)$/.exec(ready) ?? []
    if (!assigned) throw new Error('edge did not bind: ' + ready.slice(0, 180))
    if (match) service = Number(rendezvous)
    return { origin: 'https://' + host + ':' + assigned, secret, loopbackFixture: true, match: match ? host + ':' + port : undefined }
  }
  async function map(local) {
    const wan = await udp()
    wan.on('message', async (msg, src) => {
      if (src.port === service) { inside.send(msg, local, host); return }
      const remote = await mappings.get(src.port)
      if (!remote || remote === wan || src.address !== host) return
      rules.add(src.port)
      if (!rules.has(local)) { dropped++; return }
      if (block) return
      remote.send(msg, local, host)
      if (msg.toString().startsWith('W1.d.')) {
        data++; remote.send(msg, local, host); duplicated++
        if (dropAfterWrite) block = true
      }
    })
    return wan
  }
  inside.on('message', async (msg, src) => {
    if (src.address !== host || !msg.toString().startsWith('WM1.')) return
    if (!mappings.has(src.port)) mappings.set(src.port, map(src.port))
    const wan = await mappings.get(src.port)
    wan.send(msg, service, host)
  })
  try {
    const edges = [await start(true), await start(false)]
    return { edges, stop, command: name => {
      if (name === 'paths') return JSON.stringify(traffic)
      if (name === 'stats') return [rules.size, data, duplicated, dropped].join(' ')
      if (name === 'drop-ack') dropAfterWrite = true
      if (name === 'tcp') return tcp.stats()
      if (name === 'lose-one') {
        const idx = edges.findIndex(edge => new URL(edge.origin).port === currentRegion)
        if (idx === -1) return 'no active region'
        children[idx].kill()
      }
      return 'ok'
    } }
  } catch (error) { await stop(); throw error }
}

// Each observed socket gets its own outside port. Until both peers send, neither direction is admitted.
export async function automaticFixture(invalidObserver = false) {
  let observations = 0, mobilePort
  const stun = await udp(), mappings = new Map(), openings = new Set()
  let dropped = 0, payloads = 0, blocked = false, loseAck = false, fragments = 0
  const lost = new Map(), repaired = new Set(), expired = new Set()
  let dropPair = false, silencePongs = false
  const map = async inner => {
    const external = await udp()
    external.on('message', async (packet, src) => {
      const srcSocket = await mappings.get(src.port)
      if (!srcSocket || src.address !== host || src.port === inner || packet.length > 1200) return
      if (!/^D1[.][A-Za-z0-9_-]{22}[.]/.test(packet.toString())) throw new Error('unexpected peer frame')
      openings.add(src.port)
      if (blocked || expired.has(external) || !openings.has(inner)) { dropped++; return }
      if (packet.includes('session.interrupt') || packet.includes('bond-fixture')) throw new Error('unencrypted business')
      const [, , , , count, wire] = packet.toString().split('.', 6)
      if (silencePongs && packet.includes('W1.r.')) { dropped++; return }
      if (dropPair && count === '1' && wire === 'W1' && packet.includes('W1.d.')) {
        const fromMobile = src.port === mobilePort
        const sealed = packet.subarray(packet.indexOf('W1.d.'))
        if (!lost.has(fromMobile)) { lost.set(fromMobile, sealed); dropped++; return }
        if (lost.get(fromMobile).equals(sealed)) repaired.add(fromMobile)
      }
      // Count only client fragments: even a reliable request may get a small, fragmented response over UDP.
      if (src.port === mobilePort && Number(packet.toString().split('.')[4]) > 1) fragments++
      srcSocket.send(packet, inner, host)
      if (packet.includes('W1.d.')) {
        payloads++; srcSocket.send(packet, inner, host)
        if (loseAck) blocked = true
      }
    })
    return external
  }
  stun.on('message', async (bytes, src) => {
    if (src.address !== host || bytes.readUInt16BE() !== 1 || bytes.readUInt32BE(4) !== 0x2112a442 || ![20, 28].includes(bytes.length)) throw new Error('expected anonymous STUN')
    observations++
    if (bytes.length === 28) mobilePort = src.port // The Android Binding request includes FINGERPRINT.
    if (!mappings.has(src.port)) mappings.set(src.port, map(src.port))
    const outside = await mappings.get(src.port)
    const response = Buffer.alloc(32)
    response.writeUInt16BE(0x101); response.writeUInt16BE(12, 2); bytes.copy(response, 4, 4, 20)
    response.writeUInt16BE(0x20, 20); response.writeUInt16BE(8, 22); response.writeUInt16BE(1, 24)
    response.writeUInt16BE(outside.address().port ^ 0x2112, 26); response.writeUInt32BE(0x7f000001 ^ 0x2112a442, 28)
    if (invalidObserver) {
      // A valid response from the wrong source, followed by a stale transaction from the correct source.
      outside.send(Buffer.from(response), src.port, host)
      response[8] ^= 0xff
    }
    stun.send(response, src.port, host)
  })
  return { port: stun.address().port, edges: [], command(name) {
    if (name === 'stats') return [mappings.size, openings.size, payloads, fragments, dropped, observations].join(' ')
    if (name === 'drop-pair') dropPair = true
    if (name === 'repairs') return `${lost.size} ${repaired.size}`
    if (name === 'silence-pongs') silencePongs = true
    if (name === 'expire-mappings') for (const mapping of mappings.values()) void mapping.then(socket => expired.add(socket))
    if (name === 'recover') invalidObserver = false
    if (name === 'drop-ack') loseAck = true
    return 'ok'
  }, async stop() { stun.close(); for (const mapping of mappings.values()) (await mapping).close() } }
}
