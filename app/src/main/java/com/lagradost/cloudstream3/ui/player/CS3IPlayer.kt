@file:Suppress("DEPRECATION")

package com.lagradost.cloudstream3.ui.player

import android.annotation.SuppressLint
import android.content.Context
import android.content.DialogInterface
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.Rational
import android.widget.FrameLayout
import androidx.annotation.AnyThread
import androidx.annotation.MainThread
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.core.net.toUri
import androidx.media3.common.C.TIME_UNSET
import androidx.media3.common.C.TRACK_TYPE_AUDIO
import androidx.media3.common.C.TRACK_TYPE_TEXT
import androidx.media3.common.C.TRACK_TYPE_VIDEO
import androidx.media3.common.Format
import androidx.media3.common.Format.NO_VALUE
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.ExperimentalApi
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.cronet.CronetDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DecoderCounters
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultLivePlaybackSpeedControl
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer.STATE_ENABLED
import androidx.media3.exoplayer.Renderer.STATE_STARTED
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.HttpMediaDrmCallback
import androidx.media3.exoplayer.drm.LocalMediaDrmCallback
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistTracker
import androidx.media3.exoplayer.source.ClippingMediaSource
import androidx.media3.exoplayer.source.ConcatenatingMediaSource
import androidx.media3.exoplayer.source.ConcatenatingMediaSource2
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.SingleSampleMediaSource
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.exoplayer.text.TextRenderer
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.trackselection.TrackSelector
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.extractor.mp4.FragmentedMp4Extractor
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.ui.SubtitleView
import androidx.preference.PreferenceManager
import com.lagradost.cloudstream3.APIHolder.getApiFromNameNull
import com.lagradost.cloudstream3.AudioFile
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.CommonActivity.activity
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.MainActivity.Companion.deleteFileOnExit
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mvvm.debugAssert
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.mvvm.safe
import com.lagradost.cloudstream3.ui.player.CustomDecoder.Companion.fixSubtitleAlignment
import com.lagradost.cloudstream3.ui.player.live.LiveHelper
import com.lagradost.cloudstream3.ui.player.live.PREFERRED_LIVE_OFFSET
import com.lagradost.cloudstream3.ui.settings.Globals.EMULATOR
import com.lagradost.cloudstream3.ui.settings.Globals.PHONE
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.ui.subtitles.SaveCaptionStyle
import com.lagradost.cloudstream3.ui.subtitles.SubtitlesFragment.Companion.applyStyle
import com.lagradost.cloudstream3.utils.AppContextUtils.setDefaultFocus
import com.lagradost.cloudstream3.utils.CLEARKEY_DRM_UUID
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.Coroutines.runOnMainThread
import com.lagradost.cloudstream3.utils.DataStoreHelper.currentAccount
import com.lagradost.cloudstream3.utils.DrmExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkPlayList
import com.lagradost.cloudstream3.ui.browser.MediaSniffer
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.PLAYREADY_DRM_UUID
import com.lagradost.cloudstream3.utils.SubtitleHelper.fromTagToLanguageName
import com.lagradost.cloudstream3.utils.WIDEVINE_DRM_UUID
import com.lagradost.cloudstream3.utils.videoskip.VideoSkipStamp
import com.lagradost.cloudstream4.AppSettings
import com.lagradost.cloudstream4.SoftwareDecoding
import kotlinx.coroutines.delay
import okhttp3.Interceptor
import org.chromium.net.CronetEngine
import java.io.File
import java.security.SecureRandom
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSession
import kotlin.uuid.toJavaUuid

const val TAG = "CS3ExoPlayer"
const val PREFERRED_AUDIO_LANGUAGE_KEY = "preferred_audio_language"

/** Only auto-seek forward when a live stream starts more than this far behind the edge. */


/** toleranceBeforeUs – The maximum time that the actual position seeked to may precede the
 * requested seek position, in microseconds. Must be non-negative. */
const val toleranceBeforeUs = 300_000L

/**
 * toleranceAfterUs – The maximum time that the actual position seeked to may exceed the requested
 * seek position, in microseconds. Must be non-negative.
 */
const val toleranceAfterUs = 300_000L

@OptIn(UnstableApi::class)
class CS3IPlayer : IPlayer {
    private var playerListener: Player.Listener? = null
    private var offlineResumeListener: Player.Listener? = null

    /** libass for ASS/SSA subtitles, null if disabled */
    private var assSupport: LibassSubtitleSupport? = null
    private var isPlaying = false
    private var userPaused = false
    private var exoPlayer: ExoPlayer? = null
        set(value) {
            // If the old value is not null then the player has not been properly released.
            debugAssert(
                { field != null && value != null },
                { "Previous player instance should be released!" })
            field = value
        }

    var cacheSize = 0L
    var simpleCacheSize = 0L
    var videoBufferMs = 0L

    val imageGenerator = IPreviewGenerator.new()

    private val seekActionTime = 30000L
    private val isMediaSeekable
        get() = exoPlayer?.let {
            it.isCommandAvailable(Player.COMMAND_GET_CURRENT_MEDIA_ITEM) && it.isCurrentMediaItemSeekable
        } ?: false

    private var ignoreSSL: Boolean = true
    private var playBackSpeed: Float = 1.0f
    override var isLiveStream = false
    private var audioOnlyStream = false
    override val isAudioOnlyStream: Boolean
        get() = audioOnlyStream
    private var audioOnlyHint = false
    private var urlAudioOnlyHint = false

    /**
     * Shared compressor instance. It stays in the audio pipeline even while the feature is
     * disabled so it can be toggled instantly on the current playback; when disabled it simply
     * passes samples through unchanged.
     */
    var compressor: DynamicRangeCompressor? = null
        private set

    private var lastMuteVolume: Float = 1.0f

    private var currentLink: ExtractorLink? = null
    /** One-shot recovery for CDNs that disguise raw MPEG-TS as an HLS `.js` playlist. */
    private var manifestFallbackTriedFor: String? = null
    private var currentDownloadedFile: ExtractorUri? = null
    private var hasUsedFirstRender = false

    /** Set for one renewal handoff: keep the old UI status visible instead of a buffering spinner. */
    private var suppressBufferingStatus = false
    /**
     * Set by [beginSeamlessRenewal] and consumed by the next same-episode [loadPlayer]. Reusing the
     * current player swaps only its media source, so the surface and decoders never tear down.
     */
    private var inPlaceRenewalPending = false
    /** Rendition captured before a renewal reload, re-applied when the new clip's tracks arrive. */
    private var pendingVideoQuality: Pair<Int, Int>? = null
    /** Loads the previews of the current link, once it plays */
    private var pendingPreview: (() -> Unit)? = null

    private var currentWindow: Int = 0
    private var playbackPosition: Long = 0

    private val subtitleHelper = PlayerSubtitleHelper()

    /** If we want to play the audio only in the background when the app is not open */
    private var isAudioOnlyBackground = false

    /**
     * This is a way to combine the MediaItem and its duration for the concatenating MediaSource.
     * @param durationUs does not matter if only one slice is present, since it will not concatenate
     * */
    data class MediaItemSlice(
        val mediaItem: MediaItem,
        val durationUs: Long,
        val drm: DrmMetadata? = null,
        /** DRM links can point at HLS or DASH; each needs its own MediaSource factory. */
        val hls: Boolean = false,
    )

    data class DrmMetadata(
        val kid: String? = null,
        val key: String? = null,
        val uuid: UUID,
        val kty: String? = null,
        val licenseUrl: String? = null,
        val keyRequestParameters: HashMap<String, String>,
    )

    override fun getDuration(): Long? = exoPlayer?.duration
    override fun getPosition(): Long? = exoPlayer?.currentPosition
    override fun getIsPlaying(): Boolean = isPlaying
    override fun getPlayWhenReady(): Boolean = exoPlayer?.playWhenReady ?: isPlaying
    override fun hasUserPaused(): Boolean = userPaused
    override fun getVolume(): Float = exoPlayer?.volume ?: 1f
    override fun getPlaybackSpeed(): Float = playBackSpeed

    /**
     * Tracks reported to be used by exoplayer, since sometimes it has a mind of it's own when selecting subs.
     * String = id (without exoplayer track number)
     * Boolean = if it's active
     * */
    private var playerSelectedSubtitleTracks = listOf<Pair<String, Boolean>>()
    private var requestedListeningPercentages: List<Int>? = null

    private var eventHandler: ((PlayerEvent) -> Unit)? = null

    @AnyThread
    fun event(event: PlayerEvent) {
        // Ensure that all work is done on the main thread.
        if (Looper.getMainLooper().isCurrentThread) {
            eventHandler?.invoke(event)
        } else runOnMainThread {
            eventHandler?.invoke(event)
        }
    }

    /**
     * As initCallbacks and releaseCallbacks must always be done,
     * we use this to say that the player is in use.
     * */
    @Volatile
    var isPlayerActive: Boolean = false

    /** True once playback hits an unrecoverable error (e.g. ERROR_CODE_IO_BAD_HTTP_STATUS). */
    @Volatile
    private var hasFatalPlaybackError: Boolean = false

    override fun releaseCallbacks() {
        eventHandler = null
        if (isPlayerActive) {
            isPlayerActive = false
            activePlayers -= 1
            releaseCronetEngine()
        }
    }

    @AnyThread
    override fun initCallbacks(
        @MainThread eventHandler: ((PlayerEvent) -> Unit),
        requestedListeningPercentages: List<Int>?,
    ) {
        this.requestedListeningPercentages = requestedListeningPercentages
        this.eventHandler = eventHandler
        if (!isPlayerActive) {
            isPlayerActive = true
            activePlayers += 1
        }
    }

    fun String.stripTrackId(): String {
        return this.replace(Regex("""^\d+:"""), "")
    }

    fun initSubtitles(
        subView: SubtitleView?,
        subHolder: FrameLayout?,
        style: SaveCaptionStyle?,
        playerView: androidx.media3.ui.PlayerView? = null
    ) {
        subtitleHelper.initSubtitles(subView, subHolder, style)
        if (playerView != null) {
            subtitleHelper.exoPlayerView = playerView
            // The player might already exist, move the ASS overlay to the new view
            assSupport?.attachOverlay(playerView)
        }
    }

    override fun getPreview(fraction: Float): Bitmap? {
        return imageGenerator.getPreviewImage(fraction)
    }

    override fun hasPreview(): Boolean {
        // No previews on livestreams because the previews get outdated
        if (exoPlayer?.isCurrentMediaItemDynamic == true) {
            return false
        }
        return imageGenerator.hasPreview()
    }

    /**
     * Builds the expensive singletons used by online playback ahead of time.
     *
     * The Cronet engine (which loads a native library and may wipe its cache folder) and the
     * optional media cache (SQLite open + folder scan) are both created lazily on the first
     * [loadPlayer] call. Doing that synchronously on the main thread while the user waits for
     * the first frame is pure added latency, so [PlayerView] starts it in the background as
     * soon as the player screen exists, while links are still being resolved.
     */
    fun warmUp(context: Context) {
        val diskCacheSize = simpleCacheSize
        ioSafe {
            tryCreateEngine(context, diskCacheSize)
            if (simpleCacheSize > 0) {
                getSimpleCache(context, simpleCacheSize)
            }
        }
    }

    override fun loadPlayer(
        context: Context,
        sameEpisode: Boolean,
        link: ExtractorLink?,
        data: ExtractorUri?,
        startPosition: Long?,
        subtitles: Set<SubtitleData>,
        subtitle: SubtitleData?,
        autoPlay: Boolean?,
        preview: Boolean,
        freshStart: Boolean,
        forcePlay: Boolean,
    ) {
        Log.i(TAG, "loadPlayer")
        if (freshStart) {
            // A live source switch is a new player instance. Do not copy the previous
            // mirror's position, window index or play state into it; every source has its
            // own live timeline and must start from its own natural edge.
            currentWindow = 0
            playbackPosition = TIME_UNSET
        } else if (sameEpisode) {
            saveData()
        } else {
            currentSubtitles = subtitle
            playbackPosition = 0
        }

        startPosition?.let {
            playbackPosition = it
        }

        // A new video or an explicit live-source switch is a fresh user intent. Only automatic
        // same-episode reloads keep the remembered explicit pause.
        if (!sameEpisode || freshStart) userPaused = false

        // we want autoplay because of TV and UX
        isPlaying = autoPlay ?: isPlaying
        // A source switch must keep playing even when "start paused" is enabled. This is
        // applied at load time instead of firing a second Play event, which could seek a
        // freshly prepared live player using stale position/window values.
        if (forcePlay) isPlaying = true

        // A seamless renewal rebuilds only the media source on the current player. Releasing
        // here would tear down the surface and decoders and cause a visible gap, so keep the
        // player whenever a renewal asked for it and the next load is the same online episode.
        val reuseForRenewal = inPlaceRenewalPending &&
                sameEpisode &&
                exoPlayer != null &&
                link != null &&
                link.type != ExtractorLinkType.MAGNET &&
                link.type != ExtractorLinkType.TORRENT
        inPlaceRenewalPending = false
        if (!reuseForRenewal) {
            releasePlayer()
        }

        // Detect common audio files up front so they start at 1x instead of briefly using a
        // remembered video speed. Streams without an audio extension are detected from tracks.
        urlAudioOnlyHint = link?.url.looksLikeAudioFile() ||
                data?.uri?.toString().looksLikeAudioFile() ||
                data?.name.looksLikeAudioFile()
        if (urlAudioOnlyHint) {
            resetAudioOnlySpeed()
        }

        pendingPreview = null
        if (link != null) {
            manifestFallbackTriedFor = null
            // only video support atm
            (imageGenerator as? PreviewGenerator)?.let { gen ->
                if (preview) {
                    // Load the previews once the link plays. On a host that doesn't answer, the
                    // preview's MediaMetadataRetriever waits in setDataSource, holding a binder
                    // thread of the media server and one of the app until they run out.
                    // Another episode's previews go now, this episode's stay until then.
                    if (!sameEpisode) gen.clear(false)
                    pendingPreview = { gen.load(link, sameEpisode) }
                } else {
                    gen.clear(sameEpisode)
                }
            }

            loadOnlinePlayer(context, link, forcePlay = forcePlay, inPlace = reuseForRenewal)
        } else if (data != null) {
            (imageGenerator as? PreviewGenerator)?.let { gen ->
                if (preview) {
                    gen.load(context, data, sameEpisode)
                } else {
                    gen.clear(sameEpisode)
                }
            }
            loadOfflinePlayer(context, data, forcePlay = forcePlay)
        } else {
            throw IllegalArgumentException("Requires link or uri")
        }

    }

    override fun setActiveSubtitles(subtitles: Set<SubtitleData>) {
        Log.i(TAG, "setActiveSubtitles ${subtitles.size}")
        subtitleHelper.setAllSubtitles(subtitles)
    }

    private var currentSubtitles: SubtitleData? = null

    private fun getTrack(groups: List<Tracks.Group>, id: String?): Pair<TrackGroup, Int>? {
        if (id == null) return null
        // Match the same synthetic/real id used when building the track lists below.
        return groups.withIndex().firstNotNullOfOrNull { (groupIndex, group) ->
            getFormats(group, groupIndex)
                .firstOrNull { it.trackId == id }
                ?.let { group.mediaTrackGroup to it.formatIndex }
        }
    }

    override fun setMaxVideoSize(width: Int, height: Int, id: String?) {
        if (id != null) {
            val videoTrack =
                exoPlayer?.currentTracks?.groups?.filter { it.type == TRACK_TYPE_VIDEO }
                    ?.let { getTrack(it, id) }

            if (videoTrack != null) {
                exoPlayer?.trackSelectionParameters = exoPlayer?.trackSelectionParameters
                    ?.buildUpon()
                    ?.setOverrideForType(
                        TrackSelectionOverride(
                            videoTrack.first,
                            videoTrack.second
                        )
                    )
                    ?.build()
                    ?: return
                return
            }
        }

        exoPlayer?.trackSelectionParameters = exoPlayer?.trackSelectionParameters
            ?.buildUpon()
            ?.setMaxVideoSize(width, height)
            ?.build()
            ?: return
    }

    override fun setPreferredAudioTrack(trackLanguage: String?, id: String?, formatIndex: Int?) {
        preferredAudioTrackLanguage = trackLanguage
        id?.let { trackId ->
            val trackFormatIndex = formatIndex ?: 0
            exoPlayer?.currentTracks?.groups
                ?.filter { it.type == TRACK_TYPE_AUDIO }
                ?.withIndex()
                ?.firstOrNull { (groupIndex, group) ->
                    getFormats(group, groupIndex).any {
                        it.trackId == trackId && it.formatIndex == trackFormatIndex
                    }
                }
                ?.let { (_, group) ->
                    exoPlayer?.trackSelectionParameters
                        ?.buildUpon()
                        ?.setOverrideForType(
                            TrackSelectionOverride(
                                group.mediaTrackGroup,
                                trackFormatIndex
                            )
                        )
                        ?.build()
                }
                ?.let { newParams ->
                    exoPlayer?.trackSelectionParameters = newParams
                    return
                }
        }
        // Fallback to language-based selection
        exoPlayer?.trackSelectionParameters = exoPlayer?.trackSelectionParameters
            ?.buildUpon()
            ?.setPreferredAudioLanguage(trackLanguage)
            ?.build() ?: return
    }

    /**
     * A track format paired with the stable id and position used by the player UI.
     * Media3 1.11 can expose HLS formats without a Format.id (see androidx/media#3402),
     * so fall back to a group/format-based id to keep every track individually selectable.
     */
    private data class IndexedTrackFormat(
        val format: Format,
        val formatIndex: Int,
        val trackId: String,
        val isSelected: Boolean,
    ) {
        /**
         * Matches a Tracks format against exoPlayer.videoFormat.
         * Tracks formats carry the MergingMediaSource prefix and manifest properties, while
         * exoPlayer.videoFormat is the selected child format reported by the decoder.
         */
        fun matchesVideoFormat(format: Format?): Boolean {
            if (format == null) return false
            if (this.format == format) return true
            return matchesTrackId(this.format.id, format.id) &&
                sameVideoRendition(this.format, format)
        }

        fun toAudioTrack(): AudioTrack {
            return AudioTrack(
                trackId,
                format.label,
                format.language,
                format.sampleMimeType,
                format.channelCount,
                formatIndex,
            )
        }

        fun toSubtitleTrack(): TextTrack {
            return TextTrack(
                trackId,
                format.label,
                format.language,
                format.sampleMimeType,
            )
        }

        fun toVideoTrack(): VideoTrack {
            return VideoTrack(
                trackId,
                format.label,
                format.language,
                format.width,
                format.height,
                format.sampleMimeType,
                format.bitrate.takeIf { it != NO_VALUE && it > 0 }
            )
        }

        /**
         * MergingMediaSource prefixes Format.id in currentTracks with "<sourceIndex>:",
         * while exoPlayer.videoFormat is reported by the child source without that prefix.
         * A null child id becomes "<sourceIndex>:" after merging, so a blank result matches null.
         */
        private fun matchesTrackId(candidateId: String?, currentId: String?): Boolean {
            var candidate = candidateId
            if (candidate == currentId) return true
            val prefix = Regex("""^\d+:""")
            while (!candidate.isNullOrEmpty()) {
                if (!prefix.containsMatchIn(candidate)) return false
                candidate = candidate.replaceFirst(prefix, "").takeIf { it.isNotEmpty() }
                if (candidate == currentId) return true
            }
            return false
        }

        /**
         * Compares the properties that stay stable between the manifest format in currentTracks
         * and the decoder input format in exoPlayer.videoFormat. The decoder format may use a
         * different container mime type, codec casing and populated ColorInfo/bitrate values, so
         * comparing whole Format objects after clearing the id produces false negatives.
         */
        private fun sameVideoRendition(first: Format, second: Format): Boolean {
            fun differsWhenKnown(a: Int, b: Int) = a != NO_VALUE && b != NO_VALUE && a != b
            if (differsWhenKnown(first.width, second.width) ||
                differsWhenKnown(first.height, second.height)
            ) {
                return false
            }
            if (first.sampleMimeType != null && second.sampleMimeType != null &&
                !first.sampleMimeType.equals(second.sampleMimeType, ignoreCase = true)
            ) return false
            if (first.codecs != null && second.codecs != null &&
                !first.codecs.equals(second.codecs, ignoreCase = true)
            ) return false

            val bitrates = listOf(first.averageBitrate, first.peakBitrate, first.bitrate)
                .filter { it != NO_VALUE }.toSet()
            val otherBitrates = listOf(second.averageBitrate, second.peakBitrate, second.bitrate)
                .filter { it != NO_VALUE }.toSet()
            if (bitrates.isNotEmpty() && otherBitrates.isNotEmpty() &&
                bitrates.none { it in otherBitrates }
            ) return false
            return true
        }
    }

    /**
     * Audio track ids keep the MergingMediaSource source prefix because separate external
     * audio sources can each report the same local id (for example "1"); stripping it would
     * make tracks from different sources indistinguishable when selecting an override.
     * Video and subtitle ids strip the prefix so they stay comparable with exoPlayer.videoFormat
     * and embedded subtitle ids, as before.
     */
    private fun trackIdFor(
        format: Format,
        groupType: Int,
        groupIndex: Int,
        formatIndex: Int,
    ): String {
        val realId = format.id
            ?.let { if (groupType == TRACK_TYPE_AUDIO) it else it.stripTrackId() }
            ?.takeIf { it.isNotBlank() }
        return realId ?: "cs3:$groupIndex:$formatIndex"
    }

    /**
     * Gets all supported formats in a list
     * */
    private fun getFormats(groups: List<Tracks.Group>): List<IndexedTrackFormat> {
        return groups.flatMapIndexed { groupIndex, group ->
            getFormats(group, groupIndex)
        }
    }

    private fun getFormats(group: Tracks.Group, groupIndex: Int): List<IndexedTrackFormat> {
        if (!group.isSupported) return emptyList()
        return (0 until group.mediaTrackGroup.length).map { formatIndex ->
            val format = group.mediaTrackGroup.getFormat(formatIndex)
            IndexedTrackFormat(
                format = format,
                formatIndex = formatIndex,
                trackId = trackIdFor(format, group.type, groupIndex, formatIndex),
                isSelected = group.isTrackSelected(formatIndex),
            )
        }
    }

    override fun getVideoTracks(): CurrentTracks {
        val allTrackGroups = exoPlayer?.currentTracks?.groups ?: emptyList()
        val videoFormats = getFormats(allTrackGroups.filter { it.type == TRACK_TYPE_VIDEO })
        // Adaptive track groups report every variant as selected, so only use isSelected
        // when it is unambiguous and fall back to exoPlayer.videoFormat otherwise.
        val currentVideoTrack = (videoFormats.singleOrNull { it.isSelected }
            ?: videoFormats.firstOrNull { it.matchesVideoFormat(exoPlayer?.videoFormat) })
            ?.toVideoTrack()
        val videoTracks = videoFormats.map { it.toVideoTrack() }
        var currentAudioTrack: AudioTrack? = null
        val audioTracks = getFormats(allTrackGroups.filter { it.type == TRACK_TYPE_AUDIO })
            .map { indexed ->
                val audioTrack = indexed.toAudioTrack()
                if (indexed.isSelected) {
                    currentAudioTrack = audioTrack
                }
                audioTrack
            }
        val textTracks = getFormats(allTrackGroups.filter { it.type == TRACK_TYPE_TEXT })
            .map { it.toSubtitleTrack() }
        val currentTextTracks = textTracks.filter { track ->
            playerSelectedSubtitleTracks.any { it.second && it.first == track.id }
        }
        return CurrentTracks(
            currentVideoTrack,
            currentAudioTrack,
            currentTextTracks,
            videoTracks,
            audioTracks,
            textTracks
        )
    }

    /**
     * Audio-only content (music, audio files, podcasts, etc.) must always start at 1x and,
     * like live streams, must never remember a playback speed. Detect it from the tracks
     * ExoPlayer reports: audio present and no video track.
     */
    private fun updateAudioOnlyStream(tracks: Tracks) {
        val hasAudio = tracks.groups.any {
            it.type == TRACK_TYPE_AUDIO && it.mediaTrackGroup.length > 0
        }
        val hasVideo = tracks.groups.any {
            it.type == TRACK_TYPE_VIDEO && it.mediaTrackGroup.length > 0
        }
        applyAudioOnlyState(audioOnlyHint || urlAudioOnlyHint || (hasAudio && !hasVideo))
    }

    private fun applyAudioOnlyState(audioOnly: Boolean) {
        if (audioOnly) {
            if (!isAudioOnlyStream) {
                resetAudioOnlySpeed()
            }
        } else {
            audioOnlyStream = false
        }
    }

    private fun resetAudioOnlySpeed() {
        playBackSpeed = 1.0f
        exoPlayer?.setPlaybackSpeed(1.0f)
        audioOnlyStream = true
        event(PlaybackSpeedChangedEvent(1.0f))
    }

    override fun setAudioOnlyStream(audioOnly: Boolean) {
        audioOnlyHint = audioOnly
        if (audioOnly) {
            // Reset even if the previous stream was also audio, so every audio file starts at 1x.
            resetAudioOnlySpeed()
        }
    }

    private fun String?.looksLikeAudioFile(): Boolean {
        val path = this?.substringBefore('?')?.substringBefore('#')?.lowercase() ?: return false
        return AUDIO_FILE_EXTENSIONS.any { path.endsWith(it) }
    }

    /**
     * @return True if the player should be reloaded
     * */
    override fun setPreferredSubtitles(subtitle: SubtitleData?): Boolean {
        Log.i(TAG, "setPreferredSubtitles init $subtitle")
        currentSubtitles = subtitle
        val trackSelector = exoPlayer?.trackSelector as? DefaultTrackSelector ?: return false
        // Disable subtitles if null
        if (subtitle == null) {
            trackSelector.setParameters(
                trackSelector.buildUponParameters()
                    .setTrackTypeDisabled(TRACK_TYPE_TEXT, true)
                    .clearOverridesOfType(TRACK_TYPE_TEXT)
            )
            return false
        }
        // Handle subtitle based on status
        when (subtitleHelper.subtitleStatus(subtitle)) {
            SubtitleStatus.REQUIRES_RELOAD -> {
                Log.i(TAG, "setPreferredSubtitles REQUIRES_RELOAD")
                return true
            }

            SubtitleStatus.NOT_FOUND -> {
                Log.i(TAG, "setPreferredSubtitles NOT_FOUND")
                return true
            }

            SubtitleStatus.IS_ACTIVE -> {
                Log.i(TAG, "setPreferredSubtitles IS_ACTIVE")
                exoPlayer?.currentTracks?.groups
                    ?.filter { it.type == TRACK_TYPE_TEXT }
                    ?.let { getTrack(it, subtitle.getId()) }
                    ?.let { (trackGroup, trackIndex) ->
                        trackSelector.setParameters(
                            trackSelector.buildUponParameters()
                                .setTrackTypeDisabled(TRACK_TYPE_TEXT, false)
                                .setOverrideForType(TrackSelectionOverride(trackGroup, trackIndex))
                        )
                    }
                return false
            }
        }
    }

    private var currentSubtitleOffset: Long = 0

    override fun setSubtitleOffset(offset: Long) {
        currentSubtitleOffset = offset
        CustomDecoder.subtitleOffset = offset
        if (currentTextRenderer?.state == STATE_ENABLED || currentTextRenderer?.state == STATE_STARTED) {
            exoPlayer?.currentPosition?.also { pos ->
                // This seems to properly refresh all subtitles
                // It needs to be done as all subtitle cues with timings are pre-processed
                currentTextRenderer?.resetPosition(pos, false)
            }
        }
    }

    override fun getSubtitleOffset(): Long {
        return currentSubtitleOffset
    }

    override fun getSubtitleCues(): List<SubtitleCue> {
        return currentSubtitleDecoder?.getSubtitleCues() ?: emptyList()
    }

    override fun getCurrentPreferredSubtitle(): SubtitleData? {
        return subtitleHelper.getAllSubtitles().firstOrNull { sub ->
            playerSelectedSubtitleTracks.any { (id, isSelected) ->
                isSelected && sub.getId() == id
            }
        }
    }

    override fun getAspectRatio(): Rational? {
        return exoPlayer?.videoFormat?.let { format ->
            Rational(format.width, format.height)
        }
    }

    override fun updateSubtitleStyle(style: SaveCaptionStyle) {
        subtitleHelper.setSubStyle(style)
    }

    override fun saveData() {
        Log.i(TAG, "saveData")
        updatedTime()

        exoPlayer?.let { exo ->
            playbackPosition = exo.currentPosition
            currentWindow = exo.currentMediaItemIndex
            isPlaying = exo.isPlaying
        }
    }

    private fun releasePlayer(saveTime: Boolean = true) {
        Log.i(TAG, "releasePlayer")
        eventLooperIndex += 1
        hasFatalPlaybackError = false
        // A released player cannot take an in-place renewal anymore.
        inPlaceRenewalPending = false
        if (saveTime)
            updatedTime()

        currentTextRenderer = null
        currentSubtitleDecoder = null

        exoPlayer?.apply {
            playWhenReady = false

            // This may look weird, however on some TV devices the audio does not stop playing
            // so this may fix it?
            try {
                pause()
            } catch (t: Throwable) {
                // No documented exception, but just to be extra safe
                logError(t)
            }
            offlineResumeListener?.let {
                removeListener(it)
                offlineResumeListener = null
            }
            playerListener?.let {
                removeListener(it)
                playerListener = null
            }
            // LiveHelper's map holds the player through its listener, so it is never freed otherwise
            LiveHelper.unregisterPlayer(this)
            stop()
            release()
        }
        assSupport?.release()
        assSupport = null
        //simpleCache?.release()

        exoPlayer = null
        event(PlayerAttachedEvent(null))
        //simpleCache = null
    }

    override fun onStop() {
        Log.i(TAG, "onStop")

        saveData()
        if (!isAudioOnlyBackground) {
            handleEvent(CSPlayerEvent.Pause, PlayerEventSource.Player)
        }
        //releasePlayer()
    }

    override fun onPause() {
        Log.i(TAG, "onPause")
        saveData()
        if (!isAudioOnlyBackground) {
            handleEvent(CSPlayerEvent.Pause, PlayerEventSource.Player)
        }
        //releasePlayer()
    }

    override fun onResume(context: Context) {
        isAudioOnlyBackground = false
        if (exoPlayer == null)
            reloadPlayer(context)
    }

    override fun release() {
        pendingPreview = null
        imageGenerator.release()
        releasePlayer()
    }

    override fun setPlaybackSpeed(speed: Float) {
        playBackSpeed = speed
        exoPlayer?.setPlaybackSpeed(speed)
    }

    companion object {
        private const val CRONET_TIMEOUT_MS = 15_000
        private const val SKIP_CHAPTER_END_MARGIN_MS = 500L

        /** Context of the stream currently being played, used for seamless in-place URL swaps. */
        @Volatile
        private var activeRequestContext: StreamRequestContext? = null

        private val AUDIO_FILE_EXTENSIONS = listOf(
            ".mp3", ".m4a", ".m4b", ".aac", ".flac", ".wav", ".ogg", ".oga",
            ".opus", ".wma", ".aiff", ".aif", ".alac", ".ape", ".amr", ".caf",
        )

        /**
         * Single shared engine, to minimize the overhead of maintaining many as:
         * 1. Cpu time/Startup time
         * 2. Mem consumption/GC
         * 3. Disk usage, as we simply use the same folder
         * */
        @Volatile
        private var cronetEngine: CronetEngine? = null

        /**
         * How many active sessions we have.
         *
         * However in reality it should never go negative or be more than 1,
         * but this makes more sense architecturally.
         * */
        @Volatile
        private var activePlayers = 0

        /** Unique monotonically increasing id to keep track of the last release call */
        @Volatile
        private var cronetReleasedId = 0

        fun releaseCronetEngine() {
            if (cronetEngine == null) return

            // Delayed release, as we do not want to restart it when opening trailers ect
            val id = ++cronetReleasedId
            val posted = Handler(Looper.getMainLooper()).postDelayed({
                // This might get dropped, but that should be very rare
                // and should not affect it.
                releaseCronetEngineInstantly(id)
            }, 60_000) // 1min timeout before release

            // If not posted, then run instantly
            if (!posted) {
                releaseCronetEngineInstantly(id)
            }
        }

        private fun releaseCronetEngineInstantly(id: Int) {
            // We should release if and only if this was the last call, and
            // there is no active players
            if (activePlayers == 0 && id == cronetReleasedId) {
                try {
                    cronetEngine?.shutdown()
                } catch (t: Throwable) {
                    logError(t)
                } finally {
                    Log.d(TAG, "CronetEngine shutdown")
                    // Even if it fails to shutdown, the GC should take care of it
                    cronetEngine = null
                }
            }
        }

        /**
         * Setting this variable is permanent across app sessions.
         **/
        var preferredAudioTrackLanguage: String? = null
            get() {
                return field ?: getKey<String>(
                    "$currentAccount/$PREFERRED_AUDIO_LANGUAGE_KEY",
                    field
                )?.also {
                    field = it
                }
            }
            set(value) {
                setKey("$currentAccount/$PREFERRED_AUDIO_LANGUAGE_KEY", value)
                field = value
            }

        @Volatile
        private var simpleCache: SimpleCache? = null

        /** Guards the shared singletons below so only one thread ever builds them. */
        private val initLock = Any()

        /** True while [tryCreateEngine] is building on another thread. */
        @Volatile
        private var cronetBuilding = false

        /** True while the media cache is being created on another thread. */
        @Volatile
        private var simpleCacheBuilding = false

        /**
         * How much media must be buffered before playback starts, and before it resumes
         * after a rebuffer. Media3 defaults to 2500/5000 ms, which on HLS costs one to
         * three segments of wall clock before the first frame appears (~2-6 s). Starting
         * after ~1 s still yields a stable first frame and is the single biggest startup
         * win for both live and static playback.
         */
        private const val BUFFER_FOR_PLAYBACK_MS = 1_000
        private const val BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS = 2_500

        /// Create a small factory for small things, no cache, no cronet
        private fun createOnlineSource(
            headers: Map<String, String>?,
            interceptor: Interceptor?
        ): HttpDataSource.Factory {
            val client = if (interceptor == null) {
                app.baseClient
            } else {
                app.baseClient.newBuilder()
                    .addInterceptor(interceptor)
                    .build()
            }
            val source = OkHttpDataSource.Factory(client).setUserAgent(USER_AGENT)

            if (!headers.isNullOrEmpty()) {
                source.setDefaultRequestProperties(headers)
            }
            return source
        }

        fun tryCreateEngine(context: Context, diskCacheSize: Long): CronetEngine? {
            // Fast case, no need to recreate it
            cronetEngine?.let {
                return it
            }

            // [warmUp] is already building the engine on a background thread. Never block
            // this thread (usually the main one) waiting for it: the caller falls back to
            // OkHttp for this single play instead of stalling the UI.
            if (cronetBuilding) return null
            synchronized(initLock) {
                cronetEngine?.let { return it }
                if (cronetBuilding) return null
                cronetBuilding = true
            }

            // https://gist.github.com/ShivamKumarJha/3c8398b47053ae05112d2a8f8b5de531
            return try {
                val cacheDirectory = File(context.cacheDir, "CronetEngine")
                cacheDirectory.deleteRecursively()
                if (!cacheDirectory.exists()) {
                    cacheDirectory.mkdirs()
                }
                CronetEngine.Builder(context)
                    .enableBrotli(true)
                    .enableHttp2(true)
                    .enableQuic(true)
                    .setStoragePath(cacheDirectory.absolutePath)
                    .setLibraryLoader(null)
                    .enableHttpCache(CronetEngine.Builder.HTTP_CACHE_DISK, diskCacheSize)
                    .build().also { buildEngine ->
                        Log.d(
                            TAG,
                            "Created CronetEngine with cache at ${cacheDirectory.absolutePath}"
                        )
                        cronetEngine = buildEngine
                    }
            } catch (t: Throwable) {
                logError(t)
                // Something went wrong, so we use the backup okhttp
                null
            } finally {
                cronetBuilding = false
            }
        }

        private fun createVideoSource(
            link: ExtractorLink,
            engine: CronetEngine?,
            interceptor: Interceptor?,
        ): DataSource.Factory {
            val requestContext = StreamRequestContext.from(link)
            // The WebView stores the CDN's CloudFront/Akamai signed cookies when the site's own
            // player loads the master. Re-read them now: the headers saved at detection time were
            // captured before that response arrived, so variant/segment requests would otherwise
            // 403 with MissingKey and stall the first frames.
            val webViewCookies = runCatching {
                android.webkit.CookieManager.getInstance().getCookie(link.url)
            }.getOrNull()
            val mergedCookie = StreamRequestContext.mergeCookieHeaders(
                StreamRequestContext.findHeader(requestContext.headers, "Cookie"),
                webViewCookies,
            )
            if (!mergedCookie.isNullOrBlank()) {
                val key = requestContext.headers.keys.firstOrNull { it.equals("Cookie", true) }
                    ?: "Cookie"
                requestContext.updateStream(link.url, mapOf(key to mergedCookie))
            }
            activeRequestContext = requestContext
            val userAgent = requestContext.userAgent ?: USER_AGENT

            val source: HttpDataSource.Factory = if (interceptor == null) {
                if (engine == null) {
                    Log.d(TAG, "Using OkHttpDataSource for ${StreamRequestContext.safeTarget(link.url)}")
                    OkHttpDataSource.Factory(
                        if (STREAM_REQUEST_DEBUG_LOGS) attachStreamHttpLogging(app.baseClient)
                        else app.baseClient
                    ).setUserAgent(userAgent)
                } else {
                    Log.d(TAG, "Using CronetDataSource for ${StreamRequestContext.safeTarget(link.url)}")
                    CronetDataSource.Factory(engine, Executors.newSingleThreadExecutor())
                        .setUserAgent(userAgent)
                        .setConnectionTimeoutMs(CRONET_TIMEOUT_MS)
                        .setReadTimeoutMs(CRONET_TIMEOUT_MS)
                        .setResetTimeoutOnRedirects(true)
                        .setHandleSetCookieRequests(true)
                }
            } else {
                Log.d(TAG, "Using OkHttpDataSource for ${StreamRequestContext.safeTarget(link.url)}")
                val client = app.baseClient.newBuilder()
                    .addInterceptor(interceptor)
                    .build()
                OkHttpDataSource.Factory(
                    if (STREAM_REQUEST_DEBUG_LOGS) attachStreamHttpLogging(client) else client
                ).setUserAgent(userAgent)
            }

            // Provider-supplied defaults for plain loads (e.g. subtitles go through
            // createOnlineSource, this factory is only used for the media stream).
            // Adds the headers from the provider, e.g Authorization.
            source.setDefaultRequestProperties(requestContext.headers)

            // Stream-scoped request context: applied to every request the Media3 HLS
            // lifecycle makes (playlists, refreshes, segments, keys) so provider headers
            // survive redirect and playlist-derived DataSpecs instead of only covering
            // the initial request. Per-DataSpec headers still win over this context.
            val resolving = ResolvingDataSource.Factory(
                source,
                createStreamRequestResolver(requestContext),
            )
            // CDN workers that accept only open-ended ranges must still work with Media3's
            // finite-length DataSpecs (used by the cache and some extractors).
            return OpenEndedRangeDataSource.Factory(resolving)
        }

        private fun Context.createOfflineSource(): DataSource.Factory {
            return DefaultDataSource.Factory(
                this,
                DefaultHttpDataSource.Factory().setUserAgent(USER_AGENT)
            )
        }

        private fun getCache(context: Context, cacheSize: Long): SimpleCache? {
            // A zero-sized cache still writes every block to disk and evicts it again
            // immediately, so simply do not create one.
            if (cacheSize <= 0L) return null
            return try {
                val databaseProvider = StandaloneDatabaseProvider(context)
                SimpleCache(
                    File(
                        context.cacheDir, "exoplayer"
                    ).also { deleteFileOnExit(it) }, // Ensures always fresh file
                    LeastRecentlyUsedCacheEvictor(cacheSize),
                    databaseProvider
                )
            } catch (e: Exception) {
                logError(e)
                null
            }
        }

        /**
         * Returns the shared media cache, creating it at most once.
         *
         * Returns null while another thread (the warm-up) is still building it, so a play
         * started during warm-up simply runs without a cache instead of blocking the caller.
         */
        private fun getSimpleCache(context: Context, cacheSize: Long): SimpleCache? {
            simpleCache?.let { return it }
            if (simpleCacheBuilding) return null
            synchronized(initLock) {
                simpleCache?.let { return it }
                if (simpleCacheBuilding) return null
                simpleCacheBuilding = true
            }
            return try {
                getCache(context, cacheSize)?.also { simpleCache = it }
            } finally {
                simpleCacheBuilding = false
            }
        }

        private fun getMediaItemBuilder(mimeType: String):
                MediaItem.Builder {
            return MediaItem.Builder()
                //Replace needed for android 6.0.0  https://github.com/google/ExoPlayer/issues/5983
                .setMimeType(mimeType)
        }

        private fun getMediaItem(mimeType: String, uri: Uri): MediaItem {
            return getMediaItemBuilder(mimeType).setUri(uri).build()
        }

        private fun getMediaItem(mimeType: String, url: String): MediaItem {
            return getMediaItemBuilder(mimeType).setUri(url).build()
        }

        private fun getTrackSelector(context: Context, maxVideoHeight: Int?, tunnelingEnabled : Boolean): TrackSelector {
            val trackSelector = DefaultTrackSelector(context)
            trackSelector.parameters = trackSelector.buildUponParameters()
                // This will not force higher quality videos to fail
                // but will make the m3u8 pick the correct preferred
                .setMaxVideoSize(Int.MAX_VALUE, maxVideoHeight ?: Int.MAX_VALUE)
                .setPreferredAudioLanguage(null)
                .setTunnelingEnabled(tunnelingEnabled)
                .build()
            return trackSelector
        }

        private var currentSubtitleDecoder: CustomSubtitleDecoderFactory? = null
        private var currentTextRenderer: TextRenderer? = null
    }

    private fun getCurrentTimestamp(writePosition: Long? = null): VideoSkipStamp? {
        val position = writePosition ?: this@CS3IPlayer.getPosition() ?: return null
        for (lastTimeStamp in lastTimeStamps) {
            if (lastTimeStamp.timestamp.startMs <= position && (position + (toleranceBeforeUs / 1000L) + 1) < lastTimeStamp.timestamp.endMs) {
                return lastTimeStamp
            }
        }
        return null
    }

    fun updatedTime(
        writePosition: Long? = null,
        source: PlayerEventSource = PlayerEventSource.Player
    ) {
        val position = writePosition ?: exoPlayer?.currentPosition

        getCurrentTimestamp(position)?.let { timestamp ->
            event(TimestampInvokedEvent(timestamp, source))
        }

        val duration = exoPlayer?.contentDuration
        if (duration != null && position != null) {
            event(
                PositionEvent(
                    source,
                    fromMs = exoPlayer?.currentPosition ?: 0,
                    position,
                    duration
                )
            )
        }
    }

    override fun seekTime(time: Long, source: PlayerEventSource) {
        exoPlayer?.seekTime(time, source)
    }

    override fun seekTo(time: Long, source: PlayerEventSource) {
        if (isMediaSeekable) {
            updatedTime(time, source)
            exoPlayer?.seekTo(time)
        } else {
            Log.i(TAG, "Media is not seekable, we can not seek to $time")
        }
    }

    private fun ExoPlayer.seekTime(time: Long, source: PlayerEventSource) {
        if (isMediaSeekable) {
            updatedTime(currentPosition + time, source)
            seekTo(currentPosition + time)
        } else {
            Log.i(TAG, "Media is not seekable, we can not seek to $time")
        }
    }

    override fun handleEvent(event: CSPlayerEvent, source: PlayerEventSource) {
        Log.i(TAG, "handleEvent ${event.name}")
        try {
            exoPlayer?.apply {
                when (event) {
                    CSPlayerEvent.Play -> {
                        if (source == PlayerEventSource.UI) userPaused = false
                        event(PlayEvent(source))
                        // Always carry the play intent explicitly. A player rebuilt while
                        // buffering can be sitting in STATE_IDLE with playWhenReady=false; in
                        // that state a bare play() is not enough to make it start again.
                        playWhenReady = true
                        // If the player was stopped (e.g. notification dismissed) it lands in
                        // STATE_IDLE. A bare play() call is a no-op in that state, re-prepare and
                        // then resume to the current position once we are in STATE_READY again.
                        if (playbackState == Player.STATE_IDLE) {
                            val seekPosition = currentPosition
                            exoPlayer?.addListener(object : Player.Listener {
                                private var seekApplied = false
                                override fun onPlaybackStateChanged(playbackState: Int) {
                                    if (seekApplied || playbackState != Player.STATE_READY) return
                                    seekApplied = true
                                    exoPlayer?.seekTo(currentWindow, seekPosition)
                                    exoPlayer?.removeListener(this)
                                }
                            })
                            prepare()
                        }
                        play()
                    }

                    CSPlayerEvent.Pause -> {
                        if (source == PlayerEventSource.UI) userPaused = true
                        event(PauseEvent(source))
                        pause()
                    }

                    CSPlayerEvent.ToggleMute -> {
                        if (volume <= 0) {
                            //is muted
                            volume = lastMuteVolume
                        } else {
                            // is not muted
                            lastMuteVolume = volume
                            volume = 0f
                        }
                    }

                    CSPlayerEvent.PlayPauseToggle -> {
                        if (isPlaying) {
                            handleEvent(CSPlayerEvent.Pause, source)
                        } else {
                            handleEvent(CSPlayerEvent.Play, source)
                        }
                    }

                    CSPlayerEvent.SeekForward -> seekTime(seekActionTime, source)

                    CSPlayerEvent.SeekBack -> seekTime(-seekActionTime, source)

                    CSPlayerEvent.Restart -> seekTo(0, source)

                    CSPlayerEvent.NextEpisode -> event(
                        EpisodeSeekEvent(
                            offset = 1,
                            source = source
                        )
                    )

                    CSPlayerEvent.PrevEpisode -> event(
                        EpisodeSeekEvent(
                            offset = -1,
                            source = source
                        )
                    )

                    CSPlayerEvent.SkipCurrentChapter -> {
                        //val dur = this@CS3IPlayer.getDuration() ?: return@apply
                        getCurrentTimestamp()?.let { lastTimeStamp ->
                            if (lastTimeStamp.skipToNextEpisode) {
                                handleEvent(CSPlayerEvent.NextEpisode, source)
                            } else {
                                // A small margin past the end so the last frames
                                // of the skipped section are not shown
                                seekTo(lastTimeStamp.timestamp.endMs + SKIP_CHAPTER_END_MARGIN_MS)
                            }
                            event(TimestampSkippedEvent(timestamp = lastTimeStamp, source = source))
                        }
                    }

                    CSPlayerEvent.PlayAsAudio -> {
                        isAudioOnlyBackground = true
                        activity?.moveTaskToBack(false)
                    }
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "handleEvent error", t)
            event(ErrorEvent(t))
        }
    }

    // we want to push metadata when loading torrents, so we just set up a looper that loops until
    // the index changes, this way only 1 looper is active at a time, and modifying eventLooperIndex
    // will kill any active loopers
    private var eventLooperIndex = 0
    private fun torrentEventLooper(hash: String) = ioSafe {
        eventLooperIndex += 2
        // very shitty, but should work fine
        // release player is called once for the new link
        val currentIndex = eventLooperIndex + 1
        while (eventLooperIndex <= currentIndex && eventHandler != null) {
            try {
                val status = Torrent.get(hash)
                event(
                    DownloadEvent(
                        connections = status.activePeers,
                        downloadSpeed = status.downloadSpeed?.toLong()!!,
                        totalBytes = status.torrentSize!!,
                        downloadedBytes = status.bytesRead!!,
                    )
                )
            } catch (_: NullPointerException) {
            } catch (t: Throwable) {
                logError(t)
            }
            delay(1000)
        }
    }

    private fun buildExoPlayer(
        context: Context,
        mediaItemSlices: List<MediaItemSlice>,
        subSources: List<SingleSampleMediaSource>,
        currentWindow: Int,
        playbackPosition: Long,
        playBackSpeed: Float,
        subtitleOffset: Long,
        cacheSize: Long,
        videoBufferMs: Long,
        onlineSource: DataSource.Factory? = null,
        playWhenReady: Boolean = true,
        trackSelector: TrackSelector? = null,
        /**
         * Sets the m3u8 preferred video quality, will not force stop anything with higher quality.
         * Does not work if trackSelector is defined.
         **/
        maxVideoHeight: Int? = null,
        tunnelingEnabled : Boolean,
        /** External audio tracks to merge with the video */
        audioSources: List<MediaSource> = emptyList()
    ): ExoPlayer {
        // One libass instance per player
        assSupport?.release()
        val libass = LibassSubtitleSupport.createIfEnabled(context)
        assSupport = libass

        val exoPlayerBuilder =
            ExoPlayer.Builder(context)
                // ExoPlayer's default bandwidth meter is an app-wide singleton. That makes a
                // newly switched source inherit the previous source's measured throughput and
                // jump straight to its quality. Give every player its own meter so each source
                // starts from its own estimate and ramps up naturally.
                .setBandwidthMeter(DefaultBandwidthMeter.Builder(context).build())
                .setMediaSourceFactory(
                    DefaultMediaSourceFactory(context)
                        .setLiveTargetOffsetMs(PREFERRED_LIVE_OFFSET)
                        .setLoadErrorHandlingPolicy(TransientLoadErrorHandlingPolicy())
                )
                .setLivePlaybackSpeedControl(
                    DefaultLivePlaybackSpeedControl.Builder()
                        .setFallbackMaxPlaybackSpeed(1.03f)
                        .setFallbackMinPlaybackSpeed(0.97f)
                        .build()
                )
                .setRenderersFactory { eventHandler, videoRendererEventListener, audioRendererEventListener, _, metadataRendererOutput ->
                    val settings = AppSettings(context)

                    // Always build the compressor and keep it in the audio pipeline, even when
                    // the feature is currently disabled. This is what makes the compressor
                    // usable — and its dialog reachable from the player controls — instantly on
                    // a video that is already playing, instead of only after reopening the
                    // player. When disabled the processor copies samples through unchanged.
                    val isCompressorEnabled = settings.player.compressorEnabled.get()
                    val activeCompressor = DynamicRangeCompressor().apply {
                        restoreSavedSettings()
                        // The feature toggle wins on a fresh player: when the feature is off the
                        // compressor stays in passthrough no matter what the dialog saved.
                        enabled = enabled && isCompressorEnabled
                    }
                    compressor = activeCompressor

                    val audioDecoding = when (settings.player.audioSoftwareDecoding.get()) {
                        SoftwareDecoding.Automatic -> DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
                        SoftwareDecoding.Hardware -> DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF
                        SoftwareDecoding.HardwareThenSoftware -> DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
                        SoftwareDecoding.SoftwareThenHardware -> DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
                    }

                    val videoDecoding = when (settings.player.videoSoftwareDecoding.get()) {
                        SoftwareDecoding.Automatic ->
                            // We do not want TV to have software decoding, because of crashes
                            if (isLayout(PHONE or EMULATOR)) {
                                DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
                            } else {
                                DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF
                            }

                        SoftwareDecoding.Hardware -> DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF
                        SoftwareDecoding.HardwareThenSoftware -> DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
                        SoftwareDecoding.SoftwareThenHardware -> DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
                    }

                    val factory =
                        if (videoDecoding != DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF || audioDecoding != DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF) {
                            CustomRenderersFactory(
                                context,
                                compressor,
                                audioDecoding = audioDecoding,
                                videoDecoding = videoDecoding
                            ).apply {
                                setEnableDecoderFallback(true)
                            }
                        } else {
                            // No extension renderers are needed, but the compressor must stay in
                            // the audio pipeline so it can be toggled while playback is running.
                            object : DefaultRenderersFactory(context) {
                                @OptIn(UnstableApi::class)
                                override fun buildAudioSink(
                                    ctx: Context,
                                    enableFloatOutput: Boolean,
                                    enableAudioTrackPlaybackParams: Boolean
                                ) = DefaultAudioSink.Builder(ctx)
                                    .setEnableFloatOutput(enableFloatOutput)
                                    .setEnableAudioOutputPlaybackParameters(
                                        enableAudioTrackPlaybackParams
                                    )
                                    .setAudioProcessors(arrayOf<AudioProcessor>(activeCompressor))
                                    .build()
                            }
                        }

                    val style = CustomDecoder.style
                    // Custom TextOutput to apply cue styling and rules to all subtitles
                    val customTextOutput = TextOutput { cue ->
                        // Do not remove filterNotNull as Java typesystem is fucked
                        val (bitmapCues, textCues) = cue.cues.toList()
                            .partition { it.bitmap != null }

                        val styledBitmapCues = bitmapCues.map { bitmapCue ->
                            bitmapCue
                                .buildUpon()
                                .fixSubtitleAlignment()
                                .applyStyle(style)
                                .build()
                        }

                        // Reuse memory, to avoid many allocations
                        val set = HashSet<CharSequence>()
                        val buffer = StringBuilder()

                        // Move cues into one single one
                        // This is to prevent text overlap in vtt (and potentially other) subtitle files
                        val styledTextCues = textCues.groupBy {
                            // Groups cues which share the same positon
                            it.lineAnchor to it.position.times(1000.0f).toInt()
                        }.mapNotNull { (_, entries) ->
                            set.clear()
                            buffer.clear()
                            var count = 0
                            for (x in entries) {
                                // Only allow non null text, otherwise we might have "a\n\nb"
                                val text = x.text ?: continue

                                // Prevent duplicate entries, this often happens when the subtitle file
                                // uses multiple text lines as outlines. Most commonly found in fansubs
                                // with fancy subtitle styling.
                                if (!set.add(text)) {
                                    continue
                                }
                                if (++count > 1) buffer.append('\n')

                                // Trim to avoid weird formatting if the last line ends with a newline
                                buffer.append(text.trim())
                            }

                            val combinedCueText = buffer.toString()

                            // Use the style of the first entry as the base
                            entries
                                .firstOrNull()
                                ?.buildUpon()
                                ?.setText(combinedCueText)
                                ?.fixSubtitleAlignment()
                                ?.applyStyle(style)
                                ?.build()
                        }

                        val combinedCues = styledBitmapCues + styledTextCues

                        subtitleHelper.subtitleView?.setCues(combinedCues)
                    }

                    factory.createRenderers(
                        eventHandler,
                        videoRendererEventListener,
                        audioRendererEventListener,
                        customTextOutput,
                        metadataRendererOutput
                    ).map {
                        if (it is TextRenderer) {
                            CustomDecoder.subtitleOffset = subtitleOffset
                            val decoder = CustomSubtitleDecoderFactory(libass)

                            @OptIn(ExperimentalApi::class)
                            val currentTextRenderer = TextRenderer(
                                customTextOutput,
                                eventHandler.looper,
                                decoder
                            ).apply {
                                // Required to make the decoder work with old subtitles
                                // Upgrade CustomSubtitleDecoderFactory when media3 supports it
                                experimentalSetLegacyDecodingEnabled(true)
                            }.also { renderer ->
                                currentTextRenderer = renderer
                                currentSubtitleDecoder = decoder
                            }
                            currentTextRenderer
                        } else
                            it
                    }.let { renderers ->
                        // libass needs the playback position for animations
                        val timeRenderer = libass?.timeRenderer
                        if (timeRenderer != null) renderers + timeRenderer else renderers
                    }.toTypedArray()
                }
                .setTrackSelector(
                    trackSelector ?: getTrackSelector(
                        context = context,
                        maxVideoHeight = maxVideoHeight,
                        tunnelingEnabled = tunnelingEnabled
                    )
                )
                // Allows any seeking to be +- 0.3s to allow for faster seeking
                .setSeekParameters(SeekParameters(toleranceBeforeUs, toleranceAfterUs))
                .setLoadControl(
                    DefaultLoadControl.Builder()
                        .setTargetBufferBytes(
                            if (cacheSize <= 0) {
                                DefaultLoadControl.DEFAULT_TARGET_BUFFER_BYTES
                            } else {
                                if (cacheSize > Int.MAX_VALUE) Int.MAX_VALUE else cacheSize.toInt()
                            }
                        )
                        .setBackBuffer(
                            30000,
                            true
                        )
                        .setBufferDurationsMs(
                            DefaultLoadControl.DEFAULT_MIN_BUFFER_MS,
                            if (videoBufferMs <= 0) {
                                DefaultLoadControl.DEFAULT_MAX_BUFFER_MS
                            } else {
                                videoBufferMs.toInt()
                            },
                            BUFFER_FOR_PLAYBACK_MS,
                            BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS
                        ).build()
                )

        val mediaSource = createMediaSource(
            context = context,
            mediaItemSlices = mediaItemSlices,
            subSources = subSources,
            audioSources = audioSources,
            onlineSource = onlineSource
        )

        return exoPlayerBuilder.build().apply {
            // Must be attached before setMediaSource
            assSupport?.attach(this)
            assSupport?.attachOverlay(subtitleHelper.exoPlayerView)
            setPlayWhenReady(playWhenReady)

            // This preserves watch history for VOD.
            // For live streams, playbackPosition is already TIME_UNSET,
            // so ExoPlayer automatically starts at the live edge.
            setMediaSource(mediaSource, playbackPosition)

            setHandleAudioBecomingNoisy(true)
            setPlaybackSpeed(playBackSpeed)

            addAnalyticsListener(tracksAnalyticsListener)

            addListener(object : Player.Listener {

                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState != Player.STATE_READY) return

                    val timeline = currentTimeline
                    if (timeline.isEmpty) return

                    val window = Timeline.Window()
                    timeline.getWindow(currentMediaItemIndex, window)

                    val wasLive = isLiveStream
                    isLiveStream = window.isLive
                    if (isLiveStream && !wasLive) {
                        this@CS3IPlayer.playBackSpeed = 1.0f
                    }
                    updateAudioOnlyStream(currentTracks)
                    setPlaybackSpeed(this@CS3IPlayer.playBackSpeed)
                    event(PlaybackSpeedChangedEvent(this@CS3IPlayer.getPlaybackSpeed()))
                }
            })
        }
    }

    /**
     * Builds the media source graph for the given slices without creating a player. Reusing it
     * for a renewal keeps the current surface, renderers and audio pipeline alive, so only the
     * timeline is replaced instead of the whole player.
     */
    private fun createMediaSource(
        context: Context,
        mediaItemSlices: List<MediaItemSlice>,
        subSources: List<SingleSampleMediaSource>,
        audioSources: List<MediaSource>,
        onlineSource: DataSource.Factory?,
    ): MediaSource {
        // Because "Java rules" the media3 team hates to do open classes so we have to copy paste the entire thing to add a custom extractor
        // This includes the updated MKV extractor that enabled seeking in formats where the seek information is at the back of the file
        val extractorFactor = UpdatedDefaultExtractorsFactory()
            .setFragmentedMp4ExtractorFlags(FragmentedMp4Extractor.FLAG_MERGE_FRAGMENTED_SIDX)
            .also { it.assSupport = assSupport }

        // Create an online connection with cache for all online sources. When the user has
        // not configured a cache, the previous code still created a 0-byte SimpleCache and
        // routed every block through it, adding disk traffic to the play path for nothing.
        val dataSourceFactory = if (onlineSource == null) {
            null
        } else {
            val cache = getSimpleCache(context, simpleCacheSize)
            if (cache != null) {
                // Cache enabled: route media through the disk cache, using the configured
                // onlineSource (Cronet/custom headers) as the upstream.
                CacheDataSource.Factory().apply {
                    setCache(cache)
                    setUpstreamDataSourceFactory(onlineSource)
                }
            } else {
                // No-cache mode: still use the configured network source so Cronet and
                // provider/custom headers apply to media requests, without storing media
                // segments on disk.
                onlineSource
            }
        }

        val loadErrorHandlingPolicy = TransientLoadErrorHandlingPolicy()

        // Applied to the factory that is actually used, so live starts [PREFERRED_LIVE_OFFSET]
        // behind the edge instead of ExoPlayer's (much larger) default target.
        val defaultMediaSourceFactory = (if (dataSourceFactory != null) {
            DefaultMediaSourceFactory(dataSourceFactory, extractorFactor)
        } else {
            DefaultMediaSourceFactory(context, extractorFactor)
        }).setLiveTargetOffsetMs(PREFERRED_LIVE_OFFSET)
            .setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)

        assSupport?.let { libass ->
            // Embedded MKV ASS tracks are drawn by libass instead of being converted to cues
            defaultMediaSourceFactory.setSubtitleParserFactory(
                libass.wrapParserFactory(DefaultSubtitleParserFactory())
            )
        }

        // If there is only one item then treat it as normal, if multiple: concatenate the items.
        val videoMediaSource = if (mediaItemSlices.size == 1) {
            val item = mediaItemSlices.first()

            item.drm?.let { drm ->
                when (drm.uuid) {
                    CLEARKEY_DRM_UUID.toJavaUuid() -> {
                        // Use headers from DrmMetadata for media requests
                        val client = dataSourceFactory ?: onlineSource
                            ?: throw IllegalArgumentException("Must supply onlineSource")
                        val drmCallback =
                            LocalMediaDrmCallback("{\"keys\":[{\"kty\":\"${drm.kty}\",\"k\":\"${drm.key}\",\"kid\":\"${drm.kid}\"}],\"type\":\"temporary\"}".toByteArray())
                        val manager = DefaultDrmSessionManager.Builder()
                            .setPlayClearSamplesWithoutKeys(true)
                            .setMultiSession(false)
                            .setKeyRequestParameters(drm.keyRequestParameters)
                            .setUuidAndExoMediaDrmProvider(
                                drm.uuid,
                                FrameworkMediaDrm.DEFAULT_PROVIDER
                            )
                            .build(drmCallback)

                        if (item.hls) {
                            HlsMediaSource.Factory(client)
                                .setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
                                .setDrmSessionManagerProvider { manager }
                                .createMediaSource(item.mediaItem)
                        } else {
                            DashMediaSource.Factory(client)
                                .setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
                                .setDrmSessionManagerProvider { manager }
                                .createMediaSource(item.mediaItem)
                        }
                    }

                    WIDEVINE_DRM_UUID.toJavaUuid(),
                    PLAYREADY_DRM_UUID.toJavaUuid() -> {
                        // Use headers from DrmMetadata for media requests
                        val client = dataSourceFactory ?: onlineSource
                            ?: throw IllegalArgumentException("Must supply onlineSource")
                        val drmCallback = HttpMediaDrmCallback(drm.licenseUrl, client)
                        val manager = DefaultDrmSessionManager.Builder()
                            .setPlayClearSamplesWithoutKeys(true)
                            .setMultiSession(true)
                            .setKeyRequestParameters(drm.keyRequestParameters)
                            .setUuidAndExoMediaDrmProvider(
                                drm.uuid,
                                FrameworkMediaDrm.DEFAULT_PROVIDER
                            )
                            .build(drmCallback)

                        if (item.hls) {
                            HlsMediaSource.Factory(client)
                                .setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
                                .setDrmSessionManagerProvider { manager }
                                .createMediaSource(item.mediaItem)
                        } else {
                            DashMediaSource.Factory(client)
                                .setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
                                .setDrmSessionManagerProvider { manager }
                                .createMediaSource(item.mediaItem)
                        }
                    }

                    else -> {
                        Log.e(
                            TAG,
                            "DRM Metadata class is not supported: ${drm::class.simpleName}"
                        )
                        null
                    }
                }
            } ?: run {
                defaultMediaSourceFactory.createMediaSource(item.mediaItem)
            }
        } else {
            try {
                val source = ConcatenatingMediaSource2.Builder()
                mediaItemSlices.forEach { item ->
                    source.add(
                        // The duration MUST be known for it to work properly, see https://github.com/google/ExoPlayer/issues/4727
                        ClippingMediaSource(
                            defaultMediaSourceFactory.createMediaSource(item.mediaItem),
                            item.durationUs
                        )
                    )
                }
                source.build()
            } catch (_: IllegalArgumentException) {
                @Suppress("DEPRECATION")
                val source =
                    ConcatenatingMediaSource() // FIXME figure out why ConcatenatingMediaSource2 seems to fail with Torrents only
                mediaItemSlices.forEach { item ->
                    source.addMediaSource(
                        // The duration MUST be known for it to work properly, see https://github.com/google/ExoPlayer/issues/4727
                        ClippingMediaSource(
                            defaultMediaSourceFactory.createMediaSource(item.mediaItem),
                            item.durationUs
                        )
                    )
                }
                source
            }
        }
        return if (subSources.isNotEmpty() || audioSources.isNotEmpty()) {
            MergingMediaSource(
                videoMediaSource,
                *subSources.toTypedArray(),
                *audioSources.toTypedArray()
            )
        } else {
            videoMediaSource
        }
    }

    private fun loadExo(
        context: Context,
        mediaSlices: List<MediaItemSlice>,
        subSources: List<SingleSampleMediaSource>,
        audioSources: List<MediaSource> = emptyList(),
        onlineSource: DataSource.Factory? = null,
        forcePlay: Boolean = false,
    ) {
        Log.i(TAG, "loadExo")
        val maxVideoHeight = getMaxVideoHeight(context)
        val settings = AppSettings(context)
        val tunnelingEnabled = settings.player.tunneledPlayback.get()
        try {
            hasUsedFirstRender = false
            isLiveStream = false
            audioOnlyStream = audioOnlyHint || urlAudioOnlyHint

            val playWhenReady = when {
                // A live source switch must continue playing, regardless of the global
                // "start paused" preference or the old player's state.
                forcePlay -> true
                settings.player.startPaused.get() -> false
                else -> isPlaying // this keeps the current state of the player
            }

            // ye this has to be a val for whatever reason
            // this makes no sense
            exoPlayer = buildExoPlayer(
                context,
                mediaSlices,
                subSources,
                currentWindow,
                playbackPosition,
                playBackSpeed,
                cacheSize = cacheSize,
                videoBufferMs = videoBufferMs,
                playWhenReady = playWhenReady,
                subtitleOffset = currentSubtitleOffset,
                maxVideoHeight = maxVideoHeight,
                audioSources = audioSources,
                onlineSource = onlineSource,
                tunnelingEnabled = tunnelingEnabled
            )

            event(PlayerAttachedEvent(exoPlayer))

            // For offline fragmented MP4s, FLAG_MERGE_FRAGMENTED_SIDX builds the SIDX seek map
            // incrementally as data is buffered. The initial seek may resolve before the full
            // seek map/duration is known. Re-apply saved position once the item is ready and
            // seekable, but never seek if it would be a no-op/invalid position.
            offlineResumeListener?.let { listener ->
                exoPlayer?.removeListener(listener)
                offlineResumeListener = null
            }
            val resumePlayerInstance = exoPlayer
            if (onlineSource == null && playbackPosition > 0L && resumePlayerInstance != null) {
                val resumeTarget = playbackPosition
                val resumeWindow = currentWindow
                offlineResumeListener = object : Player.Listener {
                    private var seekApplied = false
                    private var removed = false

                    private fun isCurrentListener(): Boolean =
                        offlineResumeListener === this

                    private fun removeFromOwningPlayer() {
                        if (removed) return
                        removed = true
                        seekApplied = true
                        if (isCurrentListener()) {
                            offlineResumeListener = null
                        }
                        runCatching { resumePlayerInstance.removeListener(this) }
                    }

                    private fun tryApplySeek(): Boolean {
                        if (seekApplied || removed) return true
                        if (!isCurrentListener() || exoPlayer !== resumePlayerInstance) {
                            removeFromOwningPlayer()
                            return true
                        }
                        val player = resumePlayerInstance
                        if (resumeTarget <= 0L) {
                            removeFromOwningPlayer()
                            return true
                        }
                        val duration = player.duration
                        val clampedTarget = if (duration > 0L && duration != TIME_UNSET) {
                            minOf(resumeTarget, (duration - 500L).coerceAtLeast(0L))
                        } else resumeTarget
                        val current = player.currentPosition
                        val needsSeek = !player.isCurrentMediaItemSeekable || kotlin.math.abs(current - clampedTarget) > 1500L
                        if (!needsSeek) {
                            removeFromOwningPlayer()
                            return true
                        }
                        if (!player.isCurrentMediaItemSeekable) return false
                        val timeline = player.currentTimeline
                        val windowIndex = when {
                            !timeline.isEmpty && resumeWindow in 0 until timeline.windowCount -> resumeWindow
                            !timeline.isEmpty -> player.currentMediaItemIndex.coerceIn(0, timeline.windowCount - 1)
                            else -> return false
                        }
                        timeline.getWindow(windowIndex, Timeline.Window())
                        seekApplied = true
                        player.seekTo(windowIndex, clampedTarget)
                        removeFromOwningPlayer()
                        return true
                    }

                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (!isCurrentListener() || exoPlayer !== resumePlayerInstance) {
                            removeFromOwningPlayer()
                            return
                        }
                        if (playbackState == Player.STATE_IDLE || playbackState == Player.STATE_ENDED) {
                            removeFromOwningPlayer()
                            return
                        }
                        if (playbackState != Player.STATE_READY) return
                        tryApplySeek()
                    }

                    override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                        if (!isCurrentListener() || exoPlayer !== resumePlayerInstance) {
                            removeFromOwningPlayer()
                            return
                        }
                        if (resumePlayerInstance.playbackState == Player.STATE_READY) {
                            tryApplySeek()
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        removeFromOwningPlayer()
                    }
                }.also { listener ->
                    resumePlayerInstance.addListener(listener)
                }
            }

            exoPlayer?.prepare()

            exoPlayer?.let { exo ->
                if (!suppressBufferingStatus) {
                    event(StatusEvent(CSPlayerLoading.IsBuffering, CSPlayerLoading.IsBuffering))
                }
                isPlaying = exo.isPlaying
            }

            // we want to avoid an empty exoplayer from sending events
            // this is because we need PlayerAttachedEvent to be called to render the UI
            // but don't really want the rest like Player.STATE_ENDED calling next episode
            if (mediaSlices.isEmpty() && subSources.isEmpty()) {
                return
            }

            LiveHelper.registerPlayer(exoPlayer)

            exoPlayer?.addListener(object : Player.Listener {
                override fun onTracksChanged(tracks: Tracks) {
                    safe {
                        updateAudioOnlyStream(tracks)
                        applyPendingVideoQuality(tracks)

                        val textTracks = tracks.groups.filter { it.type == TRACK_TYPE_TEXT }

                        playerSelectedSubtitleTracks =
                            textTracks.flatMapIndexed { groupIndex, group ->
                                getFormats(group, groupIndex).map { indexed ->
                                    indexed.trackId to group.isSelected
                                }
                            }

                        val exoPlayerReportedTracks =
                            textTracks.flatMapIndexed { groupIndex, group ->
                                getFormats(group, groupIndex)
                            }.mapNotNull { indexed ->
                                val format = indexed.format
                                val language = format.language ?: return@mapNotNull null
                                // Filter out non subs, already used subs and subs without languages
                                if (language.startsWith("-")) return@mapNotNull null

                                return@mapNotNull SubtitleData(
                                    // Nicer looking displayed names
                                    fromTagToLanguageName(language) ?: language,
                                    format.label ?: "",
                                    // See setPreferredTextLanguage
                                    indexed.trackId,
                                    SubtitleOrigin.EMBEDDED_IN_VIDEO,
                                    format.sampleMimeType ?: MimeTypes.APPLICATION_SUBRIP,
                                    emptyMap(),
                                    language,
                                )
                            }

                        event(EmbeddedSubtitlesFetchedEvent(tracks = exoPlayerReportedTracks))
                        event(TracksChangedEvent())
                        event(SubtitlesUpdatedEvent())
                    }
                }

                // fixme: Use onPlaybackStateChanged(int) and onPlayWhenReadyChanged(boolean, int) instead.
                @Suppress("OVERRIDE_DEPRECATION")
                override fun onPlayerStateChanged(playWhenReady: Boolean, playbackState: Int) {
                    // Only a source that is actually ready ends the suppressed-buffering window.
                    // An in-place swap passes through IDLE, and clearing the flag there would let
                    // the spinner flash over the held frame.
                    if (playbackState == Player.STATE_READY || playbackState == Player.STATE_ENDED) {
                        suppressBufferingStatus = false
                    }
                    exoPlayer?.let { exo ->
                        val nextStatus =
                            when (playbackState) {
                                Player.STATE_ENDED -> CSPlayerLoading.IsEnded
                                Player.STATE_BUFFERING -> CSPlayerLoading.IsBuffering
                                else -> if (exo.isPlaying) CSPlayerLoading.IsPlaying else CSPlayerLoading.IsPaused
                            }
                        // During a renewal clip handoff the spinner would flash between two
                        // otherwise continuous clips. Keep the previous UI status until READY.
                        if (playbackState != Player.STATE_BUFFERING || !suppressBufferingStatus) {
                            event(
                                StatusEvent(
                                    wasPlaying = if (isPlaying) CSPlayerLoading.IsPlaying else CSPlayerLoading.IsPaused,
                                    isPlaying = nextStatus,
                                )
                            )
                        }
                        isPlaying = exo.isPlaying
                    }

                    when (playbackState) {
                        Player.STATE_READY -> {
                            onRenderFirst()
                        }

                        else -> {}
                    }


                    if (playWhenReady) {
                        when (playbackState) {
                            Player.STATE_READY -> {

                            }

                            Player.STATE_ENDED -> {
                                event(VideoEndedEvent())
                            }

                            Player.STATE_BUFFERING -> {
                                updatedTime(source = PlayerEventSource.Player)
                            }

                            Player.STATE_IDLE -> {

                            }

                            else -> Unit
                        }
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    // If the Network fails then ignore the exception if the stream has started playing.
                    // This is to switch mirrors automatically if the stream has not been fetched, but
                    // allow playing the buffer without internet. The duration alone does not tell:
                    // a HLS playlist gives it before any of the video has loaded.
                    when {
                        error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
                                && exoPlayer?.duration != TIME_UNSET && hasUsedFirstRender -> {
                            exoPlayer?.prepare()
                        }

        error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW -> {
            exoPlayer?.seekToDefaultPosition()
            exoPlayer?.prepare()
        }

        error.cause is HlsPlaylistTracker.PlaylistStuckException -> {
            val position = exoPlayer?.currentPosition ?: exoPlayer?.duration ?: 0
            val aheadOfLive =
                LiveHelper.getLiveManager(exoPlayer)
                    ?.getTimeAheadOfLive(position) ?: 0

            if (aheadOfLive > 100) {
                exoPlayer?.seekTo(position - aheadOfLive)
            } else {
                exoPlayer?.seekToDefaultPosition()
            }

            exoPlayer?.prepare()
        }

        // Some CDNs (furiosamedia / PlayDrive) serve raw MPEG-TS as `.js`. A browser link or
        // Continue Watching card created before the stream was inspected can still carry the
        // HLS type, and ExoPlayer then reports 3002 while parsing TS bytes as a manifest.
        // Retry exactly once as progressive TS; real HLS playlists are unaffected.
        error.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED &&
                currentLink?.let { candidate ->
                    candidate.type == ExtractorLinkType.M3U8 &&
                            MediaSniffer.isAmbiguousCdnStream(candidate.url) &&
                            manifestFallbackTriedFor != candidate.url
                } == true -> {
            val link = currentLink ?: return
            manifestFallbackTriedFor = link.url
            ioSafe {
                val isTs = runCatching {
                    val headers = StreamRequestContext.from(link).headers.toMutableMap()
                    headers["Range"] = "bytes=0-"
                    if (headers.keys.none { it.equals("Referer", ignoreCase = true) }) {
                        MediaSniffer.refererFor(link.url, null)?.let { headers["Referer"] = it }
                    }
                    val response = app.get(link.url, headers = headers)
                    if (!response.isSuccessful) return@runCatching false
                    response.okhttpResponse.body.source().use {
                        MediaSniffer.looksLikeMpegTs(it.readByteArray(128 * 1024L))
                    }
                }.getOrDefault(false)
                Handler(Looper.getMainLooper()).post {
                    if (isTs) {
                        link.type = ExtractorLinkType.VIDEO
                        link.mimeType = "video/mp2t"
                        releasePlayer(false)
                        activity?.let { loadOnlinePlayer(it, link, retry = true) }
                    } else {
                        reportFatalPlayerError(error)
                    }
                }
            }
            return
        }

        else -> reportFatalPlayerError(error)
    }

    super.onPlayerError(error)
               }

                //override fun onCues(cues: MutableList<Cue>) {
                //    super.onCues(cues.map { cue -> cue.buildUpon().setText("Hello world").setSize(Cue.DIMEN_UNSET).build() })
                //}

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    super.onIsPlayingChanged(isPlaying)
                    if (isPlaying) {
                        event(RequestAudioFocusEvent())
                        onRenderFirst()
                    }
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    super.onPlaybackStateChanged(playbackState)
                    when (playbackState) {
                        Player.STATE_READY -> {

                        }

                        Player.STATE_ENDED -> {
                            // Only play next episode if autoplay is on (default)
                            if (PreferenceManager.getDefaultSharedPreferences(context)
                                    ?.getBoolean(
                                        context.getString(R.string.autoplay_next_key),
                                        true
                                    ) == true
                            ) {
                                handleEvent(
                                    CSPlayerEvent.NextEpisode,
                                    source = PlayerEventSource.Player
                                )
                            }
                        }

                        Player.STATE_BUFFERING -> {
                            updatedTime(source = PlayerEventSource.Player)
                        }

                        Player.STATE_IDLE -> {
                            // IDLE
                        }

                        else -> Unit
                    }
                }

                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    super.onVideoSizeChanged(videoSize)
                    event(ResizedEvent(height = videoSize.height, width = videoSize.width))
                }

                override fun onRenderedFirstFrame() {
                    super.onRenderedFirstFrame()
                    onRenderFirst()
                    // Release a frozen renewal frame only after ExoPlayer has drawn a real frame.
                    event(ClearFreezeFrameEvent())
                    updatedTime(source = PlayerEventSource.Player)
                }
            }.also { playerListener = it })
        } catch (t: Throwable) {
            Log.e(TAG, "loadExo error", t)
            event(ErrorEvent(t))
        }
    }

    private var lastTimeStamps: List<VideoSkipStamp> = emptyList()

    override fun addTimeStamps(timeStamps: List<VideoSkipStamp>) {
        lastTimeStamps = timeStamps
        timeStamps.forEach { timestamp ->
            exoPlayer?.createMessage { _, _ ->
                updatedTime(source = PlayerEventSource.Player)
                //if (payload is EpisodeSkip.SkipStamp) // this should always be true
                //    onTimestampInvoked?.invoke(payload)
            }
                ?.setLooper(Looper.getMainLooper())
                ?.setPosition(timestamp.timestamp.startMs)
                //?.setPayload(timestamp)
                ?.setDeleteAfterDelivery(false)
                ?.send()
        }
        updatedTime(source = PlayerEventSource.Player)
    }

    fun onRenderFirst() {
        if (hasUsedFirstRender) { // this insures that we only call this once per player load
            return
        }
        Log.i(TAG, "Rendered first frame")
        hasUsedFirstRender = true
        pendingPreview?.invoke()
        pendingPreview = null

        setPreferredSubtitles(currentSubtitles)
        val format = exoPlayer?.videoFormat
        val width = format?.width
        val height = format?.height
        if (height != null && width != null) {
            event(ResizedEvent(width = width, height = height))
            updatedTime()
            exoPlayer?.apply {
                requestedListeningPercentages?.forEach { percentage ->
                    createMessage { _, _ ->
                        updatedTime()
                    }
                        .setLooper(Looper.getMainLooper())
                        .setPosition(contentDuration * percentage / 100)
                        //   .setPayload(customPayloadData)
                        .setDeleteAfterDelivery(false)
                        .send()
                }
            }
        }
    }

    private fun loadOfflinePlayer(context: Context, data: ExtractorUri, forcePlay: Boolean = false) {
        Log.i(TAG, "loadOfflinePlayer")
        try {
            currentDownloadedFile = data

            val mediaItem = getMediaItem(MimeTypes.VIDEO_MP4, data.uri)
            val offlineSourceFactory = context.createOfflineSource()

            val (subSources, activeSubtitles) = getSubSources(
                offlineSourceFactory = offlineSourceFactory,
                subHelper = subtitleHelper,
                interceptor = null,
            )

            subtitleHelper.setActiveSubtitles(activeSubtitles.toSet())
            loadExo(
                context,
                listOf(MediaItemSlice(mediaItem, Long.MIN_VALUE)),
                subSources,
                forcePlay = forcePlay,
            )
        } catch (t: Throwable) {
            Log.e(TAG, "loadOfflinePlayer error", t)
            event(ErrorEvent(t))
        }
    }

    private fun getSubSources(
        offlineSourceFactory: DataSource.Factory?,
        subHelper: PlayerSubtitleHelper,
        interceptor: Interceptor?,
    ): Pair<List<SingleSampleMediaSource>, List<SubtitleData>> {
        val activeSubtitles = ArrayList<SubtitleData>()
        val subSources = subHelper.getAllSubtitles().mapNotNull { sub ->
            val subConfig = MediaItem.SubtitleConfiguration.Builder(sub.getFixedUrl().toUri())
                .setMimeType(sub.mimeType)
                .setLanguage("_${sub.name}")
                .setId(sub.getId())
                .setSelectionFlags(0)
                .build()
            when (sub.origin) {
                SubtitleOrigin.DOWNLOADED_FILE, SubtitleOrigin.EMBEDDED_IN_VIDEO -> {
                    if (offlineSourceFactory != null) {
                        activeSubtitles.add(sub)
                        SingleSampleMediaSource.Factory(offlineSourceFactory)
                            .createMediaSource(subConfig, TIME_UNSET)
                    } else {
                        null
                    }
                }

                SubtitleOrigin.URL -> {
                    val dataSourceFactory = createOnlineSource(sub.headers, interceptor)
                    activeSubtitles.add(sub)
                    SingleSampleMediaSource.Factory(dataSourceFactory)
                        .createMediaSource(subConfig, TIME_UNSET)
                }
            }
        }
        return Pair(subSources, activeSubtitles)
    }

    /**
     * Creates audio media sources from ExtractorLink's audioTracks
     * @param audioTracks List of audio tracks from ExtractorLink
     * @return List of MediaSource for audio tracks
     */
    private fun getAudioSources(
        audioTracks: List<AudioFile>,
        interceptor: Interceptor?,
    ): List<MediaSource> {
        return audioTracks.mapNotNull { audio ->
            try {
                val mediaItem = getMediaItem(MimeTypes.AUDIO_UNKNOWN, audio.url)
                val dataSourceFactory = createOnlineSource(audio.headers, interceptor)
                DefaultMediaSourceFactory(dataSourceFactory).createMediaSource(mediaItem)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to create audio source for ${audio.url}: ${e.message}")
                null
            }
        }
    }

    override fun isActive(): Boolean {
        return exoPlayer != null
    }

    override fun hasFatalError(): Boolean = hasFatalPlaybackError

    @MainThread
    private fun loadTorrent(context: Context, link: ExtractorLink) {
        ioSafe {
            // we check exoPlayer a lot here, and that is because we don't want to load exo after
            // the user has left the player, in the case that the user click back when this is
            // happening
            try {
                if (exoPlayer == null) return@ioSafe
                val (newLink, status) = Torrent.transformLink(link)
                val hash = status.hash
                if (exoPlayer == null) return@ioSafe
                runOnMainThread {
                    if (exoPlayer == null) return@runOnMainThread
                    releasePlayer()
                    if (hash != null) {
                        torrentEventLooper(hash)
                    }
                    loadOnlinePlayer(context, newLink)
                }
            } catch (t: Throwable) {
                event(ErrorEvent(t))
            }
        }
    }

    /** Progressive links must carry the real container MIME or ExoPlayer picks the MP4 extractor
     * for MKV/TS/WebM files and fails with a parser error (error 3002). Browser-detected links
     * carry the CDN Content-Type; URL extensions are only a fallback. */
    private fun videoMimeTypeFor(url: String, linkMimeType: String? = null): String {
        val reported = linkMimeType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (reported.isNotBlank()) {
            return when (reported) {
                "video/mkv", "video/x-matroska", "application/x-matroska" ->
                    MimeTypes.VIDEO_MATROSKA
                "video/mp2t", "video/mpegts", "video/mp2ts" -> "video/mp2t"
                "video/webm" -> MimeTypes.VIDEO_WEBM
                else -> if (reported.startsWith("video/")) reported else MimeTypes.VIDEO_MP4
            }
        }
        val name = url.substringBefore('?').substringBefore('#')
        val extension = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return when (extension) {
            "mkv", "mk3d" -> MimeTypes.VIDEO_MATROSKA
            "webm" -> MimeTypes.VIDEO_WEBM
            "ts", "m2ts", "mts", "mpegts" -> "video/mp2t"
            else -> MimeTypes.VIDEO_MP4
        }
    }

    /** Shared fatal-error path for unrecoverable playback failures, including failed recovery. */
    private fun reportFatalPlayerError(error: PlaybackException) {
        hasFatalPlaybackError = true
        PlayerPipHelper.updatePIPModeActions(
            activity = activity,
            status = CSPlayerLoading.IsPaused,
            pipEnabled = false,
            aspectRatio = null
        )
        event(ErrorEvent(error))
    }

    @SuppressLint("UnsafeOptInUsageError")
    @MainThread
    private fun loadOnlinePlayer(
        context: Context,
        link: ExtractorLink,
        retry: Boolean = false,
        forcePlay: Boolean = false,
        /** Renewal hint: replace the current player's source instead of releasing the player. */
        inPlace: Boolean = false,
    ) {
        Log.i(TAG, "loadOnlinePlayer name=${link.name} target=${StreamRequestContext.safeTarget(link.url)}")
        try {
            val mime = when (link.type) {
                ExtractorLinkType.M3U8 -> MimeTypes.APPLICATION_M3U8
                ExtractorLinkType.DASH -> MimeTypes.APPLICATION_MPD
                ExtractorLinkType.VIDEO -> videoMimeTypeFor(link.url, link.mimeType)
                ExtractorLinkType.TORRENT, ExtractorLinkType.MAGNET -> {
                    // we check settings first, todo cleanup
                    val default = TvType.entries.toTypedArray()
                        .sorted()
                        .filter { it != TvType.NSFW }
                        .map { it.ordinal }

                    val defaultSet = default.map { it.toString() }.toSet()
                    val currentPrefMedia = try {
                        PreferenceManager.getDefaultSharedPreferences(context)
                            .getStringSet(
                                context.getString(R.string.prefer_media_type_key),
                                defaultSet
                            )
                            ?.mapNotNull { it.toIntOrNull() ?: return@mapNotNull null }
                    } catch (_: Throwable) {
                        null
                    } ?: default

                    if (!currentPrefMedia.contains(TvType.Torrent.ordinal)) {
                        val errorMessage = context.getString(R.string.torrent_preferred_media)
                        event(ErrorEvent(ErrorLoadingException(errorMessage)))
                        return
                    }

                    if (Torrent.hasAcceptedTorrentForThisSession == false) {
                        val errorMessage = context.getString(R.string.torrent_not_accepted)
                        event(ErrorEvent(ErrorLoadingException(errorMessage)))
                        return
                    }
                    // load the initial UI, we require an exoPlayer to be alive
                    if (!retry) {
                        // this causes a *bug* that restarts all torrents from 0
                        // but I would call this a feature
                        releasePlayer()
                        loadExo(context, listOf(), listOf(), forcePlay = forcePlay)
                    }
                    event(
                        StatusEvent(
                            wasPlaying = CSPlayerLoading.IsPlaying,
                            isPlaying = CSPlayerLoading.IsBuffering
                        )
                    )

                    if (Torrent.hasAcceptedTorrentForThisSession == true) {
                        loadTorrent(context, link)
                        return
                    }

                    val builder: AlertDialog.Builder = AlertDialog.Builder(context)

                    val dialogClickListener =
                        DialogInterface.OnClickListener { _, which ->
                            when (which) {
                                DialogInterface.BUTTON_POSITIVE -> {
                                    Torrent.hasAcceptedTorrentForThisSession = true
                                    loadTorrent(context, link)
                                }

                                DialogInterface.BUTTON_NEGATIVE -> {
                                    Torrent.hasAcceptedTorrentForThisSession = false
                                    val errorMessage =
                                        context.getString(R.string.torrent_not_accepted)
                                    event(ErrorEvent(ErrorLoadingException(errorMessage)))
                                }
                            }
                        }

                    builder.setTitle(R.string.play_torrent_button)
                        .setMessage(R.string.torrent_info)
                        // Ensure that the user will not accidentally start a torrent session.
                        .setCancelable(false).setOnCancelListener {
                            val errorMessage = context.getString(R.string.torrent_not_accepted)
                            event(ErrorEvent(ErrorLoadingException(errorMessage)))
                        }
                        .setPositiveButton(R.string.ok, dialogClickListener)
                        .setNegativeButton(R.string.go_back, dialogClickListener)
                        .show().setDefaultFocus()

                    return
                }
            }

            currentLink = link

            if (ignoreSSL) {
                // Disables ssl check
                val sslContext: SSLContext = SSLContext.getInstance("TLS")
                sslContext.init(null, arrayOf(SSLTrustManager()), SecureRandom())
                sslContext.createSSLEngine()
                HttpsURLConnection.setDefaultHostnameVerifier { _: String, _: SSLSession ->
                    true
                }
                HttpsURLConnection.setDefaultSSLSocketFactory(sslContext.socketFactory)
            }


            val mediaItems = when (link) {
                is ExtractorLinkPlayList -> link.playlist.map {
                    MediaItemSlice(getMediaItem(mime, it.url), it.durationUs)
                }

                is DrmExtractorLink -> {
                    listOf(
                        // Single sliced list with unset length
                        MediaItemSlice(
                            getMediaItem(mime, link.url), Long.MIN_VALUE,
                            drm = DrmMetadata(
                                kid = link.kid,
                                key = link.key,
                                uuid = link.uuid.toJavaUuid(),
                                kty = link.kty,
                                licenseUrl = link.licenseUrl,
                                keyRequestParameters = link.keyRequestParameters,
                            ),
                            hls = link.type == ExtractorLinkType.M3U8
                        )
                    )
                }

                else -> listOf(
                    // Single sliced list with unset length
                    MediaItemSlice(getMediaItem(mime, link.url), Long.MIN_VALUE)
                )
            }

            // For DASH or HLS single streams (non-playlist), prefer the player's default
            // live position instead of starting at 0. Use TIME_UNSET to let ExoPlayer pick
            // the live/default position when no explicit start position was provided.
            if (playbackPosition == 0L && (link.type == ExtractorLinkType.M3U8 || link.type == ExtractorLinkType.DASH)) {
                playbackPosition = TIME_UNSET
            }

            val provider = getApiFromNameNull(link.source)
            val interceptor: Interceptor? = provider?.getVideoInterceptor(link)

            val onlineSourceFactory =
                createVideoSource(
                    link = link,
                    engine = tryCreateEngine(context, simpleCacheSize),
                    interceptor = interceptor
                )

            val offlineSourceFactory = context.createOfflineSource()

            val (subSources, activeSubtitles) = getSubSources(
                offlineSourceFactory = offlineSourceFactory,
                subHelper = subtitleHelper,
                interceptor = interceptor, // Backwards compatibility, needs a new api to work properly
            )

            // Create audio sources from ExtractorLink's audioTracks
            val audioSources = getAudioSources(
                audioTracks = link.audioTracks,
                interceptor = interceptor, // Backwards compatibility, needs a new api to work properly
            )

            subtitleHelper.setActiveSubtitles(activeSubtitles.toSet())

            // A renewal keeps the current ExoPlayer so its surface, renderers and audio sink
            // survive the CDN change. Only when nothing can be applied in place do we fall back
            // to a full rebuild.
            val appliedInPlace = inPlace && applyMediaSourceInPlace(
                context = context,
                mediaSlices = mediaItems,
                subSources = subSources,
                audioSources = audioSources,
                onlineSource = onlineSourceFactory,
                forcePlay = forcePlay,
            )
            if (!appliedInPlace) {
                if (inPlace) {
                    // The current player could not take the new source; rebuild it cleanly.
                    releasePlayer(false)
                }
                loadExo(
                    context = context,
                    mediaSlices = mediaItems,
                    subSources = subSources,
                    audioSources = audioSources,
                    onlineSource = onlineSourceFactory,
                    forcePlay = forcePlay,
                )
            }
        } catch (t: Throwable) {
            Log.e(TAG, "loadOnlinePlayer error", t)
            event(ErrorEvent(t))
        }
    }

    /**
     * Swaps the media source on the current player instead of releasing it. The player keeps its
     * surface, renderers and audio pipeline, so a CDN host/path change does not tear down the
     * decoder and the visible handoff has nothing to re-initialise.
     *
     * @return true when the current player accepted the new source.
     */
    private fun applyMediaSourceInPlace(
        context: Context,
        mediaSlices: List<MediaItemSlice>,
        subSources: List<SingleSampleMediaSource>,
        audioSources: List<MediaSource>,
        onlineSource: DataSource.Factory,
        forcePlay: Boolean,
    ): Boolean {
        val player = exoPlayer ?: return false
        return try {
            val mediaSource = createMediaSource(
                context = context,
                mediaItemSlices = mediaSlices,
                subSources = subSources,
                audioSources = audioSources,
                onlineSource = onlineSource,
            )
            // Live sources have their own timeline; always start them at the live edge.
            val startPosition = if (player.isCurrentMediaItemLive) TIME_UNSET else player.currentPosition
            val playWhenReady = forcePlay || player.playWhenReady || player.isPlaying

            // The new source will render its own first frame; until then keep the frozen frame.
            hasUsedFirstRender = false
            suppressBufferingStatus = true
            isLiveStream = false
            audioOnlyStream = audioOnlyHint || urlAudioOnlyHint

            player.setMediaSource(mediaSource, startPosition)
            player.playWhenReady = playWhenReady
            player.prepare()
            Log.i(TAG, "applyMediaSourceInPlace start=$startPosition play=$playWhenReady")
            true
        } catch (t: Throwable) {
            Log.e(TAG, "applyMediaSourceInPlace failed", t)
            false
        }
    }

    override fun updateActiveStreamUrl(url: String, headers: Map<String, String>?) {
        activeRequestContext?.updateStream(url, headers)
    }

    override fun requestFreezeFrame() = event(RequestFreezeFrameEvent())

    override fun clearFreezeFrame() = event(ClearFreezeFrameEvent())

    override fun beginSeamlessRenewal() {
        pendingVideoQuality = exoPlayer?.videoFormat?.let { format ->
            val width = format.width.takeIf { it != Format.NO_VALUE && it > 0 } ?: 0
            val height = format.height.takeIf { it != Format.NO_VALUE && it > 0 } ?: 0
            if (height > 0) width to height else null
        }
        suppressBufferingStatus = true
        inPlaceRenewalPending = true
    }

    /** Applies the rendition captured before a renewal once the new source reports its tracks. */
    private fun applyPendingVideoQuality(tracks: Tracks) {
        val pending = pendingVideoQuality ?: return
        val (width, height) = pending
        if (height <= 0) {
            pendingVideoQuality = null
            return
        }
        val candidates = tracks.groups
            .filter { it.type == TRACK_TYPE_VIDEO }
            .flatMap { group ->
                (0 until group.mediaTrackGroup.length).map { index ->
                    Triple(group.getTrackFormat(index), group, index)
                }
            }
        if (candidates.isEmpty()) return

        val exact = candidates.firstOrNull { (format, _, _) ->
            format.height == height && (width <= 0 || format.width == width)
        }
        val nearest = exact ?: candidates.minByOrNull { (format, _, _) ->
            val trackHeight = format.height.takeIf { it != Format.NO_VALUE } ?: Int.MAX_VALUE
            kotlin.math.abs(trackHeight - height)
        }
        exoPlayer?.let { player ->
            val parameters = player.trackSelectionParameters.buildUpon()
            if (nearest != null &&
                nearest.first.height != Format.NO_VALUE &&
                nearest.first.width != Format.NO_VALUE
            ) {
                parameters.setOverrideForType(
                    TrackSelectionOverride(nearest.second.mediaTrackGroup, nearest.third)
                )
            } else {
                parameters.setMaxVideoSize(width, height)
            }
            player.trackSelectionParameters = parameters.build()
        }
        pendingVideoQuality = null
    }

    override fun reloadPlayer(context: Context) {
        Log.i(TAG, "reloadPlayer")
        PlaybackTelemetry.recordReload()
        PlaybackTelemetry.logSummary(TAG, info = false)

        // A reload is not a fresh open: it must preserve whether the user was watching.
        // Capture playWhenReady before release() clears it, because isPlaying can be false
        // while a live source is still buffering even though playback was requested.
        val shouldResume = exoPlayer?.let { it.playWhenReady || it.isPlaying } ?: isPlaying
        releasePlayer(false)
        currentLink?.let {
            loadOnlinePlayer(context, it, forcePlay = shouldResume)
        } ?: currentDownloadedFile?.let {
            loadOfflinePlayer(context, it, forcePlay = shouldResume)
        }
    }

    private val tracksAnalyticsListener = object : AnalyticsListener {

        override fun onVideoInputFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            format: Format,
            decoderReuseEvaluation: DecoderReuseEvaluation?
        ) {
            event(TracksChangedEvent())
        }

        override fun onAudioInputFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            format: Format,
            decoderReuseEvaluation: DecoderReuseEvaluation?
        ) {
            event(TracksChangedEvent())
        }

        override fun onVideoDisabled(
            eventTime: AnalyticsListener.EventTime,
            decoderCounters: DecoderCounters
        ) {
            event(TracksChangedEvent())
        }

        override fun onAudioDisabled(
            eventTime: AnalyticsListener.EventTime,
            decoderCounters: DecoderCounters
        ) {
            event(TracksChangedEvent())
        }
    }

}
