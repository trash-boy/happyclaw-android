package io.happyclaw.android

import org.junit.Assert.*
import org.junit.Test
import io.happyclaw.kit.MarkdownAsset
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers

class MarkdownMediaScopeTest {
    @Test fun bareWorkspaceMessagesUseTheirSelectedFileSessionWithoutCrossingWorkspaces() {
        val state = AppState(data = StateSnapshot(selectedWorkspaceJid = "web:main", selectedSessionId = "wt-1"))
        assertEquals("web:main#agent:wt-1", markdownMessageJid("web:main", state))
        assertEquals("web:main#agent:original", markdownMessageJid("web:main#agent:original", state))
        assertEquals("web:other", markdownMessageJid("web:other", state))
        assertEquals("web:main#agent:wt-1", markdownMessageJid(null, state))
    }
    @Test fun inlineImagesRemainAvailableWithoutServiceInOfflineDemo() = runBlocking {
        val store = WorkflowStore({ null }, { CoroutineScope(Dispatchers.Unconfined) }, { AppState(isDemo = true) }, {}, {})
        assertArrayEquals(byteArrayOf(97), store.markdownAsset(MarkdownAsset.Inline("data:image/png;base64,YQ==")))
    }

}
