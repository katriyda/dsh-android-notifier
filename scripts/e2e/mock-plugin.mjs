#!/usr/bin/env node

import http from 'node:http'

const PORT = Number(process.env.PORT ?? 3199)
const LEGACY = process.env.LEGACY === '1'

const progressions = new Map()
const events = []
const clients = new Set()
const runtime = { bootId: newBootId(), seq: 0, complete: true, unauthorized: false, dropped: 0, oldestFloor: 0 }

function newBootId() {
  return 'b-' + Math.random().toString(16).slice(2, 10)
}

function now() {
  return Date.now()
}

function emptyProjection(id, title) {
  return {
    id,
    title: title ?? '',
    revision: 0,
    turn: 'CLOSED',
    turnSeq: 0,
    interaction: 'NONE',
    interactionSeq: 0,
    summary: '',
    activity: 'NONE',
    activityLabel: '',
    jobs: { running: 0, stopping: 0 },
    children: { running: 0, awaiting: 0, failed: 0 },
    goal: null,
    queued: 0,
    outcome: { kind: 'NONE', cause: '', message: '' },
    sinceMs: now(),
    lastActivityMs: now(),
    notice: null,
    legacyPhase: 'IDLE',
    legacyAwaitingKind: null,
  }
}

function projectionOf(body) {
  const id = String(body.session ?? '')
  if (id === '') throw new Error('session is required')
  let entry = progressions.get(id)
  if (entry === undefined) {
    entry = emptyProjection(id, body.title)
    progressions.set(id, entry)
  }
  return entry
}

function wire(entry, ageBase) {
  const base = ageBase ?? 0
  const sinceMs = now() - base
  return {
    id: entry.id,
    title: entry.title,
    revision: entry.revision,
    turn: entry.turn,
    turnSeq: entry.turnSeq,
    interaction: entry.interaction,
    interactionSeq: entry.interactionSeq,
    summary: entry.summary,
    activity: entry.activity,
    activityLabel: entry.activityLabel,
    jobs: entry.jobs,
    children: entry.children,
    goal: entry.goal,
    queued: entry.queued,
    outcome: entry.outcome,
    sinceMs: base > 0 ? sinceMs : entry.sinceMs,
    ageMs: base > 0 ? base : Math.max(0, now() - entry.sinceMs),
    lastActivityMs: entry.lastActivityMs,
    notice: entry.notice,
    legacyPhase: entry.legacyPhase,
    legacyAwaitingKind: entry.legacyAwaitingKind,
  }
}

function legacyPhaseOf(entry) {
  if (entry.interaction !== 'NONE') return 'AWAITING'
  if (entry.outcome.kind === 'ERROR' && entry.turn !== 'OPEN') return 'ERROR'
  if (entry.turn === 'OPEN' || entry.turn === 'CONTINUING') return 'RUNNING'
  if (entry.turn === 'UNKNOWN') return 'IDLE'
  return 'DONE'
}

function publish(entry, options = {}) {
  entry.legacyPhase = legacyPhaseOf(entry)
  entry.legacyAwaitingKind = entry.interaction === 'NONE' ? null : entry.interaction
  runtime.seq += 1
  const notify = options.notify === true
  const frame = {
    type: 'state',
    seq: runtime.seq,
    revision: entry.revision,
    bootId: runtime.bootId,
    session: wire(entry),
    notify,
  }
  push(frame)
  if (entry.interaction !== 'NONE') {
    const kind = entry.interaction === 'APPROVAL' ? 'approval' : entry.interaction === 'PLAN' ? 'plan-review' : 'question'
    pushLegacy({ kind, v2: true, awaitingKind: entry.interaction, summary: entry.summary }, entry)
  } else if (entry.outcome.kind === 'COMPLETED' && options.legacyDone !== false) {
    pushLegacy({ kind: 'done' }, entry)
  }
}

function pushLegacy(extra, entry) {
  runtime.seq += 1
  push({
    seq: runtime.seq,
    time: Math.floor(now() / 1000),
    kind: extra.kind,
    sessionId: entry.id,
    title: entry.title,
    summary: extra.summary ?? entry.summary,
    awaitingKind: extra.awaitingKind ?? null,
    v2: extra.v2 === true,
  })
}

function push(frame) {
  events.push(frame)
  if (events.length > 1000) events.splice(0, events.length - 1000)
  if (runtime.dropped > 0) {
    runtime.dropped -= 1
    return
  }
  const payload = 'data: ' + JSON.stringify(frame) + '\n\n'
  for (const client of clients) {
    if (client.version === 3 && frame.type !== 'state') continue
    if (client.version !== 3 && frame.type === 'state') continue
    if (client.version === 2 && frame.v2 !== true && frame.kind !== undefined) continue
    try {
      client.res.write(payload)
    } catch {
      clients.delete(client)
    }
  }
}

function apply(body) {
  const type = String(body.type ?? '')
  if (type === 'remove') {
    progressions.delete(String(body.session ?? ''))
    return
  }
  const entry = projectionOf(body)
  if (body.title) entry.title = String(body.title)
  const age = Number(body.ageMs ?? 0)
  const startedAt = now() - (age > 0 ? age : 0)
  entry.revision += 1
  entry.lastActivityMs = now()
  switch (type) {
    case 'run':
      entry.turn = 'OPEN'
      entry.turnSeq = entry.revision
      entry.interaction = 'NONE'
      entry.interactionSeq = 0
      entry.summary = ''
      entry.activity = 'LLM'
      entry.activityLabel = ''
      entry.outcome = { kind: 'NONE', cause: '', message: '' }
      entry.sinceMs = startedAt
      return publish(entry)
    case 'retry':
      entry.turn = 'OPEN'
      entry.activity = 'RETRY'
      entry.activityLabel = String(body.label ?? '第 1/5 次 · 8 秒后重试')
      entry.sinceMs = startedAt
      return publish(entry)
    case 'tool':
      entry.turn = 'OPEN'
      entry.activity = 'TOOL'
      entry.activityLabel = String(body.label ?? 'git push origin main')
      entry.sinceMs = startedAt
      return publish(entry)
    case 'compact':
      entry.turn = 'OPEN'
      entry.activity = 'COMPACTION'
      entry.sinceMs = startedAt
      return publish(entry)
    case 'children':
      entry.turn = body.turn === 'CONTINUING' ? 'CONTINUING' : 'OPEN'
      entry.activity = 'CHILDREN'
      entry.children = {
        running: Number(body.running ?? 1),
        awaiting: Number(body.awaiting ?? 0),
        failed: Number(body.failed ?? 0),
      }
      entry.sinceMs = startedAt
      return publish(entry)
    case 'queue':
      entry.queued = Number(body.count ?? 1)
      entry.activity = entry.turn === 'OPEN' ? 'LLM' : 'QUEUED'
      entry.sinceMs = startedAt
      return publish(entry)
    case 'job':
      entry.jobs = { running: Number(body.count ?? 1), stopping: 0 }
      entry.activity = entry.turn === 'OPEN' ? 'TOOL' : 'TOOL'
      entry.turn = entry.turn === 'OPEN' ? 'OPEN' : 'CONTINUING'
      entry.activityLabel = String(body.label ?? 'npm run build')
      entry.sinceMs = startedAt
      return publish(entry)
    case 'goal':
      entry.goal = { state: String(body.state ?? 'ACTIVE'), round: Number(body.round ?? 1), max: Number(body.max ?? 10) }
      if (entry.turn !== 'OPEN') entry.turn = 'CONTINUING'
      entry.outcome = { kind: 'COMPLETED', cause: '', message: '' }
      entry.sinceMs = startedAt
      return publish(entry)
    case 'wait':
      entry.turn = 'OPEN'
      if (entry.turnSeq === 0) entry.turnSeq = entry.revision
      entry.interaction = String(body.interaction ?? 'APPROVAL')
      entry.interactionSeq = entry.revision
      entry.summary = String(body.summary ?? '允许执行 git push')
      entry.sinceMs = startedAt
      return publish(entry, { notify: true })
    case 'answer':
      entry.interaction = 'NONE'
      entry.interactionSeq = 0
      entry.summary = ''
      entry.activity = 'LLM'
      entry.sinceMs = now()
      return publish(entry)
    case 'notice':
      entry.notice = { text: String(body.text ?? '审批被拒绝'), atMs: now() }
      entry.interaction = 'NONE'
      return publish(entry)
    case 'end': {
      entry.turnSeq = entry.revision
      entry.interaction = 'NONE'
      entry.activity = 'NONE'
      entry.children = { running: 0, awaiting: 0, failed: Number(body.failedChildren ?? 0) }
      entry.outcome = {
        kind: String(body.outcome ?? 'COMPLETED'),
        cause: String(body.cause ?? ''),
        message: String(body.message ?? ''),
      }
      const continuing = entry.jobs.running > 0 || entry.queued > 0 || (entry.goal !== null && entry.goal.state === 'ACTIVE')
      entry.turn = continuing ? 'CONTINUING' : 'CLOSED'
      entry.sinceMs = now()
      return publish(entry)
    }
    case 'continuing':
      entry.turn = 'CONTINUING'
      entry.outcome = { kind: String(body.outcome ?? 'COMPLETED'), cause: '', message: '' }
      entry.sinceMs = startedAt
      return publish(entry)
    case 'unknown':
      entry.turn = 'UNKNOWN'
      return publish(entry)
    case 'dispose': {
      progressions.delete(entry.id)
      runtime.seq += 1
      push({ type: 'state', seq: runtime.seq, revision: entry.revision, bootId: runtime.bootId, sessionId: entry.id, removed: true })
      return
    }
    default:
      throw new Error('unknown mock event type: ' + type)
  }
}

function snapshot() {
  return {
    bootId: runtime.bootId,
    protocol: 3,
    serverTime: now(),
    streamSeq: runtime.seq,
    seq: runtime.seq,
    complete: runtime.complete,
    sessions: [...progressions.values()].map(entry => wire(entry)),
  }
}

function oldestSeq() {
  const first = events.length === 0 ? runtime.seq + 1 : events[0].seq
  return Math.max(first, runtime.oldestFloor)
}

function json(res, status, payload) {
  res.statusCode = status
  res.setHeader('content-type', 'application/json; charset=utf-8')
  res.end(JSON.stringify(payload))
}

function readBody(req) {
  return new Promise((resolve, reject) => {
    let data = ''
    req.on('data', chunk => {
      data += chunk
    })
    req.on('end', () => {
      try {
        resolve(data === '' ? {} : JSON.parse(data))
      } catch (error) {
        reject(error)
      }
    })
    req.on('error', reject)
  })
}

function backlog(since, version) {
  return events.filter(event => {
    if (event.seq <= since) return false
    if (version === 3) return event.type === 'state'
    return event.type !== 'state'
  })
}

const PAGE = '<!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1"><title>DSH mock</title></head><body><h3>DSH mock page</h3></body></html>'

const server = http.createServer(async (req, res) => {
  const url = new URL(req.url, 'http://localhost')
  const version = url.searchParams.get('v') === '3' ? 3 : url.searchParams.get('v') === '2' ? 2 : 0
  try {
    if (req.method === 'POST' && url.pathname === '/_mock/reset') {
      progressions.clear()
      events.length = 0
      runtime.seq = 0
      runtime.bootId = newBootId()
      runtime.complete = true
      runtime.unauthorized = false
      runtime.dropped = 0
      runtime.oldestFloor = 0
      return json(res, 200, { ok: true, bootId: runtime.bootId })
    }
    if (req.method === 'POST' && url.pathname === '/_mock/event') {
      apply(await readBody(req))
      return json(res, 200, { ok: true, seq: runtime.seq })
    }
    if (req.method === 'POST' && url.pathname === '/_mock/restart') {
      runtime.bootId = newBootId()
      runtime.seq = 0
      events.length = 0
      if (url.searchParams.get('keep') !== '1') progressions.clear()
      for (const client of clients) {
        try {
          client.res.end()
        } catch {
        }
      }
      clients.clear()
      return json(res, 200, { ok: true, bootId: runtime.bootId })
    }
    if (req.method === 'POST' && url.pathname === '/_mock/gap') {
      runtime.seq += Number(url.searchParams.get('drop') ?? 5)
      runtime.oldestFloor = runtime.seq
      return json(res, 200, { ok: true, seq: runtime.seq, oldestSeq: runtime.oldestFloor })
    }
    if (req.method === 'POST' && url.pathname === '/_mock/drop') {
      runtime.dropped = Number(url.searchParams.get('count') ?? 1)
      return json(res, 200, { ok: true })
    }
    if (req.method === 'POST' && url.pathname === '/_mock/dup') {
      const last = events.at(-1)
      if (last !== undefined) push(last)
      return json(res, 200, { ok: true })
    }
    if (req.method === 'POST' && url.pathname === '/_mock/mode') {
      runtime.complete = url.searchParams.get('complete') !== 'false'
      return json(res, 200, { ok: true, complete: runtime.complete })
    }
    if (req.method === 'POST' && url.pathname === '/_mock/401') {
      runtime.unauthorized = url.searchParams.get('on') === '1'
      return json(res, 200, { ok: true, unauthorized: runtime.unauthorized })
    }
    if (url.pathname === '/_mock/state') {
      return json(res, 200, snapshot())
    }
    if (url.pathname === '/') {
      res.statusCode = 200
      res.setHeader('content-type', 'text/html; charset=utf-8')
      res.end(PAGE)
      return
    }
    if (url.pathname.startsWith('/_dsh-notify/') && runtime.unauthorized) {
      res.statusCode = 401
      res.end()
      return
    }
    if (url.pathname === '/_dsh-notify/state') {
      if (LEGACY) return json(res, 404, { error: 'not found' })
      return json(res, 200, snapshot())
    }
    if (url.pathname === '/_dsh-notify/poll') {
      const raw = url.searchParams.get('since')
      const since = raw === null || raw === 'latest' ? runtime.seq : Number(raw)
      const oldest = oldestSeq()
      return json(res, 200, {
        bootId: runtime.bootId,
        latest: runtime.seq,
        protocol: LEGACY ? undefined : 3,
        serverTime: now(),
        oldestSeq: oldest,
        gap: since < oldest - 1,
        events: backlog(since, LEGACY ? 0 : version),
      })
    }
    if (url.pathname === '/_dsh-notify/stream') {
      if (LEGACY) {
        res.statusCode = 200
        res.setHeader('content-type', 'text/event-stream; charset=utf-8')
        res.setHeader('cache-control', 'no-cache')
        res.flushHeaders?.()
        res.write('data: ' + JSON.stringify({ type: 'ready', latest: runtime.seq }) + '\n\n')
        const client = { res, version: 0 }
        const raw = url.searchParams.get('since')
        const since = raw === null || raw === 'latest' ? runtime.seq : Number(raw)
        for (const event of backlog(since, 0)) res.write('data: ' + JSON.stringify(event) + '\n\n')
        clients.add(client)
        const finish = () => clients.delete(client)
        req.on('close', finish)
        res.on('close', finish)
        return
      }
      res.statusCode = 200
      res.setHeader('content-type', 'text/event-stream; charset=utf-8')
      res.setHeader('cache-control', 'no-cache')
      res.flushHeaders?.()
      res.write('data: ' + JSON.stringify({ type: 'ready', bootId: runtime.bootId, latest: runtime.seq, protocol: 3, serverTime: now() }) + '\n\n')
      const raw = url.searchParams.get('since')
      const since = raw === null || raw === 'latest' ? runtime.seq : Number(raw)
      for (const event of backlog(since, version)) res.write('data: ' + JSON.stringify(event) + '\n\n')
      const client = { res, version }
      clients.add(client)
      const heartbeat = setInterval(() => {
        try {
          res.write(': ping ' + now() + '\n\n')
        } catch {
          clearInterval(heartbeat)
          clients.delete(client)
        }
      }, 20_000)
      const finish = () => {
        clearInterval(heartbeat)
        clients.delete(client)
      }
      req.on('close', finish)
      res.on('close', finish)
      return
    }
    json(res, 404, { error: 'not found' })
  } catch (error) {
    json(res, 500, { error: error.message })
  }
})

server.listen(PORT, '0.0.0.0', () => {
  console.log('mock plugin on http://0.0.0.0:' + PORT + '/')
})
