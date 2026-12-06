package io.happyclaw.domain

/** Port of HCChatScrollPolicy (Hermex, MIT). Distances are density-independent pixels. */
object ChatScrollPolicy {
    const val bottomDetectionThreshold = 80f
    const val streamingBottomDetectionThreshold = 150f
    const val followReArmThreshold = 14f
    data class FollowLatch(val isFollowing: Boolean = true, val ignoresCoastingGesture: Boolean = false)
    sealed interface Event {
        data object Reset : Event
        data object UserScrollBegin : Event
        data class UserScrollEnd(val isAtBottom: Boolean) : Event
        data class GeometryChanged(val distance: Float, val streaming: Boolean, val interacting: Boolean) : Event
    }
    fun resolveFollow(current: FollowLatch, event: Event): FollowLatch = when (event) {
        Event.Reset -> FollowLatch(true, true)
        Event.UserScrollBegin -> FollowLatch(false, false)
        is Event.UserScrollEnd -> FollowLatch(event.isAtBottom || current.isFollowing, false)
        is Event.GeometryChanged -> when {
            event.distance <= followReArmThreshold -> FollowLatch(true, false)
            event.distance > threshold(event.streaming) && (!current.ignoresCoastingGesture || event.interacting) -> current.copy(isFollowing = false)
            else -> current
        }
    }
    private fun threshold(streaming: Boolean) = if (streaming) streamingBottomDetectionThreshold else bottomDetectionThreshold
    fun showsJumpToBottom(distance: Float, streaming: Boolean, following: Boolean, hasContent: Boolean) =
        hasContent && distance > threshold(streaming) && (!streaming || !following)
}
