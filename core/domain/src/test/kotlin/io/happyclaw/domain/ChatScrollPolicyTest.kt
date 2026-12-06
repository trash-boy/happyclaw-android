package io.happyclaw.domain

import org.junit.Assert.*
import org.junit.Test
import io.happyclaw.domain.ChatScrollPolicy.FollowLatch
import io.happyclaw.domain.ChatScrollPolicy.Event

class ChatScrollPolicyTest {
    @Test fun swipeUpReleasesFollowAndBottomRearmsIt() {
        var latch = FollowLatch()
        latch = ChatScrollPolicy.resolveFollow(latch, Event.GeometryChanged(180f, true, true))
        assertFalse(latch.isFollowing)
        assertTrue(ChatScrollPolicy.showsJumpToBottom(180f, true, latch.isFollowing, true))
        latch = ChatScrollPolicy.resolveFollow(latch, Event.GeometryChanged(8f, true, false))
        assertTrue(latch.isFollowing)
        assertFalse(ChatScrollPolicy.showsJumpToBottom(8f, true, latch.isFollowing, true))
    }
    @Test fun resetIgnoresCoastingUntilUserInteracts() {
        val reset = ChatScrollPolicy.resolveFollow(FollowLatch(false), Event.Reset)
        assertTrue(ChatScrollPolicy.resolveFollow(reset, Event.GeometryChanged(500f, true, false)).isFollowing)
        val dragged = ChatScrollPolicy.resolveFollow(reset, Event.UserScrollBegin)
        assertFalse(dragged.isFollowing)
        assertFalse(ChatScrollPolicy.resolveFollow(dragged, Event.UserScrollEnd(false)).isFollowing)
        assertTrue(ChatScrollPolicy.resolveFollow(dragged, Event.UserScrollEnd(true)).isFollowing)
    }
    @Test fun thresholdsAndEmptyContent() {
        assertFalse(ChatScrollPolicy.showsJumpToBottom(80f, false, false, true))
        assertTrue(ChatScrollPolicy.showsJumpToBottom(81f, false, false, true))
        assertFalse(ChatScrollPolicy.showsJumpToBottom(150f, true, false, true))
        assertFalse(ChatScrollPolicy.showsJumpToBottom(151f, true, true, true))
        assertFalse(ChatScrollPolicy.showsJumpToBottom(500f, false, false, false))
        assertFalse(ChatScrollPolicy.resolveFollow(FollowLatch(false), Event.GeometryChanged(15f, true, false)).isFollowing)
        assertTrue(ChatScrollPolicy.resolveFollow(FollowLatch(false), Event.GeometryChanged(14f, true, false)).isFollowing)
    }
}
