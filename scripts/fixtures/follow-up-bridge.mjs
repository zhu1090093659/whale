#!/usr/bin/env node
/**
 * Protocol v1 fixture host for the full-duplex follow-up lane.
 * Holds a turn open for HOLD_MS so a second prompt arrives mid-turn.
 * Dials: PORT (19400), DEVICE_TOKEN (fixture-device-token), SESSION (session-follow-up),
 * HOLD_MS (45000), STREAM_LINES (6).
 */
import { ok, startMockBridge } from './lib/mock-bridge.mjs'

const PORT = Number(process.env.PORT ?? 19400)
const DEVICE_TOKEN = process.env.DEVICE_TOKEN ?? 'fixture-device-token'
const SESSION = process.env.SESSION ?? 'session-follow-up'
const HOLD_MS = Number(process.env.HOLD_MS ?? 45000)
const STREAM_LINES = Number(process.env.STREAM_LINES ?? 6)

function endTurn(conn, state, reason) {
  if (!state.turnOpen) return
  state.turnOpen = false
  process.stdout.write(`TURN ${state.turn} ends reason=${reason}\n`)
  conn.emit('session.delta', { sessionId: SESSION, kind: 'turn-end', reason })
}

function startTurn(conn, state) {
  state.turn += 1
  state.turnOpen = true
  const turn = state.turn
  process.stdout.write(`TURN ${turn} starts; holding it open for ${HOLD_MS} ms\n`)
  for (let line = 1; line <= STREAM_LINES; line += 1) {
    setTimeout(() => {
      if (!state.turnOpen || state.turn !== turn) return
      conn.emit('session.delta', {
        sessionId: SESSION,
        kind: 'text',
        text: line === 1 ? `Fixture turn ${turn}: ` : ' ',
        blockIndex: 0,
      })
    }, line * 400)
  }
  setTimeout(() => {
    if (state.turn !== turn) return
    endTurn(conn, state, 'end_turn')
  }, HOLD_MS)
}

startMockBridge({
  host: '0.0.0.0',
  port: PORT,
  serverName: 'follow-up-fixture',
  nonce: 'follow-up-fixture-nonce',
  deviceToken: DEVICE_TOKEN,
  pairToken: 'fixture-bootstrap',
  unsupportedMessage: method => `follow-up-fixture serves prompts and baselines only (${method})`,
  listenMessage: p => `follow-up-fixture listening on 0.0.0.0:${p} session=${SESSION} token=${DEVICE_TOKEN} hold=${HOLD_MS}ms`,
  createState: () => ({ turn: 0, turnOpen: false, prompts: 0 }),
  answer(method, payload, conn, state) {
    switch (method) {
      case 'session.list':
        return ok({ sessions: [{ id: SESSION, title: '', updatedAt: Date.now(), agentRunning: state.turnOpen }] })
      case 'session.titles':
        return ok({ titles: { [SESSION]: 'Follow-up probe' } })
      case 'session.snapshot':
        return ok({ turns: [], lastSeq: conn.lastSeq, hasMore: false })
      case 'session.history':
        return ok({ turns: [], hasMore: false })
      case 'session.prompt': {
        const text = String(payload?.text ?? '')
        state.prompts += 1
        const during = state.turnOpen ? `running(${state.turn})` : 'none'
        process.stdout.write(`PROMPT #${state.prompts} ${JSON.stringify(text)} turn=${during} -> accepted\n`)
        conn.emit('session.delta', { sessionId: SESSION, kind: 'user-message', messageId: `m-${state.prompts}`, text })
        if (!state.turnOpen) startTurn(conn, state)
        return ok({ accepted: true })
      }
      case 'session.interrupt':
        process.stdout.write(`INTERRUPT during turn=${state.turnOpen ? state.turn : 'none'}\n`)
        endTurn(conn, state, 'aborted')
        return ok({ ok: true })
      default:
        return undefined
    }
  },
})
