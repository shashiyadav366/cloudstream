package com.lagradost.cloudstream3.ui.player

import android.content.Context
import android.graphics.Bitmap
import android.util.Rational
import androidx.annotation.AnyThread
import androidx.annotation.MainThread
import com.lagradost.cloudstream3.ui.subtitles.SaveCaptionStyle
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.videoskip.VideoSkipStamp

enum class CSPlayerEvent(val value: Int) {
    Pause(0),
    Play(1),
    SeekForward(2),
    SeekBack(3),

    SkipCurrentChapter(4),
    NextEpisode(5),
    PrevEpisode(6),
    PlayPauseToggle(7),
    ToggleMute(8),
    Restart(9),
    PlayAsAudio(10),
}

enum class CSPlayerLoading {
    IsPaused,
    IsPlaying,
    IsBuffering,
    IsEnded,
}

enum class PlayerEventSource {
    /** This event was invoked from the user pressing some button or selecting something */
    UI,

    /** This event was invoked automatically */
    Player,

    /** This event was invoked from a external sync tool like WatchTogether */
    Sync,
}

abstract class PlayerEvent {
    abstract val source: PlayerEventSource
}

/** this is used to update UI based of the current time,
 * using requestedListeningPercentages as well as saving time */
data class PositionEvent(
    override val source: PlayerEventSource,
    val fromMs: Long,
    val toMs: Long,
    /** duration of the entire video */
    val durationMs: Long,
) : PlayerEvent() {
    /** how many ms (+-) we have skipped */
    val seekMs : Long get() = toMs - fromMs
}

/** player error when rendering or misc, used to display toast or log */
data class ErrorEvent(
    val error: Throwable,
    override val source: PlayerEventSource = PlayerEventSource.Player,
) : PlayerEvent()

/** Event when timestamps appear, null when it should disappear */
data class TimestampInvokedEvent(
    val timestamp: VideoSkipStamp,
    override val source: PlayerEventSource = PlayerEventSource.Player,
) : PlayerEvent()

/** Event for when a chapter is skipped, aka when event is handled (or for future use when skip automatically ads/sponsor) */
data class TimestampSkippedEvent(
    val timestamp: VideoSkipStamp,
    override val source: PlayerEventSource = PlayerEventSource.Player,
) : PlayerEvent()

/** this is used by the player to load the next or prev episode */
data class EpisodeSeekEvent(
    /** -1 = prev, 1 = next, will never be 0, atm the user cant seek more than +-1 */
    val offset: Int,
    override val source: PlayerEventSource = PlayerEventSource.Player,
) : PlayerEvent() {
    init {
        assert(offset != 0)
    }
}

/** Event when the video is resized aka changed resolution or mirror */
data class ResizedEvent(
    val height: Int,
    val width: Int,
    override val source: PlayerEventSource = PlayerEventSource.Player,
) : PlayerEvent()

/** Event when the player status update, along with the previous status (for animation)*/
data class StatusEvent(
    val wasPlaying: CSPlayerLoading,
    val isPlaying: CSPlayerLoading,
    override val source: PlayerEventSource = PlayerEventSource.Player
) : PlayerEvent()

/** Ask the view to hold the last decoded frame while a stream is reloaded. */
data class RequestFreezeFrameEvent(
    override val source: PlayerEventSource = PlayerEventSource.Player,
) : PlayerEvent()

/** Release the held frame once the new stream has rendered. */
data class ClearFreezeFrameEvent(
    override val source: PlayerEventSource = PlayerEventSource.Player,
) : PlayerEvent()

/** Event when tracks are changed, used for UI changes */
data class TracksChangedEvent(
    override val source: PlayerEventSource = PlayerEventSource.Player
) : PlayerEvent()

/** Event from player to give all embedded subtitles */
data class EmbeddedSubtitlesFetchedEvent(
    val tracks: List<SubtitleData>,
    override val source: PlayerEventSource = PlayerEventSource.Player
) : PlayerEvent()

/** on attach player to view */
data class PlayerAttachedEvent(
    val player: Any?,
    override val source: PlayerEventSource = PlayerEventSource.Player
) : PlayerEvent()

/** Event from player to inform that subtitles have updated in some way */
data class SubtitlesUpdatedEvent(
    override val source: PlayerEventSource = PlayerEventSource.Player
) : PlayerEvent()

/** current player starts, asking for all other programs to shut the fuck up */
data class RequestAudioFocusEvent(
    override val source: PlayerEventSource = PlayerEventSource.Player
) : PlayerEvent()

/** Pause event, separate from StatusEvent */
data class PauseEvent(
    override val source: PlayerEventSource = PlayerEventSource.Player
) : PlayerEvent()

/** Play event, separate from StatusEvent */
data class PlayEvent(
    override val source: PlayerEventSource = PlayerEventSource.Player
) : PlayerEvent()

/** Event when the player video has ended, up to the settings on what to do when that happens */
data class VideoEndedEvent(
    override val source: PlayerEventSource = PlayerEventSource.Player
) : PlayerEvent()

data class PlaybackSpeedChangedEvent(
    val speed: Float,
    override val source: PlayerEventSource = PlayerEventSource.Player
) : PlayerEvent()

/** Used for torrent to pre-download a video before playing it */
data class DownloadEvent(
    val downloadedBytes: Long,
    val totalBytes: Long,
    /** bytes / sec */
    val downloadSpeed: Long,
    val connections: Int?,

    override val source: PlayerEventSource = PlayerEventSource.Player
) : PlayerEvent()

interface Track {
    /**
     * Unique among the class, used to check which track is used.
     * VideoTrack and AudioTrack can have the same id
     **/
    val id: String?
    val label: String?
    val language: String?
    val sampleMimeType : String?
}

data class VideoTrack(
    override val id: String?,
    override val label: String?,
    override val language: String?,
    val width: Int?,
    val height: Int?,
    override val sampleMimeType: String?,
    /** Average bitrate in bits/s, or null when the stream does not report it. */
    val bitrate: Int? = null,
) : Track

data class AudioTrack(
    override val id: String?,
    override val label: String?,
    override val language: String?,
    override val sampleMimeType: String?,
    val channelCount: Int?,
    val formatIndex: Int?,
) : Track

data class TextTrack(
    override val id: String?,
    override val label: String?,
    override val language: String?,
    override val sampleMimeType: String?,
) : Track


data class CurrentTracks(
    val currentVideoTrack: VideoTrack?,
    val currentAudioTrack: AudioTrack?,
    val currentTextTracks: List<TextTrack>,
    val allVideoTracks: List<VideoTrack>,
    val allAudioTracks: List<AudioTrack>,
    val allTextTracks: List<TextTrack>,
)

//http://commondatastorage.googleapis.com/gtv-videos-bucket/sample/BigBuckBunny.mp4
const val ACTION_MEDIA_CONTROL = "media_control"
const val EXTRA_CONTROL_TYPE = "control_type"

/** Abstract Exoplayer logic, can be expanded to other players */
interface IPlayer {
    /** Whether the currently loaded stream is a live stream. */
    val isLiveStream: Boolean

    /** Whether the currently loaded stream is audio-only (music, audio file, podcast, etc). */
    val isAudioOnlyStream: Boolean

    /** Hint the player that the next stream is audio-only based on its content type. */
    fun setAudioOnlyStream(audioOnly: Boolean)

    fun getPlaybackSpeed(): Float
    fun setPlaybackSpeed(speed: Float)

    fun getIsPlaying(): Boolean
    /** Whether playback was requested by the user, even while buffering or recovering. */
    fun getPlayWhenReady(): Boolean
    /** True only after an explicit UI pause, so automatic recovery never pauses by itself. */
    fun hasUserPaused(): Boolean
    /** Current player duration in milliseconds */
    fun getDuration(): Long?
    /** Current player position in milliseconds */
    fun getPosition(): Long?

    /** Current player volume, 0f means muted, 1f is max */
    fun getVolume(): Float

    fun seekTime(time: Long, source: PlayerEventSource = PlayerEventSource.UI)
    fun seekTo(time: Long, source: PlayerEventSource = PlayerEventSource.UI)

    fun getSubtitleOffset(): Long // in ms
    fun setSubtitleOffset(offset: Long) // in ms

    @AnyThread
    fun initCallbacks(
        @MainThread eventHandler: ((PlayerEvent) -> Unit),
        /** this is used to request when the player should report back view percentage */
        requestedListeningPercentages: List<Int>? = null,
    )

    fun releaseCallbacks()

    fun updateSubtitleStyle(style: SaveCaptionStyle)
    fun saveData()

    fun addTimeStamps(timeStamps: List<VideoSkipStamp>)

    fun loadPlayer(
        context: Context,
        sameEpisode: Boolean,
        link: ExtractorLink? = null,
        data: ExtractorUri? = null,
        startPosition: Long? = null,
        subtitles: Set<SubtitleData>,
        subtitle: SubtitleData?,
        autoPlay: Boolean? = true,
        preview : Boolean = true,
        /**
         * Load the media as a fresh instance: do not copy the previous source's position,
         * window index or playing state. Used when switching live sources, where each mirror
         * has its own independent timeline.
         */
        freshStart: Boolean = false,
        /**
         * Start playing even when the "start paused" preference is enabled. Used by live
         * source switches so the new mirror continues playing without a second Play event.
         */
        forcePlay: Boolean = false,
    )

    /**
     * Swaps a renewed signed URL into the currently playing stream without rebuilding the
     * player. Media3 keeps decoding and picks up the fresh token on its next playlist refresh.
     */
    fun updateActiveStreamUrl(url: String, headers: Map<String, String>? = null) {}

    /**
     * Captures the current video rendition and hides the buffering spinner for one renewal
     * handoff, so a renewed clip does not show a loader or drop back to auto quality.
     */
    fun beginSeamlessRenewal() {}

    /** Hold the last frame on screen while a domain-changing renewal reloads the player. */
    fun requestFreezeFrame() {}

    /** Remove the held frame after the renewed stream has rendered. */
    fun clearFreezeFrame() {}

    fun reloadPlayer(context: Context)

    fun getPreview(fraction : Float) : Bitmap?
    fun hasPreview() : Boolean

    fun setActiveSubtitles(subtitles: Set<SubtitleData>)
    fun setPreferredSubtitles(subtitle: SubtitleData?): Boolean // returns true if the player requires a reload, null for nothing
    fun getCurrentPreferredSubtitle(): SubtitleData?

    fun handleEvent(event: CSPlayerEvent, source: PlayerEventSource = PlayerEventSource.UI)

    fun onStop()
    fun onPause()
    fun onResume(context: Context)

    fun release()

    /** Get if player is actually used */
    fun isActive(): Boolean

    /**
     * Whether the player has hit an unrecoverable playback error and can no longer
     * render video. Used to avoid entering PiP mode (which would only show a black
     * screen) for a broken video.
     */
    fun hasFatalError(): Boolean

    fun getVideoTracks(): CurrentTracks

    /**
     * Original video aspect ratio used for PiP mode
     *
     * Set using: Width, Height.
     * Example: Rational(16, 9)
     *
     * If null will default to set no aspect ratio.
     *
     * PiP functions calling this needs to coerce this value between 0.418410 and 2.390000
     * to prevent crashes.
     */
    fun getAspectRatio(): Rational?

    /** If no parameters are set it'll default to no set size, Specifying the id allows for track overrides to force the player to pick the quality. */
    fun setMaxVideoSize(width: Int = Int.MAX_VALUE, height: Int = Int.MAX_VALUE, id: String? = null)

    /** If no trackLanguage is set it'll default to first track. Specifying the id allows for track overrides as the language can be identical. */
    fun setPreferredAudioTrack(trackLanguage: String?, id: String? = null, formatIndex: Int? = null)

    /** Get the current subtitle cues, for use with syncing */
    fun getSubtitleCues(): List<SubtitleCue>
}
