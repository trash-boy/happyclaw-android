package io.happyclaw.domain

import io.happyclaw.kit.AutomationItem
import io.happyclaw.kit.AutomationRunRecord
import io.happyclaw.kit.ChatMessage
import io.happyclaw.kit.WorkItem
import io.happyclaw.kit.plainTextPreview
import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit

data class CarBriefingItem(val title: String, val speech: String)

data class BriefingInboxItem(
    val kind: Kind,
    val title: String?,
    val detail: String,
    val workId: String? = null,
    val businessId: String? = null,
) {
    enum class Kind { Question, Approval, Failure }
}

/** A stable playlist for one trip. Failures belong to the unread inbox, never the digest. */
class CarCommuteBriefingBuilder(
    private val clock: Clock = Clock.systemDefaultZone(),
    private val zoneId: ZoneId = clock.zone,
) {
    private data class Report(val task: String, val title: String, val text: String, val time: Instant)
    private enum class Kind { Report, Question, Approval, Failure, Work }

    fun build(
        automations: List<AutomationItem> = emptyList(),
        runs: Map<String, List<AutomationRunRecord>> = emptyMap(),
        messages: Iterable<ChatMessage> = emptyList(),
        inbox: List<BriefingInboxItem> = emptyList(),
        workItems: List<WorkItem> = emptyList(),
    ): List<CarBriefingItem> = buildList {
        val now = clock.instant()
        val today = now.atZone(zoneId).toLocalDate()
        // Only yesterday can serve as a fallback, never more than 36 elapsed hours (including DST).
        val cutoff = maxOf(today.minusDays(1).atStartOfDay(zoneId).toInstant(), now.minus(36, ChronoUnit.HOURS))
        val spoken = mutableSetOf<Pair<Kind, String>>()
        val anonymous = mutableSetOf<Triple<Kind, String, String>>()
        fun addItem(kind: Kind, id: String?, intro: String, name: String?, summary: String): Boolean {
            val title = clean(name, 40)
            val detail = summary.takeUnless { it == title }.orEmpty()
            if (title.isEmpty() && detail.isEmpty()) return false
            if (id.isNullOrBlank()) {
                if (!anonymous.add(Triple(kind, title, detail))) return false
            } else if (!spoken.add(kind to id)) return false
            val body = listOf(title, detail).filter { it.isNotEmpty() }.joinToString("") {
                if (it.last() in "。！？!?…") it else "$it。"
            }
            return add(CarBriefingItem(title.ifEmpty { clean(detail, 40) }, "$intro，$body"))
        }

        val names = automations.associate { it.id to it.name }
        val reports = mutableListOf<Report>()
        val knownRuns = mutableMapOf<String, MutableSet<String>>()
        for ((task, name) in names) {
            for (run in runs[task].orEmpty()) {
                val timestamp = time(run.finishedAt?.takeIf { it.isNotBlank() } ?: run.startedAt)
                val excluded = run.silenced || run.isFailure || run.status in setOf("running", "queued", "cancelled", "canceled") ||
                    timestamp !in cutoff..now
                if (!excluded && run.summary.isNullOrBlank()) continue // Allow the timeline to supply the text.
                if (run.id.isNotBlank()) knownRuns.getOrPut(run.id) { mutableSetOf() }.add(task)
                if (!excluded) reports += Report(task, name, run.summary.orEmpty(), timestamp)
            }
        }
        // Older servers expose scheduled results only in the session timeline. Never read prompts.
        for (message in messages) {
            if (message.sourceKind != "scheduled_task_result" || message.isHiddenFollowUpInTimeline) continue
            val origin = message.automation
            val taskId = origin?.id?.takeIf { it.isNotBlank() }
            val runId = message.automationRunId?.takeIf { it.isNotBlank() } ?: origin?.runId?.takeIf { it.isNotBlank() }
            val owners = runId?.let { knownRuns[it] }
            if (owners != null && (taskId == null || taskId in owners)) continue
            // Delayed release changes displayTimestamp, not when the report was produced.
            val timestamp = time(message.timestamp)
            if (timestamp !in cutoff..now) continue
            val task = taskId ?: runId ?: message.id
            val title = names[task] ?: origin?.name.orEmpty().ifBlank { "定时任务" }
            reports += Report(task, title, message.content, timestamp)
        }
        for (report in reports.sortedWith(compareByDescending<Report> { it.time }.thenBy { it.task })) {
            if ((Kind.Report to report.task) in spoken) continue
            val summary = clean(report.text, 140)
            if (summary.isEmpty()) continue
            val date = report.time.atZone(zoneId).toLocalDate()
            val intro = if (date == today) "最新简报" else "${date.year}年${date.monthValue}月${date.dayOfMonth}日简报"
            addItem(Kind.Report, report.task, intro, report.title, summary)
        }

        val coveredWork = mutableSetOf<String>()
        for (item in inbox.sortedBy { it.kind }) {
            val (kind, intro) = when (item.kind) {
                BriefingInboxItem.Kind.Question -> Kind.Question to "请您回答"
                BriefingInboxItem.Kind.Approval -> Kind.Approval to "请您确认"
                BriefingInboxItem.Kind.Failure -> Kind.Failure to "定时任务失败"
            }
            val workId = item.workId?.takeIf { it.isNotBlank() }
            val id = item.businessId?.takeIf { it.isNotBlank() } ?: workId
            if (addItem(kind, id, intro, item.title, clean(item.detail, 140)) && workId != null) {
                coveredWork += workId
            }
        }
        for (work in workItems.sortedByDescending { time(it.updatedAt) }) {
            if (work.id.isNotBlank() && !coveredWork.add(work.id)) continue
            if (work.isEnded || work.stage == "ended") continue
            val intro = when {
                work.needsApproval || work.stage == "answer" -> "待您确认"
                (work.stage ?: work.status) in setOf("running", "open", "in_progress", "working") -> "进行中的工作"
                else -> continue
            }
            addItem(Kind.Work, work.id, intro, work.title, clean(work.attention?.takeIf { it.isNotBlank() } ?: work.summary, 140))
        }
    }

    // Older Android versions only accept UTC in Instant.parse.
    private fun time(value: String?): Instant = try {
        if (value == null) Instant.MIN else OffsetDateTime.parse(value).toInstant()
    } catch (_: DateTimeParseException) {
        Instant.MIN
    }

    private val urls = Regex("""(?i)(?:https?://|www\.)[^\s，。！？；、）<>]+""")
    private val prefixes = Regex("""(?m)^\s*(?:>\s*)*(?:[-+*]|\d+[.)])\s+""")
    private val markup = Regex("""[>#*~_`|\[\]<>]+""")
    private val whitespace = Regex("""\s+""")
    private val beforePunctuation = Regex(""" (?=[，。！？；、])""")

    internal fun clean(raw: String?, limit: Int): String {
        if (limit <= 0 || raw.isNullOrBlank()) return ""
        val plain = plainTextPreview(raw, omitCodeBlocks = true).replace(urls, " ")
            .replace(prefixes, "").replace(markup, "").replace(whitespace, " ").replace(beforePunctuation, "")
            .trim().trimEnd('。', '.')
        if (plain.length <= limit) return plain
        val end = if (plain[limit - 1].isHighSurrogate()) limit - 1 else limit
        return plain.take(end).trimEnd() + "…"
    }
}
