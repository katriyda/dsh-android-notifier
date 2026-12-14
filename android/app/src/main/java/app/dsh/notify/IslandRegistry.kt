package app.dsh.notify

enum class Overall { OFFLINE, UNKNOWN, AWAITING, ERROR, RUNNING, DONE, IDLE }

data class SessionRef(
    val sessionId: String,
    val label: String,
    val kind: StatusKind,
    val sinceMs: Long,
    val ageMs: Long,
    val summary: String,
    val detail: String,
    val primary: Boolean,
)

data class IslandModel(
    val link: Link,
    val overall: Overall,
    val awaitingCount: Int,
    val runningCount: Int,
    val continuingCount: Int,
    val errorCount: Int,
    val unknownCount: Int,
    val doneCount: Int,
    val activeCount: Int,
    val primary: SessionRef?,
    val earliestWaiting: SessionRef?,
    val slowestRunning: SessionRef?,
    val rows: List<SessionRef>,
    val moreCount: Int,
    val errorSummary: String?,
    val lastSyncAtMs: Long,
    val staleAtMs: Long,
    val demo: Boolean = false,
)

class IslandRegistry(private val clock: () -> Long = System::currentTimeMillis) {

    private class SessionState(
        val id: String,
        var label: String = "",
        var labelFromNumber: Boolean = false,
        var projection: Projection? = null,
        var revision: Long = -1L,
        var lastSeq: Long = 0L,
        var receivedAtMs: Long = 0L,
        var updatedAt: Long = 0L,
        var dismissed: Boolean = false,
        var demo: Boolean = false,
    )

    private val lock = Any()
    private val sessions = HashMap<String, SessionState>()
    private var numberCounter = 0
    private var primaryId: String? = null
    private var primaryLockUntil = 0L
    private var demoUntil = 0L
    private var lastSyncAtMs = 0L

    fun applyProjection(projection: Projection, receivedAtMs: Long = clock()): Boolean {
        synchronized(lock) {
            if (demoUntil > 0L) clearDemo()
            if (projection.sessionId.isBlank()) return false
            if (projection.revision <= 0L) return false
            val state = sessions[projection.sessionId] ?: newState(projection.sessionId)
            if (projection.revision <= state.revision) return false
            state.revision = projection.revision
            state.projection = projection
            state.receivedAtMs = receivedAtMs
            state.updatedAt = clipFuture(projection.lastActivityMs, receivedAtMs)
            state.dismissed = false
            assignLabel(state, projection.title)
            return true
        }
    }

    fun replaceFromSnapshot(snapshot: StateSnapshot, receivedAtMs: Long = clock()): Boolean {
        synchronized(lock) {
            if (demoUntil > 0L) clearDemo()
            if (snapshot.bootId.isBlank()) return false
            val touched = HashSet<String>()
            for (entry in snapshot.sessions) {
                if (entry.sessionId.isBlank()) continue
                val state = sessions[entry.sessionId] ?: newState(entry.sessionId)
                if (entry.revision > state.revision) {
                    state.revision = entry.revision
                    state.projection = entry
                }
                state.receivedAtMs = receivedAtMs
                state.updatedAt = clipFuture(entry.lastActivityMs, receivedAtMs)
                state.dismissed = false
                assignLabel(state, entry.title)
                touched.add(entry.sessionId)
            }
            if (snapshot.complete) {
                val gone = sessions.values.filter { it.id !in touched && !it.demo }
                for (state in gone) sessions.remove(state.id)
            }
            lastSyncAtMs = receivedAtMs
            return true
        }
    }

    fun remove(sessionId: String) {
        synchronized(lock) {
            sessions.remove(sessionId)
            if (primaryId == sessionId) primaryId = null
        }
    }

    fun reset() {
        synchronized(lock) {
            sessions.clear()
            primaryId = null
            primaryLockUntil = 0L
            numberCounter = 0
            demoUntil = 0L
            lastSyncAtMs = 0L
        }
    }

    fun applyLegacy(event: PushEvent) {
        synchronized(lock) {
            if (demoUntil > 0L) clearDemo()
            if (event.sessionId.isBlank()) return
            if (event.kind == "session-end") {
                sessions.remove(event.sessionId)
                return
            }
            val state = sessions[event.sessionId] ?: newState(event.sessionId)
            if (event.seq > 0L && state.lastSeq > 0L && event.seq <= state.lastSeq) return
            if (event.seq > 0L) state.lastSeq = event.seq
            val now = clock()
            val eventTime = if (event.timeMs > 0L) minOf(event.timeMs, now) else now
            val base = state.projection
                ?: Projection.unknown(event.sessionId, event.title, if (event.seq > 0) event.seq else 1L, now)
            val revision = if (event.seq > 0L) event.seq else state.revision + 1L
            val next = when (event.kind) {
                "running" -> base.copy(
                    title = event.title,
                    revision = revision,
                    turn = Turn.OPEN,
                    interaction = Interaction.NONE,
                    summary = "",
                    activity = Activity.LLM,
                    outcome = Outcome.NONE,
                    sinceMs = if (event.startedAtMs > 0L) minOf(event.startedAtMs, now) else eventTime,
                    ageMs = 0L,
                    lastActivityMs = eventTime,
                    turnSeq = revision,
                )
                "approval", "question", "plan-review" -> base.copy(
                    title = event.title,
                    revision = revision,
                    turn = Turn.OPEN,
                    interaction = when (event.awaitingKind ?: event.kind) {
                        "APPROVAL", "approval" -> Interaction.APPROVAL
                        "PLAN", "plan-review" -> Interaction.PLAN
                        else -> Interaction.QUESTION
                    },
                    summary = event.summary,
                    sinceMs = eventTime,
                    lastActivityMs = eventTime,
                    interactionSeq = revision,
                )
                "answer", "answered" -> base.copy(
                    title = event.title,
                    revision = revision,
                    interaction = Interaction.NONE,
                    summary = "",
                    activity = Activity.LLM,
                    lastActivityMs = eventTime,
                )
                "turn-end" -> base.copy(
                    title = event.title,
                    revision = revision,
                    turn = Turn.CLOSED,
                    interaction = Interaction.NONE,
                    summary = event.summary,
                    activity = Activity.NONE,
                    outcome = when (event.reason) {
                        "failed" -> Outcome.ERROR
                        "max-tokens" -> Outcome.LIMIT
                        "interrupted" -> Outcome.INTERRUPTED
                        "forked" -> Outcome.FORKED
                        "blocked" -> Outcome.BLOCKED
                        "aborted" -> Outcome.STOPPED
                        else -> Outcome.COMPLETED
                    },
                    outcomeMessage = event.summary,
                    sinceMs = eventTime,
                    lastActivityMs = eventTime,
                    turnSeq = revision,
                )
                "done" -> base.copy(
                    title = event.title,
                    revision = revision,
                    turn = Turn.CLOSED,
                    interaction = Interaction.NONE,
                    outcome = if (base.outcome == Outcome.ERROR) Outcome.ERROR else Outcome.COMPLETED,
                    sinceMs = eventTime,
                    lastActivityMs = eventTime,
                )
                else -> return
            }
            state.projection = next
            state.revision = revision
            state.receivedAtMs = now
            state.updatedAt = eventTime
            state.dismissed = false
            assignLabel(state, event.title)
        }
    }

    fun markRead(sessionId: String) {
        synchronized(lock) {
            val state = sessions[sessionId] ?: return
            val kind = state.projection?.let { kindOf(it) } ?: return
            if (kind in FINISHED_KINDS) state.dismissed = true
        }
    }

    fun clearDismissed() {
        synchronized(lock) {
            for (state in sessions.values) state.dismissed = false
        }
    }

    fun awaitingIds(): Set<String> = synchronized(lock) {
        sessions.values
            .filter { state -> state.projection?.let { it.interaction != Interaction.NONE } == true }
            .map { it.id }
            .toSet()
    }

    fun waiting(): List<Projection> = synchronized(lock) {
        sessions.values.mapNotNull { it.projection }.filter { it.interaction != Interaction.NONE }
    }

    fun failed(): List<Projection> = synchronized(lock) {
        sessions.values.mapNotNull { it.projection }.filter { it.outcome == Outcome.ERROR && it.turn != Turn.OPEN }
    }

    fun isAwaiting(id: String): Boolean = synchronized(lock) {
        sessions[id]?.projection?.interaction?.let { it != Interaction.NONE } == true
    }

    fun size(): Int = synchronized(lock) { sessions.size }

    fun lastSync(): Long = synchronized(lock) { lastSyncAtMs }

    fun clear() {
        synchronized(lock) {
            sessions.clear()
            primaryId = null
            primaryLockUntil = 0L
            numberCounter = 0
            demoUntil = 0L
            lastSyncAtMs = 0L
        }
    }

    fun injectTest() {
        synchronized(lock) {
            clearDemoInternal()
            val now = clock()
            val samples = listOf(
                Triple("test-await-approval", "审批示例", Interaction.APPROVAL),
                Triple("test-await-question", "回答示例", Interaction.QUESTION),
                Triple("test-running", "运行示例", Interaction.NONE),
            )
            for ((index, sample) in samples.withIndex()) {
                val state = newState(sample.first)
                state.demo = true
                assignLabel(state, sample.second)
                val base = Projection.unknown(sample.first, sample.second, (index + 1).toLong(), now)
                state.projection = if (sample.third == Interaction.NONE) {
                    base.copy(
                        turn = Turn.OPEN,
                        activity = Activity.TOOL,
                        activityLabel = "执行示例命令",
                        sinceMs = now - 20_000L,
                        lastActivityMs = now,
                    )
                } else {
                    base.copy(
                        turn = Turn.OPEN,
                        interaction = sample.third,
                        summary = if (sample.third == Interaction.APPROVAL) "示例：修改完成后是否推送" else "示例：先部署测试环境还是直接上线",
                        sinceMs = now - 60_000L,
                        lastActivityMs = now,
                        interactionSeq = (index + 1).toLong(),
                    )
                }
                state.revision = (index + 1).toLong()
                state.receivedAtMs = now
                state.updatedAt = now
            }
            demoUntil = now + PREVIEW_MS
        }
    }

    fun clearDemo() {
        synchronized(lock) { clearDemoInternal() }
    }

    private fun clearDemoInternal() {
        val ids = sessions.values.filter { it.demo }.map { it.id }
        for (id in ids) sessions.remove(id)
        demoUntil = 0L
    }

    fun build(
        now: Long,
        dwellMs: Long,
        link: Link,
        focusSession: String?,
        staleAtMs: Long = 0L,
    ): IslandModel {
        synchronized(lock) {
            if (demoUntil > 0L && now >= demoUntil) clearDemoInternal()
            prune(now)
            val visible = mutableListOf<Pair<SessionState, StatusKind>>()
            for (state in sessions.values) {
                val projection = state.projection ?: continue
                var kind = kindOf(projection)
                if (kind in FINISHED_KINDS) {
                    val age = now - state.receivedAtMs
                    if (state.dismissed || age > dwellFor(kind, dwellMs)) continue
                }
                visible += state to kind
            }

            val waitingKinds = setOf(StatusKind.APPROVAL, StatusKind.PLAN, StatusKind.QUESTION, StatusKind.CHILD_WAIT)
            val runningKinds = setOf(
                StatusKind.MODEL, StatusKind.RETRY, StatusKind.TOOL, StatusKind.COMPACTION,
                StatusKind.CHILDREN, StatusKind.QUEUED, StatusKind.BACKGROUND,
            )
            val failedKinds = setOf(StatusKind.ERROR)
            val unknownKinds = setOf(StatusKind.UNKNOWN)
            val doneKinds = DONE_KINDS

            fun ageOf(state: SessionState, projection: Projection): Long =
                projection.ageMs + (now - state.receivedAtMs).coerceAtLeast(0L)

            fun refOf(state: SessionState, kind: StatusKind, primary: Boolean): SessionRef {
                val projection = state.projection!!
                return SessionRef(
                    sessionId = state.id,
                    label = state.label,
                    kind = kind,
                    sinceMs = projection.sinceMs,
                    ageMs = ageOf(state, projection),
                    summary = projection.summary,
                    detail = detailOf(projection),
                    primary = primary,
                )
            }

            val waiting = visible.filter { it.second in waitingKinds }.sortedWith(
                compareBy({ waitRank(it.second) }, { it.first.projection!!.sinceMs }),
            )
            val failed = visible.filter { it.second in failedKinds }.sortedBy { it.first.projection!!.sinceMs }
            val running = visible.filter { it.second in runningKinds }.sortedBy { it.first.projection!!.sinceMs }
            val done = visible.filter { it.second in doneKinds }.sortedByDescending { it.first.updatedAt }
            val unknown = visible.filter { it.second in unknownKinds }.sortedBy { it.first.projection!!.sinceMs }

            val primaryState = choosePrimary(now, focusSession, waiting, failed, running, done, unknown, visible.map { it.first.id }.toSet())
            val primaryKind = primaryState?.let { state -> visible.first { it.first.id == state.id }.second }
            val primaryRef = if (primaryState != null && primaryKind != null) refOf(primaryState, primaryKind, true) else null

            val ordered = waiting.map { it.first to it.second } +
                failed.map { it.first to it.second } +
                running.map { it.first to it.second } +
                unknown.map { it.first to it.second } +
                done.map { it.first to it.second }
            val rows = buildRows(ordered, primaryState?.id, now)

            val overall = when {
                link == Link.OFFLINE -> Overall.OFFLINE
                waiting.isNotEmpty() -> Overall.AWAITING
                failed.isNotEmpty() -> Overall.ERROR
                running.isNotEmpty() -> Overall.RUNNING
                unknown.isNotEmpty() -> Overall.UNKNOWN
                done.isNotEmpty() -> Overall.DONE
                else -> Overall.IDLE
            }

            val primaryProjection = primaryState?.projection
            return IslandModel(
                link = link,
                overall = overall,
                awaitingCount = waiting.size,
                runningCount = running.size,
                continuingCount = visible.count { it.first.projection!!.turn == Turn.CONTINUING },
                errorCount = failed.size,
                unknownCount = unknown.size,
                doneCount = done.size,
                activeCount = visible.size,
                primary = primaryRef,
                earliestWaiting = waiting.firstOrNull()?.let { (state, kind) -> refOf(state, kind, state.id == primaryState?.id) },
                slowestRunning = (running + failed).minByOrNull { it.first.projection!!.sinceMs }
                    ?.let { (state, kind) -> refOf(state, kind, state.id == primaryState?.id) },
                rows = rows,
                moreCount = (visible.size - rows.size).coerceAtLeast(0),
                errorSummary = primaryProjection?.takeIf { it.outcome == Outcome.ERROR }?.outcomeMessage?.takeIf { it.isNotEmpty() }
                    ?: failed.firstOrNull()?.first?.projection?.outcomeMessage?.takeIf { it.isNotEmpty() },
                lastSyncAtMs = lastSyncAtMs,
                staleAtMs = staleAtMs,
                demo = sessions.values.any { it.demo },
            )
        }
    }

    private fun kindOf(p: Projection): StatusKind = when {
        p.interaction == Interaction.APPROVAL -> StatusKind.APPROVAL
        p.interaction == Interaction.PLAN -> StatusKind.PLAN
        p.interaction == Interaction.QUESTION -> StatusKind.QUESTION
        p.turn == Turn.UNKNOWN -> StatusKind.UNKNOWN
        p.childrenAwaiting > 0 -> StatusKind.CHILD_WAIT
        p.outcome == Outcome.ERROR && p.turn != Turn.OPEN -> StatusKind.ERROR
        p.childrenFailed > 0 && p.turn != Turn.OPEN && p.turn != Turn.CONTINUING -> StatusKind.ERROR
        p.turn == Turn.OPEN -> when (p.activity) {
            Activity.RETRY -> StatusKind.RETRY
            Activity.TOOL -> StatusKind.TOOL
            Activity.COMPACTION -> StatusKind.COMPACTION
            Activity.CHILDREN -> StatusKind.CHILDREN
            Activity.QUEUED -> StatusKind.QUEUED
            Activity.UNKNOWN -> StatusKind.UNKNOWN
            else -> StatusKind.MODEL
        }
        p.turn == Turn.CONTINUING -> when {
            p.jobsRunning > 0 -> StatusKind.BACKGROUND
            p.childrenRunning > 0 || p.childrenAwaiting > 0 -> StatusKind.CHILDREN
            p.queued > 0 -> StatusKind.QUEUED
            else -> StatusKind.MODEL
        }
        else -> when (p.outcome) {
            Outcome.COMPLETED -> StatusKind.DONE
            Outcome.STOPPED, Outcome.CLOSED -> StatusKind.STOPPED
            Outcome.BLOCKED -> StatusKind.BLOCKED
            Outcome.LIMIT -> StatusKind.LIMIT
            Outcome.INTERRUPTED -> StatusKind.INTERRUPTED
            Outcome.FORKED -> StatusKind.FORKED
            Outcome.ERROR -> StatusKind.ERROR
            else -> StatusKind.UNKNOWN
        }
    }

    private fun detailOf(p: Projection): String = when {
        p.turn == Turn.OPEN && p.activity == Activity.RETRY -> p.summary
        p.childrenAwaiting > 0 -> "${p.childrenAwaiting}"
        p.turn == Turn.CONTINUING && p.jobsRunning > 0 -> "${p.jobsRunning}"
        p.activity == Activity.TOOL -> p.activityLabel
        p.jobsRunning > 0 -> "${p.jobsRunning}"
        p.activity == Activity.CHILDREN -> "${p.childrenRunning}"
        p.queued > 0 -> "${p.queued}"
        p.goal != GoalPhase.NONE -> "${p.goalRound}/${p.goalMax}"
        p.outcome == Outcome.ERROR -> p.outcomeMessage
        else -> ""
    }

    private fun dwellFor(kind: StatusKind, dwellMs: Long): Long =
        if (kind == StatusKind.ERROR) ERROR_TTL_MS else dwellMs

    private fun waitRank(kind: StatusKind): Int = when (kind) {
        StatusKind.APPROVAL -> 0
        StatusKind.PLAN -> 1
        StatusKind.QUESTION -> 2
        StatusKind.CHILD_WAIT -> 3
        else -> 4
    }

    private fun rankOf(kind: StatusKind?): Int = when (kind) {
        null -> 5
        in setOf(StatusKind.APPROVAL, StatusKind.PLAN, StatusKind.QUESTION, StatusKind.CHILD_WAIT) -> 0
        StatusKind.ERROR -> 1
        in setOf(
            StatusKind.MODEL, StatusKind.RETRY, StatusKind.TOOL, StatusKind.COMPACTION,
            StatusKind.CHILDREN, StatusKind.QUEUED, StatusKind.BACKGROUND,
        ) -> 2
        StatusKind.UNKNOWN -> 3
        else -> 4
    }

    private fun prune(now: Long) {
        val removable = sessions.values.filter { state ->
            val kind = state.projection?.let { kindOf(it) } ?: StatusKind.UNKNOWN
            if (kind in FINISHED_KINDS) now - state.receivedAtMs > ERROR_TTL_MS else false
        }
        for (state in removable) sessions.remove(state.id)
        if (sessions.size > MAX_SESSIONS) {
            val stale = sessions.values
                .filter { it.projection?.let { p -> kindOf(p) in FINISHED_KINDS } == true }
                .sortedBy { it.receivedAtMs }
                .take(sessions.size - MAX_SESSIONS)
            for (state in stale) sessions.remove(state.id)
        }
        if (numberCounter > MAX_SESSIONS * 4) numberCounter = 0
    }

    private fun buildRows(ordered: List<Pair<SessionState, StatusKind>>, primaryId: String?, now: Long): List<SessionRef> {
        val rows = mutableListOf<SessionRef>()
        var doneRows = 0
        for ((state, kind) in ordered) {
            if (kind in DONE_KINDS) {
                if (doneRows >= 1) continue
                doneRows += 1
            }
            if (rows.size >= MAX_ROWS) break
            val projection = state.projection!!
            rows += SessionRef(
                sessionId = state.id,
                label = state.label,
                kind = kind,
                sinceMs = projection.sinceMs,
                ageMs = projection.ageMs + (now - state.receivedAtMs).coerceAtLeast(0L),
                summary = projection.summary,
                detail = detailOf(projection),
                primary = state.id == primaryId,
            )
        }
        return rows
    }

    private fun choosePrimary(
        now: Long,
        focusSession: String?,
        waiting: List<Pair<SessionState, StatusKind>>,
        failed: List<Pair<SessionState, StatusKind>>,
        running: List<Pair<SessionState, StatusKind>>,
        done: List<Pair<SessionState, StatusKind>>,
        unknown: List<Pair<SessionState, StatusKind>>,
        visibleIds: Set<String>,
    ): SessionState? {
        val focused = focusSession?.takeIf { it in visibleIds }?.let { sessions[it] }
        val described = waiting.firstOrNull() ?: failed.firstOrNull() ?: running.firstOrNull() ?: unknown.firstOrNull() ?: done.firstOrNull()
        if (focused != null) {
            primaryId = focused.id
            primaryLockUntil = 0L
            return focused
        }
        val desired = described?.first
        if (desired == null) {
            primaryId = null
            primaryLockUntil = 0L
            return null
        }
        val current = primaryId?.takeIf { it in visibleIds }?.let { sessions[it] }
        val currentKind = current?.projection?.let { kindOf(it) }
        val desiredKind = described.second
        val keep = current != null && current.id != desired.id && now < primaryLockUntil &&
            rankOf(desiredKind) >= rankOf(currentKind)
        if (!keep) {
            if (current?.id != desired.id) primaryLockUntil = now + PRIMARY_LOCK_MS
            primaryId = desired.id
        }
        return sessions[primaryId]
    }

    private fun newState(id: String): SessionState {
        val state = SessionState(id)
        sessions[id] = state
        return state
    }

    private fun assignLabel(state: SessionState, title: String) {
        val clean = labelText(title)
        if (clean.isEmpty()) {
            if (state.label.isEmpty()) {
                numberCounter += 1
                state.label = "会话 $numberCounter"
                state.labelFromNumber = true
            }
            return
        }
        if (state.label.isEmpty() || state.labelFromNumber) {
            state.label = uniqueLabel(clean, state.id)
            state.labelFromNumber = false
        }
    }

    private fun uniqueLabel(base: String, id: String): String {
        val taken = sessions.values.filter { it.id != id }.map { it.label }
        if (!taken.contains(base)) return base
        var suffix = 2
        while (taken.contains("$base·$suffix")) suffix += 1
        return "$base·$suffix"
    }

    private fun clipFuture(stamp: Long, received: Long): Long = if (stamp > 0L) minOf(stamp, received) else received

    companion object {
        const val MAX_ROWS = 4
        const val PREVIEW_MS = 12_000L
        const val NEVER_EXPIRE_MS = Long.MAX_VALUE
        private const val MAX_SESSIONS = 32
        private const val ERROR_TTL_MS = 60 * 60_000L
        private const val PRIMARY_LOCK_MS = 30_000L

        val DONE_KINDS = setOf(
            StatusKind.DONE, StatusKind.STOPPED, StatusKind.BLOCKED,
            StatusKind.LIMIT, StatusKind.INTERRUPTED, StatusKind.FORKED,
        )

        val FINISHED_KINDS = DONE_KINDS + StatusKind.ERROR

        fun labelText(title: String): String {
            val collapsed = title.replace(Regex("\\s+"), " ").trim()
            return if (collapsed.length > 12) collapsed.take(11) + "…" else collapsed
        }
    }
}
