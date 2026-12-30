package io.happyclaw.android

import io.happyclaw.domain.AppTab
import io.happyclaw.domain.CarSessionHandoff
import io.happyclaw.domain.CarSessionHandoffDetector
import io.happyclaw.domain.HandoffRevision
import io.happyclaw.kit.HappyClawApiError
import io.happyclaw.kit.SessionInfo
import io.happyclaw.kit.rethrowIfCancellation
import java.time.Clock
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

// Bound mobile traffic when recent pages contain only prompts or system notices.
private const val MAX_REPLY_PAGES = 5

/** Main-thread, account-scoped. Only a successful sync can open a new offer window. */
internal class CarHandoffStore(
    private val clock: Clock,
    private val state: () -> AppState,
    private val service: () -> AppService?,
    private val unauthorized: suspend () -> Unit,
) {
    private val detector = CarSessionHandoffDetector(clock)
    private val handled = mutableSetOf<HandoffRevision>()
    private val displayed = mutableMapOf<String, Instant>()
    private val mutableOffer = MutableStateFlow<CarSessionHandoff?>(null)
    val offer = mutableOffer.asStateFlow()
    private var pausedAt: Long? = null
    private var playbackGeneration = 0L
    private var pending = true
    var cycle = 0L
        private set

    fun reset() {
        handled.clear()
        displayed.clear()
        pausedAt = null
        arm()
    }

    private fun arm() {
        cycle++
        playbackGeneration++
        mutableOffer.value = null
        pending = true
    }

    fun invalidatePlayback() {
        playbackGeneration++
    }

    fun pause(elapsedMs: Long) {
        invalidatePlayback()
        pausedAt = elapsedMs
    }

    fun resume(elapsedMs: Long): Boolean {
        val start = pausedAt ?: return false
        pausedAt = null
        if (elapsedMs - start < 5 * 60_000L) return false
        arm()
        return true
    }

    fun synced() {
        if (!pending) {
            if (offer.value?.let { !isCurrent(it) } == true) mutableOffer.value = null
            return
        }
        pending = false
        detect()
    }

    private fun detect() {
        val data = state().data
        mutableOffer.value = detector.detect(data.workspaces, data.sessionsByWorkspace, handled, displayed)
    }

    fun demoSessions(workspace: String, sessions: List<SessionInfo>): List<SessionInfo> = sessions.map {
        if (workspace == "web:ios-redesign" && it.id == "sess-design") {
            it.copy(lastActiveAt = clock.instant().minusSeconds(60).toString())
        } else it
    }

    // A downloaded page (including a page loaded while another tab is open) isn't a view.
    fun viewed(key: String, displayedAt: Instant) {
        val app = state()
        if (pausedAt != null || app.activeKey() != key || app.selectedTab != AppTab.chat) return
        displayed[key] = displayedAt
        val ws = app.data.selectedWorkspaceJid ?: return
        val session = app.data.sessionsByWorkspace[ws]?.find { it.id == app.data.selectedSessionId } ?: return
        if (!CarSessionHandoffDetector.wasDisplayed(session, displayedAt)) return
        val revision = CarSessionHandoffDetector.revision(ws, session) ?: return
        handled += revision
        if (offer.value?.revision == revision) {
            // The auto-selected chat can finish positioning just after workspace discovery.
            detect()
        }
    }

    fun isCurrent(item: CarSessionHandoff): Boolean {
        val revision = item.revision
        if (offer.value != item || !item.recent(clock.instant())) return false
        val data = state().data
        val session = data.sessionsByWorkspace[revision.workspace]?.find { it.id == revision.session } ?: return false
        return data.workspaces.any { it.jid == revision.workspace } &&
            CarSessionHandoffDetector.revision(revision.workspace, session) == revision &&
            CarSessionHandoffDetector.messageTime(session) == item.messageAt
    }

    fun consume(item: CarSessionHandoff): Boolean {
        if (pausedAt != null || !isCurrent(item)) return false
        handled += item.revision
        mutableOffer.value = null
        return true
    }

    /** Read-only history lookup. Never select a chat, touch its draft, or speak a preview/prompt. */
    suspend fun reply(item: CarSessionHandoff): String? {
        val revision = item.revision
        val generation = ++playbackGeneration
        val origin = state().activeKey()
        val tab = state().selectedTab
        suspend fun checkCurrent() {
            currentCoroutineContext().ensureActive()
            if (generation != playbackGeneration || pausedAt != null || state().activeKey() != origin ||
                state().selectedTab != tab || !isCurrent(item)) throw CancellationException("Handoff changed")
        }
        checkCurrent()
        if (state().isDemo) return CarSessionHandoffDetector.latestReply(
            state().workflow.chats[revision.key]?.messages.orEmpty(),
        )?.let(CarSessionHandoffDetector::speechText)
        val api = service() ?: return null
        var before: String? = null
        var sequence: Long? = null
        try {
            for (pageNumber in 1..MAX_REPLY_PAGES) {
                val page = api.messages(revision.workspace, revision.session, before, sequence)
                checkCurrent()
                // Legacy pages can use the workspace JID. Never speak a row explicitly
                // addressed to a different conversation, even on a malformed page.
                val reply = CarSessionHandoffDetector.latestReply(page.messages.filter {
                    it.chatJid == revision.key || it.chatJid == revision.workspace
                })
                if (reply != null) return CarSessionHandoffDetector.speechText(reply)
                if (!page.hasMore || page.messages.isEmpty()) return null
                val oldest = page.messages.first().timestamp
                val next = page.messages.mapNotNull { it.ingestSequence }.minOrNull()
                if (next != null && sequence != null && next >= sequence || next == null && before != null && oldest >= before) return null
                before = oldest
                sequence = next
            }
            return null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            checkCurrent()
            if (e is HappyClawApiError.Unauthorized) unauthorized()
            throw e
        }
    }
}
