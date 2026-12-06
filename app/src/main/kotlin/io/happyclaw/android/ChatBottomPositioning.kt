package io.happyclaw.android

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import kotlinx.coroutines.flow.collectLatest

/** Keep the cache pinned while the fresh page, pagination header and markdown are measured. */
@Composable
internal fun ChatBottomPositioning(
    sessionKey: String?,
    listState: LazyListState,
    chat: ChatSessionState,
    itemCount: Int,
    initial: Boolean,
    following: Boolean,
    freshPageReady: Boolean,
    onInitialPositioned: () -> Unit,
) {
    val input by rememberUpdatedState(PositioningInput(chat, itemCount, initial, following, freshPageReady))
    val positioned by rememberUpdatedState(onInitialPositioned)
    LaunchedEffect(sessionKey, listState) {
        fun frame(): PositioningFrame {
            val layout = listState.layoutInfo
            return PositioningFrame(input, layout.totalItemsCount, layout.viewportStartOffset,
                layout.viewportEndOffset, layout.visibleItemsInfo.map { ItemGeometry(it.key, it.index, it.offset, it.size) },
                listState.canScrollForward)
        }
        snapshotFlow { frame() }.collectLatest { before ->
            if (!before.input.initial && !before.input.following) return@collectLatest
            if (before.count == 0) return@collectLatest
            if (before.canScrollForward || before.items.lastOrNull()?.key != "conversation-bottom") {
                listState.scrollToItem(before.count - 1)
                return@collectLatest
            }
            if (before.input.initial && before.input.freshPageReady && before.count == before.input.itemCount) {
                // Frame callbacks run before layout. Cross two boundaries so a pending remeasure
                // gets a full frame to change the geometry; collectLatest restarts if it does.
                withFrameNanos { }
                withFrameNanos { }
                if (frame() == before) positioned()
            }
        }
    }
}

private data class PositioningInput(
    val chat: ChatSessionState,
    val itemCount: Int,
    val initial: Boolean,
    val following: Boolean,
    val freshPageReady: Boolean,
)
private data class ItemGeometry(val key: Any, val index: Int, val offset: Int, val size: Int)
private data class PositioningFrame(
    val input: PositioningInput,
    val count: Int,
    val viewportStart: Int,
    val viewportEnd: Int,
    val items: List<ItemGeometry>,
    val canScrollForward: Boolean,
)
