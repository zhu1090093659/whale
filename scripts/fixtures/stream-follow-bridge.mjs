#!/usr/bin/env node
/**
 * Protocol v1 fixture host for the streaming-follow lane: a turn that grows faster than a frame.
 * Dials: PORT (19410), DEVICE_TOKEN (fixture-device-token), SESSION (session-stream-follow),
 * TITLE (Streaming follow), SEED_TURNS (6), DELTAS (700), CHUNK (10), DELTA_MS (15), HOLD_MS (0).
 */
import { makeTurn, ok, startMockBridge } from './lib/mock-bridge.mjs'

const PORT = Number(process.env.PORT ?? 19410)
const DEVICE_TOKEN = process.env.DEVICE_TOKEN ?? 'fixture-device-token'
const SESSION = process.env.SESSION ?? 'session-stream-follow'
const TITLE = process.env.TITLE ?? 'Streaming follow'
const SEED_TURNS = Number(process.env.SEED_TURNS ?? 6)
const DELTAS = Number(process.env.DELTAS ?? 700)
const CHUNK = Number(process.env.CHUNK ?? 10)
const DELTA_MS = Number(process.env.DELTA_MS ?? 15)
const HOLD_MS = Number(process.env.HOLD_MS ?? 0)

const WORDS = ('the stream arrives one increment at a time and the page has to keep the newest '
  + 'line on the glass without moving anything the operator did not ask to move ').split(' ')

function filler(count) {
  let text = ''
  for (let index = 0; text.length < count; index += 1) text += WORDS[index % WORDS.length] + ' '
  return text.slice(0, count)
}

function seedTurns() {
  const base = Date.now() - 900000
  const list = []
  for (let turn = 1; turn <= SEED_TURNS; turn += 1) {
    list.push(makeTurn({
      seq: (turn - 1) * 4 + 1,
      time: base + turn * 60000,
      turnIndex: turn - 1,
      prompt: 'Turn ' + turn + ': ' + filler(70),
      reply: filler(340),
    }))
  }
  return list
}

function endTurn(conn, state, reason) {
  if (!state.turnOpen) return
  state.turnOpen = false
  process.stdout.write('TURN ' + state.turn + ' ends reason=' + reason + '\n')
  conn.emit('session.delta', { sessionId: SESSION, kind: 'turn-end', reason })
}

function startTurn(conn, state) {
  state.turn += 1
  state.turnOpen = true
  const turn = state.turn
  let sent = 0
  const lastDeadline = DELTA_MS * DELTAS + Math.max(DELTA_MS, 50)
  process.stdout.write('TURN ' + turn + ' starts deltas=' + DELTAS + ' chunk=' + CHUNK + ' every ' + DELTA_MS + ' ms\n')
  for (let index = 1; index <= DELTAS; index += 1) {
    setTimeout(() => {
      if (!state.turnOpen || state.turn !== turn) return
      sent += 1
      conn.emit('session.delta', { sessionId: SESSION, kind: 'text', text: filler(CHUNK), blockIndex: 0 })
      if (sent % 50 === 0) process.stdout.write('TURN ' + turn + ' sent ' + sent + '/' + DELTAS + '\n')
    }, DELTA_MS * index)
  }
  setTimeout(() => {
    if (state.turn !== turn) return
    endTurn(conn, state, 'end_turn')
  }, lastDeadline + HOLD_MS)
}

startMockBridge({
  host: '0.0.0.0',
  port: PORT,
  serverName: 'stream-follow-fixture',
  nonce: 'stream-follow-nonce',
  deviceToken: DEVICE_TOKEN,
  pairToken: 'fixture-bootstrap',
  unsupportedMessage: method => 'stream-follow-fixture serves baselines and one streaming turn (' + method + ')',
  listenMessage: p => 'stream-follow-fixture listening on 0.0.0.0:' + p + ' session=' + SESSION
    + ' deltas=' + DELTAS + ' chunk=' + CHUNK + ' every ' + DELTA_MS + 'ms',
  createState: () => ({ turn: 0, turnOpen: false, prompts: 0 }),
  logRequest: method => (method === 'session.prompt' ? null : 'REQ ' + method),
  answer(method, payload, conn, state) {
    switch (method) {
      case 'session.list':
        return ok({ sessions: [{ id: SESSION, title: TITLE, updatedAt: Date.now(), agentRunning: state.turnOpen }] })
      case 'session.titles':
        return ok({ titles: { [SESSION]: TITLE } })
      case 'session.snapshot':
        return ok({ turns: seedTurns(), lastSeq: conn.lastSeq, hasMore: false })
      case 'session.history':
        return ok({ turns: seedTurns(), hasMore: false })
      case 'session.prompt': {
        const text = String(payload?.text ?? '')
        state.prompts += 1
        process.stdout.write('PROMPT #' + state.prompts + ' ' + JSON.stringify(text)
          + ' turn=' + (state.turnOpen ? 'running(' + state.turn + ')' : 'none') + ' -> accepted\n')
        conn.emit('session.delta', { sessionId: SESSION, kind: 'user-message', messageId: 'm-' + state.prompts, text })
        if (!state.turnOpen) startTurn(conn, state)
        return ok({ accepted: true })
      }
      case 'session.interrupt':
        process.stdout.write('INTERRUPT during turn=' + (state.turnOpen ? state.turn : 'none') + '\n')
        endTurn(conn, state, 'aborted')
        return ok({ ok: true })
      case 'jobs.list':
        return ok({ scope: payload?.scope ?? 'session', sessionId: SESSION, jobs: [] })
      case 'question.list':
        return ok({ questions: [] })
      default:
        return undefined
    }
  },
})
