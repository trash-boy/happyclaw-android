package io.happyclaw.android

import io.happyclaw.kit.*

/** Protocol boundary shared by the four workflow tabs and JVM fakes. */
interface WorkflowService {
    fun markdownCacheNamespace(): String = "offline"
    suspend fun markdownAsset(asset: MarkdownAsset): ByteArray = error("Unsupported")
    suspend fun hydrate(ws: String, sid: String): SessionHydrationPayload? = null
    suspend fun sessions(ws: String): List<SessionInfo> = emptyList()
    suspend fun messages(ws: String, sid: String, before: String?, beforeSequence: Long? = null): HappyClawApiClient.MessagesPage = HappyClawApiClient.MessagesPage(emptyList(), false)
    suspend fun send(ws: String, sid: String, text: String, images: List<OutgoingImageAttachment>, mode: FollowUpMode, clientId: String): MessageCreateResponse = error("Unsupported")
    suspend fun stop(ws: String, sid: String) { error("Unsupported") }
    suspend fun followUps(key: String): List<QueuedFollowUp> = emptyList()
    suspend fun followUp(key: String, id: String, action: FollowUpQueueAction, run: String?, content: String?): FollowUpActionResponse = error("Unsupported")
    suspend fun trace(key: String, turn: String): TurnTraceData = error("Unsupported")
    suspend fun context(ws: String, sid: String): ContextUsage? = null
    suspend fun model(ws: String, sid: String): SessionModelSelectionState? = null
    suspend fun setModel(ws: String, sid: String, config: String?, model: String?, effort: String?): SessionModelSelectionState = error("Unsupported")
    suspend fun files(ws: String, sid: String, path: String): List<WorkspaceFileEntry> = emptyList()
    suspend fun upload(ws: String, name: String, data: ByteArray, mime: String, path: String, sid: String): List<UploadedFileResult> = error("Unsupported")
    suspend fun original(key: String, id: String, index: Int): ByteArray = error("Unsupported")
    suspend fun pinWorkspace(ws: String, pinned: Boolean): String? = error("Unsupported")
    suspend fun pinSession(ws: String, sid: String, pinned: Boolean): String? = error("Unsupported")
    suspend fun renameSession(ws: String, sid: String, name: String) { error("Unsupported") }
    suspend fun createSession(ws: String, name: String): SessionInfo = error("Unsupported")
    suspend fun workItems(): List<WorkItem> = emptyList()
    suspend fun skills(): List<SkillItem> = emptyList()
    suspend fun toggleAutomation(id: String, active: Boolean): AutomationItem? = error("Unsupported")
    suspend fun runAutomation(id: String) { error("Unsupported") }
    suspend fun saveAutomation(item: AutomationItem, create: Boolean): AutomationItem = error("Unsupported")
    suspend fun deleteAutomation(id: String) { error("Unsupported") }
    suspend fun audioTranscribeStatus(): AudioTranscribeStatus? = null
    suspend fun transcribeAudio(
        audioBytes: ByteArray,
        fileName: String = "dictation.wav",
        mimeType: String = "audio/wav",
        language: String? = null,
    ): AudioTranscribeResponse = error("Unsupported")
}

class ApiWorkflowService(private val api: HappyClawApiClient) : WorkflowService {
    override fun markdownCacheNamespace() = api.markdownCacheNamespace()
    override suspend fun markdownAsset(asset: MarkdownAsset) = api.fetchMarkdownAsset(asset)
    override suspend fun hydrate(ws: String, sid: String) = api.fetchSessionHydration(ws, sid)
    override suspend fun sessions(ws: String) = api.fetchSessions(ws)
    override suspend fun messages(ws: String, sid: String, before: String?, beforeSequence: Long?) = api.fetchMessagesPage(ws, sid, before = before, beforeSequence = beforeSequence)
    override suspend fun send(ws: String, sid: String, text: String, images: List<OutgoingImageAttachment>, mode: FollowUpMode, clientId: String) = api.sendMessage(ws, sid, text, images, mode, clientId)
    override suspend fun stop(ws: String, sid: String) = api.stopSession(ws, sid)
    override suspend fun followUps(key: String) = api.fetchFollowUps(key)
    override suspend fun followUp(key: String, id: String, action: FollowUpQueueAction, run: String?, content: String?) = api.actOnFollowUp(key, id, action, run, content)
    override suspend fun trace(key: String, turn: String) = api.fetchTurnTrace(key, turn)
    override suspend fun context(ws: String, sid: String) = api.fetchContextUsage(ws, sid)
    override suspend fun model(ws: String, sid: String) = api.fetchModelSelection(ws, sid)
    override suspend fun setModel(ws: String, sid: String, config: String?, model: String?, effort: String?) = api.updateModelSelection(ws, sid, config, model, effort)
    override suspend fun files(ws: String, sid: String, path: String) = api.fetchFiles(ws, sid, path)
    override suspend fun upload(ws: String, name: String, data: ByteArray, mime: String, path: String, sid: String) = api.uploadWorkspaceFile(ws, name, data, mime, path, sid)
    override suspend fun original(key: String, id: String, index: Int) = api.fetchOriginalAttachment(key, id, index)
    override suspend fun pinWorkspace(ws: String, pinned: Boolean) = api.setWorkspacePinned(ws, pinned)
    override suspend fun pinSession(ws: String, sid: String, pinned: Boolean) = api.setSessionPinned(ws, sid, pinned)
    override suspend fun renameSession(ws: String, sid: String, name: String) = api.renameSession(ws, sid, name)
    override suspend fun createSession(ws: String, name: String) = api.createSession(ws, name)
    override suspend fun workItems() = api.fetchWorkItems()
    override suspend fun skills() = api.fetchSkills()
    override suspend fun toggleAutomation(id: String, active: Boolean): AutomationItem? {
        if (active) api.resumeAutomation(id) else api.pauseAutomation(id)
        // Pause/resume increments revision; use the authoritative item before allowing edits.
        return api.fetchAutomations().find { it.id == id }
    }
    override suspend fun runAutomation(id: String) = api.runAutomationNow(id)
    override suspend fun saveAutomation(item: AutomationItem, create: Boolean) = api.saveWorkflowAutomation(item, create)
    override suspend fun deleteAutomation(id: String) = api.deleteWorkflowAutomation(id)
    override suspend fun audioTranscribeStatus() = api.fetchAudioTranscribeStatus()
    override suspend fun transcribeAudio(
        audioBytes: ByteArray,
        fileName: String,
        mimeType: String,
        language: String?,
    ) = api.transcribeAudio(audioBytes, fileName, mimeType, language = language)
}
