#!/usr/bin/env node
/**
 * Protocol v1 fixture host for a decision that leaves the app: approval.resolve & question.answer.
 * Dials: HOST (0.0.0.0), PORT (19410), SESSION (session-decision),
 * QUESTION_CALL (bridge:decision-call-1), ROTATE_MS (45000), DEVICE_TOKEN (fixture-device-token).
 */
import { ok, startMockBridge } from './lib/mock-bridge.mjs'

const HOST = process.env.HOST ?? '0.0.0.0'
const PORT = Number(process.env.PORT ?? 19410)
const DEVICE_TOKEN = process.env.DEVICE_TOKEN ?? 'fixture-device-token'
const SESSION = process.env.SESSION ?? 'session-decision'
const QUESTION_CALL = process.env.QUESTION_CALL ?? 'bridge:decision-call-1'
const ROTATE_MS = Number(process.env.ROTATE_MS ?? 45000)

let approvalSerial = 0
const approvalId = () => `approval-${SESSION}-${++approvalSerial}`

const question = () => ({
  sessionId: SESSION,
  callId: QUESTION_CALL,
  state: 'open',
  questions: [
    {
      id: 'q1',
      header: 'Which skeleton',
      question: 'Which narrative skeleton should the redo use?',
      options: [{ label: 'Keep the old skeleton' }, { label: 'Replace it' }],
    },
  ],
})

const approval = () => ({
  id: approvalId(),
  sessionId: SESSION,
  summary: 'The fixture wants to run one command.',
  toolName: 'bash',
})

startMockBridge({
  host: HOST,
  port: PORT,
  serverName: 'decision-fixture',
  minor: 18,
  nonce: 'decision-nonce',
  deviceToken: DEVICE_TOKEN,
  capabilities: ['session.stream.v1', 'approvals.v1', 'questions.v1', 'push.v1'],
  unsupportedMessage: method => `decision-fixture serves the decision frames only (${method})`,
  listenMessage: p => `decision-fixture listening on ${HOST}:${p} session=${SESSION} token=${DEVICE_TOKEN}`,
  createState: () => ({ rotation: null }),
  onClose(_conn, state) { clearInterval(state.rotation) },
  answer(method, payload, conn) {
    switch (method) {
      case 'session.list':
        return ok({ sessions: [{ id: SESSION, title: '', updatedAt: Date.now(), agentRunning: false }] })
      case 'session.titles':
        return ok({ titles: { [SESSION]: 'Decision fixture' } })
      case 'session.snapshot':
        return ok({ turns: [], lastSeq: conn.lastSeq, hasMore: false })
      case 'session.history':
        return ok({ turns: [], hasMore: false })
      case 'question.list':
        return ok({ questions: [question()], complete: true })
      case 'approval.resolve':
        process.stdout.write(`APPROVAL id=${payload.id} decision=${payload.decision}\n`)
        return ok({ ok: true })
      case 'question.answer':
        process.stdout.write(`ANSWER callId=${payload.callId} answers=${JSON.stringify(payload.answers)}\n`)
        return ok({ ok: true })
      case 'session.interrupt':
        process.stdout.write('INTERRUPT\n')
        return ok({ ok: true })
      default:
        return undefined
    }
  },
  afterResponse(method, _params, _answer, conn, state) {
    if (method !== 'hello') return
    const announce = () => conn.emit('approval.request', approval())
    conn.emit('question.request', question())
    announce()
    clearInterval(state.rotation)
    state.rotation = setInterval(announce, ROTATE_MS)
  },
})
