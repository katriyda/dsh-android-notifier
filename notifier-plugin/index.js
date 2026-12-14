export const name = 'dsh-android-notifier'
export const inject = ['sessions', 'agents', 'webServer']

const STREAM_PATH = '/_dsh-notify/stream'
const POLL_PATH = '/_dsh-notify/poll'
const STATE_PATH = '/_dsh-notify/state'
const MAX_EVENTS = 1000
const MAX_SESSIONS = 64
const HEARTBEAT_MS = 20_000
const MIN_GAP_MS = 3000
const SUMMARY_LIMIT = 24
const LABEL_LIMIT = 20
const PROTOCOL = 3

const RELEVANT_TYPES = new Set([
  'turn/start', 'turn/end', 'approval/asked', 'approval/decided', 'tool/call', 'tool/result',
  'request/header', 'llm/retry', 'llm/retry-started', 'compaction/start', 'compaction/end',
  'compaction/summary', 'job/registered', 'job/settled', 'goal/change', 'agent/inbox/spliced',
  'session/title', 'user/message',
])

const INTERACTION_PRIORITY = { APPROVAL: 0, PLAN: 1, QUESTION: 2 }

function resolveConfig(raw) {
  const input = raw !== null && typeof raw === 'object' ? raw : {}
  const key = typeof input.key === 'string' ? input.key.trim() : ''
  return { key }
}

function oneLine(text, limit) {
  const collapsed = String(text ?? '').replace(/\s+/gu, ' ').trim()
  return collapsed.length > limit ? `${collapsed.slice(0, limit).trimEnd()}…` : collapsed
}

function frame(payload) {
  return `data: ${JSON.stringify(payload)}\n\n`
}

function childOf(session) {
  const header = session.header ?? {}
  if (header.origin !== 'subagent' && header.parentSession === undefined) return null
  return header.parentSession === undefined ? null : String(header.parentSession)
}

function isMuted(session) {
  return childOf(session) !== null || (session.header ?? {}).origin === 'subagent'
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

function toolLabel(name, argumentsJson) {
  if (name === 'ask_user_question') return questionInfo(argumentsJson)?.summary ?? ''
  if (name === 'bash') {
    try {
      const args = JSON.parse(String(argumentsJson))
      const command = String(args?.command ?? '').split('\n').find(line => line.trim() !== '') ?? ''
      if (command.trim() !== '') return oneLine(command, LABEL_LIMIT)
    } catch {
      return oneLine(name, LABEL_LIMIT)
    }
  }
  return oneLine(name, LABEL_LIMIT)
}

function outcomeOf(reason) {
  const kind = reason?.kind
  if (kind === 'completed') return { kind: 'COMPLETED', cause: '', message: '' }
  if (kind === 'error') return { kind: 'ERROR', cause: '', message: oneLine(reason?.error?.message, SUMMARY_LIMIT) }
  if (kind === 'max-tokens') return { kind: 'LIMIT', cause: '', message: '' }
  if (kind === 'interrupted') return { kind: 'INTERRUPTED', cause: '', message: '' }
  if (kind === 'forked') return { kind: 'FORKED', cause: '', message: '' }
  if (kind === 'blocked') return { kind: 'BLOCKED', cause: '', message: '' }
  if (kind === 'aborted') {
    const cause = String(reason?.reason?.kind ?? 'legacy')
    if (cause === 'disposed') return { kind: 'CLOSED', cause, message: '' }
    return { kind: 'STOPPED', cause, message: '' }
  }
  return { kind: 'UNKNOWN', cause: '', message: '' }
}

export function apply(ctx, config) {
  const settings = resolveConfig(config)
  const bootId = `b-${Math.random().toString(16).slice(2, 10)}`
  const events = []
  const clients = new Set()
  const lastSent = new Map()
  const folds = new Map()
  let latest = 0

  function emptyFold(session) {
    return {
      id: String(session.id),
      title: '',
      parent: childOf(session),
      seq: -1,
      revision: 0,
      turnOpen: false,
      turnSeq: 0,
      turnNumber: 0,
      turnStartAt: 0,
      turnEndAt: 0,
      requestAt: 0,
      endReason: null,
      approvals: new Map(),
      questions: new Map(),
      jobs: new Map(),
      openCalls: new Map(),
      retry: null,
      compaction: null,
      queue: 0,
      queueAt: 0,
      goal: null,
      goalAt: 0,
      notice: null,
      lastActivityAt: 0,
    }
  }

  function foldOf(session) {
    const id = String(session.id)
    let fold = folds.get(id)
    if (fold === undefined) {
      fold = emptyFold(session)
      folds.set(id, fold)
    }
    fold.parent = childOf(session)
    return fold
  }

  function applyEventToFold(fold, event) {
    const seq = Number(event.seq ?? fold.seq)
    const time = Number(event.time ?? Date.now())
    fold.seq = seq
    fold.revision = Math.max(fold.revision, seq)
    fold.lastActivityAt = Math.max(fold.lastActivityAt, time)
    const data = event.data ?? {}
    switch (event.type) {
      case 'turn/start': {
        fold.turnOpen = true
        fold.turnSeq = seq
        fold.turnNumber = Number(data.turn ?? 0)
        fold.turnStartAt = time
        fold.retry = null
        fold.openCalls.clear()
        fold.queue = 0
        fold.queueAt = 0
        return
      }
      case 'turn/end': {
        fold.turnOpen = false
        fold.turnSeq = seq
        fold.turnEndAt = time
        fold.endReason = data.reason ?? { kind: 'unknown' }
        fold.approvals.clear()
        fold.questions.clear()
        fold.openCalls.clear()
        fold.retry = null
        fold.compaction = null
        return
      }
      case 'approval/asked': {
        const id = String(data.id ?? '')
        fold.approvals.set(id, { seq, time, summary: oneLine(data.reason ?? data.toolName ?? '', SUMMARY_LIMIT) })
        return
      }
      case 'approval/decided': {
        const id = String(data.id ?? '')
        fold.approvals.delete(id)
        const outcome = String(data.outcome ?? '')
        if (outcome === 'rejected' || outcome === 'cancelled' || outcome === 'unavailable') {
          const word = outcome === 'rejected' ? '审批被拒绝' : outcome === 'cancelled' ? '审批已取消' : '审批不可用'
          fold.notice = { text: word, atMs: time, seq }
        }
        return
      }
      case 'tool/call': {
        const callId = String(data.callId ?? '')
        if (data.name === 'ask_user_question') {
          const info = questionInfo(data.arguments)
          if (info === null) return
          fold.questions.set(callId, { seq, time, kind: info.kind, summary: info.summary })
        } else {
          fold.openCalls.set(callId, { seq, time, name: String(data.name ?? ''), label: toolLabel(data.name, data.arguments) })
        }
        return
      }
      case 'tool/result': {
        const callId = String(data.message?.toolCallId ?? data.toolCallId ?? data.callId ?? '')
        if (fold.questions.delete(callId)) fold.answeredAt = seq
        fold.openCalls.delete(callId)
        return
      }
      case 'request/header': {
        fold.requestAt = time
        fold.retry = null
        return
      }
      case 'llm/retry': {
        fold.retry = { seq, time, attempt: Number(data.retry ?? 0), max: Number(data.maxRetries ?? 0), delayMs: Number(data.delayMs ?? 0) }
        return
      }
      case 'llm/retry-started': {
        fold.retry = null
        return
      }
      case 'compaction/start': {
        fold.compaction = { seq, time, id: String(data.compactionId ?? '') }
        return
      }
      case 'compaction/end': {
        if (fold.compaction !== null && fold.compaction.id === String(data.compactionId ?? '')) fold.compaction = null
        return
      }
      case 'job/registered': {
        fold.jobs.set(String(data.jobId ?? ''), {
          seq,
          label: oneLine(data.label ?? '', LABEL_LIMIT),
          startedAt: Number(data.startedAt ?? time),
          kind: String(data.kind ?? ''),
        })
        return
      }
      case 'job/settled': {
        fold.jobs.delete(String(data.jobId ?? ''))
        if (data.status === 'failed') fold.notice = { text: '后台任务失败', atMs: time, seq }
        return
      }
      case 'goal/change': {
        if (data.operation === 'clear' || data.goal === undefined) {
          fold.goal = null
        } else {
          fold.goal = {
            state: String(data.goal?.phase ?? '').toUpperCase(),
            round: Number(data.roundsStarted ?? 0),
            max: Number(data.goal?.maxGoalRounds ?? 0),
          }
          fold.goalAt = time
        }
        return
      }
      case 'agent/inbox/spliced': {
        if (data.target !== 'next-turn') return
        const inserted = Array.isArray(data.inserted) ? data.inserted : []
        const userMessages = inserted.filter(message => message?.source?.kind !== 'goal')
        const removed = Number(data.removedCount ?? 0)
        fold.queue = Math.max(0, fold.queue + userMessages.length - removed)
        fold.queueAt = time
        return
      }
      case 'session/title': {
        const title = oneLine(data.title, 80)
        if (title !== '') fold.title = title
        return
      }
      case 'user/message': {
        if (fold.title !== '') return
        if (data.source?.kind !== 'user') return
        const text = Array.isArray(data.content)
          ? data.content.filter(block => block?.type === 'text' && typeof block.text === 'string').map(block => block.text).join(' ')
          : ''
        const preview = oneLine(text, 60)
        if (preview !== '') fold.title = preview
        return
      }
      default:
    }
  }

  function scan(session, fold) {
    let batch = []
    try {
      batch = session.snapshotEvents(fold.seq + 1)
    } catch (error) {
      ctx.logger?.warn?.(`dsh-android-notifier: cannot read log for ${fold.id}: ${error.message}`)
      fold.unreadable = true
      return
    }
    for (const event of batch) {
      if (event?.seq === undefined) continue
      applyEventToFold(fold, event)
    }
    fold.unreadable = false
  }

  function pendingInteraction(fold) {
    const candidates = []
    for (const approval of fold.approvals.values()) candidates.push({ interaction: 'APPROVAL', ...approval })
    for (const question of fold.questions.values()) {
      candidates.push({
        interaction: question.kind === 'plan-review' ? 'PLAN' : question.kind === 'approval' ? 'APPROVAL' : 'QUESTION',
        ...question,
      })
    }
    if (candidates.length === 0) return null
    candidates.sort((a, b) => INTERACTION_PRIORITY[a.interaction] - INTERACTION_PRIORITY[b.interaction] || a.seq - b.seq)
    return candidates[0]
  }

  function childrenOf(parentId) {
    const result = { running: 0, awaiting: 0, failed: 0, since: 0 }
    let live = []
    try {
      live = ctx.sessions.list()
    } catch {
      return result
    }
    for (const session of live) {
      if (childOf(session) !== parentId) continue
      const fold = foldOf(session)
      scan(session, fold)
      const pending = pendingInteraction(fold)
      const outcome = fold.turnOpen ? { kind: 'NONE' } : outcomeOf(fold.endReason)
      if (pending !== null) {
        result.awaiting += 1
        if (result.since === 0 || pending.time < result.since) result.since = pending.time
      } else if (fold.turnOpen) {
        result.running += 1
        if (result.since === 0 || fold.turnStartAt < result.since) result.since = fold.turnStartAt
      } else if (outcome.kind === 'ERROR') {
        result.failed += 1
        if (result.since === 0 || fold.turnEndAt < result.since) result.since = fold.turnEndAt
      }
    }
    return result
  }

  function activityOf(fold, children) {
    if (fold.compaction !== null) {
      return { activity: 'COMPACTION', label: '', since: fold.compaction.time }
    }
    let oldestJob = null
    for (const job of fold.jobs.values()) {
      if (oldestJob === null || job.startedAt < oldestJob.startedAt) oldestJob = job
    }
    if (oldestJob !== null) return { activity: 'TOOL', label: oldestJob.label, since: Math.min(oldestJob.startedAt, Date.now()) }
    if (fold.openCalls.size > 0) {
      let oldest = null
      for (const call of fold.openCalls.values()) {
        if (oldest === null || call.seq < oldest.seq) oldest = call
      }
      return { activity: 'TOOL', label: oldest.label, since: oldest.time }
    }
    if (fold.retry !== null) return { activity: 'RETRY', label: '', since: fold.retry.time }
    if (children.running > 0 || children.awaiting > 0) {
      return { activity: 'CHILDREN', label: '', since: children.since === 0 ? fold.turnStartAt : children.since }
    }
    if (fold.queue > 0) return { activity: 'QUEUED', label: '', since: fold.queueAt === 0 ? fold.turnStartAt : fold.queueAt }
    return { activity: 'LLM', label: '', since: fold.requestAt === 0 ? fold.turnStartAt : fold.requestAt }
  }

  function project(session, now) {
    const fold = foldOf(session)
    scan(session, fold)
    const children = childrenOf(fold.id)
    const pending = pendingInteraction(fold)
    const outcome = outcomeOf(fold.endReason)
    const goal = fold.goal === null
      ? null
      : { state: fold.goal.state, round: fold.goal.round, max: fold.goal.max }
    const continuing = !fold.turnOpen && (
      fold.jobs.size > 0
      || children.running > 0
      || children.awaiting > 0
      || fold.queue > 0
      || (fold.goal !== null && fold.goal.state === 'ACTIVE')
    )
    let turn = fold.turnOpen ? 'OPEN' : continuing ? 'CONTINUING' : 'CLOSED'
    if (fold.unreadable === true) turn = 'UNKNOWN'

    let interaction = 'NONE'
    let interactionSeq = 0
    let summary = ''
    let since = fold.turnEndAt
    if (pending !== null) {
      interaction = pending.interaction
      interactionSeq = pending.seq
      summary = pending.summary
      since = pending.time
    } else if (fold.turnOpen) {
      const activity = activityOf(fold, children)
      since = activity.since
    } else if (continuing) {
      if (fold.jobs.size > 0) {
        let earliest = 0
        for (const job of fold.jobs.values()) if (earliest === 0 || job.startedAt < earliest) earliest = job.startedAt
        since = earliest
      } else if (children.running > 0 || children.awaiting > 0) {
        since = children.since === 0 ? fold.turnEndAt : children.since
      } else if (fold.queue > 0) {
        since = fold.queueAt === 0 ? fold.turnEndAt : fold.queueAt
      } else {
        since = fold.goalAt === 0 ? fold.turnEndAt : fold.goalAt
      }
    }
    if (since <= 0) since = now

    let activity = 'NONE'
    let activityLabel = ''
    if (pending === null && (fold.turnOpen || continuing)) {
      if (fold.turnOpen) {
        const current = activityOf(fold, children)
        activity = current.activity
        activityLabel = current.label
      } else if (fold.jobs.size > 0) {
        activity = 'TOOL'
        let label = ''
        for (const job of fold.jobs.values()) if (label === '' ) label = job.label
        activityLabel = label
      } else if (children.running > 0 || children.awaiting > 0) {
        activity = 'CHILDREN'
      } else if (fold.queue > 0) {
        activity = 'QUEUED'
      }
    }

    const legacyPhase = pending !== null
      ? 'AWAITING'
      : outcome.kind === 'ERROR' && !continuing ? 'ERROR'
      : fold.turnOpen || continuing ? 'RUNNING'
      : 'DONE'
    const legacyAwaitingKind = pending === null ? null : pending.interaction

    return {
      id: fold.id,
      title: fold.title,
      revision: Math.max(fold.revision, fold.seq),
      turn,
      turnSeq: fold.turnSeq,
      interaction,
      interactionSeq,
      summary,
      activity,
      activityLabel,
      jobs: { running: fold.jobs.size, stopping: 0 },
      children: { running: children.running, awaiting: children.awaiting, failed: children.failed },
      goal,
      queued: fold.queue,
      outcome: { kind: outcome.kind, cause: outcome.cause, message: outcome.message },
      sinceMs: Math.floor(since),
      ageMs: Math.max(0, now - Math.floor(since)),
      lastActivityMs: Math.floor(fold.lastActivityAt),
      notice: fold.notice === null ? null : { text: fold.notice.text, atMs: fold.notice.atMs },
      legacyPhase,
      legacyAwaitingKind,
      updatedAt: Math.floor(fold.lastActivityAt),
    }
  }

  function emit(kind, session, extra = {}, options = {}) {
    const { throttle = false, min = 'v3' } = options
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
      title: foldOf(session).title,
      ...extra,
    }
    if (min !== 'v3') {
      if (min === 'v2') event.v2 = true
    } else {
      event.v3 = true
    }
    events.push(event)
    if (events.length > MAX_EVENTS) events.splice(0, events.length - MAX_EVENTS)
    const payload = frame(stripInternal(event))
    for (const client of clients) {
      if (event.v3 === true && client.version !== 3) continue
      if (event.v3 !== true && client.version === 3) continue
      if (event.v2 === true && client.version !== 2) continue
      try {
        client.res.write(payload)
      } catch {
        clients.delete(client)
      }
    }
    return event
  }

  function stripInternal(event) {
    const { v2, v3, ...rest } = event
    return rest
  }

  function emitState(session, options = {}) {
    const projection = project(session, Date.now())
    const fingerprint = stateFingerprint(projection)
    const fold = foldOf(session)
    if (fold.emittedState !== undefined && fold.emittedState === fingerprint && !options.force) return projection
    fold.emittedState = fingerprint
    const notify = projection.interaction !== 'NONE' || projection.outcome.kind === 'ERROR'
    emit('state', session, {
      revision: projection.revision,
      bootId,
      session: projection,
      notify,
    })
    return projection
  }

  function stateFingerprint(projection) {
    return JSON.stringify({
      turn: projection.turn,
      interaction: projection.interaction,
      interactionSeq: projection.interactionSeq,
      turnSeq: projection.turnSeq,
      summary: projection.summary,
      activity: projection.activity,
      activityLabel: projection.activityLabel,
      jobs: projection.jobs,
      children: projection.children,
      goal: projection.goal,
      queued: projection.queued,
      outcome: projection.outcome,
      sinceMs: projection.sinceMs,
      notice: projection.notice,
    })
  }

  function emitLegacyFor(session, type, event) {
    const data = event.data ?? {}
    switch (type) {
      case 'turn/start':
        emit('running', session, { startedAt: Number(event.time ?? Date.now()) }, { min: 'v2' })
        return
      case 'turn/end': {
        const outcome = outcomeOf(data.reason)
        const reason = outcome.kind === 'ERROR' ? 'failed' : 'completed'
        emit('turn-end', session, { reason, summary: outcome.message }, { min: 'v2' })
        if (reason === 'completed') emit('done', session, {}, { throttle: true, min: 'legacy' })
        return
      }
      case 'approval/asked': {
        const summary = oneLine(data.reason ?? data.toolName ?? '', SUMMARY_LIMIT)
        emit('approval', session, { awaitingKind: 'APPROVAL', summary }, { throttle: true, min: 'legacy' })
        return
      }
      case 'approval/decided':
        emit('answer', session, { id: String(data.id ?? ''), outcome: String(data.outcome ?? '') }, { min: 'v2' })
        return
      case 'tool/call': {
        if (data.name !== 'ask_user_question') return
        const info = questionInfo(data.arguments)
        if (info === null) return
        emit(info.kind, session, { awaitingKind: info.kind === 'plan-review' ? 'PLAN' : info.kind === 'approval' ? 'APPROVAL' : 'QUESTION', summary: info.summary }, { throttle: true, min: 'legacy' })
        return
      }
      case 'tool/result': {
        const fold = foldOf(session)
        if (fold.answeredAt === Number(event.seq)) emit('answered', session, {}, { min: 'v2' })
        return
      }
      default:
    }
  }

  ctx.on('session/disposed', (session) => {
    const id = String(session.id)
    const fold = folds.get(id)
    folds.delete(id)
    const parent = fold?.parent
    emit('session-end', session, {}, { min: 'v2' })
    emit('state', session, { removed: true, bootId, revision: fold?.revision ?? 0 }, {})
    if (parent !== undefined && parent !== null) {
      const parentSession = findSession(parent)
      if (parentSession !== null) emitState(parentSession, { force: true })
    }
  })

  function findSession(id) {
    try {
      return ctx.sessions.list().find(session => String(session.id) === id) ?? null
    } catch {
      return null
    }
  }

  ctx.on('session/event', (session, event) => {
    if (event === null || typeof event !== 'object') return
    const fold = foldOf(session)
    const wasTitle = fold.title
    if (event.seq !== undefined) applyEventToFold(fold, event)
    if (isMuted(session)) {
      const parent = fold.parent
      if (parent !== null) {
        const parentSession = findSession(parent)
        if (parentSession !== null && RELEVANT_TYPES.has(event.type)) emitState(parentSession, { force: true })
      }
      return
    }
    if (!RELEVANT_TYPES.has(event.type)) return
    if (event.type === 'session/title' && wasTitle === fold.title) return
    emitLegacyFor(session, event.type, event)
    emitState(session)
  })

  function backlogFrom(since, version) {
    return events
      .filter(event => event.seq > since)
      .filter(event => {
        if (version === 3) return event.v3 === true
        if (version === 2) return event.v3 !== true
        return event.v3 !== true && event.v2 !== true
      })
      .map(event => ({ ...stripInternal(event), replay: true }))
  }

  function oldestSeq() {
    return events.length === 0 ? latest + 1 : events[0].seq
  }

  function snapshot() {
    const now = Date.now()
    let listed = null
    try {
      listed = ctx.sessions.list()
    } catch (error) {
      ctx.logger?.warn?.(`dsh-android-notifier: sessions.list failed: ${error.message}`)
    }
    const complete = listed !== null
    const sessions = []
    const liveIds = new Set()
    for (const session of listed ?? []) {
      const id = String(session.id)
      liveIds.add(id)
      if (isMuted(session)) continue
      const projection = project(session, now)
      sessions.push(projection)
    }
    if (complete) {
      for (const id of folds.keys()) {
        if (!liveIds.has(id)) folds.delete(id)
      }
    }
    sessions.sort((a, b) => b.updatedAt - a.updatedAt)
    const capped = sessions.slice(0, MAX_SESSIONS)
    return {
      bootId,
      protocol: PROTOCOL,
      serverTime: now,
      streamSeq: latest,
      seq: latest,
      complete,
      sessions: capped,
    }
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

  function queryOf(req) {
    return new URL(String(req.url), 'http://localhost').searchParams
  }

  function versionOf(req) {
    const raw = queryOf(req).get('v')
    if (raw === '3') return 3
    if (raw === '2') return 2
    return 0
  }

  function sinceOf(req) {
    const raw = queryOf(req).get('since')
    if (raw === 'latest' || raw === null) return latest
    const value = Number(raw)
    return Number.isSafeInteger(value) && value >= 0 ? value : latest
  }

  function sendJson(res, status, payload) {
    res.statusCode = status
    res.setHeader('content-type', 'application/json; charset=utf-8')
    res.setHeader('cache-control', 'no-store')
    res.end(JSON.stringify(payload))
  }

  function sendEvents(res, req) {
    const version = versionOf(req)
    const since = sinceOf(req)
    const oldest = oldestSeq()
    const gap = since < oldest - 1
    sendJson(res, 200, {
      bootId,
      latest,
      protocol: PROTOCOL,
      serverTime: Date.now(),
      oldestSeq: oldest,
      gap,
      events: backlogFrom(since, version),
    })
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
      try {
        const listed = ctx.sessions.list()
        for (const session of listed) if (!isMuted(session)) foldOf(session)
      } catch {
      }
      sendEvents(res, req)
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
      const version = versionOf(req)
      res.statusCode = 200
      res.setHeader('content-type', 'text/event-stream; charset=utf-8')
      res.setHeader('cache-control', 'no-cache, no-transform')
      res.setHeader('connection', 'keep-alive')
      res.flushHeaders?.()
      res.write(frame({ type: 'ready', bootId, latest, protocol: PROTOCOL, serverTime: Date.now() }))
      for (const event of backlogFrom(sinceOf(req), version)) res.write(frame(event))
      const client = { res, version }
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

  ctx.logger?.info?.(`dsh-android-notifier: boot ${bootId}`)
}
