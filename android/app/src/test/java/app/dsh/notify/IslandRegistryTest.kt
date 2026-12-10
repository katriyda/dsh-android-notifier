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

    private fun event(
        kind: String,
        seq: Long,
        sessionId: String = "s1",
        title: String = "签署链接与协议",
        summary: String = "",
        awaitingKind: String? = null,
        reason: String? = null,
        timeMs: Long = now,
        startedAtMs: Long = 0,
    ) = PushEvent(
        seq = seq,
        timeMs = timeMs,
        kind = kind,
        sessionId = sessionId,
        title = title,
        summary = summary,
        awaitingKind = awaitingKind,
        reason = reason,
        startedAtMs = startedAtMs,
    )

    private fun model(
        connected: Boolean = true,
        dwellMs: Long = 15_000L,
        focus: String? = null,
        liveTtlMs: Long = IslandRegistry.NEVER_EXPIRE_MS,
    ) = registry.build(now, dwellMs, connected, focus, liveTtlMs)

    @Test
    fun `legacy done clears a waiting session`() {
        registry.applyEvent(event("question", 1, summary = "粤享行"))
        assertEquals(Overall.AWAITING, model().overall)

        now += 2 * 60_000L
        registry.applyEvent(event("done", 2))

        val done = model()
        assertEquals(Overall.DONE, done.overall)
        assertEquals(0, done.awaitingCount)
        assertEquals(1, done.doneCount)

        now += 16_000L
        val idle = model()
        assertEquals(Overall.IDLE, idle.overall)
        assertEquals(0, idle.activeCount)
    }

    @Test
    fun `v2 turn-end clears a waiting session`() {
        registry.applyEvent(event("question", 1, awaitingKind = "QUESTION"))
        now += 30_000
        registry.applyEvent(event("turn-end", 2, reason = "completed"))

        val result = model()
        assertEquals(Overall.DONE, result.overall)
        assertTrue(registry.awaitingIds().isEmpty())
    }

    @Test
    fun `answer returns a waiting session to running`() {
        registry.applyEvent(event("question", 1))
        registry.applyEvent(event("answered", 2))

        assertEquals(Overall.RUNNING, model().overall)
        assertTrue(registry.awaitingIds().isEmpty())
    }

    @Test
    fun `session-end removes the session immediately`() {
        registry.applyEvent(event("question", 1))
        registry.applyEvent(event("session-end", 2))

        val result = model()
        assertEquals(Overall.IDLE, result.overall)
        assertEquals(0, result.activeCount)
        assertEquals(0, registry.size())
    }

    @Test
    fun `duplicate and out-of-order events cannot resurrect a finished session`() {
        registry.applyEvent(event("question", 10))
        registry.applyEvent(event("done", 11))
        registry.applyEvent(event("question", 10))
        registry.applyEvent(event("question", 9))

        assertEquals(Overall.DONE, model().overall)
    }

    @Test
    fun `done never downgrades an error`() {
        registry.applyEvent(event("turn-end", 1, reason = "failed", summary = "磁盘已满"))
        registry.applyEvent(event("done", 2))

        val result = model()
        assertEquals(Overall.ERROR, result.overall)
        assertEquals("磁盘已满", result.errorSummary)
    }

    @Test
    fun `unknown events do not create ghost sessions`() {
        registry.applyEvent(event("ready", 1))
        registry.applyEvent(event("whatever", 2))

        assertEquals(0, registry.size())
        assertEquals(Overall.IDLE, model().overall)
    }

    @Test
    fun `a long wait survives far beyond the old ttl`() {
        registry.applyEvent(event("question", 1, awaitingKind = "APPROVAL"))
        now += 95 * 60_000L

        val result = model()
        assertEquals(Overall.AWAITING, result.overall)
        assertEquals(1, result.awaitingCount)
        assertEquals(now - 95 * 60_000L, result.earliestWaiting!!.sinceMs)
    }

    @Test
    fun `legacy mode still expires unconfirmed waiting sessions`() {
        registry.applyEvent(event("question", 1))
        now += 31 * 60_000L

        val result = model(liveTtlMs = 30 * 60_000L)
        assertEquals(Overall.IDLE, result.overall)
        assertEquals(0, registry.awaitingIds().size)
    }

    @Test
    fun `snapshot replaces stale sessions and keeps the rest`() {
        registry.applyEvent(event("question", 1, sessionId = "s1", title = "甲"))
        registry.applyEvent(event("question", 2, sessionId = "s2", title = "乙"))

        now += 10_000
        registry.replaceFromSnapshot(
            20,
            listOf(
                SnapshotSession("s1", "甲", "RUNNING", null, "", now - 5_000, now - 5_000),
                SnapshotSession("s3", "丙", "AWAITING", "APPROVAL", "允许部署", now - 1_000, now),
            ),
        )

        val result = model()
        assertEquals(Overall.AWAITING, result.overall)
        assertEquals(setOf("s3"), registry.awaitingIds())
        assertEquals(1, result.awaitingCount)
        assertEquals(1, result.runningCount)
    }

    @Test
    fun `snapshot with an empty list clears the island`() {
        registry.applyEvent(event("question", 1))
        registry.replaceFromSnapshot(5, emptyList())

        assertEquals(Overall.IDLE, model().overall)
        assertEquals(0, registry.size())
    }

    @Test
    fun `multi session counts rows and prefers the earliest wait`() {
        registry.applyEvent(event("question", 1, sessionId = "a", title = "甲", awaitingKind = "APPROVAL"))
        now += 5_000
        registry.applyEvent(event("question", 2, sessionId = "b", title = "乙", awaitingKind = "QUESTION"))
        now += 5_000
        registry.applyEvent(event("running", 3, sessionId = "c", title = "丙", startedAtMs = now))

        val result = model()
        assertEquals(Overall.AWAITING, result.overall)
        assertEquals(2, result.awaitingCount)
        assertEquals(1, result.runningCount)
        assertEquals("甲", result.primary?.label)
        assertEquals(3, result.rows.size)
        assertEquals(3, result.activeCount)
        assertEquals(0, result.moreCount)
    }

    @Test
    fun `focus overrides the primary session`() {
        registry.applyEvent(event("question", 1, sessionId = "a", title = "甲", awaitingKind = "APPROVAL"))
        now += 5_000
        registry.applyEvent(event("question", 2, sessionId = "b", title = "乙", awaitingKind = "QUESTION"))

        assertEquals("甲", model().primary?.label)
        assertEquals("乙", model(focus = "b").primary?.label)
    }

    @Test
    fun `rows cap at four with a folded remainder`() {
        for (index in 0 until 7) {
            registry.applyEvent(
                event("question", index.toLong() + 1, sessionId = "s$index", title = "会话$index"),
            )
            now += 1_000
        }

        val result = model()
        assertEquals(IslandRegistry.MAX_ROWS, result.rows.size)
        assertEquals(3, result.moreCount)
    }

    @Test
    fun `only finished sessions are evicted when the registry is full`() {
        for (index in 0 until 40) {
            registry.applyEvent(event("question", index.toLong() * 2 + 1, sessionId = "q$index", title = "等$index"))
        }
        assertEquals(40, registry.size())

        for (index in 0 until 5) {
            registry.applyEvent(event("done", 1000L + index, sessionId = "d$index", title = "完$index"))
        }
        model()
        assertEquals(40, registry.size())
    }

    @Test
    fun `offline overrides every visible state`() {
        registry.applyEvent(event("question", 1))
        val result = model(connected = false)

        assertEquals(Overall.OFFLINE, result.overall)
        assertEquals(1, result.awaitingCount)
    }

    @Test
    fun `connecting again rebuilds the waiting state`() {
        registry.applyEvent(event("question", 1))
        assertEquals(Overall.AWAITING, model().overall)
    }

    @Test
    fun `a micro turn is not left as a completed session`() {
        registry.applyEvent(event("running", 1, startedAtMs = now))
        now += 1_000
        registry.applyEvent(event("turn-end", 2, reason = "completed"))

        assertEquals(Overall.IDLE, model().overall)
        assertEquals(0, registry.size())
    }

    @Test
    fun `labels do not duplicate across sessions`() {
        registry.applyEvent(event("question", 1, sessionId = "a", title = "同名会话标题很长"))
        registry.applyEvent(event("question", 2, sessionId = "b", title = "同名会话标题很长"))

        val result = model()
        assertEquals(2, result.rows.size)
        assertEquals(2, result.rows.map { it.label }.distinct().size)
    }
}
