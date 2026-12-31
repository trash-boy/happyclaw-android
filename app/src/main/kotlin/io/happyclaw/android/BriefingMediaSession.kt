package io.happyclaw.android

import android.content.Context
import android.content.Intent
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent

internal enum class BriefingCommand { Play, Pause, PlayPause, Next, Previous, Stop }

internal fun interface BriefingMediaSession {
    fun activate(dispatch: (BriefingCommand) -> Unit): AutoCloseable
}

internal interface BriefingMediaSessionHandle {
    fun setCallback(callback: MediaSession.Callback?, handler: Handler?)
    fun setMetadata(metadata: MediaMetadata)
    fun setPlaybackState(state: PlaybackState)
    fun setActive(active: Boolean)
    fun release()
}

private class PlatformMediaSessionHandle(private val session: MediaSession) : BriefingMediaSessionHandle {
    override fun setCallback(callback: MediaSession.Callback?, handler: Handler?) = session.setCallback(callback, handler)
    override fun setMetadata(metadata: MediaMetadata) = session.setMetadata(metadata)
    override fun setPlaybackState(state: PlaybackState) = session.setPlaybackState(state)
    override fun setActive(active: Boolean) { session.isActive = active }
    override fun release() = session.release()
}

/** No card text or identifiers cross the media session boundary. */
internal class AndroidBriefingMediaSession(
    private val title: () -> String,
    private val createSession: () -> BriefingMediaSessionHandle,
    private val callbackHandler: () -> Handler? = { Handler(Looper.getMainLooper()) },
) : BriefingMediaSession {
    constructor(context: Context) : this(
        title = { context.getString(R.string.briefing_media_title) },
        createSession = { PlatformMediaSessionHandle(MediaSession(context, "CommuteBriefing")) },
    )

    override fun activate(dispatch: (BriefingCommand) -> Unit): AutoCloseable {
        val session = createSession()
        val release = AutoCloseable {
            try {
                try {
                    session.setPlaybackState(
                        PlaybackState.Builder()
                            .setActions(0L)
                            .setState(PlaybackState.STATE_STOPPED, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 0f)
                            .build()
                    )
                } finally {
                    try {
                        session.setActive(false)
                    } finally {
                        session.setCallback(null, null)
                    }
                }
            } finally {
                session.release()
            }
        }
        try {
            session.setCallback(object : MediaSession.Callback() {
                override fun onPlay() = dispatch(BriefingCommand.Play)
                override fun onPause() = dispatch(BriefingCommand.Pause)
                override fun onSkipToNext() = dispatch(BriefingCommand.Next)
                override fun onSkipToPrevious() = dispatch(BriefingCommand.Previous)
                override fun onStop() = dispatch(BriefingCommand.Stop)

                @Suppress("DEPRECATION") // Typed getParcelableExtra requires API 33.
                override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                    if (mediaButtonIntent.action != Intent.ACTION_MEDIA_BUTTON) return super.onMediaButtonEvent(mediaButtonIntent)
                    val event = mediaButtonIntent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
                    if (event?.keyCode != KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) return super.onMediaButtonEvent(mediaButtonIntent)
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) dispatch(BriefingCommand.PlayPause)
                    return true
                }
            }, callbackHandler())
            session.setMetadata(MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_TITLE, title()).build())
            session.setPlaybackState(PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
                    PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or PlaybackState.ACTION_STOP)
                .setState(PlaybackState.STATE_PLAYING, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f).build())
            session.setActive(true)
            return release
        } catch (e: Exception) {
            release.close()
            throw e
        }
    }
}
