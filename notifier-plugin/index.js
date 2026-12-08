/**
 * Server-side session watcher for the DSH Android app.
 *
 * The DSH web process already holds every session log, so notifications are
 * detected here instead of in the page: the Android app keeps one native
 * connection and posts system notifications even while its WebView is
 * background-throttled or gone. Events are also buffered on this side so a
 * client that was offline can catch up with `since=<seq>`.
 *
 * @module @local/dsh-android-notifier
 */

export const name = 'dsh-android-notifier'
export const inject = ['sessions', 'webServer']

const STREAM_PATH = '/_dsh-notify/stream'
const POLL_PATH = '/_dsh-notify/poll'
const MAX_EVENTS = 1000
const HEARTBEAT_MS = 20_000
const MIN_GAP_MS = 3000
const ATTENTION_KINDS = ['question', 'approval', 'plan-review']

/** Validate the plugin row's untrusted config. */
function resolveConfig(raw) {
  const input = raw !== null && typeof raw === 'object' ? raw : {}
  const key = typeof input.key === 'string' ? input.key.trim() : ''
  return { key }
}

/** Whether a session belongs to a delegated child rather than the human's conversation. */
function muted(session) {
  const header = session.header ?? {}
  return header.origin === 'subagent' || header.parentSession !== undefined
}

/** Read the presentation intent of an `ask_user_question` call. */
function questionKind(argumentsJson) {
  try {
    const args = JSON.parse(String(argumentsJson))
    for (const question of Array.isArray(args?.questions) ? args.questions : []) {
      const kind = question?.intent?.kind
      if (kind === 'plan-review') return 'plan-review'
      if (kind === 'approval') return 'approval'
    }
  } catch {}
  return 'question'
}

/** Collapse one title to a single bounded line. */
function oneLine(text, limit) {
  const collapsed = String(text ?? '').replace(/\s+/gu, ' ').trim()
  return collapsed.length > limit ? `${collapsed.slice(0, limit).trimEnd()}…` : collapsed
}

/** SSE `data:` frame carrying one JSON payload. */
function frame(payload) {
  return `data: ${JSON.stringify(payload)}\n\n`
}

export function apply(ctx, config) {
  const settings = resolveConfig(config)
  const events = []
  const clients = new Set()
  const titles = new Map()
  const lastSent = new Map()
  let latest = 0

  function titleOf(session) {
    return titles.get(session.id) ?? oneLine(session.id, 48)
  }

  function broadcast(event) {
    const payload = frame(event)
    for (const res of clients) {
      try {
        res.write(payload)
      } catch {
        clients.delete(res)
      }
    }
  }

  function publish(kind, session) {
    const key = `${session.id}:${kind}`
    const now = Date.now()
    if (now - (lastSent.get(key) ?? 0) < MIN_GAP_MS) return
    lastSent.set(key, now)
    latest += 1
    const event = {
      seq: latest,
      time: Math.floor(now / 1000),
      kind,
      sessionId: String(session.id),
      title: titleOf(session),
    }
    events.push(event)
    if (events.length > MAX_EVENTS) events.splice(0, events.length - MAX_EVENTS)
    broadcast(event)
    ctx.logger?.info?.(`dsh-android-notifier: ${kind} ${event.sessionId}`)
  }

  ctx.on('session/event', (session, event) => {
    if (muted(session)) return
    switch (event.type) {
      case 'session/title': {
        const title = oneLine(event.data?.title, 80)
        if (title !== '') titles.set(session.id, title)
        return
      }
      case 'user/message': {
        const source = event.data?.source
        if (source?.kind !== 'user' && source !== undefined) return
        if (titles.has(session.id)) return
        const text = Array.isArray(event.data?.content)
          ? event.data.content
            .filter(block => block?.type === 'text' && typeof block.text === 'string')
            .map(block => block.text)
            .join(' ')
          : ''
        const preview = oneLine(text, 60)
        if (preview !== '') titles.set(session.id, preview)
        return
      }
      case 'approval/asked':
        publish('approval', session)
        return
      case 'tool/call':
        if (event.data?.name === 'ask_user_question') publish(questionKind(event.data.arguments), session)
        return
      case 'turn/end':
        if (event.data?.reason?.kind === 'completed') publish('done', session)
        return
      default:
    }
  })

  function authorized(req, res) {
    if (settings.key === '') return true
    const url = new URL(String(req.url), 'http://localhost')
    const supplied = url.searchParams.get('key') ?? ''
    if (supplied === settings.key) return true
    res.statusCode = 401
    res.end()
    return false
  }

  /** Parse `since`: a sequence number, `latest`, or absent (meaning latest). */
  function sinceOf(req) {
    const url = new URL(String(req.url), 'http://localhost')
    const raw = url.searchParams.get('since')
    if (raw === 'latest' || raw === null) return latest
    const value = Number(raw)
    return Number.isSafeInteger(value) && value >= 0 ? value : latest
  }

  function backlogFrom(since) {
    return since >= latest ? [] : events.filter(event => event.seq > since)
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
      const since = sinceOf(req)
      sendJson(res, 200, { latest, events: backlogFrom(since).map(event => ({ ...event, replay: true }) ) })
    },
  }), 'dsh-android-notifier: poll route')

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
      res.statusCode = 200
      res.setHeader('content-type', 'text/event-stream; charset=utf-8')
      res.setHeader('cache-control', 'no-cache, no-transform')
      res.setHeader('connection', 'keep-alive')
      res.flushHeaders?.()
      res.write(frame({ type: 'ready', latest }))
      for (const event of backlogFrom(sinceOf(req))) res.write(frame(event))
      clients.add(res)
      const heartbeat = setInterval(() => {
        try {
          res.write(`: ping ${Date.now()}\n\n`)
        } catch {
          clearInterval(heartbeat)
          clients.delete(res)
        }
      }, HEARTBEAT_MS)
      const finish = () => {
        clearInterval(heartbeat)
        clients.delete(res)
      }
      req.on('close', finish)
      res.on('close', finish)
      res.on('error', finish)
    },
  }), 'dsh-android-notifier: stream route')
}
