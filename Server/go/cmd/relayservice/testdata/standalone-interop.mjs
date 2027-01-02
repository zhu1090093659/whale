// 本机互通：测试进程仅交换公开路由与端到端密文。邀请经匿名管道传入，禁止输出任何凭据。
import { generateKeyPairSync, sign } from "node:crypto";
import { createServer } from "node:http";
import { once } from "node:events";
import { createInterface } from "node:readline";
import { join } from "node:path";
import { pathToFileURL } from "node:url";

const load = file => import(pathToFileURL(join(process.env.WHALE_BRIDGE_DIR, file)).href);
const { StandaloneRelayManager } = await load("src/host/standalone-relay.ts");
const { parseStandalonePairingUrl } = await load("src/core/standalone.ts");
const { createIngressGate } = await load("src/host/ingress-gate.ts");
const { isStandaloneEdgeHeaders } = await load("src/host/edge-origin.ts");
const { makePairTokenHandler } = await load("src/host/routes.ts");
const { makeBareHub, requestFrame } = await load("tests/support/harness.ts");
const { serveUpgrade } = await load("src/host/websocket.ts");
const { createAeadSecretLookup } = await load("src/core/pairing.ts");
const { AeadSession } = await load("src/core/envelope.ts");
const { tokenHash } = await load("src/core/crypto.ts");
const { FramePacketAssembler, encodeFramePackets } = await load("src/core/frame-packet.ts");

const lines = createInterface({ input: process.stdin })[Symbol.asyncIterator]();
const { invite, home, ca } = JSON.parse((await lines.next()).value);
const { hub, pairing, roster, gateway } = makeBareHub({ rosterFile: join(home, "roster.json") });
await roster.load();
function check(value, stage) { if (!value) throw new Error(stage); }

const server = createServer();
server.on("upgrade", (req, socket, head) => {
  const standalone = isStandaloneEdgeHeaders(req.headers);
  check(standalone && req.url === "/ios/v1" && !req.headers["x-whale-route"] && !req.headers.authorization, "ingress");
  const lookup = createAeadSecretLookup(pairing, roster);
  let auth;
  serveUpgrade({ socket, head, hub, standalone, auto: false, secWebSocketKey: req.headers["sec-websocket-key"],
    aead: { required: true, resolveSecret(rid) {
      const match = lookup(rid);
      if (match?.deviceId) auth = { deviceId: match.deviceId, aeadDevice: true };
      return match?.secret;
    } }, resolveAeadAuth: () => auth,
  });
});
server.listen(0, "127.0.0.1");
await once(server, "listening");
const gate = createIngressGate({ upstreamHost: "127.0.0.1", upstreamPort: server.address().port });
const { port } = await gate.start();
const manager = new StandaloneRelayManager({
  profile: "interop", home, dialHost: "127.0.0.1", gatePort: () => port, attachTimeoutMs: 4000,
  ...(ca ? { ca } : {}),
});

// 用配套协议实现模拟手机，WSS 由 Go 测试进程建立；不以此代替原生客户端验收。
async function dial(route, secret) {
  console.log("dial:" + route);
  const replies = new Map();
  const assembler = new FramePacketAssembler();
  const client = new AeadSession({ role: "initiator", secret, requireAead: true,
    sendText: text => console.log("send:" + text),
    onPlaintext(text) {
      const part = assembler.accept(text);
      check(part.kind !== "invalid", "packet");
      if (part.kind !== "frame") return;
      const frame = JSON.parse(part.text);
      if (frame.t === "res") replies.set(frame.id, frame);
    },
    onClose: () => { throw new Error("AEAD refused"); },
  });
  async function pump(ready) {
    for (let count = 0; !ready(); count++) {
      check(count < 24, "too many frames");
      console.log("read");
      client.handleText(JSON.parse((await lines.next()).value));
    }
  }
  client.start();
  await pump(() => client.ready);
  async function request(id, method, payload) {
    const parts = encodeFramePackets(requestFrame(id, method, payload), { compress: false });
    if (method === "session.prompt") check(parts.length > 1, "missing uplink fragments");
    for (const part of parts) client.send(part);
    await pump(() => replies.has(id));
    check(replies.get(id).ok, method);
    return replies.get(id).r;
  }
  const hello = await request(1, "hello", { proto: 1, cap: ["frame.packet.v1", "relay.schedule.v1", "relay.tier.v1"] });
  check(hello.capabilities.includes("relay.schedule.v1") && hello.capabilities.includes("frame.packet.v1"), "scheduling");
  check(!hello.capabilities.includes("relay.tier.v1") && !hello.relay, "official announcement");
  return { request, hello };
}

try {
  const staged = await manager.stage({ publicOrigin: invite.publicOrigin, invite: JSON.stringify(invite) });
  check(staged.ok && !manager.pairFacts().ready, "stage");
  check((await manager.confirm()).ok, "confirm");
  const facts = manager.pairFacts();
  check(facts.ready && facts.pin === invite.pin, "identity");
  let pairingLink;
  makePairTokenHandler({ pairing, standalone: () => facts, log: () => {} })(
    { socket: { remoteAddress: "127.0.0.1" }, headers: { host: "127.0.0.1" }, method: "GET" },
    { writeHead() {}, end(body) { pairingLink = JSON.parse(body).pairingUrl; } },
  );
  const parsed = parseStandalonePairingUrl(pairingLink);
  check(parsed?.routeId === facts.routeId && parsed.pin === invite.pin, "pairing QR");
  const initial = await dial(parsed.routeId, parsed.token);
  const { nonce } = await initial.request(2, "pair.begin", { token: parsed.token });
  const { publicKey, privateKey } = generateKeyPairSync("ec", { namedCurve: "prime256v1" });
  const devicePubKey = publicKey.export({ type: "spki", format: "der" }).toString("base64url");
  const signature = sign("sha256", Buffer.from(nonce, "base64url"), { key: privateKey, dsaEncoding: "ieee-p1363" }).toString("base64url");
  const { deviceToken } = await initial.request(3, "pair.finish", { devicePubKey, signature });
  check(deviceToken && roster.devices().length === 1, "pair.finish");
  const restored = await dial(parsed.routeId, tokenHash(deviceToken));
  check(restored.hello.auth === "paired", "paired reconnect");
  const prompt = await restored.request(2, "session.prompt", { sessionId: "fixture", requestId: "one", text: "x".repeat(70000) });
  check(prompt.accepted && gateway.countOf("session", "prompt") === 1
    && gateway.lastArgs("session", "prompt")?.request?.content?.[0]?.text === "x".repeat(70000), "single delivery");
  const result = await manager.unbind();
  check(result.ok && result.released && !manager.isStandaloneActive(), "release");
  console.log("verified");
} finally {
  manager.dispose();
  gate.stop();
  server.close();
  await lines.return();
}
