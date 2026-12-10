export const name = 'dsh-android-notifier'
export const inject = ['sessions', 'agents', 'webServer']

const STREAM_PATH = '/_dsh-notify/stream'
const POLL_PATH = '/_dsh-notify/poll'
const STATE_PATH = '/_dsh-notify/state'
const MAX_EVENTS = 1000
const MAX_SESSIONS = 32
const REGISTRY_TTL_MS = 30 * 60_000
const HEARTBEAT_MS = 20_000
const MIN_GAP_MS = 3000
const SUMMARY_LIMIT = 24

function resolveConfig(raw) {
  const input = raw !== null && typeof raw === 'object' ? raw : {}
  const key = typeof input.key === 'string' ? input.key.trim() : ''
  return { key }
}

function muted(session) {
  const header = session.header ?? {}
  return header.origin === 'subagent' || header.parentSession !== undefined
}

function questionInfo(argumentsJson) {
  let args = null
  try {
    args = JSON.parse(String(argumentsJson))
  } catch {
    return null
  }
  const questions = Array.isArray(args?.questions) ? args.questions : []
  let kind = 'question'
  for (const question of questions) {
    const declared = question?.intent?.kind
    if (declared === 'plan-review') kind = 'plan-review'
    else if (declared === 'approval' && kind !== 'plan-review') kind = 'approval'
  }
  const text = questions[0]?.header ?? questions[0]?.question ?? ''
  return { kind, summary: oneLine(text, SUMMARY_LIMIT) }
}

function oneLine(text, limit) {
  const collapsed = String(text ?? '').replace(/\s+/gu, ' ').trim()
  return collapsed.length > limit ? `${collapsed.slice(0, limit).trimEnd()}…` : collapsed
}

function frame(payload) {
  return `data: ${JSON.stringify(payload)}\n\n`
}

function awaitingKindOf(kind) {
  if (kind === 'approval') return 'APPROVAL'
  if (kind === 'plan-review') return 'PLAN'
  return 'QUESTION'
}

export function apply(ctx, config) {
  const settings = resolveConfig(config)
  const events = []
  const clients = new Set()
  const titles = new Map()
  const lastSent = new Map()
  const registry = new Map()
  const questions = new Map()
  const approvals = new Map()
  let latest = 0
  const protocol = 2

  function titleOf(session) {
    const id = String(session.id)

    return titles.get(id) || registry.get(id)?.title || ''
  }

  function stateOf(session) {
    const id = String(session.id)
    let state = registry.get(id)
    if (state === undefined) {
      state = {
        id,
        title: titles.get(id) ?? '',
        phase: 'IDLE',
        awaitingKind: null,
        summary: '',
        runSinceMs: 0,
        awaitSinceMs: 0,
        updatedAt: Date.now(),
      }
      registry.set(id, state)
    } else {
      const known = titles.get(id)
      if (known) state.title = known
    }
    return state
  }

  function emit(kind, session, extra = {}, options = {}) {
    const { throttle = false, v2 = false } = options
    const key = `${session.id}:${kind}`
    const now = Date.now()
    if (throttle) {
      if (now - (lastSent.get(key) ?? 0) < MIN_GAP_MS) return
      lastSent.set(key, now)
    }
    latest += 1
    const event = {
      seq: latest,
      time: Math.floor(now / 1000),
      kind,
      sessionId: String(session.id),
      title: titleOf(session),
      ...extra,
    }
    if (v2) event.v2 = true
    events.push(event)
    if (events.length > MAX_EVENTS) events.splice(0, events.length - MAX_EVENTS)
    const payload = frame(stripInternal(event))
    for (const client of clients) {
      if (event.v2 === true && client.v2 !== true) continue
      try {
        client.res.write(payload)
      } catch {
        clients.delete(client)
      }
    }
    ctx.logger?.info?.(`dsh-android-notifier: ${kind} ${event.sessionId}`)
  }

  function stripInternal(event) {
    const { v2, ...rest } = event
    return rest
  }

  function markRunning(session) {
    const now = Date.now()
    const state = stateOf(session)
    state.phase = 'RUNNING'
    state.awaitingKind = null
    state.summary = ''
    state.runSinceMs = now
    state.awaitSinceMs = 0
    state.updatedAt = now
    return state
  }

  function markAwaiting(session, kind, summary) {
    const now = Date.now()
    const state = stateOf(session)
    const alreadyWaiting = state.phase === 'AWAITING'
    state.phase = 'AWAITING'

    if (!alreadyWaiting || state.awaitingKind === null) {
      state.awaitingKind = kind
      state.awaitSinceMs = now
    }
    if (summary) state.summary = summary
    state.updatedAt = now
    return state
  }

  function clearAwaiting(session) {
    const state = stateOf(session)
    if (state.phase !== 'AWAITING') return state

    state.phase = 'RUNNING'
    state.awaitingKind = null
    state.summary = ''
    state.updatedAt = Date.now()
    return state
  }

  function clearPendingOf(sessionId) {
    for (const [callId, owner] of questions) if (owner === sessionId) questions.delete(callId)
    for (const [approvalId, owner] of approvals) if (owner === sessionId) approvals.delete(approvalId)
  }

  function onTurnStart(session) {
    const state = markRunning(session)
    emit('running', session, { startedAt: state.runSinceMs, summary: '' }, { v2: true })
  }

  function onTurnEnd(session, event) {
    const now = Date.now()
    const raw = event.data?.reason?.kind
    const reason = raw === 'completed' ? 'completed' : raw === 'error' ? 'failed' : 'aborted'
    const state = stateOf(session)
    const failure = reason === 'failed' ? oneLine(event.data?.reason?.error?.message, SUMMARY_LIMIT) : ''
    state.phase = reason === 'failed' ? 'ERROR' : 'DONE'
    state.awaitingKind = null
    state.summary = failure
    state.runSinceMs = 0
    state.awaitSinceMs = 0
    state.updatedAt = now
    clearPendingOf(state.id)
    emit('turn-end', session, { reason, summary: failure }, { v2: true })

    if (reason === 'completed') emit('done', session, {}, { throttle: true })
  }

  function onApprovalAsked(session, event) {
    const approvalId = String(event.data?.id ?? '')
    if (approvalId !== '') approvals.set(approvalId, String(session.id))
    const summary = oneLine(event.data?.reason ?? event.data?.toolName ?? '', SUMMARY_LIMIT)
    const state = markAwaiting(session, 'APPROVAL', summary)
    emit('approval', session, { awaitingKind: state.awaitingKind, summary: state.summary }, { throttle: true })
  }

  function onApprovalDecided(session, event) {
    const approvalId = String(event.data?.id ?? '')
    const owner = approvals.get(approvalId)
    approvals.delete(approvalId)
    if (owner !== undefined && owner !== String(session.id)) return
    const outcome = String(event.data?.outcome ?? '')
    clearAwaiting(session)
    emit('answer', session, { id: approvalId, outcome }, { v2: true })
  }

  function onToolCall(session, event) {
    if (event.data?.name !== 'ask_user_question') return
    const info = questionInfo(event.data?.arguments)
    if (info === null) return
    const callId = String(event.data?.callId ?? '')
    if (callId !== '') questions.set(callId, String(session.id))
    const state = markAwaiting(session, awaitingKindOf(info.kind), info.summary)
    emit(info.kind, session, { awaitingKind: state.awaitingKind, summary: state.summary }, { throttle: true })
  }

  function onToolResult(session, event) {
    const callId = String(event.data?.message?.toolCallId ?? '')
    const owner = questions.get(callId)
    if (owner === undefined) return
    questions.delete(callId)
    if (owner !== String(session.id)) return
    clearAwaiting(session)
    emit('answered', session, {}, { v2: true })
  }

  ctx.on('session/disposed', (session) => {
    const id = String(session.id)
    clearPendingOf(id)
    emit('session-end', session, {}, { v2: true })
    registry.delete(id)
    titles.delete(id)
  })

  ctx.on('session/event', (session, event) => {
    if (muted(session)) return
    switch (event.type) {
      case 'session/title': {
        const title = oneLine(event.data?.title, 80)
        if (title !== '') {
          titles.set(String(session.id), title)
          const state = registry.get(String(session.id))
          if (state !== undefined) state.title = title
        }
        return
      }
      case 'user/message': {
        const source = event.data?.source
        if (source?.kind !== 'user' && source !== undefined) return
        if (titles.has(String(session.id))) return
        const text = Array.isArray(event.data?.content)
          ? event.data.content
            .filter(block => block?.type === 'text' && typeof block.text === 'string')
            .map(block => block.text)
            .join(' ')
          : ''
        const preview = oneLine(text, 60)
        if (preview !== '') titles.set(String(session.id), preview)
        return
      }
      case 'turn/start':
        onTurnStart(session)
        return
      case 'turn/end':
        onTurnEnd(session, event)
        return
      case 'approval/asked':
        onApprovalAsked(session, event)
        return
      case 'approval/decided':
        onApprovalDecided(session, event)
        return
      case 'tool/call':
        onToolCall(session, event)
        return
      case 'tool/result':
        onToolResult(session, event)
        return
      default:
    }
  })

  function openTurn(session) {
    try {
      const boundary = ctx.agents.turnBoundaryOf(session)
      return boundary?.openTurnStartSeq !== null && boundary?.openTurnStartSeq !== undefined
    } catch {
      return false
    }
  }

  function sinceOf(state) {
    if (state.phase === 'RUNNING') return state.runSinceMs
    if (state.phase === 'AWAITING') return state.awaitSinceMs
    return state.updatedAt
  }

  function pruneRegistry(now) {
    for (const [id, state] of registry) {
      const finished = state.phase === 'DONE' || state.phase === 'ERROR'
      if (finished && now - state.updatedAt > REGISTRY_TTL_MS) registry.delete(id)
    }
    if (registry.size > MAX_SESSIONS) {
      const stale = [...registry.values()]
        .filter(state => state.phase === 'DONE' || state.phase === 'ERROR')
        .sort((a, b) => a.updatedAt - b.updatedAt)
        .slice(0, registry.size - MAX_SESSIONS)
      for (const state of stale) registry.delete(state.id)
    }
  }

  function snapshot() {
    const now = Date.now()
    let listed = []
    let listedOk = false
    try {
      listed = ctx.sessions.list()
      listedOk = true
    } catch (error) {
      ctx.logger?.warn?.(`dsh-android-notifier: sessions.list failed: ${error.message}`)
    }
    const liveIds = new Set()
    const openIds = new Set()
    for (const session of listed) {
      const id = String(session.id)
      liveIds.add(id)
      let open = false
      try {
        open = Boolean(openTurn(session))
      } catch {
        open = false
      }
      if (open) openIds.add(id)
      if (muted(session)) continue
      if (registry.has(id)) continue
      if (!open) continue
      registry.set(id, {
        id,
        title: titles.get(id) ?? '',
        phase: 'RUNNING',
        awaitingKind: null,
        summary: '',
        runSinceMs: now,
        awaitSinceMs: 0,
        updatedAt: now,
      })
    }
    if (listedOk) {
      for (const [id, state] of registry) {
        const pending = state.phase === 'RUNNING' || state.phase === 'AWAITING'
        if (!pending) continue
        if (!liveIds.has(id) || !openIds.has(id)) registry.delete(id)
      }
    }
    pruneRegistry(now)
    const sessions = [...registry.values()]
      .sort((a, b) => b.updatedAt - a.updatedAt)
      .map(state => ({
        id: state.id,
        title: state.title,
        phase: state.phase,
        awaitingKind: state.awaitingKind,
        summary: state.summary,
        sinceMs: sinceOf(state),
        updatedAt: state.updatedAt,
      }))
    return { seq: latest, protocol, sessions }
  }

  function authorized(req, res) {
    if (settings.key === '') return true
    const url = new URL(String(req.url), 'http://localhost')
    const supplied = url.searchParams.get('key') ?? ''
    if (supplied === settings.key) return true
    res.statusCode = 401
    res.end()
    return false
  }

  function sinceOfUrl(req) {
    const url = new URL(String(req.url), 'http://localhost')
    const raw = url.searchParams.get('since')
    if (raw === 'latest' || raw === null) return latest
    const value = Number(raw)
    return Number.isSafeInteger(value) && value >= 0 ? value : latest
  }

  function wantsV2(req) {
    const url = new URL(String(req.url), 'http://localhost')
    return url.searchParams.get('v') === '2'
  }

  function backlogFrom(since, v2) {
    if (since >= latest) return []
    return events
      .filter(event => event.seq > since)
      .filter(event => v2 || event.v2 !== true)
      .map(event => ({ ...stripInternal(event), replay: true }))
  }

  function sendJson(res, status, payload) {
    res.statusCode = status
    res.setHeader('content-type', 'application/json; charset=utf-8')
    res.setHeader('cache-control', 'no-store')
    res.end(JSON.stringify(payload))
  }

  ctx.effect(() => ctx.webServer.register({
    kind: 'exact',
    path: POLL_PATH,
    handler(req, res) {
      if (!authorized(req, res)) return
      if (req.method !== 'GET') {
        res.statusCode = 405
        res.setHeader('allow', 'GET')
        res.end()
        return
      }
      sendJson(res, 200, { latest, protocol, events: backlogFrom(sinceOfUrl(req), wantsV2(req)) })
    },
  }), 'dsh-android-notifier: poll route')

  ctx.effect(() => ctx.webServer.register({
    kind: 'exact',
    path: STATE_PATH,
    handler(req, res) {
      if (!authorized(req, res)) return
      if (req.method !== 'GET') {
        res.statusCode = 405
        res.setHeader('allow', 'GET')
        res.end()
        return
      }
      sendJson(res, 200, snapshot())
    },
  }), 'dsh-android-notifier: state route')

  ctx.effect(() => ctx.webServer.register({
    kind: 'exact',
    path: STREAM_PATH,
    handler(req, res) {
      if (!authorized(req, res)) return
      if (req.method !== 'GET') {
        res.statusCode = 405
        res.setHeader('allow', 'GET')
        res.end()
        return
      }
      const v2 = wantsV2(req)
      res.statusCode = 200
      res.setHeader('content-type', 'text/event-stream; charset=utf-8')
      res.setHeader('cache-control', 'no-cache, no-transform')
      res.setHeader('connection', 'keep-alive')
      res.flushHeaders?.()
      res.write(frame({ type: 'ready', latest, protocol }))
      for (const event of backlogFrom(sinceOfUrl(req), v2)) res.write(frame(event))
      const client = { res, v2 }
      clients.add(client)
      const heartbeat = setInterval(() => {
        try {
          res.write(`: ping ${Date.now()}\n\n`)
        } catch {
          clearInterval(heartbeat)
          clients.delete(client)
        }
      }, HEARTBEAT_MS)
      const finish = () => {
        clearInterval(heartbeat)
        clients.delete(client)
      }
      req.on('close', finish)
      res.on('close', finish)
      res.on('error', finish)
    },
  }), 'dsh-android-notifier: stream route')
}
