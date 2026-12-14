import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'

import { apply } from '../index.js'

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

function frameData(chunks) {
  return chunks
    .join('')
    .split('\n\n')
    .filter(block => block.startsWith('data: '))
    .map(block => JSON.parse(block.slice('data: '.length)))
}

function harness({ preloaded = [], startClock = 1_000_000 } = {}) {
  const routes = new Map()
  const listeners = new Map()
  const clock = { now: startClock }
  const nextSeq = { value: 0 }
  const live = []
  const realNow = Date.now
  Date.now = () => clock.now

  function sessionOf(id, options = {}) {
    const existing = live.find(entry => entry.id === id)
    if (existing !== undefined) return existing
    const session = {
      id,
      header: {
        id,
        ...(options.parent === undefined ? {} : { parentSession: options.parent, origin: 'subagent' }),
        ...(options.header ?? {}),
      },
      events: [],
      snapshotEvents(from = 0) {
        return session.events.filter(event => event.seq >= from)
      },
    }
    for (const event of options.events ?? []) {
      session.events.push({ seq: event.seq ?? nextSeq.value++, time: event.time ?? clock.now, ...event })
    }
    live.push(session)
    return session
  }

  for (const entry of preloaded) sessionOf(entry.id, entry)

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
    sessions: { list: () => live },
    agents: { turnBoundaryOf: () => ({ openTurnStartSeq: null }) },
  }
  apply(ctx, {})

  function dispatch(type, session, event) {
    for (const handler of listeners.get(type) ?? []) handler(session, event)
  }

  const ref = {
    ctx,
    routes,
    live,
    clock,
    session: sessionOf,
    emit(type, session, data = {}, options = {}) {
      const target = typeof session === 'string' ? sessionOf(session) : session.events === undefined ? sessionOf(session.id) : session
      const event = {
        type,
        seq: options.seq ?? nextSeq.value++,
        time: options.time ?? clock.now,
        data,
      }
      target.events.push(event)
      dispatch('session/event', target, event)
      return event
    },
    dispose(session) {
      const target = typeof session === 'string' ? sessionOf(session) : session.events === undefined ? sessionOf(session.id) : session
      const index = live.indexOf(target)
      if (index >= 0) live.splice(index, 1)
      dispatch('session/disposed', target)
    },
    advance(ms) {
      clock.now += ms
    },
    get(path) {
      const route = routes.get(path.split('?')[0])
      const res = fakeRes()
      route.handler(fakeReq(path), res)
      const text = res.chunks.join('')
      return String(res.headers['content-type']).includes('json') ? JSON.parse(text) : text
    },
    state() {
      return ref.get('/_dsh-notify/state')
    },
    poll(version = 3, since = 0) {
      return ref.get('/_dsh-notify/poll?since=' + since + '&v=' + version)
    },
    stream(version, since = 'latest') {
      const route = routes.get('/_dsh-notify/stream')
      const res = fakeRes()
      const req = fakeReq('/_dsh-notify/stream?since=' + since + '&v=' + version)
      route.handler(req, res)
      return { req, res, frames: frameData(res.chunks) }
    },
    restore() {
      Date.now = realNow
    },
  }
  return ref
}

function turnStart(ref, session, turn = 1) {
  ref.emit('turn/start', session, { turn })
}

function turnEnd(ref, session, reason, turn = 1) {
  ref.emit('turn/end', session, { turn, reason })
}

function completed() {
  return { kind: 'completed' }
}

const session = id => ({ id })

test('a running turn is derived from the log alone, without live event history', () => {
  const ref = harness({
    preloaded: [{
      id: 's1',
      events: [
        { type: 'turn/start', data: { turn: 1 }, seq: 0 },
        { type: 'request/header', data: { header: {} }, seq: 1 },
      ],
    }],
  })
  const entry = ref.state().sessions[0]
  assert.equal(entry.turn, 'OPEN')
  assert.equal(entry.activity, 'LLM')
  assert.equal(entry.sinceMs, 1_000_000)
  ref.restore()
})

test('a pending approval inside an open turn survives a plugin reload', () => {
  const ref = harness({
    preloaded: [{
      id: 's1',
      events: [
        { type: 'session/title', data: { title: '部署灰度' }, seq: 0 },
        { type: 'turn/start', data: { turn: 1 }, seq: 1 },
        { type: 'approval/asked', data: { id: 'a1', toolName: 'bash', reason: '允许执行 git push' }, seq: 2 },
      ],
    }],
  })
  const entry = ref.state().sessions[0]
  assert.equal(entry.turn, 'OPEN')
  assert.equal(entry.interaction, 'APPROVAL')
  assert.equal(entry.summary, '允许执行 git push')
  assert.equal(entry.revision, 2)
  assert.equal(entry.legacyPhase, 'AWAITING')
  ref.restore()
})

test('two approvals within three seconds both reach a v3 client', () => {
  const ref = harness()
  const s = session('s1')
  turnStart(ref, s)
  ref.emit('approval/asked', s, { id: 'a1', toolName: 'bash', reason: '第一条' })
  ref.advance(500)
  ref.emit('approval/decided', s, { id: 'a1', outcome: 'allowed-once' })
  ref.advance(500)
  ref.emit('approval/asked', s, { id: 'a2', toolName: 'bash', reason: '第二条' })

  const frames = ref.poll(3).events.filter(event => event.kind === 'state')
  const waits = frames.filter(event => event.session.interaction === 'APPROVAL')
  assert.equal(waits.length, 2, 'the second approval must not be swallowed')
  assert.deepEqual(waits.map(event => event.session.summary), ['第一条', '第二条'])
  assert.notEqual(waits[0].session.interactionSeq, waits[1].session.interactionSeq)

  const legacy = ref.poll(2).events.filter(event => event.kind === 'approval')
  assert.equal(legacy.length, 1, 'legacy attention events keep the three second gap')
  ref.restore()
})

test('the poll endpoint reports a gap when the buffer dropped events', () => {
  const ref = harness()
  const s = session('s1')
  for (let index = 0; index < 1010; index += 1) {
    ref.emit(index % 2 === 0 ? 'turn/start' : 'request/header', s, { turn: 1, header: {} })
  }
  const poll = ref.poll(3, 1)
  assert.equal(poll.gap, true)
  assert.equal(typeof poll.oldestSeq, 'number')
  assert.ok(poll.oldestSeq > 1)
  assert.ok(poll.events.length <= 1000)
  ref.restore()
})

test('a failed session list marks the snapshot incomplete', () => {
  const ref = harness()
  const s = session('s1')
  turnStart(ref, s)
  ref.ctx.sessions.list = () => {
    throw new Error('store unavailable')
  }
  const snapshot = ref.state()
  assert.equal(snapshot.complete, false)
  assert.deepEqual(snapshot.sessions, [])
  ref.restore()
})

test('a waiting session without an open turn keeps its interaction facts', () => {
  const ref = harness({
    preloaded: [{
      id: 's1',
      events: [
        { type: 'turn/start', data: { turn: 1 }, seq: 0 },
        { type: 'turn/end', data: { turn: 1, reason: { kind: 'aborted', reason: { kind: 'user' } } }, seq: 1 },
        { type: 'session/title', data: { title: '之后又问了' }, seq: 2 },
      ],
    }],
  })
  const entry = ref.state().sessions[0]
  assert.equal(entry.turn, 'CLOSED')
  assert.equal(entry.outcome.kind, 'STOPPED')
  assert.equal(entry.outcome.cause, 'user')
  ref.restore()
})

test('a second process generation gets a new boot id and a fresh stream sequence', () => {
  const one = harness()
  const s = one.session('s1')
  turnStart(one, s)
  one.advance(4000)
  turnEnd(one, s, completed())
  const first = one.state()
  assert.equal(first.bootId.startsWith('b-'), true)
  assert.ok(first.streamSeq >= 2)

  const two = harness({ preloaded: [{ id: 's1', events: s.events }], startClock: one.clock.now + 1000 })
  const second = two.state()
  assert.notEqual(first.bootId, second.bootId)
  assert.equal(second.streamSeq, 0)
  assert.equal(second.sessions[0].turn, 'CLOSED')
  one.restore()
  two.restore()
})

test('a two second turn on an active session does not delete the session', () => {
  const ref = harness()
  const s = session('s1')
  turnStart(ref, s)
  ref.advance(1000)
  turnEnd(ref, s, completed())
  assert.equal(ref.state().sessions.length, 1)
  ref.advance(1000)
  turnStart(ref, s, 2)
  ref.advance(500)
  turnEnd(ref, s, completed(), 2)
  const entry = ref.state().sessions[0]
  assert.equal(entry.turn, 'CLOSED')
  assert.equal(entry.revision > 0, true)
  ref.restore()
})

test('a waiting child session is counted into its parent instead of listed', () => {
  const ref = harness()
  const parent = ref.session('p1')
  const child = ref.session('c1', { parent: 'p1' })
  displayTitle(ref, 'p1', '父会话')
  turnStart(ref, parent)
  turnStart(ref, child)
  ref.emit('approval/asked', child, { id: 'a1', toolName: 'bash', reason: '允许删除' })

  const snapshot = ref.state()
  assert.deepEqual(snapshot.sessions.map(entry => entry.id), ['p1'])
  const entry = snapshot.sessions[0]
  assert.equal(entry.children.awaiting, 1)
  assert.equal(entry.activity, 'CHILDREN')
  ref.restore()
})

function displayTitle(ref, id, title) {
  ref.emit('session/title', id, { title })
}

test('a failed child session surfaces as a failed child', () => {
  const ref = harness()
  const parent = ref.session('p1')
  const child = ref.session('c1', { parent: 'p1' })
  turnStart(ref, parent)
  turnStart(ref, child)
  turnEnd(ref, child, { kind: 'error', error: { message: '工具调用失败' } })
  const entry = ref.state().sessions[0]
  assert.equal(entry.children.failed, 1)
  ref.restore()
})

test('a background job outliving its turn keeps the session continuing', () => {
  const ref = harness()
  const s = session('s1')
  turnStart(ref, s)
  ref.emit('job/registered', s, { jobId: 'j1', kind: 'bash', label: 'npm run build', startedAt: ref.clock.now })
  ref.advance(30_000)
  turnEnd(ref, s, completed())
  ref.advance(10_000)

  const entry = ref.state().sessions[0]
  assert.equal(entry.turn, 'CONTINUING')
  assert.equal(entry.jobs.running, 1)
  assert.equal(entry.outcome.kind, 'COMPLETED')
  assert.equal(entry.sinceMs, 1_000_000)

  ref.emit('job/settled', s, { jobId: 'j1', status: 'completed', finishedAt: ref.clock.now })
  const finished = ref.state().sessions[0]
  assert.equal(finished.turn, 'CLOSED')
  assert.equal(finished.jobs.running, 0)
  ref.restore()
})

test('an active goal keeps the session continuing between rounds', () => {
  const ref = harness()
  const s = session('s1')
  turnStart(ref, s)
  ref.emit('goal/change', s, { operation: 'create', goal: { phase: 'active', maxGoalRounds: 10 }, roundsStarted: 1 })
  turnEnd(ref, s, completed())
  const entry = ref.state().sessions[0]
  assert.equal(entry.turn, 'CONTINUING')
  assert.deepEqual(entry.goal, { state: 'ACTIVE', round: 1, max: 10 })
  ref.restore()
})

test('a queued message keeps the session continuing after the turn ends', () => {
  const ref = harness()
  const s = session('s1')
  turnStart(ref, s)
  ref.emit('agent/inbox/spliced', s, { target: 'next-turn', start: 0, inserted: [{ role: 'user', source: { kind: 'user' }, content: [{ type: 'text', text: '再改一下' }] }] })
  ref.advance(1000)
  turnEnd(ref, s, completed())
  const entry = ref.state().sessions[0]
  assert.equal(entry.turn, 'CONTINUING')
  assert.equal(entry.queued, 1)
  assert.equal(entry.activity, 'QUEUED')
  ref.restore()
})

test('retry and compaction show up as their own activity', () => {
  const ref = harness()
  const s = session('s1')
  turnStart(ref, s)
  ref.emit('llm/retry', s, { retry: 2, maxRetries: 5, delayMs: 8000 })
  let entry = ref.state().sessions[0]
  assert.equal(entry.activity, 'RETRY')
  ref.advance(9000)
  ref.emit('llm/retry-started', s, { retry: 2 })
  ref.emit('compaction/start', s, { compactionId: 'c1', turn: 1 })
  entry = ref.state().sessions[0]
  assert.equal(entry.activity, 'COMPACTION')
  ref.emit('compaction/end', s, { compactionId: 'c1', turn: 1 })
  entry = ref.state().sessions[0]
  assert.equal(entry.activity, 'LLM')
  ref.restore()
})

test('a long tool call names the command it runs', () => {
  const ref = harness()
  const s = session('s1')
  turnStart(ref, s)
  ref.emit('tool/call', s, { callId: 'c1', name: 'bash', arguments: JSON.stringify({ command: 'git push origin main' }) })
  ref.advance(180_000)
  const entry = ref.state().sessions[0]
  assert.equal(entry.activity, 'TOOL')
  assert.equal(entry.activityLabel, 'git push origin main')
  assert.equal(entry.ageMs, 180_000)
  ref.emit('tool/result', s, { message: { toolCallId: 'c1', content: [] } })
  assert.equal(ref.state().sessions[0].activity, 'LLM')
  ref.restore()
})

test('every turn end reason maps to its own outcome', () => {
  const cases = [
    [{ kind: 'completed' }, 'COMPLETED', ''],
    [{ kind: 'aborted', reason: { kind: 'user' } }, 'STOPPED', 'user'],
    [{ kind: 'aborted', reason: { kind: 'parent' } }, 'STOPPED', 'parent'],
    [{ kind: 'aborted', reason: { kind: 'hook' } }, 'STOPPED', 'hook'],
    [{ kind: 'aborted', reason: { kind: 'disposed' } }, 'CLOSED', 'disposed'],
    [{ kind: 'blocked' }, 'BLOCKED', ''],
    [{ kind: 'max-tokens' }, 'LIMIT', ''],
    [{ kind: 'interrupted' }, 'INTERRUPTED', ''],
    [{ kind: 'forked' }, 'FORKED', ''],
    [{ kind: 'error', error: { message: '磁盘已满' } }, 'ERROR', ''],
  ]
  for (const [reason, kind, cause] of cases) {
    const ref = harness()
    const s = session('s1')
    turnStart(ref, s)
    turnEnd(ref, s, reason)
    const entry = ref.state().sessions[0]
    assert.equal(entry.outcome.kind, kind, reason.kind)
    assert.equal(entry.outcome.cause, cause, reason.kind)
    if (kind === 'ERROR') assert.equal(entry.outcome.message, '磁盘已满')
    ref.restore()
  }
})

test('a rejected approval leaves a one-off notice and returns to running', () => {
  const ref = harness()
  const s = session('s1')
  turnStart(ref, s)
  ref.emit('approval/asked', s, { id: 'a1', toolName: 'bash', reason: '允许删除' })
  ref.emit('approval/decided', s, { id: 'a1', outcome: 'rejected' })
  const entry = ref.state().sessions[0]
  assert.equal(entry.interaction, 'NONE')
  assert.equal(entry.turn, 'OPEN')
  assert.equal(entry.notice.text, '审批被拒绝')
  ref.restore()
})

test('disposing a session removes it and tells v3 clients', () => {
  const ref = harness()
  const s = session('s1')
  turnStart(ref, s)
  ref.emit('approval/asked', s, { id: 'a1', toolName: 'bash' })
  assert.equal(ref.state().sessions.length, 1)
  ref.dispose(s)
  assert.deepEqual(ref.state().sessions, [])
  const frames = ref.poll(3).events
  const removal = frames.at(-1)
  assert.equal(removal.sessionId, 's1')
  assert.equal(removal.removed, true)
  ref.restore()
})

test('revision never goes backwards as the log grows', () => {
  const ref = harness()
  const s = session('s1')
  turnStart(ref, s)
  ref.emit('request/header', s, { header: {} })
  ref.emit('tool/call', s, { callId: 'c1', name: 'read', arguments: '{}' })
  const revisions = ref.poll(3).events.filter(event => event.kind === 'state').map(event => event.session.revision)
  for (let index = 1; index < revisions.length; index += 1) assert.ok(revisions[index] > revisions[index - 1])
  ref.restore()
})

test('v3 clients see only state frames while v2 clients keep the legacy stream', () => {
  const ref = harness()
  const s = session('s1')
  displayTitle(ref, 's1', '老客户端')
  turnStart(ref, s)
  ref.emit('approval/asked', s, { id: 'a1', toolName: 'bash' })
  ref.emit('approval/decided', s, { id: 'a1', outcome: 'allowed-once' })
  turnEnd(ref, s, completed())

  const v3 = ref.poll(3).events.map(event => event.kind)
  assert.deepEqual(v3.filter(kind => kind !== 'state'), [])
  const v2 = ref.poll(2).events.map(event => event.kind)
  assert.deepEqual(v2, ['running', 'approval', 'answer', 'turn-end', 'done'])
  const legacy = ref.poll(0).events.map(event => event.kind)
  assert.deepEqual(legacy, ['approval', 'done'])
  ref.restore()
})

test('a state snapshot lists every live session exactly once and is stable', () => {
  const ref = harness()
  for (const id of ['a', 'b', 'c']) {
    const s = session(id)
    turnStart(ref, s)
    ref.advance(1000)
    turnEnd(ref, s, completed())
  }
  const first = ref.state()
  const second = ref.state()
  assert.equal(first.sessions.length, 3)
  assert.deepEqual(first.sessions.map(entry => entry.id), second.sessions.map(entry => entry.id))
  assert.equal(first.complete, true)
  ref.restore()
})

test('the island protocol announces boot id, protocol and server time', () => {
  const ref = harness()
  const { frames, req, res } = ref.stream(3, 0)
  try {
    const ready = frames[0]
    assert.equal(ready.type, 'ready')
    assert.equal(ready.protocol, 3)
    assert.equal(ready.bootId.startsWith('b-'), true)
    assert.equal(typeof ready.serverTime, 'number')
  } finally {
    req.close()
    res.close()
  }
  ref.restore()
})

function fixtureEvents() {
  return readFileSync(new URL('./fixtures/session-15739e80.jsonl', import.meta.url), 'utf8')
    .split('\n')
    .filter(line => line.trim() !== '')
    .map(line => JSON.parse(line))
}

test('the real session log replays into the state the page showed', () => {
  const events = fixtureEvents()
  const ref = harness({ preloaded: [{ id: 'session-15739e80', events }] })
  const snapshot = ref.state()
  assert.equal(snapshot.complete, true)
  assert.equal(snapshot.sessions.length, 1)
  const entry = snapshot.sessions[0]
  assert.equal(entry.turn, 'CLOSED')
  assert.equal(entry.outcome.kind, 'COMPLETED')
  assert.equal(entry.title.startsWith('现在消息的一致性'), true)
  assert.equal(entry.jobs.running, 0)
  assert.equal(entry.interaction, 'NONE')
  assert.equal(entry.revision, events.at(-1).seq)
  ref.restore()
})

test('the real session log shows the long bash call as a running tool while it ran', () => {
  const events = fixtureEvents()
  const cut = events.findIndex(event => event.type === 'job/registered' && String(event.data.label).includes('ls -la'))
  assert.ok(cut > 0)
  const ref = harness({ preloaded: [{ id: 'session-15739e80', events: events.slice(0, cut + 1) }] })
  const entry = ref.state().sessions[0]
  assert.equal(entry.turn, 'OPEN')
  assert.equal(entry.activity, 'TOOL')
  assert.equal(entry.activityLabel.startsWith('pwd && ls -la'), true)
  ref.restore()
})
