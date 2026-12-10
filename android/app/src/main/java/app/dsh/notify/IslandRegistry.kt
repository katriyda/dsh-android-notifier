package app.dsh.notify

enum class Phase { IDLE, RUNNING, AWAITING, DONE, ERROR }

enum class AskKind { QUESTION, APPROVAL, PLAN }

enum class Overall { OFFLINE, AWAITING, RUNNING, DONE, ERROR, IDLE }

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
    val activeCount: Int,
    val primary: SessionRef?,
    val earliestWaiting: WaitingRef?,
    val slowestRunning: RunningRef?,
    val rows: List<IslandRow>,
    val moreCount: Int,
    val errorSummary: String?,
    val demo: Boolean = false,
)

data class SnapshotSession(
    val id: String,
    val title: String,
    val phase: String,
    val awaitingKind: String?,
    val summary: String,
    val sinceMs: Long,
    val updatedAt: Long,
)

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
        var lastSeq: Long = 0,
        var labelFromNumber: Boolean = false,
    )

    private val lock = Any()
    private val sessions = HashMap<String, SessionState>()
    private val demoIds = mutableSetOf<String>()
    private var demoUntil = 0L
    private var numberCounter = 0
    private var primaryId: String? = null
    private var primaryLockUntil = 0L

    @Volatile
    var snapshotFloor: Long = -1L
        private set

    fun applyEvent(event: PushEvent) {
        synchronized(lock) {
            if (demoIds.isNotEmpty()) clearDemo()
            val now = clock()
            val eventTime = if (event.timeMs > 0) minOf(event.timeMs, now) else now
            if (event.kind !in KNOWN_KINDS) return@synchronized
            val state = sessions[event.sessionId] ?: newState(event.sessionId)
            if (event.seq > 0 && state.lastSeq > 0 && event.seq <= state.lastSeq) return@synchronized
            if (event.seq > 0) state.lastSeq = event.seq
            if (event.kind == "session-end") {
                sessions.remove(state.id)
                return@synchronized
            }
            assignLabel(state, event.title)
            state.updatedAt = now
            when (event.kind) {
                "done" -> {
                    if (state.phase != Phase.DONE && state.phase != Phase.ERROR) {
                        state.phase = Phase.DONE
                        state.awaitingKind = null
                        state.summary = ""
                        state.runSinceMs = 0
                        state.awaitSinceMs = 0
                    }
                }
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
            demoIds.clear()
            demoUntil = 0L
            snapshotFloor = seq
        }
    }

    fun injectTest() {
        synchronized(lock) {
            clearDemo()
            val now = clock()
            val samples = listOf(
                TestSession("test-await-approval", "审批示例", AskKind.APPROVAL, now - 60_000L, "示例：修改完成后是否推送"),
                TestSession("test-await-question", "回答示例", AskKind.QUESTION, now - 30_000L, "示例：先部署测试环境还是直接上线"),
                TestSession("test-running", "运行示例", null, now - 20_000L, "示例：正在修改设置面板"),
            )
            for (sample in samples) {
                val state = newState(sample.id)
                demoIds.add(sample.id)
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
            demoUntil = now + PREVIEW_MS
        }
    }

    fun clearDemo() {
        synchronized(lock) {
            for (id in demoIds) sessions.remove(id)
            demoIds.clear()
            demoUntil = 0L
        }
    }

    fun size(): Int = synchronized(lock) { sessions.size }

    fun isAwaiting(id: String): Boolean = synchronized(lock) { sessions[id]?.phase == Phase.AWAITING }

    fun awaitingIds(): Set<String> = synchronized(lock) {
        sessions.values.filter { it.phase == Phase.AWAITING }.map { it.id }.toSet()
    }

    fun clear() {
        synchronized(lock) {
            sessions.clear()
            demoIds.clear()
            demoUntil = 0L
            primaryId = null
            primaryLockUntil = 0L
            snapshotFloor = -1L
        }
    }

    fun build(now: Long, dwellMs: Long, connected: Boolean, focusSession: String?, liveTtlMs: Long = NEVER_EXPIRE_MS): IslandModel {
        synchronized(lock) {
            if (demoUntil > 0L && now >= demoUntil) clearDemo()
            prune(now, liveTtlMs)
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
                demo = demoIds.isNotEmpty(),
            )
        }
    }

    private fun newState(id: String): SessionState {
        val state = SessionState(id)
        sessions[id] = state
        return state
    }

    private fun prune(now: Long, liveTtlMs: Long) {
        val gone = sessions.values.filter { state ->
            val ttl = when (state.phase) {
                Phase.RUNNING, Phase.AWAITING -> liveTtlMs
                else -> IDLE_TTL_MS
            }
            ttl != NEVER_EXPIRE_MS && now - state.updatedAt > ttl
        }
        for (state in gone) sessions.remove(state.id)
        if (sessions.size > MAX_SESSIONS) {
            val stale = sessions.values
                .filter { it.phase == Phase.IDLE || it.phase == Phase.DONE || it.phase == Phase.ERROR }
                .sortedBy { it.updatedAt }
                .take(sessions.size - MAX_SESSIONS)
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
        const val PREVIEW_MS = 12_000L
        const val NEVER_EXPIRE_MS = Long.MAX_VALUE
        private const val MAX_SESSIONS = 32
        private const val IDLE_TTL_MS = 30 * 60_000L
        private const val MICRO_TURN_MS = 2_000L
        private const val PRIMARY_LOCK_MS = 30_000L
        private val KNOWN_KINDS = setOf(
            "running", "turn-end", "approval", "question", "plan-review",
            "answer", "answered", "done", "session-end",
        )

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
