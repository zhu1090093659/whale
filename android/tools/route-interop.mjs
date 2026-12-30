// 回环夹具：协议、加密、签名与配对均使用配套桥的实现，网络可达性由测试控制。
import { createServer } from 'node:http'
import { once } from 'node:events'
import { mkdtemp, rmdir, unlink } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { pathToFileURL } from 'node:url'
import { createInterface } from 'node:readline'
import { automaticFixture, fixture } from './bond-interop.mjs'

const load = file => import(pathToFileURL(join(process.env.WHALE_BRIDGE_DIR, file)).href)
const { makeBareHub } = await load('tests/support/harness.ts')
const { createRouteCatalog } = await load('src/host/route-catalog.ts')
const { createAeadSecretLookup } = await load('src/core/pairing.ts')
const { makePairTokenHandler } = await load('src/host/routes.ts')
const { serveUpgrade } = await load('src/host/websocket.ts')
const dir = await mkdtemp(join(tmpdir(), 'whale-routes-'))
const file = join(dir, 'transport.pk8')
const rosterFile = join(dir, 'devices.json')
const direct = new Set()
const publicOnly = process.argv.includes('CUT') || process.argv.includes('ROAM')
let online = !publicOnly
let wan = false
const catalog = createRouteCatalog({ file, get directOrigins() { return wan ? 'wss://[2001:db8::7]:443' : '' }, log: () => {},
  lan: () => online ? { address: '192.168.20.5', port: 8099 } : undefined,
})
const { hub, pairing, roster, gateway } = makeBareHub({ rosterFile, routeCatalog: catalog })
const automatic = process.argv.includes('--auto') ? await automaticFixture(process.argv.includes('ROAM')) : undefined
const test = automatic ?? (process.argv.includes('--bond') ? await fixture(process.env.WHALE_EDGE_TEST) : undefined)
const quicTest = process.argv.includes('--quic')
let quic
if (quicTest) {
  const { startDirectQUIC } = await load('src/host/direct-quic.ts')
  const { createSocket } = await import('node:dgram')
  const udp = createSocket('udp4')
  udp.bind(0, '127.0.0.1'); await once(udp, 'listening')
  const addr = '127.0.0.1:' + udp.address().port
  udp.close(); await once(udp, 'close')
  const root = process.env.WHALE_QUIC_TEST
  quic = startDirectQUIC({ DSH_REMOTE_QUIC_BIN: join(root, process.env.WHALE_EDGE_BIN || 'edge.exe'),
    DSH_REMOTE_QUIC_ADDR: addr, DSH_REMOTE_QUIC_ORIGIN: 'https://' + addr,
    DSH_REMOTE_QUIC_CERT: join(root, 'ca.crt'), DSH_REMOTE_QUIC_KEY: join(root, 'test.key') }, () => {})
  if (!await quic?.started) throw new Error('QUIC test listener did not start')
}
await roster.load()
const server = createServer()
const connections = new Set()
server.on('upgrade', (req, socket, head) => {
  const isLAN = req.headers['x-test-route'] === 'lan'
  if (req.headers['x-test-route'] === 'wan' && !wan) { socket.destroy(); return }
  if (req.url !== '/ios/v1' || req.headers.authorization || (isLAN && !online)) { socket.destroy(); return }
  connections.add(socket)
  if (isLAN) direct.add(socket)
  socket.on('close', () => { connections.delete(socket); direct.delete(socket) })
  let auth
  const lookup = createAeadSecretLookup(pairing, roster)
  serveUpgrade({ socket, secWebSocketKey: req.headers['sec-websocket-key'], head, hub,
    quic, edges: quicTest ? [] : test?.edges,
    auto: automatic && !process.argv.includes('OFF')
      ? { mode: process.argv.includes('LAN_ONLY') ? 'lan' : 'all', loopbackStunPort: automatic.port } : false,
    aead: { required: true, resolveSecret(rid) {
      const match = lookup(rid)
      if (match?.deviceId) auth = { deviceId: match.deviceId, aeadDevice: true }
      return match?.secret
    } },
    resolveAeadAuth: () => auth,
  })
})
server.listen(0, '127.0.0.1')
await once(server, 'listening')
const messages = createInterface({ input: process.stdin })
let pairingLink
makePairTokenHandler({ pairing, log: () => {},
  realtime: () => process.argv.includes('CUT') ? 'https://8957f5eb13560cdc.dsh-market.com' : 'https://relay.test',
  lan: () => online ? { address: '192.168.20.5', port: 8099 } : undefined,
})({ socket: { remoteAddress: '127.0.0.1' }, headers: { host: '127.0.0.1' }, method: 'GET' },
  { writeHead() {}, end(body) { pairingLink = JSON.parse(body).pairingUrl } })
process.stdout.write(`${server.address().port} ${pairingLink} ${automatic?.port ?? 0}\n`)
try {
  for await (const message of messages) {
    if (message === 'end') break
    if (test || quicTest) {
      if (message === 'cut') for (const conn of connections) conn.destroy()
      if (message === 'writes') { process.stdout.write(String(gateway.countOf('session', 'cancel')) + '\n'); continue }
      process.stdout.write((test?.command(message) ?? 'ok') + '\n'); continue
    }
    online = message === 'home'
    wan = message === 'wan'
    if (!online) for (const socket of direct) socket.destroy()
    process.stdout.write('ok\n')
  }
} finally {
  hub.dispose()
  quic?.stop()
  await test?.stop()
  for (const socket of connections) socket.destroy()
  server.close()
  await once(server, 'close')
  for (const path of [file, rosterFile]) await unlink(path).catch(error => { if (error.code !== 'ENOENT') throw error })
  await rmdir(dir)
}
