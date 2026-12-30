package io.happyclaw.android

import io.happyclaw.kit.*
import org.junit.Assert.*
import org.junit.Test

class PlatformInboxTest {
    private val key = "web:w#agent:s"
    private val question = StreamingStep("q", StepKind.tool, toolName = "AskUserQuestion", questions = listOf(StepQuestion("Which?", options = listOf("A", "B"))))
    private fun message(id: String, assistant: Boolean) = ChatMessage(id, key, "u", "Name", id, "2026-12-06", assistant)
    @Test fun settledQuestionsIgnoreHiddenFollowupsAndNextUserMessageAnswers() {
        val assistant = message("a", true).copy(turnId = "t")
        val traces = mapOf("$key:t" to TurnTraceData("t", steps = listOf(question)))
        assertEquals("Which?", unansweredQuestion(listOf(assistant), traces, key))
        assertNull(unansweredQuestion(listOf(assistant, message("user", false)), traces, key))
    }
    @Test fun inboxDeduplicatesQuestionsOrdersApprovalFailureRunningAndDropsReadFailures() {
        val work = WorkItem("w", "Approve", "waiting_human", workspaceJid = "web:w", agentId = "s", stage = "approval")
        val state = AppState(data = StateSnapshot(sessionsByWorkspace = mapOf("web:w" to listOf(SessionInfo("s", "Session"))), automations = listOf(AutomationItem("a", "Automation"))), workflow = WorkflowState(chats = mapOf(key to ChatSessionState(streaming = true, steps = listOf(question.copy(status = StepStatus.running)))), workItems = listOf(work)), platform = PlatformState(runs = mapOf("a" to listOf(AutomationRunRecord("r", "failed", failure = "Oops"), AutomationRunRecord("read", "failed", readAt = "now")))))
        val items = state.inboxItems(); assertEquals(listOf(InboxKind.question, InboxKind.approval, InboxKind.failure), items.map { it.kind }); assertEquals("Which?", items.first().title)
        val ended = state.copy(workflow = state.workflow.copy(chats = emptyMap(), workItems = listOf(work.copy(status = "ended"))))
        assertEquals(listOf(InboxKind.failure), ended.inboxItems().map { it.kind })
    }
    @Test fun activeSnapshotIdleOverridesStaleSessionStatus() {
        val state = AppState(data = StateSnapshot(sessionsByWorkspace = mapOf("web:w" to listOf(SessionInfo("s", "Session", status = "running")))))
        assertEquals(InboxKind.running, state.inboxItems().single().kind)
        assertTrue(state.copy(workflow = WorkflowState(runnerStates = mapOf(key to "idle"))).inboxItems().isEmpty())
    }
}
