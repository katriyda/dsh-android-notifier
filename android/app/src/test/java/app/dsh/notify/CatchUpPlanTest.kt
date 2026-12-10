package app.dsh.notify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CatchUpPlanTest {

    private fun event(seq: Long, kind: String, sessionId: String) = PushEvent(
        seq = seq,
        timeMs = 1_000_000L + seq,
        kind = kind,
        sessionId = sessionId,
        title = "",
    )

    @Test
    fun `a resolved question produces no alert and clears the session`() {
        val plan = resolveCatchUp(
            listOf(
                event(1, "question", "s1"),
                event(2, "answered", "s1"),
            ),
        )

        assertTrue(plan.alerts.isEmpty())
        assertEquals(setOf("s1"), plan.clear)
    }

    @Test
    fun `an open question still alerts once`() {
        val plan = resolveCatchUp(
            listOf(
                event(1, "running", "s1"),
                event(2, "question", "s1"),
                event(3, "question", "s1"),
            ),
        )

        assertEquals(listOf("s1"), plan.alerts.map { it.sessionId })
        assertTrue(plan.clear.isEmpty())
    }

    @Test
    fun `completion clears a previously waiting session and may notify`() {
        val plan = resolveCatchUp(
            listOf(
                event(1, "question", "s1"),
                event(2, "done", "s1"),
            ),
        )

        assertEquals(listOf("done"), plan.alerts.map { it.kind })
        assertEquals(setOf("s1"), plan.clear)
    }

    @Test
    fun `each session is decided by its final event`() {
        val plan = resolveCatchUp(
            listOf(
                event(1, "question", "waiting"),
                event(2, "question", "resolved"),
                event(3, "turn-end", "resolved"),
                event(4, "running", "busy"),
            ),
        )

        assertEquals(listOf("waiting"), plan.alerts.map { it.sessionId })
        assertEquals(setOf("resolved", "busy"), plan.clear)
    }

    @Test
    fun `a disposed session clears without an alert`() {
        val plan = resolveCatchUp(
            listOf(
                event(1, "question", "s1"),
                event(2, "session-end", "s1"),
            ),
        )

        assertTrue(plan.alerts.isEmpty())
        assertEquals(setOf("s1"), plan.clear)
    }
}
