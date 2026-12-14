package app.dsh.notify

import android.content.Context
import java.util.Calendar

object IslandText {

    private const val CHIP_LIMIT = 7
    private const val TITLE_LIMIT = 20
    private const val BODY_LIMIT = 24

    fun chip(context: Context, model: IslandModel): String? {
        if (model.demo) return context.getString(R.string.island_chip_preview)
        val text = when {
            model.link == Link.OFFLINE -> context.getString(R.string.island_chip_offline)
            model.overall == Overall.IDLE -> null
            model.link == Link.STALE -> context.getString(R.string.island_chip_unknown)
            model.overall == Overall.AWAITING -> if (model.awaitingCount >= 2) {
                context.getString(R.string.island_chip_awaiting_n, model.awaitingCount)
            } else {
                when (model.primary?.kind) {
                    StatusKind.APPROVAL -> context.getString(R.string.island_chip_approval)
                    StatusKind.PLAN -> context.getString(R.string.island_chip_plan)
                    StatusKind.CHILD_WAIT -> context.getString(R.string.island_chip_child_wait)
                    else -> context.getString(R.string.island_chip_question)
                }
            }
            model.overall == Overall.ERROR -> context.getString(R.string.island_chip_error)
            model.overall == Overall.UNKNOWN -> context.getString(R.string.island_chip_unknown)
            model.overall == Overall.RUNNING -> when (model.primary?.kind) {
                StatusKind.RETRY -> context.getString(R.string.island_chip_retry)
                StatusKind.TOOL -> context.getString(R.string.island_chip_tool)
                StatusKind.COMPACTION -> context.getString(R.string.island_chip_compaction)
                StatusKind.CHILDREN -> context.getString(R.string.island_chip_children)
                StatusKind.BACKGROUND -> context.getString(R.string.island_chip_background)
                else -> if (model.runningCount >= 2) context.getString(R.string.island_chip_running_n, model.runningCount) else null
            }
            model.overall == Overall.DONE -> context.getString(R.string.island_chip_done)
            else -> null
        }
        return text?.let { limit(it, CHIP_LIMIT) }
    }

    fun title(context: Context, model: IslandModel): String {
        if (model.demo) return context.getString(R.string.island_title_preview)
        val text = when {
            model.link == Link.OFFLINE -> context.getString(R.string.island_title_offline)
            model.overall == Overall.IDLE -> context.getString(R.string.service_title)
            model.link == Link.STALE -> context.getString(R.string.island_title_stale)
            model.overall == Overall.AWAITING -> if (model.awaitingCount >= 2 || model.primary == null) {
                context.getString(R.string.island_title_awaiting_n, model.awaitingCount)
            } else {
                val primary = model.primary
                val label = primary.label
                when (primary.kind) {
                    StatusKind.APPROVAL -> context.getString(R.string.island_title_awaiting_approval, label)
                    StatusKind.PLAN -> context.getString(R.string.island_title_awaiting_plan, label)
                    StatusKind.CHILD_WAIT -> context.getString(R.string.island_title_child_wait, label)
                    else -> context.getString(R.string.island_title_awaiting_question, label)
                }
            }
            model.overall == Overall.ERROR -> {
                val label = model.primary?.label ?: context.getString(R.string.session_fallback)
                if (model.errorCount >= 2) context.getString(R.string.island_title_error_n, model.errorCount)
                else context.getString(R.string.island_title_error_one, label)
            }
            model.overall == Overall.RUNNING -> runningTitle(context, model)
            model.overall == Overall.UNKNOWN -> context.getString(R.string.island_title_unknown)
            model.overall == Overall.DONE -> if (model.activeCount == 1 && model.primary != null) {
                context.getString(R.string.island_title_done_one, model.primary.label)
            } else {
                context.getString(R.string.island_title_done_n)
            }
            else -> context.getString(R.string.service_title)
        }
        return limit(text, TITLE_LIMIT)
    }

    private fun runningTitle(context: Context, model: IslandModel): String {
        val primary = model.primary
        if (model.runningCount >= 2 && primary == null) return context.getString(R.string.island_title_running_many, model.runningCount)
        if (primary == null) return context.getString(R.string.island_title_running_many, model.runningCount)
        return when (primary.kind) {
            StatusKind.RETRY -> context.getString(R.string.island_title_retry)
            StatusKind.TOOL -> context.getString(R.string.island_title_tool)
            StatusKind.COMPACTION -> context.getString(R.string.island_title_compaction)
            StatusKind.CHILDREN -> context.getString(R.string.island_title_children, primary.detail.ifBlank { "?" })
            StatusKind.BACKGROUND -> context.getString(R.string.island_title_background)
            StatusKind.QUEUED -> context.getString(R.string.island_title_running_one, primary.label)
            else -> if (model.runningCount >= 2) {
                context.getString(R.string.island_title_running_n, model.runningCount)
            } else {
                context.getString(R.string.island_title_running_one, primary.label)
            }
        }
    }

    fun body(context: Context, model: IslandModel, host: String, now: Long = System.currentTimeMillis()): String {
        if (model.demo) return context.getString(R.string.island_body_preview)
        val text = when {
            model.link == Link.OFFLINE -> context.getString(R.string.island_body_offline, host, clock(model.staleAtMs))
            model.overall == Overall.IDLE -> context.getString(R.string.service_text)
            model.link == Link.STALE -> context.getString(R.string.island_body_stale)
            model.overall == Overall.AWAITING -> waitingBody(context, model)
            model.overall == Overall.ERROR -> model.errorSummary ?: context.getString(R.string.island_body_error_default)
            model.overall == Overall.RUNNING -> runningBody(context, model)
            model.overall == Overall.UNKNOWN -> context.getString(R.string.island_body_unknown, clock(model.primary?.sinceMs ?: model.lastSyncAtMs))
            model.overall == Overall.DONE -> doneBody(context, model)
            else -> context.getString(R.string.service_text)
        }
        return limit(text, BODY_LIMIT)
    }

    private fun waitingBody(context: Context, model: IslandModel): String {
        if (model.awaitingCount >= 2) {
            val earliest = model.earliestWaiting
            if (earliest == null) return context.getString(R.string.island_title_awaiting_n, model.awaitingCount)
            return context.getString(R.string.island_body_earliest, kindWord(context, earliest.kind), elapsedAge(context, earliest.ageMs))
        }
        val primary = model.primary ?: return context.getString(R.string.island_body_waiting_default)
        val summary = primary.summary.takeIf { it.isNotEmpty() } ?: when (primary.kind) {
            StatusKind.APPROVAL -> context.getString(R.string.notify_approval_hint)
            StatusKind.PLAN -> context.getString(R.string.notify_plan_hint)
            StatusKind.CHILD_WAIT -> context.getString(R.string.island_hint_child_wait)
            else -> context.getString(R.string.notify_question_hint)
        }
        return context.getString(R.string.island_body_waiting, summary, elapsedAge(context, primary.ageMs))
    }

    private fun runningBody(context: Context, model: IslandModel): String {
        val primary = model.primary ?: return context.getString(R.string.island_title_running_many, model.runningCount)
        val detail = primary.detail
        return when (primary.kind) {
            StatusKind.RETRY -> detail.ifBlank { context.getString(R.string.island_body_retry_default) }
            StatusKind.TOOL -> context.getString(R.string.island_body_tool, detail.ifBlank { context.getString(R.string.island_body_tool_default) }, elapsedAge(context, primary.ageMs))
            StatusKind.COMPACTION -> context.getString(R.string.island_body_compaction, elapsedAge(context, primary.ageMs))
            StatusKind.CHILDREN -> context.getString(R.string.island_body_children, elapsedAge(context, primary.ageMs))
            StatusKind.QUEUED -> context.getString(R.string.island_body_queued, detail.ifBlank { "1" })
            StatusKind.BACKGROUND -> context.getString(R.string.island_body_background, detail.ifBlank { "1" }, elapsedAge(context, primary.ageMs))
            else -> if (detail.contains('/')) {
                context.getString(R.string.island_body_goal, detail)
            } else if (model.runningCount >= 2) {
                context.getString(R.string.island_body_running_slowest, primary.label, durationAge(context, primary.ageMs))
            } else {
                context.getString(R.string.island_body_model, durationAge(context, primary.ageMs))
            }
        }
    }

    private fun doneBody(context: Context, model: IslandModel): String {
        val primary = model.primary ?: return context.getString(R.string.island_body_done_n, model.doneCount)
        return when (primary.kind) {
            StatusKind.STOPPED -> context.getString(R.string.island_body_stopped)
            StatusKind.BLOCKED -> primary.summary.ifBlank { context.getString(R.string.island_body_blocked) }
            StatusKind.LIMIT -> context.getString(R.string.island_body_limit)
            StatusKind.INTERRUPTED -> context.getString(R.string.island_body_interrupted)
            StatusKind.FORKED -> context.getString(R.string.island_body_forked)
            else -> context.getString(R.string.island_body_done, durationAge(context, primary.ageMs))
        }
    }

    fun expanded(context: Context, model: IslandModel, now: Long = System.currentTimeMillis()): String {
        if (model.rows.size <= 1 && model.moreCount == 0 && (model.overall == Overall.AWAITING || model.overall == Overall.RUNNING)) {
            return ""
        }
        val lines = mutableListOf<String>()
        for (row in model.rows) {
            val marker = if (row.primary) "●" else "○"
            val period = when (row.kind) {
                StatusKind.MODEL, StatusKind.TOOL, StatusKind.CHILDREN, StatusKind.BACKGROUND -> durationAge(context, row.ageMs)
                else -> elapsedAge(context, row.ageMs)
            }
            lines += marker + " " + kindWord(context, row.kind) + " · " + row.label + "    " + period
        }
        if (model.moreCount > 0) {
            lines += context.getString(R.string.island_l3_more, model.moreCount) + " · " + context.getString(R.string.island_l3_open)
        }
        return lines.joinToString("\n")
    }

    fun publicTitle(context: Context, model: IslandModel): String = if (model.demo) {
        context.getString(R.string.island_public_preview)
    } else when {
        model.link == Link.OFFLINE -> context.getString(R.string.island_public_offline)
        model.overall == Overall.AWAITING -> context.getString(R.string.island_public_awaiting)
        model.overall == Overall.ERROR -> context.getString(R.string.island_public_error)
        model.overall == Overall.RUNNING -> context.getString(R.string.island_public_running)
        model.overall == Overall.DONE -> context.getString(R.string.island_public_done)
        else -> context.getString(R.string.service_title)
    }

    fun publicBody(context: Context, model: IslandModel): String = if (model.demo) {
        context.getString(R.string.island_body_preview)
    } else when (model.overall) {
        Overall.AWAITING -> context.getString(R.string.island_title_awaiting_n, model.awaitingCount)
        Overall.ERROR -> context.getString(R.string.island_title_error_n, model.errorCount)
        Overall.RUNNING -> context.getString(R.string.island_title_running_many, model.runningCount)
        Overall.DONE -> context.getString(R.string.island_body_done_n, model.doneCount)
        Overall.UNKNOWN -> context.getString(R.string.island_chip_unknown)
        else -> context.getString(R.string.service_text)
    }

    fun kindWord(context: Context, kind: StatusKind): String = when (kind) {
        StatusKind.APPROVAL -> context.getString(R.string.island_l3_waiting_approval)
        StatusKind.PLAN -> context.getString(R.string.island_l3_waiting_plan)
        StatusKind.QUESTION -> context.getString(R.string.island_l3_waiting_question)
        StatusKind.CHILD_WAIT -> context.getString(R.string.island_l3_child_wait)
        StatusKind.RETRY -> context.getString(R.string.island_l3_retry)
        StatusKind.TOOL -> context.getString(R.string.island_l3_tool)
        StatusKind.COMPACTION -> context.getString(R.string.island_l3_compaction)
        StatusKind.CHILDREN -> context.getString(R.string.island_l3_children)
        StatusKind.QUEUED -> context.getString(R.string.island_l3_queued)
        StatusKind.BACKGROUND -> context.getString(R.string.island_l3_background)
        StatusKind.MODEL -> context.getString(R.string.island_l3_running)
        StatusKind.DONE -> context.getString(R.string.island_l3_done)
        StatusKind.STOPPED -> context.getString(R.string.island_l3_stopped)
        StatusKind.BLOCKED -> context.getString(R.string.island_l3_blocked)
        StatusKind.LIMIT -> context.getString(R.string.island_l3_limit)
        StatusKind.INTERRUPTED -> context.getString(R.string.island_l3_interrupted)
        StatusKind.FORKED -> context.getString(R.string.island_l3_forked)
        StatusKind.ERROR -> context.getString(R.string.island_l3_error)
        StatusKind.UNKNOWN -> context.getString(R.string.island_l3_unknown)
    }

    fun elapsedAge(context: Context, ageMs: Long): String {
        val seconds = (ageMs.coerceAtLeast(0L)) / 1000
        return when {
            seconds < 60 -> context.getString(R.string.island_time_just_now)
            seconds < 3600 -> context.getString(R.string.island_time_minutes, seconds / 60)
            else -> context.getString(R.string.island_time_hours, seconds / 3600, (seconds % 3600) / 60)
        }
    }

    fun durationAge(context: Context, ageMs: Long): String {
        val seconds = (ageMs.coerceAtLeast(0L)) / 1000
        return if (seconds < 3600) {
            "%02d:%02d".format(seconds / 60, seconds % 60)
        } else {
            context.getString(R.string.island_time_hours, seconds / 3600, (seconds % 3600) / 60)
        }
    }

    fun elapsed(context: Context, sinceMs: Long, now: Long): String = elapsedAge(context, now - sinceMs)

    fun duration(context: Context, sinceMs: Long, now: Long): String = durationAge(context, now - sinceMs)

    fun clock(epochMs: Long): String {
        if (epochMs <= 0L) return "--:--"
        val calendar = Calendar.getInstance()
        calendar.timeInMillis = epochMs
        return "%02d:%02d".format(calendar.get(Calendar.HOUR_OF_DAY), calendar.get(Calendar.MINUTE))
    }

    private fun limit(text: String, limit: Int): String =
        if (text.length > limit) text.take(limit - 1) + "…" else text
}
