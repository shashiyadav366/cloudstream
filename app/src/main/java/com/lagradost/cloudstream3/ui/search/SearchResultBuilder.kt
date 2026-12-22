package com.lagradost.cloudstream3.ui.search

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.KeyEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.cardview.widget.CardView
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.palette.graphics.Palette
import androidx.preference.PreferenceManager
import com.lagradost.cloudstream3.AnimeSearchResponse
import com.lagradost.cloudstream3.CardBadgeSearchResponse
import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.LiveSearchResponse
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.SearchQuality
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.isMovieType
import com.lagradost.cloudstream3.providers.customlivestream.CustomLiveStreamApi
import com.lagradost.cloudstream3.syncproviders.SyncAPI
import com.lagradost.cloudstream3.ui.settings.Globals.EMULATOR
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.utils.AppContextUtils.getNameFull
import com.lagradost.cloudstream3.utils.AppContextUtils.getShortSeasonText
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.DataStoreHelper.fixVisual
import com.lagradost.cloudstream3.utils.ImageLoader.loadImage
import com.lagradost.cloudstream3.utils.SubtitleHelper
import com.lagradost.cloudstream3.utils.UIHelper.colorFromAttribute
import com.lagradost.cloudstream3.utils.UIHelper.toPx
import com.lagradost.cloudstream3.utils.getImageFromDrawable
import java.util.Locale
import kotlin.math.roundToInt

object SearchResultBuilder {
    private val showCache: MutableMap<String, Boolean> = mutableMapOf()

    private enum class CardMode {
        MATCHUP,
        SINGLE,
        FALLBACK,
    }

    private enum class CardEventType {
        LIVE,
        UPCOMING_LEAGUE,
        INTERNATIONAL,
        WOMEN,
        TEST_MATCH,
        T10,
        FEATURED,
        SPECIAL,
    }

    /** The shared landscape card size the badge overlay was designed for. */
    private const val PUBLIC_CARD_REFERENCE_WIDTH_DP = 200f
    private const val PUBLIC_CARD_REFERENCE_HEIGHT_DP = 127f

    private val womenEventRegex =
        Regex("\\b(women|woman|womens?|females?)\\b", RegexOption.IGNORE_CASE)
    private val internationalEventRegex =
        Regex("\\b(internationals?|odis?|t20is?)\\b", RegexOption.IGNORE_CASE)
    private val testEventRegex = Regex("\\btests?\\b", RegexOption.IGNORE_CASE)
    private val t10EventRegex = Regex("\\bt\\s*10\\b", RegexOption.IGNORE_CASE)
    private val featuredEventRegex = Regex("\\bfeatureds?\\b", RegexOption.IGNORE_CASE)
    private val specialEventRegex = Regex("\\bspecials?\\b", RegexOption.IGNORE_CASE)
    private val leagueEventRegex = Regex("\\bleagues?\\b", RegexOption.IGNORE_CASE)

    /** Classifies only from feed-provided text and the displayed status. */
    private fun cardEventType(card: CardBadgeSearchResponse): CardEventType {
        val label = listOf(card.tournamentName, card.name).joinToString(" ").trim()
        return when {
            card.badge.equals("LIVE", ignoreCase = true) -> CardEventType.LIVE
            womenEventRegex.containsMatchIn(label) -> CardEventType.WOMEN
            internationalEventRegex.containsMatchIn(label) -> CardEventType.INTERNATIONAL
            testEventRegex.containsMatchIn(label) -> CardEventType.TEST_MATCH
            t10EventRegex.containsMatchIn(label) -> CardEventType.T10
            featuredEventRegex.containsMatchIn(label) -> CardEventType.FEATURED
            specialEventRegex.containsMatchIn(label) -> CardEventType.SPECIAL
            card.badge.equals("UPCOMING", ignoreCase = true) -> CardEventType.UPCOMING_LEAGUE
            leagueEventRegex.containsMatchIn(label) -> CardEventType.UPCOMING_LEAGUE
            else -> CardEventType.UPCOMING_LEAGUE
        }
    }

    fun updateCache(context: Context?) {
        if (context == null) return
        val settingsManager = PreferenceManager.getDefaultSharedPreferences(context)

        for (k in context.resources.getStringArray(R.array.poster_ui_options_values)) {
            showCache[k] = settingsManager.getBoolean(k, showCache[k] ?: true)
        }
    }

    private val ignoredImageQueryKeys = setOf(
        "fbclid",
        "gclid",
        "igshid",
        "mc_cid",
        "mc_eid",
        "ref",
        "ref_src",
        "source",
        "timestamp",
        "ts",
    )

    /** Canonicalizes image identity without collapsing different image paths. */
    private fun normalizeCardImageUrl(value: String?): String {
        val raw = value?.trim().orEmpty()
        if (raw.isBlank()) return ""
        return runCatching {
            val uri = Uri.parse(raw)
            val scheme = uri.scheme?.lowercase(Locale.ROOT).orEmpty()
            val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
            val port = if (uri.port != -1 && uri.port != 80 && uri.port != 443) {
                ":${uri.port}"
            } else {
                ""
            }
            val path = Uri.decode(uri.encodedPath.orEmpty()).trimEnd('/')
            val query = uri.encodedQuery
                ?.split('&')
                ?.mapNotNull { pair ->
                    val key = Uri.decode(pair.substringBefore('=')).lowercase(Locale.ROOT)
                    if (key.startsWith("utm_") || key in ignoredImageQueryKeys) {
                        null
                    } else {
                        Uri.decode(pair)
                    }
                }
                ?.sorted()
                ?.joinToString("&")
                .orEmpty()
            val fragment = Uri.decode(uri.fragment.orEmpty())
            buildString {
                if (scheme.isNotBlank()) append(scheme).append("://")
                if (host.isNotBlank()) append(host).append(port)
                append(path)
                if (query.isNotBlank()) append('?').append(query)
                if (fragment.isNotBlank()) append('#').append(fragment)
            }.ifBlank { raw.trimEnd('/') }
        }.getOrDefault(raw.trimEnd('/'))
    }

    private fun ImageView.setCardImage(url: String, show: Boolean) {
        if (!show || url.isBlank()) {
            loadImage(imageData = null as String?)
            setImageDrawable(null)
            isVisible = false
            return
        }
        isVisible = true
        loadImage(url)
    }

    /**
     * Returns how much the in-card badge overlay must shrink to fit the actual card.
     * It is capped at 1f so a badge card can never become larger than a normal card.
     */
    fun getPublicCardScale(widthPx: Int, heightPx: Int, density: Float): Float {
        if (widthPx <= 0 || heightPx <= 0 || density <= 0f) return 1f
        val widthScale = widthPx / (PUBLIC_CARD_REFERENCE_WIDTH_DP * density)
        val heightScale = heightPx / (PUBLIC_CARD_REFERENCE_HEIGHT_DP * density)
        val scale = if (widthScale < heightScale) widthScale else heightScale
        return scale.coerceIn(0.45f, 1f)
    }

    /** Fits in-card public event content to the shared landscape card size. */
    fun scalePublicCard(itemView: View, scale: Float) {
        val density = itemView.resources.displayMetrics.density
        val safeScale = scale.coerceIn(0.45f, 1f)

        fun px(dp: Float): Int = (dp * safeScale * density).roundToInt()

        fun View.setSquare(dp: Float) {
            layoutParams?.let { params ->
                params.width = px(dp)
                params.height = px(dp)
                layoutParams = params
            }
        }

        fun View.setTextPx(sp: Float) {
            (this as? TextView)?.setTextSize(
                TypedValue.COMPLEX_UNIT_PX,
                sp * safeScale * density,
            )
        }

        fun View.setTopMargin(dp: Float) {
            (layoutParams as? ViewGroup.MarginLayoutParams)?.let { params ->
                params.topMargin = px(dp)
                layoutParams = params
            }
        }

        fun View.setStartMargin(dp: Float) {
            (layoutParams as? ViewGroup.MarginLayoutParams)?.let { params ->
                params.leftMargin = px(dp)
                layoutParams = params
            }
        }

        fun View.setEndMargin(dp: Float) {
            (layoutParams as? ViewGroup.MarginLayoutParams)?.let { params ->
                params.rightMargin = px(dp)
                layoutParams = params
            }
        }

        listOfNotNull(
            itemView.findViewById<View>(R.id.card_single_team_ring),
            itemView.findViewById<View>(R.id.card_team_left_ring),
            itemView.findViewById<View>(R.id.card_team_right_ring),
        ).forEach { it.setSquare(90f) }

        itemView.findViewById<View>(R.id.card_team_vs)?.apply {
            layoutParams?.let { params ->
                params.width = px(10f)
                params.height = px(90f)
                layoutParams = params
            }
            setTextPx(16f)
        }
        itemView.findViewById<View>(R.id.card_status_dot)?.setSquare(6f)
        itemView.findViewById<View>(R.id.card_status_row)?.apply {
            setStartMargin(7f)
            setTopMargin(6f)
        }
        itemView.findViewById<View>(R.id.card_badge)?.apply {
            setStartMargin(4f)
            setTextPx(9f)
        }
        itemView.findViewById<TextView>(R.id.card_meta)?.apply {
            setTopMargin(6f)
            setEndMargin(7f)
            maxWidth = px(88f)
            setTextPx(9f)
        }
        itemView.findViewById<TextView>(R.id.card_tournament_name)?.apply {
            layoutParams?.let { params ->
                params.width = px(164f)
                layoutParams = params
            }
            setTopMargin(18f)
            setTextPx(8f)
        }
        itemView.findViewById<View>(R.id.card_team_matchup)
            ?.setPadding(0, px(18f), 0, px(2f))
        itemView.findViewById<View>(R.id.card_single_team_container)
            ?.setPadding(0, px(18f), 0, px(2f))
        itemView.findViewById<View>(R.id.card_team_left_name)?.setTextPx(9f)
        itemView.findViewById<View>(R.id.card_team_right_name)?.setTextPx(9f)
        itemView.findViewById<View>(R.id.card_single_team_name)?.setTextPx(8f)
    }

    @SuppressLint("StringFormatInvalid")
    fun bind(
        clickCallback: (SearchClickCallback) -> Unit,
        card: SearchResponse,
        position: Int,
        itemView: View,
        nextFocusUp: Int? = null,
        nextFocusDown: Int? = null,
        colorCallback: ((Palette) -> Unit)? = null
    ) {
        val cardView: ImageView = itemView.findViewById(R.id.imageView)
        val cardText: TextView? = itemView.findViewById(R.id.imageText)

        val textIsDub: TextView? = itemView.findViewById(R.id.text_is_dub)
        val textIsSub: TextView? = itemView.findViewById(R.id.text_is_sub)
        val textFlag: TextView? = itemView.findViewById(R.id.text_flag)
        val rating: TextView? = itemView.findViewById(R.id.text_rating)

        val textQuality: TextView? = itemView.findViewById(R.id.text_quality)
        val shadow: View? = itemView.findViewById(R.id.title_shadow)

        val bg: CardView = itemView.findViewById(R.id.background_card)
        val thumbBackground: View? = itemView.findViewById(R.id.card_thumbnail_background)
        val badgeView: TextView? = itemView.findViewById(R.id.card_badge)
        val statusDot: View? = itemView.findViewById(R.id.card_status_dot)
        val metaView: TextView? = itemView.findViewById(R.id.card_meta)
        val teamRow: View? = itemView.findViewById(R.id.card_team_row)
        val teamLeft: ImageView? = itemView.findViewById(R.id.card_team_left)
        val teamRight: ImageView? = itemView.findViewById(R.id.card_team_right)
        val teamVs: TextView? = itemView.findViewById(R.id.card_team_vs)
        val tournamentName: TextView? = itemView.findViewById(R.id.card_tournament_name)
        val teamLeftName: TextView? = itemView.findViewById(R.id.card_team_left_name)
        val teamRightName: TextView? = itemView.findViewById(R.id.card_team_right_name)
        val teamMatchup: View? = itemView.findViewById(R.id.card_team_matchup)
        val singleTeamContainer: View? = itemView.findViewById(R.id.card_single_team_container)
        val singleTeamLogo: ImageView? = itemView.findViewById(R.id.card_single_team_logo)
        val singleTeamName: TextView? = itemView.findViewById(R.id.card_single_team_name)

        val bar: ProgressBar? = itemView.findViewById(R.id.watchProgress)
        val playImg: ImageView? = itemView.findViewById(R.id.search_item_download_play)
        val episodeText: TextView? = itemView.findViewById(R.id.episode_text)
        val backgroundCard: View? = itemView.findViewById(R.id.background_card)

        // On touch layouts the card container has its own click listener, so it never receives
        // focus and the focus outline on the root would never show. Keep the card's selection
        // state in sync so the outline is drawn while the item is focused.
        if (backgroundCard != null) {
            backgroundCard.isDuplicateParentStateEnabled = true
        }

        // Do logic

        val badgeCard = card as? CardBadgeSearchResponse
        thumbBackground?.isVisible = badgeCard != null
        // Clear any live dot a recycled card title may still carry.
        cardText?.setCompoundDrawablesWithIntrinsicBounds(0, 0, 0, 0)
        badgeView?.isVisible = false
        statusDot?.isVisible = false
        metaView?.isVisible = false
        teamRow?.isVisible = false
        teamLeft?.isVisible = false
        teamRight?.isVisible = false
        teamVs?.isVisible = false
        tournamentName?.isVisible = false
        teamLeftName?.isVisible = false
        teamRightName?.isVisible = false
        teamMatchup?.isVisible = false
        singleTeamContainer?.isVisible = false
        singleTeamLogo?.isVisible = false
        singleTeamName?.isVisible = false
        cardView.scaleType = ImageView.ScaleType.CENTER_CROP
        cardView.setPadding(0, 0, 0, 0)
        if (badgeCard != null) {
            bg.setCardBackgroundColor(ContextCompat.getColor(itemView.context, R.color.darkBar))
        } else {
            bg.setCardBackgroundColor(itemView.context.colorFromAttribute(R.attr.primaryGrayBackground))
        }

        bar?.isVisible = false
        playImg?.isVisible = false
        textIsDub?.isVisible = false
        textIsSub?.isVisible = false
        textFlag?.isVisible = false
        rating?.isVisible = false
        episodeText?.isVisible = false

        val showSub = showCache[textIsDub?.context?.getString(R.string.show_sub_key)] ?: false
        val showDub = showCache[textIsDub?.context?.getString(R.string.show_dub_key)] ?: false
        val showTitle = showCache[cardText?.context?.getString(R.string.show_title_key)] ?: false
        val showEpisodeText = showCache[cardText?.context?.getString(R.string.show_episode_text_key)] ?: false
        val showHd = showCache[textQuality?.context?.getString(R.string.show_hd_key)] ?: false
        val showRatingView =
            showCache[textQuality?.context?.getString(R.string.show_rating_key)] ?: false
        if (card is SyncAPI.LibraryItem) {
            val ratingText = card.personalRating?.toStringNull(0.1, 10, 1)
            val showRating = !ratingText.isNullOrBlank()
            rating?.isVisible = showRating
            if (showRating) {
                rating?.text = ratingText
            }
        } else if (showRatingView) {
            val ratingText = card.score?.toStringNull(0.1, 10, 1)
            val showRating = !ratingText.isNullOrBlank()
            rating?.isVisible = showRating
            if (showRating) {
                rating?.text = ratingText
            }
        }

        shadow?.isVisible = showTitle && badgeCard == null

        when (card.quality) {
            SearchQuality.BlueRay -> R.string.quality_blueray
            SearchQuality.Cam -> R.string.quality_cam
            SearchQuality.CamRip -> R.string.quality_cam_rip
            SearchQuality.DVD -> R.string.quality_dvd
            SearchQuality.HD -> R.string.quality_hd
            SearchQuality.HQ -> R.string.quality_hq
            SearchQuality.HdCam -> R.string.quality_cam_hd
            SearchQuality.Telecine -> R.string.quality_tc
            SearchQuality.Telesync -> R.string.quality_ts
            SearchQuality.WorkPrint -> R.string.quality_workprint
            SearchQuality.SD -> R.string.quality_sd
            SearchQuality.FourK -> R.string.quality_4k
            SearchQuality.UHD -> R.string.quality_uhd
            SearchQuality.SDR -> R.string.quality_sdr
            SearchQuality.HDR -> R.string.quality_hdr
            SearchQuality.WebRip -> R.string.quality_webrip
            null -> null
        }?.let { textRes ->
            textQuality?.setText(textRes)
            textQuality?.isVisible = showHd
        } ?: run {
            textQuality?.isVisible = false
        }

        cardText?.text = card.name
        cardText?.isVisible =
            (showTitle || (badgeCard != null && episodeText != null)) && card.name.isNotBlank()
        if (badgeCard != null) {
            cardView.setCardImage("", false)
        } else {
            cardView.isVisible = true
            if (!card.posterUrl.isNullOrEmpty()) {
                cardView.loadImage(card.posterUrl, card.posterHeaders) {
                    error { getImageFromDrawable(itemView.context, R.drawable.default_cover) }
                }
            } else cardView.loadImage(R.drawable.default_cover)
        }

        fun click(view: View?) {
            clickCallback.invoke(
                SearchClickCallback(
                    if (card is DataStoreHelper.ResumeWatchingResult) SEARCH_ACTION_PLAY_FILE else SEARCH_ACTION_LOAD,
                    view ?: return,
                    position,
                    card
                )
            )
        }

        fun longClick(view: View?) {
            clickCallback.invoke(
                SearchClickCallback(
                    SEARCH_ACTION_SHOW_METADATA,
                    view ?: return,
                    position,
                    card
                )
            )
        }

        fun focus(view: View?, focus: Boolean) {
            if (focus) {
                clickCallback.invoke(
                    SearchClickCallback(
                        SEARCH_ACTION_FOCUSED,
                        view ?: return,
                        position,
                        card
                    )
                )
            }
        }

        bg.isFocusable = false
        bg.isFocusableInTouchMode = false
        if (!isLayout(TV)) {
            bg.setOnClickListener {
                click(it)
            }
            bg.setOnLongClickListener {
                longClick(it)
                return@setOnLongClickListener true
            }
        }
        //
        //
        //

        itemView.setOnClickListener {
            click(it)
        }
        if (nextFocusUp != null) {
            itemView.nextFocusUpId = nextFocusUp
        }

        if (nextFocusDown != null) {
            itemView.nextFocusDownId = nextFocusDown
        }

        /*when (nextFocusBehavior) {
            true -> itemView.nextFocusLeftId = bg.id
            false -> itemView.nextFocusRightId = bg.id
            null -> {
                bg.nextFocusRightId = -1
                bg.nextFocusLeftId = -1
            }
        }*/

        /*if (nextFocusUp != null) {
            bg.nextFocusUpId = nextFocusUp
        }

        if (nextFocusDown != null) {
            bg.nextFocusDownId = nextFocusDown
        }

        */

        if (isLayout(TV)) {
            // bg.isFocusable = true
            // bg.isFocusableInTouchMode = true
            // bg.touchscreenBlocksFocus = false
            itemView.isFocusableInTouchMode = true
            itemView.isFocusable = true
        }

        /**/

        itemView.setOnLongClickListener {
            longClick(it)
            return@setOnLongClickListener true
        }

        // A held D-pad center/OK press is not delivered as a long click to a focused
        // RecyclerView item, so emulate one for Continue Watching cards. Long press
        // opens the card options, short press keeps opening the player as before.
        if (isLayout(TV or EMULATOR) && card is DataStoreHelper.ResumeWatchingResult) {
            itemView.setOnKeyListener(emulatedLongPress { longClick(itemView) })
        }

        /*bg.setOnFocusChangeListener { view, b ->
            focus(view, b)
        }*/

        itemView.setOnFocusChangeListener { view, b ->
            focus(view, b)
            // Make children with duplicateParentState (e.g. the card) draw the focus outline
            view.isSelected = b
        }

        when (card) {
            is LiveSearchResponse -> {
                SubtitleHelper.getFlagFromIso(card.lang)?.let { flagEmoji ->
                    textFlag?.apply {
                        isVisible = true
                        text = flagEmoji
                    }
                }
                // The in-app live provider's cricket and sports cards get the
                // same red live dot + LIVE label the PlayFy/Cricify cards show.
                // Their in-card content is scaled by the same scalePublicCard()
                // path from HomeChildItemAdapter, so both look identical.
                val path = card.url.lowercase()
                if (card.apiName == CustomLiveStreamApi.SOURCE &&
                    ("/cricket/" in path || "/sports/" in path)
                ) {
                    // The status row lives inside card_team_row, which is hidden
                    // for plain live cards - show it so the dot can render.
                    teamRow?.isVisible = true
                    statusDot?.apply {
                        isVisible = true
                        backgroundTintList =
                            ColorStateList.valueOf(Color.parseColor("#FFFF4438"))
                    }
                    badgeView?.apply {
                        text = "LIVE"
                        background = null
                        isVisible = true
                    }
                    // The title itself is a centered, match_parent TextView, so a
                    // compound drawable would sit at the far left while the text
                    // stays centered. HomeChildItemAdapter instead prepends the
                    // dot inline (ImageSpan), keeping dot and name together.
                }
            }

            is CardBadgeSearchResponse -> {
                val isLive = card.badge.equals("LIVE", ignoreCase = true)
                if (card.badge.isNotBlank()) {
                    statusDot?.apply {
                        isVisible = true
                        backgroundTintList = ColorStateList.valueOf(
                            Color.parseColor(if (isLive) "#FFFF4438" else "#FF7C5CFF"),
                        )
                    }
                    badgeView?.apply {
                        text = card.badge
                        background = null
                        isVisible = true
                    }
                }
                if (card.meta.isNotBlank()) {
                    metaView?.apply {
                        text = card.meta.replace('\n', ' ').replace("  ", " ").trim()
                        isVisible = true
                    }
                }

                val logoUrl = card.posterUrl.orEmpty().trim()
                val left = card.teamLeftLogo.trim()
                val right = card.teamRightLogo.trim()
                val logoKey = normalizeCardImageUrl(logoUrl)
                val leftKey = normalizeCardImageUrl(left)
                val rightKey = normalizeCardImageUrl(right)

                val distinctImages = listOf(logoKey, leftKey, rightKey)
                    .filter { it.isNotBlank() }
                    .distinct()
                    .size

                // Team flags always get their own circles, even when both sides share one image.
                val mode = when {
                    distinctImages == 0 -> CardMode.FALLBACK
                    leftKey.isNotBlank() && rightKey.isNotBlank() -> CardMode.MATCHUP
                    else -> CardMode.SINGLE
                }

                val backgroundStyle = when (cardEventType(card)) {
                    CardEventType.LIVE -> CardBackgroundView.Style.ROYAL_PURPLE
                    CardEventType.UPCOMING_LEAGUE -> CardBackgroundView.Style.EMERALD
                    CardEventType.INTERNATIONAL -> CardBackgroundView.Style.BLUE_ORANGE
                    CardEventType.WOMEN -> CardBackgroundView.Style.NEON_MAGENTA
                    CardEventType.TEST_MATCH -> CardBackgroundView.Style.MIDNIGHT_INDIGO
                    CardEventType.T10 -> CardBackgroundView.Style.GOLDEN_ARENA
                    CardEventType.FEATURED -> CardBackgroundView.Style.RUBY_STADIUM
                    CardEventType.SPECIAL -> CardBackgroundView.Style.TEAL_PULSE
                }
                (thumbBackground as? CardBackgroundView)?.setStyle(backgroundStyle)
                thumbBackground?.isVisible = true

                val tournament = card.tournamentName.trim()
                tournamentName?.apply {
                    text = tournament
                    isVisible = tournament.isNotBlank()
                }

                teamRow?.isVisible = true

                when (mode) {
                    CardMode.SINGLE -> {
                        teamMatchup?.isVisible = false
                        teamVs?.isVisible = false
                        teamLeft?.isVisible = false
                        teamRight?.isVisible = false
                        teamLeftName?.isVisible = false
                        teamRightName?.isVisible = false

                        val singleUrl = when {
                            logoKey.isNotBlank() -> logoUrl
                            leftKey.isNotBlank() -> left
                            else -> right
                        }
                        singleTeamContainer?.isVisible = true
                        singleTeamLogo?.setCardImage(singleUrl, true)
                        val singleName = card.name.trim()
                        singleTeamName?.apply {
                            text = singleName
                            isVisible = singleName.isNotBlank()
                        }
                    }

                    CardMode.MATCHUP -> {
                        teamMatchup?.isVisible = true
                        teamVs?.isVisible = true
                        teamLeft?.setCardImage(left, leftKey.isNotBlank())
                        teamRight?.setCardImage(right, rightKey.isNotBlank())

                        val leftName = card.teamLeftName.trim()
                        teamLeftName?.apply {
                            text = leftName
                            isVisible = leftName.isNotBlank()
                        }
                        val rightName = card.teamRightName.trim()
                        teamRightName?.apply {
                            text = rightName
                            isVisible = rightName.isNotBlank()
                        }
                    }

                    CardMode.FALLBACK -> {
                        teamMatchup?.isVisible = false
                        teamVs?.isVisible = false
                        teamLeft?.isVisible = false
                        teamRight?.isVisible = false
                        teamLeftName?.isVisible = false
                        teamRightName?.isVisible = false
                        singleTeamLogo?.isVisible = false
                        singleTeamName?.isVisible = false
                    }
                }
            }

            is DataStoreHelper.ResumeWatchingResult -> {
                val pos = card.watchPos?.fixVisual()
                if (pos != null) {
                    bar?.max = (pos.duration / 1000).toInt()
                    bar?.progress = (pos.position / 1000).toInt()
                    bar?.visibility = View.VISIBLE
                }
                playImg?.visibility = View.VISIBLE
                if (card.type?.isMovieType() == false && showEpisodeText) {
                    episodeText?.context?.getShortSeasonText(card.episode, card.season)?.let {text->
                        episodeText.text = text
                        episodeText.isVisible = true
                    }
                }
            }

            is AnimeSearchResponse -> {
                val dubStatus = card.dubStatus
                if (!dubStatus.isNullOrEmpty()) {
                    if (dubStatus.contains(DubStatus.Dubbed)) {
                        textIsDub?.isVisible = showDub
                    }
                    if (dubStatus.contains(DubStatus.Subbed)) {
                        textIsSub?.isVisible = showSub
                    }
                }

                val dubEpisodes = card.episodes[DubStatus.Dubbed]
                val subEpisodes = card.episodes[DubStatus.Subbed]

                textIsDub?.apply {
                    val dubText = context.getString(R.string.app_dubbed_text)
                    text = if (dubEpisodes != null && dubEpisodes > 0) {
                        context.getString(R.string.app_dub_sub_episode_text_format)
                            .format(dubText, dubEpisodes)
                    } else {
                        dubText
                    }
                }

                textIsSub?.apply {
                    val subText = context.getString(R.string.app_subbed_text)
                    text = if (subEpisodes != null && subEpisodes > 0) {
                        context.getString(R.string.app_dub_sub_episode_text_format)
                            .format(subText, subEpisodes)
                    } else {
                        subText
                    }
                }
            }
        }

        // This is the logic for making the rounded corners more round on the top and bottom element
        // a bit dirty to do memory allocation, but it makes it more extensible and is easier to reason about
        // then a large if statement

        // Requires that the ordering here is the same as in the xml
        val boxes = arrayListOf<TextView>()
        for (view in arrayOf(textIsDub, textIsSub, rating)) {
            if (view?.isVisible == true) {
                boxes.add(view)
            }
        }
        if (boxes.size == 1) {
            boxes[0].setBackgroundResource(R.drawable.bg_color_both)
        } else if (boxes.size > 1) {
            boxes[0].setBackgroundResource(R.drawable.bg_color_top)
            for (i in 1 until boxes.size) {
                boxes[i].setBackgroundResource(R.drawable.bg_color_center)
            }
            boxes[boxes.size - 1].setBackgroundResource(R.drawable.bg_color_bottom)
        }
        textIsDub?.apply {
            backgroundTintList = ColorStateList.valueOf(context.colorFromAttribute(R.attr.textColor))
        }
    }
}

/**
 * Turns a held D-pad center/OK press into a long click. The framework only runs
 * long-click detection for touch, so key input needs this to report the press.
 */
private fun emulatedLongPress(onLongPress: (View) -> Unit): View.OnKeyListener {
    val handler = Handler(Looper.getMainLooper())
    val timeout = ViewConfiguration.getLongPressTimeout().toLong()
    var pending: Runnable? = null
    var triggered = false

    return View.OnKeyListener { view, keyCode, event ->
        if (keyCode != KeyEvent.KEYCODE_DPAD_CENTER && keyCode != KeyEvent.KEYCODE_ENTER) {
            return@OnKeyListener false
        }
        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount == 0) {
                    triggered = false
                    pending?.let { handler.removeCallbacks(it) }
                    val press = Runnable {
                        triggered = true
                        onLongPress(view)
                    }
                    pending = press
                    handler.postDelayed(press, timeout)
                }
                false
            }

            KeyEvent.ACTION_UP -> {
                pending?.let { handler.removeCallbacks(it) }
                pending = null
                if (triggered) {
                    // Swallow the key up so the long press does not also click.
                    triggered = false
                    true
                } else {
                    false
                }
            }

            else -> false
        }
    }
}
