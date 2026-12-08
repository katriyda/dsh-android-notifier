package app.dsh.notify

/** Phase of one session on the status island. */
enum class Phase { IDLE, RUNNING, AWAITING, DONE, ERROR }

/** What a waiting session waits for. */
enum class AskKind { QUESTION, APPROVAL, PLAN }

/** What the island as a whole is showing. */
enum class Overall { OFFLINE, AWAITING, RUNNING, DONE, ERROR, IDLE }

/** One line of the island's expanded list. */
enum class RowKind { APPROVAL, QUESTION, PLAN, RUNNING, DONE, ERROR }

data class SessionRef(
    val sessionId: String,
    val label: String,
    val kind: RowKind?,
    val sinceMs: Long,
    val summary: String,
)

data class WaitingRef(val label: String, val kind: RowKind, val sinceMs: Long, val summary: String)

data class RunningRef(val label: String, val sinceMs: Long)

data class IslandRow(val sessionId: String, val label: String, val kind: RowKind, val sinceMs: Long, val primary: Boolean)

data class IslandModel(
    val overall: Overall,
    val awaitingCount: Int,
    val runningCount: Int,
    val doneCount: Int,
    val idleCount: Int,
    val activeCount: Int,
    val primary: SessionRef?,
    val earliestWaiting: WaitingRef?,
    val slowestRunning: RunningRef?,
    val rows: List<IslandRow>,
    val moreCount: Int,
    val errorSummary: String?,
)

/** One session as reported by the plugin's `/state` snapshot. */
data class SnapshotSession(
    val id: String,
    val title: String,
    val phase: String,
    val awaitingKind: String?,
    val summary: String,
    val sinceMs: Long,
    val updatedAt: Long,
)

/**
 * Aggregates push events and `/state` snapshots into one island model.
 *
 * The registry is the only writer of per-session state; the push thread feeds it
 * events and the service asks for a model after every change. All entry points are
 * synchronized because the push thread, the heartbeat and the UI thread all touch it.
 */
class IslandRegistry(private val clock: () -> Long = System::currentTimeMillis) {

    private class TestSession(
        val id: String,
        val title: String,
        val kind: AskKind?,
        val sinceMs: Long,
        val summary: String,
    )

    class SessionState(
        val id: String,
        var label: String = "",
        var phase: Phase = Phase.IDLE,
        var awaitingKind: AskKind? = null,
        var summary: String = "",
        var runSinceMs: Long = 0,
        var awaitSinceMs: Long = 0,
        var updatedAt: Long = 0,
        var labelFromNumber: Boolean = false,
    )

    private val lock = Any()
    private val sessions = HashMap<String, SessionState>()
    private var numberCounter = 0
    private var primaryId: String? = null
    private var primaryLockUntil = 0L

    @Volatile
    var snapshotFloor: Long = -1L
        private set

    /** Applies one push event; unknown kinds are ignored so an old plugin cannot break the island. */
    fun applyEvent(event: PushEvent) {
        synchronized(lock) {
            // Local receive time drives the dwell; the server clock may run slightly ahead.
            val now = clock()
            val eventTime = if (event.timeMs > 0) minOf(event.timeMs, now) else now
            val state = sessions[event.sessionId] ?: newState(event.sessionId)
            assignLabel(state, event.title)
            state.updatedAt = now
            when (event.kind) {
                "running" -> {
                    state.phase = Phase.RUNNING
                    state.awaitingKind = null
                    state.summary = ""
                    state.runSinceMs = if (event.startedAtMs > 0) minOf(event.startedAtMs, now) else now
                    state.awaitSinceMs = 0
                }
                "turn-end" -> {
                    val failed = event.reason == "failed"
                    if (!failed && state.phase == Phase.RUNNING && now - state.runSinceMs < MICRO_TURN_MS) {
                        // A turn that ended almost as soon as it started never becomes a
                        // completion on the island; it would only make the island flicker.
                        sessions.remove(state.id)
                        return@synchronized
                    }
                    state.phase = if (failed) Phase.ERROR else Phase.DONE
                    state.awaitingKind = null
                    state.summary = event.summary
                    state.runSinceMs = 0
                    state.awaitSinceMs = 0
                }
                "approval", "question", "plan-review" -> {
                    val kind = awaitingKindOf(event.awaitingKind ?: event.kind)
                    if (state.phase != Phase.AWAITING || state.awaitingKind == null) {
                        state.awaitingKind = kind
                        state.awaitSinceMs = eventTime
                    }
                    state.phase = Phase.AWAITING
                    if (event.summary.isNotEmpty()) state.summary = event.summary
                }
                "answer", "answered" -> {
                    if (state.phase == Phase.AWAITING) {
                        state.phase = Phase.RUNNING
                        state.awaitingKind = null
                        state.summary = ""
                    }
                }
            }
        }
    }

    /** Replaces the registry with the plugin's snapshot, keeping labels of sessions that continue. */
    fun replaceFromSnapshot(seq: Long, snapshot: List<SnapshotSession>) {
        synchronized(lock) {
            val now = clock()
            val next = HashMap<String, SessionState>()
            for (entry in snapshot) {
                val state = sessions[entry.id] ?: newState(entry.id)
                assignLabel(state, entry.title)
                state.updatedAt = if (entry.updatedAt > 0) minOf(entry.updatedAt, now) else now
                state.phase = phaseOf(entry.phase)
                state.awaitingKind = awaitingKindOf(entry.awaitingKind)
                state.summary = entry.summary
                val since = if (entry.sinceMs > 0) minOf(entry.sinceMs, now) else state.updatedAt
                when (state.phase) {
                    Phase.RUNNING -> {
                        state.runSinceMs = since
                        state.awaitSinceMs = 0
                    }
                    Phase.AWAITING -> {
                        state.runSinceMs = since
                        state.awaitSinceMs = since
                    }
                    else -> {
                        state.runSinceMs = 0
                        state.awaitSinceMs = 0
                    }
                }
                next[entry.id] = state
            }
            sessions.clear()
            sessions.putAll(next)
            snapshotFloor = seq
        }
    }

    /** Seeds three sessions (two waiting, one running) so the user can see the target form. */
    fun injectTest() {
        synchronized(lock) {
            val now = clock()
            val samples = listOf(
                TestSession("test-await-approval", "重构通知模块", AskKind.APPROVAL, now - 12 * 60_000L, "允许执行 git push"),
                TestSession("test-await-question", "部署到测试环境", AskKind.QUESTION, now - 3 * 60_000L, "部署到测试环境并运行冒烟测试"),
                TestSession("test-running", "修复登录白屏", null, now - 151_000L, "正在改 Notifier.kt"),
            )
            for (sample in samples) {
                val state = newState(sample.id)
                assignLabel(state, sample.title)
                state.updatedAt = now
                if (sample.kind == null) {
                    state.phase = Phase.RUNNING
                    state.runSinceMs = sample.sinceMs
                    state.summary = sample.summary
                } else {
                    state.phase = Phase.AWAITING
                    state.awaitingKind = sample.kind
                    state.awaitSinceMs = sample.sinceMs
                    state.summary = sample.summary
                }
            }
        }
    }

    /** Number of sessions the registry knows; used by the self-check panel. */
    fun size(): Int = synchronized(lock) { sessions.size }

    /** Drops the registry (the push connection was reset). */
    fun clear() {
        synchronized(lock) {
            sessions.clear()
            primaryId = null
            primaryLockUntil = 0L
            snapshotFloor = -1L
        }
    }

    fun build(now: Long, dwellMs: Long, connected: Boolean, focusSession: String?): IslandModel {
        synchronized(lock) {
            prune(now)
            for (state in sessions.values) {
                if ((state.phase == Phase.DONE || state.phase == Phase.ERROR) && now - state.updatedAt > dwellMs) {
                    state.phase = Phase.IDLE
                    state.summary = ""
                    state.updatedAt = now - dwellMs
                }
            }
            val awaiting = sessions.values.filter { it.phase == Phase.AWAITING }
            val running = sessions.values.filter { it.phase == Phase.RUNNING }
            val done = sessions.values.filter { it.phase == Phase.DONE || it.phase == Phase.ERROR }
            val idle = sessions.values.count { it.phase == Phase.IDLE }

            val earliestWaiting = awaiting.minByOrNull { it.awaitSinceMs }
            val slowestRunning = running.minByOrNull { it.runSinceMs }

            val primary = choosePrimary(now, focusSession)
            val overall = when {
                !connected -> Overall.OFFLINE
                awaiting.isNotEmpty() -> Overall.AWAITING
                running.isNotEmpty() -> Overall.RUNNING
                done.any { it.phase == Phase.ERROR } && done.none { it.phase == Phase.DONE } -> Overall.ERROR
                done.isNotEmpty() -> Overall.DONE
                else -> Overall.IDLE
            }

            val ordered = (awaiting.sortedBy { it.awaitSinceMs } + running.sortedBy { it.runSinceMs } +
                done.sortedByDescending { it.updatedAt })
            val rows = buildRows(ordered, primary?.id)
            val moreCount = (awaiting.size + running.size + done.size) - rows.size

            return IslandModel(
                overall = overall,
                awaitingCount = awaiting.size,
                runningCount = running.size,
                doneCount = done.size,
                idleCount = idle,
                activeCount = awaiting.size + running.size + done.size,
                primary = primary?.let {
                    SessionRef(
                        sessionId = it.id,
                        label = it.label,
                        kind = kindOf(it),
                        sinceMs = sinceOf(it),
                        summary = it.summary,
                    )
                },
                earliestWaiting = earliestWaiting?.let { WaitingRef(it.label, kindOf(it) ?: RowKind.QUESTION, it.awaitSinceMs, it.summary) },
                slowestRunning = slowestRunning?.let { RunningRef(it.label, it.runSinceMs) },
                rows = rows,
                moreCount = moreCount,
                errorSummary = primary?.takeIf { it.phase == Phase.ERROR }?.summary?.takeIf { it.isNotEmpty() },
            )
        }
    }

    // ---------------------------------------------------------------- internals

    private fun newState(id: String): SessionState {
        val state = SessionState(id)
        sessions[id] = state
        return state
    }

    private fun prune(now: Long) {
        val gone = sessions.values.filter { now - it.updatedAt > IDLE_TTL_MS }
        for (state in gone) sessions.remove(state.id)
        if (sessions.size > MAX_SESSIONS) {
            val stale = sessions.values.sortedBy { it.updatedAt }.take(sessions.size - MAX_SESSIONS)
            for (state in stale) sessions.remove(state.id)
        }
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
            val base = uniqueLabel(clean, state.id)
            state.label = base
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

    private fun choosePrimary(now: Long, focusSession: String?): SessionState? {
        val focused = focusSession?.let { sessions[it] }?.takeIf { it.phase != Phase.IDLE }
        val current = primaryId?.let { sessions[it] }?.takeIf { it.phase != Phase.IDLE }
        val awaiting = sessions.values.filter { it.phase == Phase.AWAITING }
        val running = sessions.values.filter { it.phase == Phase.RUNNING }
        val finished = sessions.values.filter { it.phase == Phase.DONE || it.phase == Phase.ERROR }

        val desired = focused
            ?: awaiting.minByOrNull { it.awaitSinceMs }
            ?: running.minByOrNull { it.runSinceMs }
            ?: finished.maxByOrNull { it.updatedAt }

        if (desired == null) {
            primaryId = null
            primaryLockUntil = 0
            return null
        }
        // The lock keeps the title from bouncing between sessions that started within
        // milliseconds of each other; a higher-priority arrival or a tap overrides it.
        val keep = current != null && current.id != desired.id &&
            now < primaryLockUntil &&
            !(desired.phase == Phase.AWAITING && current.phase != Phase.AWAITING) &&
            focused?.id != desired.id
        if (!keep) {
            if (current?.id != desired.id) primaryLockUntil = if (desired == focused) 0L else now + PRIMARY_LOCK_MS
            primaryId = desired.id
        }
        return sessions[primaryId]
    }

    private fun buildRows(ordered: List<SessionState>, primaryId: String?): List<IslandRow> {
        val rows = mutableListOf<IslandRow>()
        var doneRows = 0
        for (state in ordered) {
            if (state.phase == Phase.DONE || state.phase == Phase.ERROR) {
                if (doneRows >= 1) continue
                doneRows += 1
            }
            if (rows.size >= MAX_ROWS) break
            rows += IslandRow(state.id, state.label, kindOf(state) ?: RowKind.RUNNING, sinceOf(state), state.id == primaryId)
        }
        return rows
    }

    private fun sinceOf(state: SessionState): Long = when (state.phase) {
        Phase.RUNNING -> state.runSinceMs
        Phase.AWAITING -> state.awaitSinceMs
        else -> state.updatedAt
    }

    private fun kindOf(state: SessionState): RowKind? = when (state.phase) {
        Phase.AWAITING -> when (state.awaitingKind) {
            AskKind.APPROVAL -> RowKind.APPROVAL
            AskKind.PLAN -> RowKind.PLAN
            else -> RowKind.QUESTION
        }
        Phase.RUNNING -> RowKind.RUNNING
        Phase.DONE -> RowKind.DONE
        Phase.ERROR -> RowKind.ERROR
        Phase.IDLE -> null
    }

    companion object {
        const val MAX_ROWS = 4
        private const val MAX_SESSIONS = 32
        private const val IDLE_TTL_MS = 30 * 60_000L
        private const val MICRO_TURN_MS = 2_000L
        private const val PRIMARY_LOCK_MS = 30_000L

        /** Truncates a DSH title to the island's 12-character label. */
        fun labelText(title: String): String {
            val collapsed = title.replace(Regex("\\s+"), " ").trim()
            return if (collapsed.length > 12) collapsed.take(11) + "…" else collapsed
        }

        fun phaseOf(raw: String?): Phase = when (raw) {
            "RUNNING" -> Phase.RUNNING
            "AWAITING" -> Phase.AWAITING
            "DONE" -> Phase.DONE
            "ERROR" -> Phase.ERROR
            else -> Phase.IDLE
        }

        fun awaitingKindOf(raw: String?): AskKind? = when (raw) {
            "APPROVAL" -> AskKind.APPROVAL
            "QUESTION" -> AskKind.QUESTION
            "PLAN" -> AskKind.PLAN
            "approval" -> AskKind.APPROVAL
            "plan-review" -> AskKind.PLAN
            "question" -> AskKind.QUESTION
            else -> null
        }
    }
}
