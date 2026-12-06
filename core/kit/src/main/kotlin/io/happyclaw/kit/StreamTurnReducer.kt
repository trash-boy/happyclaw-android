package io.happyclaw.kit

/** Pure port of shared/stream-steps.ts through the Apple reducer. All times are milliseconds. */
class StreamTurnReducer {
    var partialText = ""
        private set

    private val mutableSteps = mutableListOf<StreamingStep>()
    val steps: List<StreamingStep>
        get() = mutableSteps.toList()

    var statusText: String? = null
        private set

    var isStreaming = false
        private set

    var runStartedAt: Double? = null
        private set

    var awaitingModel = false
        private set

    private var counter = 0

    fun reset() {
        partialText = ""
        mutableSteps.clear()
        statusText = null
        isStreaming = false
        runStartedAt = null
        awaitingModel = false
        counter = 0
    }

    fun start(startedAt: Double = System.currentTimeMillis().toDouble()) {
        isStreaming = true
        if (runStartedAt == null) runStartedAt = startedAt
    }

    val isThinkingActive
        get() = mutableSteps.any { it.kind == StepKind.thinking && it.status == StepStatus.running }

    val activeToolSteps
        get() = mutableSteps.filter { it.kind == StepKind.tool && it.status == StepStatus.running }

    val combinedThinkingText
        get() =
            mutableSteps
                .filter { it.kind == StepKind.thinking }
                .mapNotNull { it.text?.trim()?.takeIf(String::isNotEmpty) }
                .joinToString("\n\n")

    val latestThinkingTitle
        get() =
            mutableSteps
                .lastOrNull { it.kind == StepKind.thinking && !it.title.isNullOrEmpty() }
                ?.title

    val totalThinkingDurationMs
        get() =
            mutableSteps
                .filter { it.kind == StepKind.thinking }
                .sumOf { it.durationMs ?: 0 }
                .takeIf { it > 0 }

    val phaseLabel: String
        get() {
            statusText
                ?.takeIf { it.isNotEmpty() }
                ?.let {
                    if (it == "compacting") return "压缩上下文中"
                    if (it != "idle") return it
                }
            if (isThinkingActive) return "思考中"
            activeToolSteps.lastOrNull()?.let {
                return it.skillName?.takeIf(String::isNotEmpty)?.let { s -> "使用技能 $s" }
                    ?: it.toolName?.takeIf(String::isNotEmpty)?.let { n -> "调用 $n" }
                    ?: "调用工具中"
            }
            if (partialText.isNotEmpty()) return "回复中"
            return if (awaitingModel) "等待模型响应" else "思考中"
        }

    private fun nextId(prefix: String) = "$prefix-${++counter}"

    private fun thinkingIndex() =
        mutableSteps.indexOfLast { it.kind == StepKind.thinking && it.status == StepStatus.running }

    private fun update(index: Int, block: (StreamingStep) -> StreamingStep) {
        if (index >= 0) mutableSteps[index] = block(mutableSteps[index])
    }

    private fun closeThinking(now: Double, duration: Int? = null) =
        update(thinkingIndex()) {
            it.copy(
                status = StepStatus.done,
                endedAt = now,
                durationMs = duration ?: maxOf(0, (now - it.at).toInt()),
            )
        }

    fun apply(event: StreamEventPayload, nowMs: Double = System.currentTimeMillis().toDouble()) {
        if (
            (event.isNested == true || !event.parentToolUseId.isNullOrEmpty()) &&
                event.eventType in
                    setOf(
                        "text_delta",
                        "thinking_start",
                        "thinking_delta",
                        "thinking_end",
                        "commentary",
                        "tool_use_start",
                        "tool_progress",
                        "tool_use_end",
                        "tool_result",
                    )
        )
            return
        if (event.eventType == "status" && event.statusText == "idle") {
            statusText = null
            awaitingModel = false
            return
        }
        start(nowMs)
        when (event.eventType) {
            "text_delta" ->
                event.text?.takeIf(String::isNotEmpty)?.let {
                    awaitingModel = false
                    closeThinking(nowMs)
                    partialText += it
                }
            "commentary" ->
                event.text?.takeIf(String::isNotEmpty)?.let {
                    awaitingModel = false
                    closeThinking(nowMs)
                    mutableSteps.add(
                        StreamingStep(
                            id = nextId("commentary"),
                            kind = StepKind.text,
                            at = nowMs,
                            endedAt = nowMs,
                            status = StepStatus.done,
                            text = it,
                            commentary = true,
                            progress = event.progress,
                        )
                    )
                }
            "thinking_start" -> {
                awaitingModel = false
                if (thinkingIndex() < 0)
                    mutableSteps.add(
                        StreamingStep(
                            id = nextId("thinking"),
                            kind = StepKind.thinking,
                            at = nowMs,
                            text = "",
                        )
                    )
            }
            "thinking_delta" ->
                event.text?.takeIf(String::isNotEmpty)?.let { delta ->
                    awaitingModel = false
                    val index = thinkingIndex()
                    if (index >= 0)
                        update(index) {
                            val text = it.text.orEmpty() + delta
                            it.copy(text = text, title = extractThinkingTitle(text))
                        }
                    else
                        mutableSteps.add(
                            StreamingStep(
                                id = nextId("thinking"),
                                kind = StepKind.thinking,
                                at = nowMs,
                                text = delta,
                                title = extractThinkingTitle(delta),
                            )
                        )
                }
            "thinking_end" -> closeThinking(nowMs, event.thinkingDurationMs)
            "tool_use_start" -> {
                awaitingModel = false
                closeThinking(nowMs)
                val id = event.toolUseId ?: nextId("tool")
                val index =
                    mutableSteps.indexOfLast { it.kind == StepKind.tool && it.toolUseId == id }
                if (index >= 0)
                    update(index) {
                        it.copy(
                            summary = event.toolInputSummary ?: it.summary,
                            skillName = event.skillName ?: it.skillName,
                            questions =
                                event.questions?.takeIf { q -> q.isNotEmpty() } ?: it.questions,
                        )
                    }
                else
                    mutableSteps.add(
                        StreamingStep(
                            id = id,
                            kind = StepKind.tool,
                            at = nowMs,
                            toolUseId = id,
                            toolName = event.toolName ?: "Tool",
                            skillName = event.skillName,
                            summary = event.toolInputSummary,
                            questions = event.questions,
                        )
                    )
            }
            "tool_progress" ->
                if (event.toolUseId != null)
                    update(
                        mutableSteps.indexOfLast {
                            it.kind == StepKind.tool && it.toolUseId == event.toolUseId
                        }
                    ) {
                        it.copy(
                            summary =
                                event.toolInputSummary?.takeIf(String::isNotEmpty) ?: it.summary
                        )
                    }
            "tool_use_end",
            "tool_result" -> {
                val exact =
                    event.toolUseId?.let { id ->
                        mutableSteps.indexOfLast { it.kind == StepKind.tool && it.toolUseId == id }
                    } ?: -1
                val index =
                    if (exact >= 0) exact
                    else
                        mutableSteps.indexOfLast {
                            it.kind == StepKind.tool && it.status == StepStatus.running
                        }
                update(index) {
                    it.copy(
                        endedAt = nowMs,
                        status = if (event.isError == true) StepStatus.error else StepStatus.done,
                        resultPreview =
                            event.toolResultPreview?.takeIf(String::isNotEmpty) ?: it.resultPreview,
                    )
                }
            }
            "task_start" -> {
                closeThinking(nowMs)
                val id = event.taskId ?: nextId("task")
                mutableSteps.add(
                    StreamingStep(
                        id = id,
                        kind = StepKind.task,
                        at = nowMs,
                        title = event.taskDescription ?: event.summary ?: "子任务",
                        summary = event.summary,
                        taskId = id,
                    )
                )
            }
            "task_progress",
            "task_updated",
            "task_notification" ->
                if (event.taskId != null)
                    update(
                        mutableSteps.indexOfLast {
                            it.kind == StepKind.task && it.taskId == event.taskId
                        }
                    ) {
                        val next =
                            it.copy(
                                summary = event.summary?.takeIf(String::isNotEmpty) ?: it.summary
                            )
                        if (event.eventType == "task_notification")
                            next.copy(
                                endedAt = nowMs,
                                status =
                                    if (event.taskStatus in setOf("failed", "stopped"))
                                        StepStatus.error
                                    else StepStatus.done,
                            )
                        else next
                    }
            "status" -> statusText = event.statusText ?: event.text
        }
    }

    fun applySnapshot(
        snapshot: StreamSnapshotPayload,
        startedAt: Double? = null,
        nowMs: Double = System.currentTimeMillis().toDouble(),
    ) {
        isStreaming = true
        awaitingModel = snapshot.awaitingModel
        statusText = snapshot.systemStatus
        runStartedAt =
            if (startedAt != null) minOf(runStartedAt ?: startedAt, startedAt)
            else runStartedAt ?: snapshot.thinkingStartedAt?.takeIf { it > 0 } ?: nowMs
        if (snapshot.partialText.isNotEmpty() && snapshot.partialText.length >= partialText.length)
            partialText = snapshot.partialText
        if (snapshot.thinkingText.isNotBlank() || snapshot.isThinking) {
            val status = if (snapshot.isThinking) StepStatus.running else StepStatus.done
            val index = mutableSteps.indexOfLast { it.kind == StepKind.thinking }
            if (index >= 0)
                update(index) {
                    val replace = snapshot.thinkingText.length >= it.text.orEmpty().length
                    it.copy(
                        text = if (replace) snapshot.thinkingText else it.text,
                        title =
                            if (replace) extractThinkingTitle(snapshot.thinkingText) else it.title,
                        status = status,
                        durationMs = snapshot.thinkingDurationMs ?: it.durationMs,
                        endedAt = if (status == StepStatus.done) it.endedAt ?: nowMs else it.endedAt,
                    )
                }
            else
                mutableSteps.add(
                    0,
                    StreamingStep(
                        id = nextId("thinking"),
                        kind = StepKind.thinking,
                        at = snapshot.thinkingStartedAt ?: nowMs,
                        endedAt = if (status == StepStatus.done) nowMs else null,
                        status = status,
                        text = snapshot.thinkingText,
                        title = extractThinkingTitle(snapshot.thinkingText),
                        durationMs = snapshot.thinkingDurationMs,
                    ),
                )
        }
        snapshot.activeTools
            .filterNot { it.isNested }
            .forEach { tool ->
                val index =
                    mutableSteps.indexOfLast {
                        it.kind == StepKind.tool && it.toolUseId == tool.toolUseId
                    }
                if (index >= 0)
                    update(index) {
                        it.copy(
                            status = StepStatus.running,
                            summary =
                                tool.toolInputSummary?.takeIf(String::isNotEmpty) ?: it.summary,
                        )
                    }
                else
                    mutableSteps.add(
                        StreamingStep(
                            id = tool.toolUseId,
                            kind = StepKind.tool,
                            at = nowMs,
                            toolUseId = tool.toolUseId,
                            toolName = tool.toolName,
                            skillName = tool.skillName,
                            summary = tool.toolInputSummary,
                        )
                    )
            }
        snapshot.progress.map(String::trim).filter(String::isNotEmpty).forEach { text ->
            if (mutableSteps.none { it.kind == StepKind.text && it.text == text })
                mutableSteps.add(
                    StreamingStep(
                        id = nextId("progress"),
                        kind = StepKind.text,
                        at = nowMs,
                        endedAt = nowMs,
                        status = StepStatus.done,
                        text = text,
                        commentary = true,
                        progress = true,
                    )
                )
        }
    }

    fun finish(nowMs: Double = System.currentTimeMillis().toDouble()) {
        mutableSteps.indices.forEach { index ->
            update(index) {
                if (it.status == StepStatus.running)
                    it.copy(
                        status = StepStatus.done,
                        endedAt = nowMs,
                        durationMs =
                            if (it.kind == StepKind.thinking)
                                it.durationMs ?: maxOf(0, (nowMs - it.at).toInt())
                            else it.durationMs,
                    )
                else it
            }
        }
        statusText = null
        awaitingModel = false
        isStreaming = false
    }

    companion object {
        fun extractThinkingTitle(text: String): String? =
            text
                .lineSequence()
                .map { it.trim().replace("**", "").replace("#", "").trim() }
                .firstOrNull(String::isNotEmpty)
                ?.let { if (it.length > 60) it.take(59) + "…" else it }
    }
}
