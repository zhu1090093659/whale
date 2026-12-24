#!/usr/bin/env node
/**
 * Protocol v1 fixture host for the composer lane: `WhaleUITests/ComposerUITests`.
 *
 * Two listeners: PORT (19395, full catalogs) and PORT + 1 (19396, legacy host refusing catalogs).
 * Dials: HOST (0.0.0.0), PORT (19395), DEVICE_TOKEN (fixture-device-token), TURNS (6).
 */
import { makeTurn, ok, startMockBridge, unsupported } from './lib/mock-bridge.mjs'

const HOST = process.env.HOST ?? '0.0.0.0'
const PORT = Number(process.env.PORT ?? 19395)
const DEVICE_TOKEN = process.env.DEVICE_TOKEN ?? 'fixture-device-token'
const TURNS = Math.max(4, Number(process.env.TURNS ?? 6))

const SESSION = 'session-composer-parity'
const TITLE = 'Composer parity'
const FIRST_PROMPT = "Summarize today's build failures for the release branch."

const PRESETS = [
  { id: 'read-only', name: 'Read only', description: 'Reads files and answers; changes nothing.' },
  { id: 'edit', name: 'Edit', description: 'Writes inside the workspace.' },
  { id: 'auto', name: 'Auto', description: 'Runs without asking for every write.' },
]

const PROVIDERS = [
  {
    id: 'deepseek',
    name: 'DeepSeek',
    models: [
      {
        id: 'deepseek-v4',
        name: 'DeepSeek V4',
        description: 'The long-context model this session runs on.',
        reasoning: {
          efforts: [
            { id: 'low', name: 'Low' },
            { id: 'medium', name: 'Medium' },
            { id: 'high', name: 'High' },
          ],
          defaultEffort: 'high',
        },
        preferredEffort: 'high',
      },
      { id: 'deepseek-v3', name: 'DeepSeek V3', description: 'The cheaper one.' },
    ],
  },
]

function turns() {
  const base = Date.now() - 900000
  const list = []
  for (let turn = 1; turn <= TURNS; turn += 1) {
    list.push(makeTurn({
      seq: (turn - 1) * 4 + 1,
      time: base + turn * 60000,
      turnIndex: turn - 1,
      prompt: turn === 1 ? FIRST_PROMPT : `turn ${turn}: a line the operator typed`,
      reply: `turn ${turn}: the answer that came back, one paragraph of ordinary prose`,
    }))
  }
  return list
}

function currentPreset(id) {
  const preset = PRESETS.find(row => row.id === id) ?? PRESETS[0]
  return { id: preset.id, name: preset.name, sandbox: 'workspace-write', approval: 'on-request' }
}

function currentModel() {
  const group = PROVIDERS[0]
  return { provider: group.id, model: group.models[0].id, reasoningEffort: 'high' }
}

function listen(port, catalogs, label) {
  const refused = method => unsupported(`composer-parity-fixture serves no ${method}`)
  return startMockBridge({
    host: HOST,
    port,
    serverName: 'composer-parity-fixture',
    nonce: 'composer-parity-nonce',
    deviceToken: DEVICE_TOKEN,
    pairToken: DEVICE_TOKEN,
    label,
    numberConnections: true,
    initialSeq: TURNS * 4 + 1,
    listenMessage: p => `listening on ${HOST}:${p} session=${SESSION} catalogs=${catalogs}`,
    createState: () => ({ snapshots: 0, prompts: 0 }),
    answer(method, params) {
      switch (method) {
        case 'session.list':
          return ok({ sessions: [{ id: SESSION, title: TITLE, updatedAt: Date.now(), agentRunning: false }] })
        case 'session.titles':
          return ok({ titles: { [SESSION]: TITLE } })
        case 'session.snapshot':
          return ok({ turns: turns(), lastSeq: TURNS * 4, hasMore: false })
        case 'session.history':
          return ok({ turns: turns(), hasMore: false })
        case 'jobs.list':
          return ok({ scope: params?.scope ?? 'session', sessionId: params?.sessionId ?? SESSION, jobs: [] })
        case 'question.list':
          return ok({ questions: [] })
        case 'session.permissions':
          return catalogs ? ok({ current: currentPreset('read-only'), options: PRESETS, custom: false }) : refused(method)
        case 'session.models':
          return catalogs ? ok({ current: currentModel(), default: currentModel(), groups: PROVIDERS, failures: [] }) : refused(method)
        case 'session.setPermission':
          return catalogs ? ok({ current: currentPreset(params?.id) }) : refused(method)
        case 'session.setModel':
        case 'session.setEffort':
          return catalogs ? ok({ current: currentModel() }) : refused(method)
        case 'session.prompt':
          return ok({ accepted: true })
        case 'question.answer':
        case 'approval.resolve':
          return ok({ done: true })
        default:
          return undefined
      }
    },
    beforeResponse(method, params, answer, conn, state) {
      if (method === 'session.prompt' && answer.ok === true) {
        state.prompts += 1
        conn.emit('session.delta', {
          sessionId: params?.sessionId ?? SESSION,
          kind: 'user-message',
          messageId: `m-fixture-${state.prompts}`,
          text: String(params?.text ?? ''),
        })
      }
    },
    logRequest(method, _params, _answer, _conn, state) {
      if (method === 'session.snapshot' || method === 'session.history') {
        state.snapshots += 1
        return `${method} #${state.snapshots}`
      }
      return `REQ ${method}`
    },
  })
}

listen(PORT, true, 'parity')
listen(PORT + 1, false, 'legacy')
