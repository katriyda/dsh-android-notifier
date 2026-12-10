import assert from 'node:assert/strict'
import test from 'node:test'

import { apply } from '../index.js'

function harness({ sessions = [], openTurns = [], now = () => Date.now() } = {}) {
  const routes = new Map()
  const listeners = new Map()
  let clock = now()
  const realNow = Date.now
  Date.now = () => clock
  const ctx = {
    logger: { info() {}, warn() {}, error() {} },
    on(type, handler) {
      const list = listeners.get(type) ?? []
      list.push(handler)
      listeners.set(type, list)
    },
    effect(fn) {
      fn()
    },
    webServer: {
      register(route) {
        routes.set(route.path, route)
        return () => routes.delete(route.path)
      },
    },
    sessions: { list: () => sessions },
    agents: {
      turnBoundaryOf: session => ({ openTurnStartSeq: openTurns.includes(String(session.id)) ? 1 : null }),
    },
  }
  apply(ctx, {})

  const emit = (sessionObject, event) => {
    const id = String(sessionObject.id)
    if (!sessions.some(entry => String(entry.id) === id)) sessions.push(sessionObject)
    for (const handler of listeners.get('session/event') ?? []) handler(sessionObject, event)
  }
  const dispose = sessionObject => {
    const id = String(sessionObject.id)
    const liveIndex = sessions.findIndex(entry => String(entry.id) === id)
    if (liveIndex >= 0) sessions.splice(liveIndex, 1)
    const openIndex = openTurns.indexOf(id)
    if (openIndex >= 0) openTurns.splice(openIndex, 1)
    for (const handler of listeners.get('session/disposed') ?? []) handler(sessionObject)
  }
  const advance = ms => {
    clock += ms
  }
  const restore = () => {
    Date.now = realNow
  }
  return { ctx, routes, emit, dispose, advance, restore, live: sessions, open: openTurns }
}

function fakeReq(url, method = 'GET') {
  const listeners = new Map()
  return {
    url,
    method,
    on(event, handler) {
      const list = listeners.get(event) ?? []
      list.push(handler)
      listeners.set(event, list)
    },
    close() {
      for (const handler of listeners.get('close') ?? []) handler()
    },
  }
}

function fakeRes() {
  const listeners = new Map()
  const res = {
    statusCode: 200,
    headers: {},
    ended: false,
    chunks: [],
    setHeader(name, value) {
      res.headers[name.toLowerCase()] = value
    },
    flushHeaders() {},
    write(chunk) {
      res.chunks.push(String(chunk))
      return true
    },
    end(chunk) {
      if (chunk !== undefined) res.chunks.push(String(chunk))
      res.ended = true
    },
    on(event, handler) {
      const list = listeners.get(event) ?? []
      list.push(handler)
      listeners.set(event, list)
    },
    close() {
      for (const handler of listeners.get('close') ?? []) handler()
    },
  }
  return res
}

function getJson(harnessRef, path) {
  const route = harnessRef.routes.get(path.split('?')[0])
  const res = fakeRes()
  route.handler(fakeReq(path), res)
  return JSON.parse(res.chunks.join(''))
}

function frameData(chunks) {
  return chunks
    .join('')
    .split('\n\n')
    .filter(block => block.startsWith('data: '))
    .map(block => JSON.parse(block.slice('data: '.length)))
}

const session = id => ({ id, header: { id }, createdAt: Date.now() })

function turnStart(ref, sessionObject) {
  const id = String(sessionObject.id)
  if (!ref.open.includes(id)) ref.open.push(id)
  ref.emit(sessionObject, { type: 'turn/start', data: { turn: 1 } })
}
function turnEnd(ref, sessionObject, reason) {
  const id = String(sessionObject.id)
  const index = ref.open.indexOf(id)
  if (index >= 0) ref.open.splice(index, 1)
  ref.emit(sessionObject, { type: 'turn/end', data: { turn: 1, reason } })
}

test('running and turn-end reach v2 clients only', () => {
  const ref = harness()
  ref.emit(session('s1'), { type: 'session/title', data: { title: '重构通知模块' } })
  turnStart(ref, session('s1'))
  ref.advance(5000)
  turnEnd(ref, session('s1'), { kind: 'completed' })

  const legacy = getJson(ref, '/_dsh-notify/poll?since=0')
  const modern = getJson(ref, '/_dsh-notify/poll?since=0&v=2')
  assert.deepEqual(
    legacy.events.map(event => event.kind),
    ['done'],
    'a client that does not ask for v2 only sees the legacy completion event',
  )
  assert.deepEqual(
    modern.events.map(event => event.kind),
    ['running', 'turn-end', 'done'],
  )
  assert.equal(modern.events[0].title, '重构通知模块')
  assert.equal(modern.events[1].reason, 'completed')
  assert.equal(modern.events[0].v2, undefined)
  ref.restore()
})

test('approval lifecycle: asked marks awaiting, decided returns to running', () => {
  const ref = harness()
  const s = session('s1')
  turnStart(ref, s)
  ref.advance(4000)
  ref.emit(s, {
    type: 'approval/asked',
    data: { id: 'a1', toolName: 'bash', reason: '允许执行 git push' },
  })
  ref.advance(6000)
  ref.emit(s, { type: 'approval/decided', data: { id: 'a1', outcome: 'allowed-once' } })

  const state = getJson(ref, '/_dsh-notify/state')
  assert.equal(state.sessions.length, 1)
  const entry = state.sessions[0]
  assert.equal(entry.phase, 'RUNNING', 'an answered approval no longer counts as awaiting')
  assert.equal(entry.awaitingKind, null)
  assert.equal(state.seq, 3)

  const events = getJson(ref, '/_dsh-notify/poll?since=0&v=2').events
  assert.deepEqual(events.map(event => event.kind), ['running', 'approval', 'answer'])
  assert.equal(events[1].awaitingKind, 'APPROVAL')
  assert.equal(events[1].summary, '允许执行 git push')
  assert.equal(events[2].outcome, 'allowed-once')
  ref.restore()
})

test('one approval and one question in the same turn stay a single waiting session', () => {
  const ref = harness()
  const s = session('s1')
  turnStart(ref, s)
  ref.advance(1000)
  ref.emit(s, { type: 'approval/asked', data: { id: 'a1', toolName: 'bash' } })
  ref.advance(1000)
  ref.emit(s, {
    type: 'tool/call',
    data: {
      callId: 'c1',
      name: 'ask_user_question',
      arguments: JSON.stringify({ questions: [{ id: 'q1', question: '部署到哪套环境？' }] }),
    },
  })

  const state = getJson(ref, '/_dsh-notify/state')
  assert.equal(state.sessions.length, 1, 'both asks collapse into one session')
  assert.equal(state.sessions[0].phase, 'AWAITING')
  assert.equal(state.sessions[0].awaitingKind, 'APPROVAL', 'the first ask keeps the kind')
  const started = state.sessions[0].sinceMs

  ref.advance(30_000)
  const later = getJson(ref, '/_dsh-notify/state').sessions[0]
  assert.equal(later.sinceMs, started, 'the waiting clock keeps the earliest ask')

  ref.emit(s, { type: 'tool/result', data: { message: { toolCallId: 'c1' } } })
  const answered = getJson(ref, '/_dsh-notify/poll?since=0&v=2').events.map(event => event.kind)
  assert.deepEqual(answered, ['running', 'approval', 'question', 'answered'])
  const after = getJson(ref, '/_dsh-notify/state').sessions[0]
  assert.equal(after.phase, 'RUNNING')
  ref.restore()
})

test('a question keeps its plan-review intent', () => {
  const ref = harness()
  const s = session('s1')
  turnStart(ref, s)
  ref.emit(s, {
    type: 'tool/call',
    data: {
      callId: 'c1',
      name: 'ask_user_question',
      arguments: JSON.stringify({
        questions: [{ id: 'q1', question: '按这个计划开始吗？', intent: { kind: 'plan-review', approve: '开始' } }],
      }),
    },
  })
  const events = getJson(ref, '/_dsh-notify/poll?since=0&v=2').events
  assert.equal(events.at(-1).kind, 'plan-review')
  assert.equal(events.at(-1).awaitingKind, 'PLAN')
  const state = getJson(ref, '/_dsh-notify/state').sessions[0]
  assert.equal(state.awaitingKind, 'PLAN')
  ref.restore()
})

test('turn/end clears waiting and maps its reason', () => {
  const ref = harness()
  const s = session('s1')
  turnStart(ref, s)
  ref.emit(s, { type: 'approval/asked', data: { id: 'a1', toolName: 'bash' } })
  turnEnd(ref, s, { kind: 'aborted', reason: { kind: 'cancelled' } })
  const aborted = getJson(ref, '/_dsh-notify/state').sessions[0]
  assert.equal(aborted.phase, 'DONE')
  assert.equal(aborted.awaitingKind, null)

  turnStart(ref, s)
  turnEnd(ref, s, { kind: 'error', error: { message: '工具调用失败：磁盘已满', code: 'UNKNOWN' } })
  const failed = getJson(ref, '/_dsh-notify/state').sessions[0]
  assert.equal(failed.phase, 'ERROR')
  assert.equal(failed.summary, '工具调用失败：磁盘已满')
  const turnEndEvent = getJson(ref, '/_dsh-notify/poll?since=0&v=2').events.find(event => event.kind === 'turn-end' && event.reason === 'failed')
  assert.equal(turnEndEvent.summary, '工具调用失败：磁盘已满')
  ref.restore()
})

test('state snapshot lists an open turn this process never saw and hides muted sessions', () => {
  const ref = harness({ sessions: [session('busy'), session('idle'), { id: 'child', header: { origin: 'subagent' } }, { id: 'orphan', header: { parentSession: 'x' } }], openTurns: ['busy'] })
  const state = getJson(ref, '/_dsh-notify/state')
  assert.deepEqual(state.sessions.map(sessionState => sessionState.id), ['busy'])
  assert.equal(state.sessions[0].phase, 'RUNNING')
  assert.equal(state.protocol, 2)
  ref.restore()
})

test('registry prunes idle sessions after thirty minutes and caps at thirty-two', () => {
  const ref = harness()
  for (let index = 0; index < 40; index += 1) {
    turnStart(ref, session(`s${index}`))
    ref.advance(1)
    turnEnd(ref, session(`s${index}`), { kind: 'completed' })
    ref.advance(1)
  }
  const capped = getJson(ref, '/_dsh-notify/state')
  assert.equal(capped.sessions.length, 32)
  assert.equal(capped.sessions[0].id, 's39', 'newest session first')

  ref.advance(31 * 60_000)
  const pruned = getJson(ref, '/_dsh-notify/state')
  assert.equal(pruned.sessions.length, 0, 'idle sessions expire')
  ref.restore()
})

test('three second suppression keeps attention events from repeating', () => {
  const ref = harness()
  const s = session('s1')
  turnStart(ref, s)
  for (let index = 0; index < 3; index += 1) {
    ref.emit(s, { type: 'approval/asked', data: { id: `a${index}`, toolName: 'bash' } })
    ref.advance(500)
  }
  const events = getJson(ref, '/_dsh-notify/poll?since=0&v=2').events
  assert.equal(events.filter(event => event.kind === 'approval').length, 1)
  const legacy = getJson(ref, '/_dsh-notify/poll?since=0')
  assert.equal(legacy.events.filter(event => event.kind === 'approval').length, 1)
  ref.restore()
})

test('stream announces the island protocol and filters legacy clients', () => {
  const ref = harness()
  const s = session('s1')
  ref.emit(s, { type: 'session/title', data: { title: '部署到测试环境' } })
  turnStart(ref, s)
  ref.emit(s, { type: 'approval/asked', data: { id: 'a1', toolName: 'bash', reason: '允许部署' } })

  const open = path => {
    const route = ref.routes.get('/_dsh-notify/stream')
    const res = fakeRes()
    const req = fakeReq(path)
    route.handler(req, res)
    return { req, res }
  }

  const modern = open('/_dsh-notify/stream?since=latest&v=2')
  const legacy = open('/_dsh-notify/stream?since=0')
  try {
    const ready = frameData(modern.res.chunks)[0]
    assert.equal(ready.type, 'ready')
    assert.equal(ready.protocol, 2)
    const replay = frameData(legacy.res.chunks).filter(frame => frame.type !== 'ready')
    assert.deepEqual(replay.map(frame => frame.kind), ['approval'])
  } finally {
    modern.req.close()
    modern.res.close()
    legacy.req.close()
    legacy.res.close()
  }
  ref.restore()
})

test('an old client sees exactly the events it always saw', () => {
  const ref = harness()
  const s = session('s1')
  ref.emit(s, { type: 'session/title', data: { title: '老客户端' } })
  turnStart(ref, s)
  ref.emit(s, { type: 'approval/asked', data: { id: 'a1', toolName: 'bash' } })
  ref.emit(s, { type: 'tool/call', data: { callId: 'c1', name: 'ask_user_question', arguments: JSON.stringify({ questions: [{ id: 'q1', question: '继续吗' }] }) } })
  ref.emit(s, { type: 'tool/result', data: { message: { toolCallId: 'c1' } } })
  turnEnd(ref, s, { kind: 'completed' })

  const legacy = getJson(ref, '/_dsh-notify/poll?since=0')
  assert.deepEqual(legacy.events.map(event => event.kind), ['approval', 'question', 'done'])
  for (const event of legacy.events) {
    for (const field of ['seq', 'time', 'kind', 'sessionId', 'title']) assert.equal(typeof event[field], field === 'kind' || field === 'sessionId' || field === 'title' ? 'string' : 'number')
  }
  ref.restore()
})

test('disposing a session removes it from state and tells v2 clients', () => {
  const s = session('s1')
  const ref = harness({ sessions: [s], openTurns: ['s1'] })
  turnStart(ref, s)
  ref.emit(s, {
    type: 'tool/call',
    data: { callId: 'c1', name: 'ask_user_question', arguments: JSON.stringify({ questions: [{ id: 'q1', header: '确认？' }] }) },
  })
  const before = getJson(ref, '/_dsh-notify/state')
  assert.equal(before.sessions[0].phase, 'AWAITING')

  ref.dispose(s)
  const after = getJson(ref, '/_dsh-notify/state')
  assert.deepEqual(after.sessions, [], 'a disposed session must not linger in the snapshot')

  const modern = getJson(ref, '/_dsh-notify/poll?since=0&v=2').events.map(event => event.kind)
  assert.equal(modern.at(-1), 'session-end')
  const legacy = getJson(ref, '/_dsh-notify/poll?since=0').events.map(event => event.kind)
  assert.equal(legacy.includes('session-end'), false, 'legacy clients never receive v2-only events')
  ref.restore()
})

test('the snapshot drops registry entries whose session is no longer live', () => {
  const s = session('s1')
  const ref = harness({ sessions: [s], openTurns: ['s1'] })
  ref.emit(s, { type: 'approval/asked', data: { id: 'a1', toolName: 'bash' } })
  assert.equal(getJson(ref, '/_dsh-notify/state').sessions[0].phase, 'AWAITING')

  ref.live.length = 0
  const state = getJson(ref, '/_dsh-notify/state')
  assert.deepEqual(state.sessions, [], 'a closed session must not survive its live store entry')
  ref.restore()
})

test('the snapshot drops a live entry whose turn is no longer open', () => {
  const s = session('s1')
  const openTurns = ['s1']
  const ref = harness({ sessions: [s], openTurns })
  turnStart(ref, s)
  ref.emit(s, {
    type: 'tool/call',
    data: { callId: 'c1', name: 'ask_user_question', arguments: JSON.stringify({ questions: [{ id: 'q1', header: '确认？' }] }) },
  })

  openTurns.length = 0
  assert.deepEqual(getJson(ref, '/_dsh-notify/state').sessions, [])
  ref.restore()
})

test('a live session with an open turn keeps its waiting state', () => {
  const s = session('s1')
  const ref = harness({ sessions: [s], openTurns: ['s1'] })
  turnStart(ref, s)
  ref.emit(s, { type: 'approval/asked', data: { id: 'a1', toolName: 'bash' } })
  ref.advance(30_000)
  const state = getJson(ref, '/_dsh-notify/state').sessions[0]
  assert.equal(state.phase, 'AWAITING')
  assert.equal(state.sinceMs !== undefined, true)
  ref.restore()
})

test('a long wait is never pruned while nothing has finished', () => {
  const s = session('s1')
  const ref = harness({ sessions: [s], openTurns: ['s1'] })
  turnStart(ref, s)
  ref.emit(s, { type: 'approval/asked', data: { id: 'a1', toolName: 'bash' } })
  ref.advance(90 * 60_000)
  const state = getJson(ref, '/_dsh-notify/state').sessions[0]
  assert.equal(state.phase, 'AWAITING', 'a question open for over an hour must still be listed')
  ref.restore()
})

test('the session cap only evicts finished entries', () => {
  const ref = harness()
  for (let index = 0; index < 40; index += 1) {
    const s = session(`s${index}`)
    turnStart(ref, s)
    ref.emit(s, { type: 'approval/asked', data: { id: `a${index}`, toolName: 'bash' } })
  }
  const state = getJson(ref, '/_dsh-notify/state')
  assert.equal(state.sessions.length, 40, 'a flood of waiting sessions must not hide any of them')
  ref.restore()
})
