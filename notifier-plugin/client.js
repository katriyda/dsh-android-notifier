window.__ModuleLoader__.load({
  id: '@local/dsh-android-notifier',
  factory() {
    const MIN_GAP_MS = 3000
    const ATTENTION_KINDS = ['question', 'approval', 'plan-review']

    function bridgeCall(method, payload) {
      try {
        const bridge = window.DshNotify
        if (!bridge || typeof bridge[method] !== 'function') return false
        bridge[method](JSON.stringify(payload))
        return true
      } catch {
        return false
      }
    }

    return {
      inject: ['uiSession', 'sessions'],
      apply(ctx) {
        const status = ctx.uiSession && ctx.uiSession.sessionStatus
        if (!status || typeof status.getSnapshot !== 'function' || typeof status.subscribe !== 'function') {
          console.debug('[dsh-android-notifier] session status service missing, notifying disabled')
          return
        }

        const previous = new Map(status.getSnapshot() || [])
        const lastSent = new Map()

        function summaryOf(id) {
          try {
            const list = ctx.sessions && ctx.sessions.list
            const snapshot = list && typeof list.getSnapshot === 'function' ? list.getSnapshot() : undefined
            return snapshot && snapshot.byId ? snapshot.byId[id] : undefined
          } catch {
            return undefined
          }
        }

        function muted(id) {
          const row = summaryOf(id)
          if (!row) return false
          return row.blank === true || row.origin === 'subagent' || row.parentId !== undefined
        }

        function emit(kind, id) {
          if (muted(id)) return
          const now = Date.now()
          if (now - (lastSent.get(id) || 0) < MIN_GAP_MS) return
          lastSent.set(id, now)
          const row = summaryOf(id)
          const title = row && typeof row.displayTitle === 'string' ? row.displayTitle : ''
          bridgeCall('notify', { v: 1, kind, sessionId: String(id), title })
        }

        function diff(snapshot) {
          if (!snapshot || typeof snapshot[Symbol.iterator] !== 'function') return
          for (const [id, next] of snapshot) {
            const prior = previous.get(id)
            previous.set(id, next)
            // A session seen for the first time only establishes a baseline: no notification.
            if (!prior || !next) continue
            const pending = next.pendingInteraction
            const priorPending = prior.pendingInteraction
            if (pending && (!priorPending || priorPending.key !== pending.key)) {
              if (ATTENTION_KINDS.includes(pending.kind)) emit(pending.kind, id)
              continue
            }
            if (!pending && prior.running === true && next.running === false) emit('done', id)
          }
        }

        const dispose = status.subscribe(() => {
          try {
            diff(status.getSnapshot())
          } catch (error) {
            console.debug('[dsh-android-notifier] status diff failed', error)
          }
        })
        ctx.effect(() => () => {
          try {
            dispose()
          } catch {}
        }, 'dsh-android-notifier: session status subscription')

        bridgeCall('hello', { v: 1, plugin: 'dsh-android-notifier' })
        console.debug('[dsh-android-notifier] active v1')
      },
    }
  },
})
