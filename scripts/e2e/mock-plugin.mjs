#!/usr/bin/env node
/**
 * Minimal stand-in for the notifier plugin, used by the device E2E run.
 *
 * It speaks the same three endpoints as `notifier-plugin/index.js` (stream, poll,
 * state) but with a scripted timeline instead of DSH events, so acceptance items
 * (counts, primary choice, row order, chip length) can be driven deterministically:
 *
 *   curl -XPOST localhost:3199/_mock/reset
 *   curl -XPOST localhost:3199/_mock/event -d '{"type":"running","session":"a","title":"重构通知模块"}'
 */
import http from 'node:http'

const PORT = Number(process.env.PORT ?? 3199)
// LEGACY=1 simulates the 0.1.x plugin: no /state snapshot and no v2 event kinds.
const LEGACY = process.env.LEGACY === '1'

const sessions = new Map()
const events = []
const clients = new Set()
let seq = 0

function now() {
  return Date.now()
}

function stateOf(id, title) {
  if (!sessions.has(id)) {
    sessions.set(id, { id, title: title ?? '', phase: 'IDLE', awaitingKind: null, summary: '', sinceMs: 0, updatedAt: now(), runSinceMs: 0, awaitSinceMs: 0 })
  }
  const state = sessions.get(id)
  if (title) state.title = title
  return state
}

function frame(payload) {
  return `data: ${JSON.stringify(payload)}\n\n`
}

function emit(kind, session, extra = {}, v2 = true) {
  seq += 1
  const event = {
    seq,
    time: Math.floor(now() / 1000),
    kind,
    sessionId: session.id,
    title: session.title,
    ...extra,
    v2: Boolean(v2),
  }
  events.push(event)
  if (events.length > 500) events.splice(0, events.length - 500)
  const payload = frame(event)
  for (const client of clients) {
    if (v2 && !client.v2) continue
    try {
      client.res.write(payload)
    } catch {
      clients.delete(client)
    }
  }
}

function apply(body) {
  const type = body.type
  const state = stateOf(body.session, body.title)
  const time = now()
  switch (type) {
    case 'running': {
      state.phase = 'RUNNING'
      state.runSinceMs = time - (body.ageMs ?? 0)
      state.awaitSinceMs = 0
      state.awaitingKind = null
      state.summary = ''
      state.updatedAt = time
      emit('running', state, { startedAt: state.runSinceMs }, true)
      return
    }
    case 'turn-end': {
      const failed = body.reason === 'failed'
      state.phase = failed ? 'ERROR' : 'DONE'
      state.summary = body.summary ?? ''
      state.awaitingKind = null
      state.runSinceMs = 0
      state.updatedAt = time
      emit('turn-end', state, { reason: body.reason ?? 'completed', summary: state.summary }, true)
      if (!failed) emit('done', state, {}, false)
      return
    }
    case 'approval':
    case 'question':
    case 'plan-review': {
      if (state.phase !== 'AWAITING' || !state.awaitSinceMs) state.awaitSinceMs = time - (body.ageMs ?? 0)
      state.phase = 'AWAITING'
      state.awaitingKind = body.awaitingKind ?? (type === 'approval' ? 'APPROVAL' : type === 'plan-review' ? 'PLAN' : 'QUESTION')
      state.summary = body.summary ?? ''
      state.updatedAt = time
      emit(type, state, { awaitingKind: state.awaitingKind, summary: state.summary }, false)
      return
    }
    case 'answer':
    case 'answered': {
      if (state.phase === 'AWAITING') {
        state.phase = 'RUNNING'
        state.awaitingKind = null
        state.summary = ''
      }
      state.updatedAt = time
      emit(type, state, {}, true)
      return
    }
    case 'remove': {
      sessions.delete(body.session)
      return
    }
    default:
      throw new Error(`unknown mock event type: ${type}`)
  }
}

function snapshot() {
  const list = [...sessions.values()]
    .map(state => ({
      id: state.id,
      title: state.title,
      phase: state.phase,
      awaitingKind: state.awaitingKind,
      summary: state.summary,
      sinceMs: state.phase === 'RUNNING' ? state.runSinceMs : state.phase === 'AWAITING' ? state.awaitSinceMs : state.updatedAt,
      updatedAt: state.updatedAt,
    }))
    .sort((a, b) => b.updatedAt - a.updatedAt)
  return { seq, protocol: 2, sessions: list }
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

const PAGE = `<!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
<title>DSH mock</title><style>body{font-family:sans-serif;margin:0;display:grid;place-items:center;height:100vh;background:#f6f7fa}</style></head>
<body><h3>DSH mock page</h3></body></html>`

const server = http.createServer(async (req, res) => {
  const url = new URL(req.url, 'http://localhost')
  try {
    if (req.method === 'POST' && url.pathname === '/_mock/reset') {
      sessions.clear()
      events.length = 0
      seq = 0
      json(res, 200, { ok: true })
      return
    }
    if (req.method === 'POST' && url.pathname === '/_mock/event') {
      const body = await readBody(req)
      if (url.searchParams.get('seq') !== null) seq = Number(url.searchParams.get('seq'))
      apply(body)
      json(res, 200, { ok: true, seq })
      return
    }
    if (url.pathname === '/_mock/state') {
      json(res, 200, snapshot())
      return
    }
    if (url.pathname === '/') {
      res.statusCode = 200
      res.setHeader('content-type', 'text/html; charset=utf-8')
      res.end(PAGE)
      return
    }
    if (url.pathname === '/_dsh-notify/state') {
      if (LEGACY) {
        json(res, 404, { error: 'not found' })
        return
      }
      json(res, 200, snapshot())
      return
    }
    if (url.pathname === '/_dsh-notify/poll') {
      const since = url.searchParams.get('since')
      const start = since === null || since === 'latest' ? seq : Number(since)
      const v2 = url.searchParams.get('v') === '2' && !LEGACY
      json(res, 200, {
        latest: seq,
        protocol: LEGACY ? undefined : 2,
        events: events.filter(event => event.seq > start && ((v2 && !LEGACY) || event.v2 !== true)),
      })
      return
    }
    if (url.pathname === '/_dsh-notify/stream') {
      const v2 = url.searchParams.get('v') === '2' && !LEGACY
      const since = url.searchParams.get('since')
      const start = since === null || since === 'latest' ? seq : Number(since)
      res.statusCode = 200
      res.setHeader('content-type', 'text/event-stream; charset=utf-8')
      res.setHeader('cache-control', 'no-cache')
      res.flushHeaders?.()
      res.write(frame(LEGACY ? { type: 'ready', latest: seq } : { type: 'ready', latest: seq, protocol: 2 }))
      const client = { res, v2 }
      for (const event of events.filter(event => event.seq > start && ((v2 && !LEGACY) || event.v2 !== true))) res.write(frame(event))
      clients.add(client)
      const heartbeat = setInterval(() => {
        try {
          res.write(`: ping ${now()}\n\n`)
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
  console.log(`mock plugin on http://0.0.0.0:${PORT}/`)
})
