package app.dsh.notify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class IslandRegistryTest {

    private var now = 1_000_000L
    private lateinit var registry: IslandRegistry

    @Before
    fun setUp() {
        now = 1_000_000L
        registry = IslandRegistry { now }
    }

    private fun projection(
        id: String = "s1",
        revision: Long = 1L,
        title: String = "签署链接与协议",
        turn: Turn = Turn.OPEN,
        interaction: Interaction = Interaction.NONE,
        activity: Activity = Activity.LLM,
        activityLabel: String = "",
        summary: String = "",
        jobsRunning: Int = 0,
        childrenRunning: Int = 0,
        childrenAwaiting: Int = 0,
        childrenFailed: Int = 0,
        goal: GoalPhase = GoalPhase.NONE,
        goalRound: Int = 0,
        goalMax: Int = 0,
        queued: Int = 0,
        outcome: Outcome = Outcome.NONE,
        outcomeMessage: String = "",
        sinceMs: Long = now - 60_000L,
        ageMs: Long = 60_000L,
        turnSeq: Long = 1L,
        interactionSeq: Long = 0L,
        lastActivityMs: Long = now - 1_000L,
    ) = Projection(
        sessionId = id,
        title = title,
        revision = revision,
        turn = turn,
        interaction = interaction,
        summary = summary,
        activity = activity,
        activityLabel = activityLabel,
        jobsRunning = jobsRunning,
        jobsStopping = 0,
        childrenRunning = childrenRunning,
        childrenAwaiting = childrenAwaiting,
        childrenFailed = childrenFailed,
        goal = goal,
        goalRound = goalRound,
        goalMax = goalMax,
        queued = queued,
        outcome = outcome,
        outcomeMessage = outcomeMessage,
        outcomeCause = "",
        sinceMs = sinceMs,
        ageMs = ageMs,
        lastActivityMs = lastActivityMs,
        turnSeq = turnSeq,
        interactionSeq = interactionSeq,
    )

    private fun model(link: Link = Link.LIVE, focus: String? = null) =
        registry.build(now, 15_000L, link, focus, now)

    @Test
    fun `revision decides whether a projection is applied`() {
        assertTrue(registry.applyProjection(projection(revision = 10, summary = "第一", interaction = Interaction.QUESTION), now))
        assertEquals(false, registry.applyProjection(projection(revision = 10, summary = "重复", interaction = Interaction.QUESTION), now))
        assertEquals(false, registry.applyProjection(projection(revision = 9, summary = "旧", interaction = Interaction.QUESTION), now))
        assertTrue(registry.applyProjection(projection(revision = 11, summary = "新", interaction = Interaction.QUESTION), now))
        assertEquals("新", model().primary?.summary)
    }

    @Test
    fun `an incomplete snapshot never deletes a local session`() {
        registry.applyProjection(projection(id = "a", revision = 3), now)
        registry.replaceFromSnapshot(
            StateSnapshot("b-1", now, 9, complete = false, sessions = listOf(projection(id = "b", revision = 1))),
            now,
        )
        assertEquals(2, registry.size())
    }

    @Test
    fun `a complete snapshot drops sessions that are gone`() {
        registry.applyProjection(projection(id = "a", revision = 3), now)
        registry.replaceFromSnapshot(
            StateSnapshot("b-1", now, 9, complete = true, sessions = listOf(projection(id = "b", revision = 1))),
            now,
        )
        assertEquals(1, registry.size())
    }

    @Test
    fun `waiting outranks running and error ranks above running`() {
        registry.applyProjection(projection(id = "run", revision = 1, activity = Activity.TOOL), now)
        registry.applyProjection(projection(id = "wait", revision = 1, interaction = Interaction.APPROVAL), now)
        registry.applyProjection(
            projection(id = "bad", revision = 1, turn = Turn.CLOSED, outcome = Outcome.ERROR, outcomeMessage = "磁盘已满"),
            now,
        )
        val first = model()
        assertEquals(Overall.AWAITING, first.overall)
        assertEquals("wait", first.primary?.sessionId)

        registry.applyProjection(projection(id = "wait", revision = 2), now)
        val second = model()
        assertEquals(Overall.ERROR, second.overall)
        assertEquals("bad", second.primary?.sessionId)

        registry.markRead("bad")
        val third = model()
        assertEquals(Overall.RUNNING, third.overall)
    }

    @Test
    fun `an approval outranks a plan and a plan outranks a question`() {
        registry.applyProjection(projection(id = "q", revision = 1, interaction = Interaction.QUESTION, sinceMs = now - 300_000L), now)
        registry.applyProjection(projection(id = "p", revision = 1, interaction = Interaction.PLAN, sinceMs = now - 200_000L), now)
        registry.applyProjection(projection(id = "a", revision = 1, interaction = Interaction.APPROVAL, sinceMs = now - 10_000L), now)
        val result = model()
        assertEquals(3, result.awaitingCount)
        assertEquals("a", result.earliestWaiting?.sessionId)
        assertEquals(StatusKind.APPROVAL, result.earliestWaiting?.kind)
        assertEquals("a", result.rows[0].sessionId)
    }

    @Test
    fun `a job outliving its turn keeps the island running instead of done`() {
        registry.applyProjection(
            projection(turn = Turn.CONTINUING, activity = Activity.TOOL, jobsRunning = 2, activityLabel = "npm run build", outcome = Outcome.COMPLETED),
            now,
        )
        val result = model()
        assertEquals(Overall.RUNNING, result.overall)
        assertEquals(0, result.doneCount)
        assertEquals(StatusKind.BACKGROUND, result.primary?.kind)
        assertEquals("2", result.primary?.detail)
        assertTrue(result.continuingCount > 0)
    }

    @Test
    fun `retry compaction tool children and queue each map to their own kind`() {
        val cases = listOf(
            projection(activity = Activity.RETRY) to StatusKind.RETRY,
            projection(activity = Activity.TOOL, activityLabel = "git push") to StatusKind.TOOL,
            projection(activity = Activity.COMPACTION) to StatusKind.COMPACTION,
            projection(activity = Activity.CHILDREN, childrenRunning = 2) to StatusKind.CHILDREN,
            projection(activity = Activity.QUEUED, queued = 1) to StatusKind.QUEUED,
            projection(activity = Activity.LLM) to StatusKind.MODEL,
        )
        for ((entry, kind) in cases) {
            registry.clear()
            registry.applyProjection(entry, now)
            assertEquals(kind, model().primary?.kind)
        }
    }

    @Test
    fun `a child waiting for approval becomes the parent's wait`() {
        registry.applyProjection(projection(childrenAwaiting = 1, activity = Activity.CHILDREN, summary = ""), now)
        val result = model()
        assertEquals(Overall.AWAITING, result.overall)
        assertEquals(StatusKind.CHILD_WAIT, result.primary?.kind)
        assertEquals("1", result.primary?.detail)
    }

    @Test
    fun `a goal continuation shows its round instead of completing`() {
        registry.applyProjection(
            projection(turn = Turn.CONTINUING, goal = GoalPhase.ACTIVE, goalRound = 3, goalMax = 10, outcome = Outcome.COMPLETED),
            now,
        )
        val result = model()
        assertEquals(Overall.RUNNING, result.overall)
        assertEquals("3/10", result.primary?.detail)
    }

    @Test
    fun `queued messages keep the island running`() {
        registry.applyProjection(projection(turn = Turn.CONTINUING, activity = Activity.QUEUED, queued = 1, outcome = Outcome.COMPLETED), now)
        val result = model()
        assertEquals(Overall.RUNNING, result.overall)
        assertEquals(StatusKind.QUEUED, result.primary?.kind)
        assertEquals("1", result.primary?.detail)
    }

    @Test
    fun `every outcome maps to its own kind`() {
        val cases = listOf(
            Outcome.COMPLETED to StatusKind.DONE,
            Outcome.STOPPED to StatusKind.STOPPED,
            Outcome.CLOSED to StatusKind.STOPPED,
            Outcome.BLOCKED to StatusKind.BLOCKED,
            Outcome.LIMIT to StatusKind.LIMIT,
            Outcome.INTERRUPTED to StatusKind.INTERRUPTED,
            Outcome.FORKED to StatusKind.FORKED,
            Outcome.ERROR to StatusKind.ERROR,
            Outcome.NONE to StatusKind.UNKNOWN,
        )
        for ((outcome, kind) in cases) {
            registry.clear()
            now += 1_000
            registry.applyProjection(
                projection(turn = Turn.CLOSED, outcome = outcome, outcomeMessage = "原因", revision = now),
                now,
            )
            assertEquals(kind, model().primary?.kind)
        }
    }

    @Test
    fun `marking a session read hides a finished row`() {
        registry.applyProjection(projection(turn = Turn.CLOSED, outcome = Outcome.COMPLETED, revision = 5), now)
        assertEquals(Overall.DONE, model().overall)
        registry.markRead("s1")
        assertEquals(Overall.IDLE, model().overall)
    }

    @Test
    fun `an error is retained far longer than a completion`() {
        registry.applyProjection(projection(turn = Turn.CLOSED, outcome = Outcome.COMPLETED, revision = 5), now)
        registry.applyProjection(projection(id = "bad", turn = Turn.CLOSED, outcome = Outcome.ERROR, revision = 5), now)
        now += 10 * 60_000L
        val result = model()
        assertEquals(Overall.ERROR, result.overall)
        assertEquals(0, result.doneCount)
    }

    @Test
    fun `age is the server age plus the local time since receipt`() {
        registry.applyProjection(projection(turn = Turn.CONTINUING, jobsRunning = 1, sinceMs = now - 120_000L, ageMs = 120_000L), now)
        now += 30_000L
        val result = model()
        assertEquals(150_000L, result.primary!!.ageMs)
    }

    @Test
    fun `focus overrides the primary session`() {
        registry.applyProjection(projection(id = "a", revision = 1, interaction = Interaction.APPROVAL), now)
        registry.applyProjection(projection(id = "b", revision = 1, interaction = Interaction.QUESTION), now)
        assertEquals("a", model().primary?.sessionId)
        assertEquals("b", model(focus = "b").primary?.sessionId)
    }

    @Test
    fun `rows cap at four and keep only one finished row`() {
        for (index in 0 until 7) {
            now += 1_000
            registry.applyProjection(projection(id = "s$index", title = "会话$index", revision = index + 1L), now)
        }
        registry.applyProjection(projection(id = "done1", title = "完成一", turn = Turn.CLOSED, outcome = Outcome.COMPLETED, revision = 1), now)
        registry.applyProjection(projection(id = "done2", title = "完成二", turn = Turn.CLOSED, outcome = Outcome.COMPLETED, revision = 1), now)
        val result = model()
        assertEquals(IslandRegistry.MAX_ROWS, result.rows.size)
        assertEquals(0, result.rows.count { it.kind == StatusKind.DONE })
        assertEquals(7 + 2 - result.rows.size, result.moreCount)
    }

    @Test
    fun `an offline link overrides every visible state`() {
        registry.applyProjection(projection(interaction = Interaction.APPROVAL), now)
        val result = model(link = Link.OFFLINE)
        assertEquals(Overall.OFFLINE, result.overall)
        assertEquals(1, result.awaitingCount)
    }

    @Test
    fun `a stale link keeps the state and marks staleness`() {
        registry.applyProjection(projection(interaction = Interaction.APPROVAL), now)
        val result = model(link = Link.STALE)
        assertEquals(Overall.AWAITING, result.overall)
        assertEquals(now, result.staleAtMs)
    }

    @Test
    fun `an unknown projection is shown as unknown rather than idle`() {
        registry.applyProjection(projection(turn = Turn.UNKNOWN, revision = 3), now)
        val result = model()
        assertEquals(Overall.UNKNOWN, result.overall)
        assertEquals(StatusKind.UNKNOWN, result.primary?.kind)
    }

    @Test
    fun `legacy events still drive the state`() {
        registry.applyLegacy(PushEvent(seq = 1, timeMs = now, kind = "question", sessionId = "s1", title = "旧插件", summary = "继续吗", awaitingKind = "QUESTION"))
        assertEquals(Overall.AWAITING, model().overall)
        registry.applyLegacy(PushEvent(seq = 2, timeMs = now, kind = "answered", sessionId = "s1", title = "旧插件"))
        assertEquals(Overall.RUNNING, model().overall)
        registry.applyLegacy(PushEvent(seq = 3, timeMs = now, kind = "done", sessionId = "s1", title = "旧插件"))
        assertEquals(Overall.DONE, model().overall)
    }

    @Test
    fun `duplicate legacy events cannot resurrect a finished session`() {
        registry.applyLegacy(PushEvent(seq = 1, timeMs = now, kind = "question", sessionId = "s1", title = "a"))
        registry.applyLegacy(PushEvent(seq = 2, timeMs = now, kind = "done", sessionId = "s1", title = "a"))
        registry.applyLegacy(PushEvent(seq = 1, timeMs = now, kind = "question", sessionId = "s1", title = "a"))
        assertEquals(Overall.DONE, model().overall)
    }

    @Test
    fun `generation reset drops every session`() {
        registry.applyProjection(projection(), now)
        registry.reset()
        assertEquals(0, registry.size())
        assertEquals(Overall.IDLE, model().overall)
    }
}
