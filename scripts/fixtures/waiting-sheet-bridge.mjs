#!/usr/bin/env node
/**
 * Protocol v1 fixture host for `WhaleUITests/WaitingCardSheetUITests`:
 * session-sheet-approval, session-sheet-question, and session-gap.
 * Dials: HOST (0.0.0.0), PORT (19450), ANNOUNCE_MS (3000), DROP (true),
 * DROP_AFTER_MS (25000), DEVICE_TOKEN (fixture-device-token).
 */
import { makeTurn, ok, startMockBridge } from './lib/mock-bridge.mjs'

const HOST = process.env.HOST ?? '0.0.0.0'
const PORT = Number(process.env.PORT ?? 19450)
const DEVICE_TOKEN = process.env.DEVICE_TOKEN ?? 'fixture-device-token'
const ANNOUNCE_MS = Number(process.env.ANNOUNCE_MS ?? 3000)
const DROP = process.env.DROP !== 'false'
const DROP_AFTER_MS = Number(process.env.DROP_AFTER_MS ?? 25000)

const APPROVAL = 'session-sheet-approval'
const QUESTION = 'session-sheet-question'
const GAP_SESSION = 'session-gap'

const TITLES = {
  [APPROVAL]: 'Storefront migration',
  [QUESTION]: 'Docs pass',
  [GAP_SESSION]: 'Release train',
}

const CARDS = [
  {
    m: 'approval.request',
    p: {
      id: 'approval-sheet-1',
      sessionId: APPROVAL,
      summary: 'Run the migration against the staging database',
      toolName: 'bash',
    },
  },
  {
    m: 'question.request',
    p: {
      sessionId: QUESTION,
      callId: 'bridge:sheet-1',
      state: 'open',
      questions: [{ id: 'q1', header: 'Follow behaviour', question: 'Where should the view sit while a turn streams?' }],
    },
  },
  {
    m: 'question.request',
    p: {
      sessionId: QUESTION,
      callId: 'bridge:sheet-2',
      state: 'open',
      questions: [{ id: 'q2', header: 'Branch', question: 'Which branch should the docs land on?' }],
    },
  },
]

function turns() {
  const base = Date.now() - 600000
  return [
    makeTurn({
      seq: 1,
      time: base,
      endDelta: 4000,
      prompt: 'open the storefront and see what the migration says',
      reply: 'The migration reads clean on the staging copy.',
    }),
    makeTurn({
      seq: 5,
      time: base + 5000,
      endDelta: 4000,
      prompt: 'and the second one?',
      reply: 'Same answer: nothing to fix before the run.',
    }),
  ]
}

startMockBridge({
  host: HOST,
  port: PORT,
  serverName: 'waiting-sheet-fixture',
  nonce: 'waiting-sheet-nonce',
  deviceToken: DEVICE_TOKEN,
  pairToken: DEVICE_TOKEN,
  numberConnections: true,
  capabilities: ['session.stream.v1', 'questions.v1', 'approvals.v1', 'session.fork.v1'],
  unsupportedMessage: method => `waiting-sheet-fixture serves three pages and their cards (${method})`,
  listenMessage: p => `waiting-sheet-fixture listening on ${HOST}:${p} token=${DEVICE_TOKEN} announce=${ANNOUNCE_MS}ms drop=${DROP}`,
  createState: () => ({ announced: false, gapAnswers: 0, snapshots: 0 }),
  logRequest: (method, _params, answer) => `REQ ${method}${answer.ok ? '' : ` -> ${answer.e.code}`}`,
  answer(method, payload, conn, state) {
    switch (method) {
      case 'session.list':
        return ok({
          sessions: [APPROVAL, QUESTION, GAP_SESSION].map(id => ({
            id,
            title: TITLES[id],
            updatedAt: Date.now(),
            agentRunning: false,
          })),
        })
      case 'session.titles':
        return ok({ titles: TITLES })
      case 'session.snapshot': {
        state.snapshots += 1
        const sessionID = payload.sessionId ?? '-'
        process.stdout.write(`SNAPSHOT #${state.snapshots} ${sessionID}\n`)
        if (sessionID === GAP_SESSION) {
          state.gapAnswers += 1
          if (DROP && state.gapAnswers === 1) {
            setTimeout(() => {
              process.stdout.write('DROP the socket: the page has rows to keep\n')
              conn.close()
            }, DROP_AFTER_MS)
          }
          if (state.gapAnswers > 1) {
            return {
              ok: false,
              e: { code: 'snapshot-unavailable', msg: 'the release train never came back on this fixture' },
            }
          }
        }
        return ok({ turns: turns(), lastSeq: 8, hasMore: false })
      }
      case 'session.history':
        return ok({ turns: turns(), hasMore: false })
      case 'jobs.list':
        return ok({ jobs: [] })
      default:
        return undefined
    }
  },
  afterResponse(method, _params, _answer, conn, state) {
    if (method !== 'session.list' || state.announced) return
    state.announced = true
    setTimeout(() => {
      for (const card of CARDS) {
        conn.emit(card.m, card.p)
        process.stdout.write(`EVENT ${card.m} ${card.p.sessionId} ${card.p.callId ?? card.p.id}\n`)
      }
    }, ANNOUNCE_MS)
  },
})
