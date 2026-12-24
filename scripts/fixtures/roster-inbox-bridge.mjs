#!/usr/bin/env node
/**
 * Protocol v1 fixture host for the roster's waiting band and the inbox card it leads to
 * (`WhaleUITests/RosterGroupingUITests`).
 * Dials: HOST (0.0.0.0), PORT (19425), DEVICE_TOKEN (fixture-bootstrap).
 */
import { ok, startMockBridge } from './lib/mock-bridge.mjs'

const HOST = process.env.HOST ?? '0.0.0.0'
const PORT = Number(process.env.PORT ?? 19425)
const DEVICE_TOKEN = process.env.DEVICE_TOKEN ?? 'fixture-bootstrap'

const RUNNING = 'session-running'
const WAITING = 'session-waiting'
const APPROVAL = 'session-approval'
const IDLE = 'session-idle'

const ROSTER = [
  { id: RUNNING, title: 'release train', cwd: '/Users/dev/release-branch', agentRunning: true },
  { id: WAITING, title: 'docs pass', cwd: '/Users/dev/handbook', agentRunning: false },
  { id: APPROVAL, title: 'migration', cwd: '/Users/dev/storefront', agentRunning: false },
  { id: IDLE, title: 'spare notes', cwd: '/Users/dev/notes', agentRunning: false },
]

const CARDS = [
  {
    m: 'question.request',
    p: {
      sessionId: WAITING,
      callId: 'bridge:inbox-1',
      state: 'open',
      questions: [{ id: 'q1', header: 'Follow behaviour', question: 'Where should the view sit while a turn streams?' }],
    },
  },
  {
    m: 'question.request',
    p: {
      sessionId: WAITING,
      callId: 'bridge:inbox-2',
      state: 'open',
      questions: [{ id: 'q2', header: 'Branch', question: 'Which branch should the docs land on?' }],
    },
  },
  {
    m: 'approval.request',
    p: {
      id: 'approval-1',
      sessionId: APPROVAL,
      summary: 'Run the migration against the staging database',
      toolName: 'bash',
    },
  },
]

startMockBridge({
  host: HOST,
  port: PORT,
  serverName: 'roster-inbox-fixture',
  nonce: 'roster-inbox-nonce',
  deviceToken: DEVICE_TOKEN,
  pairToken: DEVICE_TOKEN,
  capabilities: ['session.stream.v1', 'questions.v1', 'approvals.v1', 'jobs.v1', 'session.fork.v1'],
  unsupportedMessage: method => `roster-inbox-fixture serves the roster and its two cards (${method})`,
  listenMessage: p => `roster-inbox-fixture listening on ${HOST}:${p} token=${DEVICE_TOKEN}`,
  createState: () => ({ announced: false }),
  logRequest: method => `REQ ${method}`,
  answer(method, _payload, conn) {
    switch (method) {
      case 'session.list':
        return ok({ sessions: ROSTER.map(row => ({ ...row, updatedAt: Date.now() })) })
      case 'session.titles':
        return ok({ titles: Object.fromEntries(ROSTER.map(row => [row.id, row.title])) })
      case 'session.snapshot':
        return ok({ turns: [], lastSeq: conn.lastSeq, hasMore: false })
      case 'session.history':
        return ok({ turns: [], hasMore: false })
      case 'jobs.list':
        return ok({ jobs: [] })
      default:
        return undefined
    }
  },
  afterResponse(method, _params, _answer, conn, state) {
    if (method !== 'session.list' || state.announced) return
    state.announced = true
    for (const card of CARDS) {
      conn.emit(card.m, card.p)
      process.stdout.write(`EVENT ${card.m} ${card.p.sessionId} ${card.p.callId ?? card.p.id}\n`)
    }
  },
})
