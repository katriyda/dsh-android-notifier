package app.dsh.notify

enum class Turn { OPEN, CLOSED, CONTINUING, UNKNOWN }

enum class Interaction { NONE, APPROVAL, PLAN, QUESTION }

enum class Activity { NONE, LLM, RETRY, TOOL, COMPACTION, CHILDREN, QUEUED, UNKNOWN }

enum class Outcome { NONE, COMPLETED, STOPPED, CLOSED, BLOCKED, ERROR, LIMIT, INTERRUPTED, FORKED, UNKNOWN }

enum class GoalPhase { NONE, ACTIVE, PAUSED, COMPLETE, BLOCKED }

enum class Link { LIVE, STALE, OFFLINE }

enum class StatusKind {
    APPROVAL, PLAN, QUESTION, CHILD_WAIT, RETRY, TOOL, COMPACTION, CHILDREN, QUEUED,
    BACKGROUND, MODEL, DONE, STOPPED, BLOCKED, LIMIT, INTERRUPTED, FORKED, ERROR, UNKNOWN,
}

data class Notice(val text: String, val atMs: Long)

data class Projection(
    val sessionId: String,
    val title: String,
    val revision: Long,
    val turn: Turn,
    val interaction: Interaction,
    val summary: String,
    val activity: Activity,
    val activityLabel: String,
    val jobsRunning: Int,
    val jobsStopping: Int,
    val childrenRunning: Int,
    val childrenAwaiting: Int,
    val childrenFailed: Int,
    val goal: GoalPhase,
    val goalRound: Int,
    val goalMax: Int,
    val queued: Int,
    val outcome: Outcome,
    val outcomeMessage: String,
    val outcomeCause: String,
    val sinceMs: Long,
    val ageMs: Long,
    val lastActivityMs: Long,
    val turnSeq: Long,
    val interactionSeq: Long,
    val notice: Notice? = null,
) {
    fun waitKey(): String = "$sessionId:$turnSeq:$interactionSeq"

    companion object {
        fun unknown(sessionId: String, title: String = "", revision: Long = 0L, nowMs: Long = 0L) = Projection(
            sessionId = sessionId,
            title = title,
            revision = revision,
            turn = Turn.UNKNOWN,
            interaction = Interaction.NONE,
            summary = "",
            activity = Activity.UNKNOWN,
            activityLabel = "",
            jobsRunning = 0,
            jobsStopping = 0,
            childrenRunning = 0,
            childrenAwaiting = 0,
            childrenFailed = 0,
            goal = GoalPhase.NONE,
            goalRound = 0,
            goalMax = 0,
            queued = 0,
            outcome = Outcome.NONE,
            outcomeMessage = "",
            outcomeCause = "",
            sinceMs = nowMs,
            ageMs = 0L,
            lastActivityMs = nowMs,
            turnSeq = 0L,
            interactionSeq = 0L,
        )
    }
}

data class StateSnapshot(
    val bootId: String,
    val serverTimeMs: Long,
    val streamSeq: Long,
    val complete: Boolean,
    val sessions: List<Projection>,
)

data class PushEvent(
    val seq: Long,
    val timeMs: Long,
    val kind: String,
    val sessionId: String,
    val title: String,
    val summary: String = "",
    val awaitingKind: String? = null,
    val reason: String? = null,
    val outcome: String? = null,
    val startedAtMs: Long = 0,
)

interface PushListener {
    fun onReady(bootId: String, latest: Long)

    fun onSnapshot(snapshot: StateSnapshot)

    fun onProjection(projection: Projection, notify: Boolean)

    fun onRemoved(sessionId: String, revision: Long)

    fun onLegacyEvent(event: PushEvent)

    fun onGap()

    fun onProtocolLegacy()

    fun onLinkState(state: PushLinkState)
}

enum class PushLinkState { CONNECTED, DISCONNECTED }

object ProtocolJson {
    fun turn(raw: String?): Turn = when (raw) {
        "OPEN" -> Turn.OPEN
        "CLOSED" -> Turn.CLOSED
        "CONTINUING" -> Turn.CONTINUING
        else -> Turn.UNKNOWN
    }

    fun interaction(raw: String?): Interaction = when (raw) {
        "APPROVAL" -> Interaction.APPROVAL
        "PLAN" -> Interaction.PLAN
        "QUESTION" -> Interaction.QUESTION
        else -> Interaction.NONE
    }

    fun activity(raw: String?): Activity = when (raw) {
        "LLM" -> Activity.LLM
        "RETRY" -> Activity.RETRY
        "TOOL" -> Activity.TOOL
        "COMPACTION" -> Activity.COMPACTION
        "CHILDREN" -> Activity.CHILDREN
        "QUEUED" -> Activity.QUEUED
        "NONE" -> Activity.NONE
        else -> Activity.UNKNOWN
    }

    fun outcome(raw: String?): Outcome = when (raw) {
        "COMPLETED" -> Outcome.COMPLETED
        "STOPPED" -> Outcome.STOPPED
        "CLOSED" -> Outcome.CLOSED
        "BLOCKED" -> Outcome.BLOCKED
        "ERROR" -> Outcome.ERROR
        "LIMIT" -> Outcome.LIMIT
        "INTERRUPTED" -> Outcome.INTERRUPTED
        "FORKED" -> Outcome.FORKED
        else -> Outcome.NONE
    }

    fun goal(raw: String?): GoalPhase = when (raw) {
        "ACTIVE" -> GoalPhase.ACTIVE
        "PAUSED" -> GoalPhase.PAUSED
        "COMPLETE" -> GoalPhase.COMPLETE
        "BLOCKED" -> GoalPhase.BLOCKED
        else -> GoalPhase.NONE
    }
}
