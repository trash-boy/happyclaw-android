package io.happyclaw.domain

import io.happyclaw.kit.AutomationItem
import io.happyclaw.kit.AutomationRunRecord
import io.happyclaw.kit.ChatMessage
import io.happyclaw.kit.SpeechSentenceSplitter
import io.happyclaw.kit.WorkItem
import io.happyclaw.kit.plainTextPreview
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException

data class CarBriefingItem(
    val title: String,
    val speech: String,
    val id: String = "item:${title.trim()}:${speech.hashCode()}",
    val categoryLabel: String = "",
    val updatedAt: String? = null,
    val bullets: List<String> = emptyList(),
)

data class BriefingInboxItem(
    val kind: Kind,
    val title: String?,
    val detail: String,
    val workId: String? = null,
) {
    enum class Kind { Question, Approval, Failure }
}

/** A stable playlist for one trip. Failures belong to the unread inbox, never the digest. */
object CarCommuteBriefingBuilder {
    private data class Report(
        val task: String,
        val runId: String,
        val title: String,
        val text: String,
        val timestamp: String?,
        val time: Instant,
    )

    private val WorkItem.needsResponse get() = needsApproval || stage == "answer"

    private val ChatMessage.resolvedRunId: String?
        get() = automationRunId?.takeIf { it.isNotBlank() } ?: automation?.runId

    fun build(
        automations: List<AutomationItem> = emptyList(),
        runs: Map<String, List<AutomationRunRecord>> = emptyMap(),
        messages: Iterable<ChatMessage> = emptyList(),
        inbox: List<BriefingInboxItem> = emptyList(),
        workItems: List<WorkItem> = emptyList(),
        now: Instant? = null,
    ): List<CarBriefingItem> = buildList {
        val cutoff = now?.minusSeconds(24 * 60 * 60)
        val seenIds = mutableSetOf<String>()
        val spokenFull = mutableSetOf<Pair<String, String>>()

        fun addItem(
            id: String,
            intro: String,
            rawName: String?,
            rawDetail: String,
            updatedAt: String? = null,
        ): Boolean {
            val title = clean(rawName, 40)
            val summary = clean(rawDetail, 140)
            val detail = summary.takeUnless { it == title }.orEmpty()
            if (title.isEmpty() && detail.isEmpty()) return false
            if (!seenIds.add(id)) return false
            val fullName = clean(rawName, 10_000)
            val fullDetail = clean(rawDetail, 10_000).takeUnless { it == fullName }.orEmpty()
            if (!spokenFull.add(fullName to fullDetail)) return false
            val body = listOf(title, detail).filter { it.isNotEmpty() }.joinToString("") {
                if (it.last() in "。！？!?…") it else "$it。"
            }
            val bullets = extractBullets(rawDetail.ifBlank { rawName.orEmpty() }, title)
            return add(
                CarBriefingItem(
                    title = title.ifEmpty { clean(detail, 40) },
                    speech = "$intro，$body",
                    id = id,
                    categoryLabel = intro,
                    updatedAt = updatedAt?.takeIf { it.isNotBlank() },
                    bullets = bullets,
                )
            )
        }

        val names = automations.associate { it.id to it.name }
        val reports = mutableListOf<Report>()
        val knownRuns = mutableSetOf<String>()
        for ((task, name) in names) {
            for (run in runs[task].orEmpty()) {
                if (run.silenced || run.isFailure || run.status in setOf("running", "queued", "cancelled", "canceled")) {
                    knownRuns += run.id
                    continue
                }
                val summary = run.summary?.takeIf { it.isNotBlank() } ?: continue
                knownRuns += run.id
                val stamp = run.finishedAt ?: run.startedAt
                reports += Report(task, run.id, name, summary, stamp, time(stamp))
            }
        }
        // Older servers expose scheduled results only in the session timeline. Never read prompts.
        for (message in messages) {
            if (message.sourceKind != "scheduled_task_result" || message.isHiddenFollowUpInTimeline) continue
            if (message.resolvedRunId in knownRuns) continue
            val origin = message.automation
            val task = origin?.id?.takeIf { it.isNotBlank() } ?: origin?.name?.takeIf { it.isNotBlank() } ?: message.chatJid
            val title = names[task] ?: origin?.name.orEmpty().ifBlank { "定时任务" }
            val runId = message.resolvedRunId ?: message.id
            reports += Report(task, runId, title, message.content, message.displayTimestamp, time(message.displayTimestamp))
        }
        val reported = mutableSetOf<String>()
        for (report in reports.sortedWith(compareByDescending<Report> { it.time }.thenBy { it.task })) {
            if (report.task in reported) continue
            if (cutoff != null && report.time != Instant.MIN && report.time.isBefore(cutoff)) continue
            val summary = clean(report.text, 140)
            if (summary.isEmpty()) continue
            reported += report.task
            val stableId = "report:${report.task}:${report.runId.ifBlank { report.timestamp.orEmpty() }}"
            addItem(stableId, "最新简报", report.title, report.text, report.timestamp)
        }

        val coveredWork = mutableSetOf<String>()
        for ((idx, item) in inbox.sortedBy { it.kind }.withIndex()) {
            val intro = when (item.kind) {
                BriefingInboxItem.Kind.Question -> "请您回答"
                BriefingInboxItem.Kind.Approval -> "请您确认"
                BriefingInboxItem.Kind.Failure -> "定时任务失败"
            }
            if (item.workId in coveredWork) continue
            val stableId = item.workId?.takeIf { it.isNotBlank() }?.let { "work:$it" }
                ?: "inbox:${item.kind.name.lowercase()}:${clean(item.title, 80).ifEmpty { idx.toString() }}:${clean(item.detail, 200).hashCode()}"
            if (addItem(stableId, intro, item.title, item.detail) && item.workId != null) {
                coveredWork += item.workId
            }
        }
        for (work in workItems.sortedByDescending { time(it.updatedAt) }.distinctBy { it.id }) {
            if (work.id in coveredWork || work.isEnded || work.stage == "ended") continue
            val updatedInstant = time(work.updatedAt)
            if (!work.needsResponse && cutoff != null && updatedInstant != Instant.MIN && updatedInstant.isBefore(cutoff)) {
                continue
            }
            val intro = when {
                work.needsResponse -> "待您确认"
                (work.stage ?: work.status) in setOf("running", "open", "in_progress", "working") -> "进行中的工作"
                else -> continue
            }
            val rawDetail = (work.attention?.takeIf { it.isNotBlank() } ?: work.summary).orEmpty()
            addItem("work:${work.id}", intro, work.title, rawDetail, work.updatedAt)
        }
    }

    /** Freeze the socket-backed inbox at wake-up. Approval decisions take priority over reports. */
    fun duringRest(
        enteredAt: Long,
        endedAt: Long,
        workItems: List<WorkItem>,
        automations: List<AutomationItem>,
        runs: Map<String, List<AutomationRunRecord>>,
        messages: Iterable<ChatMessage>,
    ): List<CarBriefingItem> {
        val start = Instant.ofEpochMilli(enteredAt)
        val end = Instant.ofEpochMilli(endedAt)
        fun arrived(timestamp: String?) = time(timestamp).let { it > start && it <= end }
        // Resolve the newest state before filtering so a settled approval cannot resurface.
        val pending = workItems.sortedByDescending { time(it.updatedAt) }.distinctBy { it.id }
            .filter { it.needsResponse && arrived(it.updatedAt) }
        val tasks = automations + (runs.keys - automations.map { it.id }.toSet()).map { AutomationItem(it, "定时任务") }
        val outside = mutableSetOf<String>()
        val recent = runs.mapValues { (_, records) ->
            records.distinctBy { it.id }.filter { run ->
                arrived(run.finishedAt ?: run.startedAt).also { if (!it) outside += run.id }
            }
        }
        val failures = tasks.flatMap { task ->
            recent[task.id].orEmpty().filter { it.isFailure && !it.silenced && it.readAt == null }.map {
                BriefingInboxItem(BriefingInboxItem.Kind.Failure, task.name, it.summary ?: it.failure.orEmpty())
            }
        }
        val results = messages.filter { it.sourceKind == "scheduled_task_result" &&
            it.resolvedRunId !in outside && arrived(it.displayTimestamp) }
        return build(workItems = pending) + build(tasks, recent, results, failures)
    }

    private fun extractBullets(raw: String, title: String): List<String> =
        SpeechSentenceSplitter.split(raw, maxLength = 72)
            .map { it.trim().trimEnd('。', '.') }
            .filter { it.isNotEmpty() && it != title }
            .distinct()
            .take(3)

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
