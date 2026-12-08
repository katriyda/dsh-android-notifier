package app.dsh.notify

import android.content.Context

/** Turns an [IslandModel] into the island's fixed set of strings (PRD 6.2/6.3/6.4). */
object IslandText {

    private const val CHIP_LIMIT = 7
    private const val TITLE_LIMIT = 20
    private const val BODY_LIMIT = 24

    /** L1 chip text; null means "no text", which lets the system draw the chronometer instead. */
    fun chip(context: Context, model: IslandModel): String? {
        val text = when (model.overall) {
            Overall.OFFLINE -> context.getString(R.string.island_chip_offline)
            Overall.AWAITING -> if (model.awaitingCount >= 2) {
                context.getString(R.string.island_chip_awaiting_n, model.awaitingCount)
            } else {
                context.getString(R.string.island_chip_awaiting_one)
            }
            Overall.RUNNING -> if (model.runningCount >= 2) {
                context.getString(R.string.island_chip_running_n, model.runningCount)
            } else {
                null
            }
            Overall.DONE -> if (model.doneCount >= 2) {
                context.getString(R.string.island_chip_done_n, model.doneCount)
            } else {
                context.getString(R.string.island_chip_done)
            }
            Overall.ERROR -> context.getString(R.string.island_chip_error)
            Overall.IDLE -> context.getString(R.string.island_chip_idle)
        }
        return text?.let { limit(it, CHIP_LIMIT) }
    }

    fun title(context: Context, model: IslandModel): String {
        val text = when (model.overall) {
            Overall.OFFLINE -> context.getString(R.string.island_title_offline)
            Overall.AWAITING -> if (model.awaitingCount >= 2 || model.primary == null) {
                context.getString(R.string.island_title_awaiting_n, model.awaitingCount)
            } else {
                val primary = model.primary
                val label = primary.label
                when (primary.kind) {
                    RowKind.APPROVAL -> context.getString(R.string.island_title_awaiting_approval, label)
                    RowKind.PLAN -> context.getString(R.string.island_title_awaiting_plan, label)
                    else -> context.getString(R.string.island_title_awaiting_question, label)
                }
            }
            Overall.RUNNING -> when {
                model.runningCount == 1 && model.primary != null ->
                    context.getString(R.string.island_title_running_one, model.primary.label)
                model.runningCount == 2 ->
                    context.getString(R.string.island_title_running_n, model.runningCount)
                else -> context.getString(R.string.island_title_running_many, model.runningCount)
            }
            Overall.DONE -> if (model.activeCount == 1 && model.primary != null) {
                context.getString(R.string.island_title_done_one, model.primary.label)
            } else {
                context.getString(R.string.island_title_done_n)
            }
            Overall.ERROR -> context.getString(
                R.string.island_title_error_one,
                model.primary?.label ?: context.getString(R.string.session_fallback),
            )
            Overall.IDLE -> context.getString(R.string.island_title_idle)
        }
        return limit(text, TITLE_LIMIT)
    }

    fun body(context: Context, model: IslandModel, host: String, now: Long = System.currentTimeMillis()): String {
        val main = when (model.overall) {
            Overall.OFFLINE -> context.getString(R.string.island_body_offline, host)
            Overall.AWAITING -> if (model.awaitingCount >= 2) {
                val earliest = model.earliestWaiting
                if (earliest == null) context.getString(R.string.island_title_awaiting_n, model.awaitingCount)
                else context.getString(
                    R.string.island_body_earliest,
                    kindWord(context, earliest.kind),
                    elapsed(context, earliest.sinceMs, now),
                )
            } else {
                val primary = model.primary
                val summary = primary?.summary?.takeIf { it.isNotEmpty() }
                    ?: when (primary?.kind) {
                        RowKind.APPROVAL -> context.getString(R.string.notify_approval_hint)
                        RowKind.PLAN -> context.getString(R.string.notify_plan_hint)
                        else -> context.getString(R.string.notify_question_hint)
                    }
                val waited = if (primary == null) "" else elapsed(context, primary.sinceMs, now)
                context.getString(R.string.island_body_waiting, summary, waited)
            }
            Overall.RUNNING -> if (model.runningCount >= 2) {
                val slowest = model.slowestRunning
                if (slowest == null) {
                    context.getString(R.string.island_title_running_many, model.runningCount)
                } else {
                    context.getString(
                        R.string.island_body_running_slowest,
                        slowest.label,
                        duration(context, slowest.sinceMs, now),
                    )
                }
            } else {
                model.primary?.summary?.takeIf { it.isNotEmpty() }
                    ?: context.getString(R.string.island_body_running_default)
            }
            Overall.DONE -> context.getString(R.string.island_body_done_n, model.doneCount)
            Overall.ERROR -> model.errorSummary ?: context.getString(R.string.island_title_error_one, model.primary?.label ?: "")
            Overall.IDLE -> if (model.idleCount > 0) {
                context.getString(R.string.island_body_idle, model.idleCount)
            } else {
                ""
            }
        }
        val tail = if (model.overall == Overall.AWAITING && model.runningCount > 0) {
            " · " + context.getString(R.string.island_body_more_running, model.runningCount)
        } else {
            ""
        }
        return when {
            tail.isEmpty() -> limit(main, BODY_LIMIT)
            main.length > BODY_LIMIT -> limit(main, BODY_LIMIT)
            main.length + tail.length <= BODY_LIMIT -> main + tail
            else -> limit(main, BODY_LIMIT)
        }
    }

    /** L3 list: at most four session rows plus one folded row. */
    fun expanded(context: Context, model: IslandModel, now: Long = System.currentTimeMillis()): String {
        val lines = mutableListOf<String>()
        for (row in model.rows) {
            val marker = if (row.primary) "●" else "○"
            val period = if (row.kind == RowKind.RUNNING) {
                duration(context, row.sinceMs, now)
            } else {
                elapsed(context, row.sinceMs, now)
            }
            lines += "$marker ${kindWord(context, row.kind)} · ${row.label}    $period"
        }
        if (model.moreCount > 0) {
            lines += context.getString(R.string.island_l3_more, model.moreCount) + " · " + context.getString(R.string.island_l3_open)
        }
        return lines.joinToString("\n")
    }

    /** Lock-screen text when private content is hidden: state and counts only, never a session name. */
    fun publicTitle(context: Context, model: IslandModel): String = when (model.overall) {
        Overall.OFFLINE -> context.getString(R.string.island_public_offline)
        Overall.AWAITING -> context.getString(R.string.island_public_awaiting)
        Overall.RUNNING -> context.getString(R.string.island_public_running)
        Overall.DONE -> context.getString(R.string.island_public_done)
        Overall.ERROR -> context.getString(R.string.island_public_done)
        Overall.IDLE -> context.getString(R.string.island_public_idle)
    }

    fun publicBody(context: Context, model: IslandModel): String = when (model.overall) {
        Overall.AWAITING -> context.getString(R.string.island_title_awaiting_n, model.awaitingCount)
        Overall.RUNNING -> context.getString(R.string.island_title_running_many, model.runningCount)
        Overall.DONE, Overall.ERROR -> context.getString(R.string.island_body_done_n, model.doneCount)
        Overall.OFFLINE -> context.getString(R.string.island_public_retry)
        Overall.IDLE -> context.getString(R.string.island_title_idle)
    }

    fun kindWord(context: Context, kind: RowKind): String = when (kind) {
        RowKind.APPROVAL -> context.getString(R.string.island_l3_waiting_approval)
        RowKind.QUESTION -> context.getString(R.string.island_l3_waiting_question)
        RowKind.PLAN -> context.getString(R.string.island_l3_waiting_plan)
        RowKind.RUNNING -> context.getString(R.string.island_l3_running)
        RowKind.DONE -> context.getString(R.string.island_l3_done)
        RowKind.ERROR -> context.getString(R.string.island_l3_error)
    }

    /** "12 分钟" / "1 小时 05 分" / "刚刚": how long something has been going on. */
    fun elapsed(context: Context, sinceMs: Long, now: Long): String {
        val seconds = ((now - sinceMs).coerceAtLeast(0)) / 1000
        return when {
            seconds < 60 -> context.getString(R.string.island_time_just_now)
            seconds < 3600 -> context.getString(R.string.island_time_minutes, seconds / 60)
            else -> context.getString(R.string.island_time_hours, seconds / 3600, (seconds % 3600) / 60)
        }
    }

    /** "02:31": the chronometer form used for running sessions. */
    fun duration(context: Context, sinceMs: Long, now: Long): String {
        val seconds = ((now - sinceMs).coerceAtLeast(0)) / 1000
        return if (seconds < 3600) {
            "%02d:%02d".format(seconds / 60, seconds % 60)
        } else {
            context.getString(R.string.island_time_hours, seconds / 3600, (seconds % 3600) / 60)
        }
    }

    private fun limit(text: String, limit: Int): String =
        if (text.length > limit) text.take(limit - 1) + "…" else text
}
