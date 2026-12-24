package com.lagradost.cloudstream3.ui.home

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import androidx.core.view.isGone
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import coil3.BitmapImage
import coil3.SingletonImageLoader
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.ImageRequest
import coil3.request.crossfade
import coil3.size.Precision
import java.util.concurrent.ConcurrentHashMap
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.databinding.HomeScrollViewBinding
import com.lagradost.cloudstream3.databinding.HomeScrollViewTvBinding
import com.lagradost.cloudstream3.ui.BaseAdapter
import com.lagradost.cloudstream3.ui.ViewHolderState
import com.lagradost.cloudstream3.ui.result.ResultFragment.bindLogo
import com.lagradost.cloudstream3.ui.settings.Globals.EMULATOR
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.utils.AppContextUtils.html
import com.lagradost.cloudstream3.utils.ImageLoader.loadImage

class HomeScrollAdapter(
    val callback: ((View, Int, LoadResponse) -> Unit)
) : RecyclerView.Adapter<ViewHolderState<Any>>() {
    companion object {
        // A large virtual list lets us reuse pages at both ends so the slider can wrap
        // with a normal single-page animation instead of scrolling through every item.
        private const val LOOPED_ITEM_COUNT = 100_000
    }

    var hasMoreItems: Boolean = false
    private var items: List<LoadResponse> = emptyList()

    /**
     * Dominant color per artwork URL for the flat ambient fill. Computed once per
     * image and reused on every rebind, so paging back and forth never recomputes
     * or changes color mid-scroll.
     */
    private val ambientColorCache = ConcurrentHashMap<String, Int>()

    /** Theme gray from the layout, captured on first use and restored on recycle. */
    private var ambientDefaultColor: Int? = null

    /** GPU blur for the ambient background copy, created once (API 31+). */
    private var blurEffect: RenderEffect? = null

    /** Artwork URLs whose image has finished loading, so the pager can wait for them. */
    private val loadedArtUrls = ConcurrentHashMap.newKeySet<String>()

    /** True when [url] is already decoded/loaded and safe to slide in fully. */
    fun isArtLoaded(url: String?): Boolean = url != null && loadedArtUrls.contains(url)

    fun submitList(list: Collection<LoadResponse>?) {
        val newItems = list?.toList().orEmpty()
        if (newItems == items) return
        val previousItems = items
        items = newItems
        val sameCardsInSameOrder = previousItems.size == newItems.size &&
            newItems.zip(previousItems).all { (new, old) -> new.url == old.url }
        if (sameCardsInSameOrder) {
            // Upgrade-only update (same cards, richer details): rebind just the
            // changed pages. A full data-set reset here can snap the pager while
            // the user is mid-swipe, disturbing the slide view.
            newItems.indices.forEach { index ->
                if (newItems[index] !== previousItems[index]) {
                    notifyItemChanged(centeredPosition(index))
                }
            }
        } else {
            notifyDataSetChanged()
        }
    }

    /**
     * Warms the artwork of every current item up front. Without this the first
     * manual swipe to each card pays its decode on the spot (and auto-slide
     * waits for it), so the slider only feels smooth after the user has
     * visited every card once. Successful preloads also mark the URL loaded,
     * which is what the auto-slide readiness check looks at.
     */
    fun preloadArt(context: Context) {
        if (items.isEmpty()) return
        val loader = SingletonImageLoader.get(context)
        val seen = HashSet<String>()
        for (item in items) {
            val url = item.backgroundPosterUrl ?: item.posterUrl ?: continue
            if (!seen.add(url) || loadedArtUrls.contains(url)) continue
            val request = ImageRequest.Builder(context)
                .data(url)
                .httpHeaders(NetworkHeaders.Builder().also { headerBuilder ->
                    item.posterHeaders?.forEach { (name, value) -> headerBuilder[name] = value }
                }.build())
                .listener(onSuccess = { _, _ -> loadedArtUrls.add(url) })
                .build()
            loader.enqueue(request)
        }
    }

    fun getItemOrNull(position: Int): LoadResponse? = items.getOrNull(realPosition(position))

    fun realPosition(position: Int): Int =
        if (items.isEmpty()) 0 else position.mod(items.size)

    fun isLastItem(position: Int): Boolean =
        items.isNotEmpty() && realPosition(position) == items.lastIndex

    fun centeredPosition(realPosition: Int): Int {
        if (items.size <= 1) return 0
        val center = LOOPED_ITEM_COUNT / 2
        val base = center - center.mod(items.size)
        return base + realPosition.mod(items.size)
    }

    override fun getItemCount(): Int =
        if (items.size > 1) LOOPED_ITEM_COUNT else items.size

    private fun itemAt(position: Int): LoadResponse =
        items[position.mod(items.size)]

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolderState<Any> {
        val inflater = LayoutInflater.from(parent.context)
        val binding = if (isLayout(TV or EMULATOR)) {
            HomeScrollViewTvBinding.inflate(inflater, parent, false)
        } else {
            HomeScrollViewBinding.inflate(inflater, parent, false)
        }

        return ViewHolderState(binding)
    }

    override fun onBindViewHolder(holder: ViewHolderState<Any>, position: Int) {
        onBindContent(holder, itemAt(position), realPosition(position))
    }

    override fun onViewRecycled(holder: ViewHolderState<Any>) {
        onClearView(holder)
        super.onViewRecycled(holder)
    }

    private fun onClearView(holder: ViewHolderState<Any>) {
        when (val binding = holder.view) {
            is HomeScrollViewBinding -> {
                BaseAdapter.clearImage(binding.homeScrollPreviewForeground)
                BaseAdapter.clearImage(binding.homeScrollPreviewBlur)
                binding.homeScrollPreviewForeground.tag = null
                resetAmbientColor(binding.homeScrollPreviewAmbient)
            }

            is HomeScrollViewTvBinding -> {
                BaseAdapter.clearImage(binding.homeScrollPreviewForeground)
                BaseAdapter.clearImage(binding.homeScrollPreviewBlur)
                binding.homeScrollPreviewForeground.tag = null
                resetAmbientColor(binding.homeScrollPreviewAmbient)
            }
        }
    }

    private fun ambientDefault(ambient: View): Int {
        ambientDefaultColor?.let { return it }
        val color = (ambient.background as? ColorDrawable)?.color ?: run {
            // Theme-attribute background may not surface as a ColorDrawable
            // (state-list/ripple wrappers), so resolve the attribute directly
            // instead of falling back to black.
            val typedArray = ambient.context.theme.obtainStyledAttributes(
                intArrayOf(R.attr.primaryGrayBackground)
            )
            try {
                typedArray.getColor(0, Color.BLACK)
            } finally {
                typedArray.recycle()
            }
        }
        ambientDefaultColor = color
        return color
    }

    /**
     * Moves the ambient fill to [target] over a short crossfade. The fill is never
     * flipped instantly: a hard green-to-red switch mid-slide reads as a flicker,
     * while this morph is gradual whether it happens offscreen (preloaded neighbor
     * page) or during the slide itself.
     */
    private fun animateAmbientColor(ambient: View, target: Int) {
        (ambient.tag as? ValueAnimator)?.cancel()
        val current = (ambient.background as? ColorDrawable)?.color ?: ambientDefault(ambient)
        if (current == target) return
        val animator = ValueAnimator.ofArgb(current, target).apply {
            duration = 300
            addUpdateListener { ambient.setBackgroundColor(it.animatedValue as Int) }
            start()
        }
        ambient.tag = animator
    }

    /** Applies the cached dominant color for [imageUrl], or the theme default. */
    private fun applyAmbientColor(ambient: View, imageUrl: String?) {
        animateAmbientColor(
            ambient,
            imageUrl?.let { ambientColorCache[it] } ?: ambientDefault(ambient),
        )
    }

    /** Instant reset used only on recycle, when the view is offscreen/unbound. */
    private fun resetAmbientColor(ambient: View) {
        (ambient.tag as? ValueAnimator)?.cancel()
        ambient.tag = null
        ambient.setBackgroundColor(ambientDefault(ambient))
    }

    /**
     * Average color of the artwork, slightly darkened so the sharp foreground art
     * stands out from its fill. Sampled from a 24x24 downscale: cheap, and cached
     * per URL by the caller.
     */
    private fun averageColor(source: Bitmap): Int? = runCatching {
        // Coil decodes hardware bitmaps on API 28+; they cannot be sampled or
        // scaled directly and throw. Work on a software copy instead. Any failure
        // just skips the tint — it must never fail the image load itself.
        val software = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            source.config == Bitmap.Config.HARDWARE
        ) {
            source.copy(Bitmap.Config.ARGB_8888, false) ?: source
        } else {
            source
        }
        val scaled = Bitmap.createScaledBitmap(software, 24, 24, true)
        try {
            var r = 0L
            var g = 0L
            var b = 0L
            var n = 0
            for (y in 0 until scaled.height) {
                for (x in 0 until scaled.width) {
                    val px = scaled.getPixel(x, y)
                    r += Color.red(px)
                    g += Color.green(px)
                    b += Color.blue(px)
                    n++
                }
            }
            if (n == 0) {
                null
            } else {
                val darkening = 0.78f
                Color.rgb(
                    ((r / n) * darkening).toInt().coerceIn(0, 255),
                    ((g / n) * darkening).toInt().coerceIn(0, 255),
                    ((b / n) * darkening).toInt().coerceIn(0, 255),
                )
            }
        } finally {
            if (scaled !== software) scaled.recycle()
            if (software !== source) software.recycle()
        }
    }.getOrNull()

    /**
     * Loads slider art and decides how it fills the slot once the real image
     * aspect is known:
     *
     * - The card orientation matches the slot (horizontal art on a wide
     *   TV/tablet slot, vertical art on a tall phone slot): the art fills the
     *   whole slider sharp, anchored to the top so the bottom 10-20% is skipped
     *   and the upper part occupies the space. No blur is used.
     * - The card orientation does not match (vertical poster on a wide slot,
     *   horizontal art on a tall phone slot): the full art is shown uncropped
     *   over a GPU-blurred copy of itself.
     *
     * The flat ambient fill underneath always carries the image's dominant color
     * (crossfaded, never flipped), so a not-yet-loaded page already shows the
     * right colours. The view tag guards against a late load callback touching a
     * view that has since been recycled.
     */
    private fun loadSliderArt(
        foreground: SliderArtImageView,
        ambient: View,
        blur: ImageView,
        badge: View?,
        posterUrl: String?,
        posterHeaders: Map<String, String>?,
    ) {
        foreground.tag = posterUrl
        foreground.onArtRectChanged = badge?.let { b ->
            {
                val r = foreground.visibleArtRect
                val density = b.resources.displayMetrics.density
                b.translationX = r.left + 8f * density
                b.translationY = r.top + 8f * density
            }
        }
        // TV keeps an 8% safe area at both edges of a filled card (horizontal
        // cards on wide slots); the phone layout is already good with a plain
        // top anchor.
        val tvSafeArea = isLayout(TV or EMULATOR)
        foreground.topSkipFraction = if (tvSafeArea) 0.08f else 0f
        foreground.bottomReserveFraction = if (tvSafeArea) 0.08f else 0f
        applyAmbientColor(ambient, posterUrl)
        // Blurred ambient copy: a real GPU blur of the full-size image. Unlike the
        // earlier downscale trick it is not resampled while pages move, so it
        // cannot shimmer; it travels with the page as one texture. Below API 31
        // there is no RenderEffect, so the flat ambient color alone is the fill.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            blur.isVisible = true
            val effect = blurEffect ?: RenderEffect.createBlurEffect(
                18f * blur.resources.displayMetrics.density,
                18f * blur.resources.displayMetrics.density,
                Shader.TileMode.CLAMP,
            ).also { blurEffect = it }
            blur.setRenderEffect(effect)
            // No crossfade: a fading-in image reads as a half-drawn one on the
            // slider; it should appear complete or not at all. INEXACT precision
            // stops Coil from re-decoding when the view resizes (rotation), which
            // was the "settle again" after rotating the device.
            blur.loadImage(posterUrl, posterHeaders) {
                crossfade(false)
                precision(Precision.INEXACT)
            }
        } else {
            blur.isVisible = false
        }
        foreground.loadImage(posterUrl, posterHeaders) {
            crossfade(false)
            precision(Precision.INEXACT)
            listener(
                onSuccess = { _, result ->
                    // Fully guarded: this is cosmetic and must never throw into
                    // Coil's pipeline, which would cost the artwork itself.
                    runCatching {
                        val bitmap = (result.image as? BitmapImage)?.bitmap
                            ?: return@runCatching
                        val url = posterUrl ?: return@runCatching
                        loadedArtUrls.add(url)
                        averageColor(bitmap)?.let { color ->
                            ambientColorCache[url] = color
                            if (foreground.tag == url) {
                                animateAmbientColor(ambient, color)
                            }
                        }
                        // The art view picks fill vs fit by itself the moment
                        // the drawable is set (no resize flicker). Only the
                        // blurred copy behind it needs to be dropped when the
                        // orientation matches and the art fills the slot.
                        val imageWide = bitmap.width >= bitmap.height
                        val slotWide = foreground.width >= foreground.height
                        if (foreground.width > 0 && slotWide == imageWide) {
                            blur.isVisible = false
                            BaseAdapter.clearImage(blur)
                        }
                        // Keep the badge on the artwork itself: when the image is
                        // letterboxed the frame's corner is outside the picture.
                        badge?.let { b ->
                            val r = foreground.visibleArtRect
                            val density = b.resources.displayMetrics.density
                            // TV and tablets get an extra 10dp top offset.
                            val isLargeScreen = isLayout(TV or EMULATOR) ||
                                foreground.resources.configuration.screenWidthDp >= 600
                            val topGap = if (isLargeScreen) 18f else 8f
                            b.translationX = r.left + 8f * density
                            b.translationY = r.top + topGap * density
                        }
                    }
                }
            )
        }
    }

    private fun onBindContent(
        holder: ViewHolderState<Any>,
        item: LoadResponse,
        position: Int,
    ) {
        val binding = holder.view

        val posterUrl = item.backgroundPosterUrl ?: item.posterUrl

        // Adaptive art: the foreground fit-centers the image uncropped, so portrait
        // posters stay whole on wide TV/tablet slots and landscape backdrops stay
        // whole on narrow phone slots. Whatever the foreground letterboxes is
        // filled by a flat solid tint sampled from that image (see loadSliderArt),
        // which cannot shimmer while pages slide. Title, tags and shadow layers
        // above stay fully visible in every case.
        when (binding) {
            is HomeScrollViewBinding -> {
                binding.homeScrollPreviewForeground.setOnClickListener { view ->
                    callback.invoke(view, position, item)
                }
                loadSliderArt(
                    binding.homeScrollPreviewForeground,
                    binding.homeScrollPreviewAmbient,
                    binding.homeScrollPreviewBlur,
                    binding.homeScrollPreviewLive,
                    posterUrl,
                    item.posterHeaders,
                )
                binding.homeScrollPreviewLive.isVisible = item.isLiveDotCard()
                binding.homeScrollPreviewTags.apply {
                    text = item.tags?.joinToString(" • ") ?: ""
                    isGone = item.tags.isNullOrEmpty()
                    maxLines = 2
                }
                binding.homeScrollPreviewTitle.text = cleanSliderTitle(item.name).html()
                binding.homeScrollPreviewTitle.setLiveDotIndicator(item.isLiveDotCard())

                bindLogo(
                    url = item.logoUrl,
                    headers = item.posterHeaders,
                    titleView = binding.homeScrollPreviewTitle,
                    logoView = binding.homePreviewLogo
                )
            }

            is HomeScrollViewTvBinding -> {
                binding.homeScrollPreviewLive.isVisible = item.isLiveDotCard()
                binding.homeScrollPreviewForeground.isFocusable = false
                binding.homeScrollPreviewForeground.setOnClickListener { view ->
                    callback.invoke(view, position, item)
                }
                loadSliderArt(
                    binding.homeScrollPreviewForeground,
                    binding.homeScrollPreviewAmbient,
                    binding.homeScrollPreviewBlur,
                    binding.homeScrollPreviewLive,
                    posterUrl,
                    item.posterHeaders,
                )
            }
        }
    }
}

/** Words that only describe quality, codec, language or source — never the title. */
private val SLIDER_TITLE_JUNK_TOKENS = setOf(
    "480p", "540p", "720p", "900p", "1080p", "1440p", "2160p", "4k", "8k", "fhd", "uhd", "hd", "sd",
    "hdr", "hdr10", "10bit", "8bit", "x264", "x265", "h264", "h265", "hevc", "avc", "xvid",
    "aac", "ac3", "dts", "dd", "dd5", "dd51", "ddp5", "ddp51", "dolby", "atmos",
    "webdl", "webrip", "bluray", "bdrip", "hdrip", "dvdrip", "camrip", "hdcam", "cam", "web", "dl",
    "esubs", "subs", "subbed", "dubbed", "dualaudio", "org",
    "hindi", "english", "tamil", "telugu", "bengali", "marathi", "punjabi", "malayalam",
    "kannada", "gujarati", "urdu",
    "official", "series", "download", "watch", "online", "free",
)

/** Promo words that may lead a title segment without being part of the real title. */
private val SLIDER_TITLE_LEADING_JUNK_TOKENS = setOf(
    "official", "download", "watch", "online", "free",
)

private fun normalizeSliderTitleToken(token: String): String =
    token.trim().trim('(', ')', '[', ']', '{', '}', '|', ':', ';', ',', '.', '-', '–', '—', '•', '·')
        .lowercase()
        .replace(Regex("[^a-z0-9]"), "")

private fun isSliderTitleJunkToken(token: String): Boolean {
    val normalized = normalizeSliderTitleToken(token)
    return normalized in SLIDER_TITLE_JUNK_TOKENS ||
        Regex("^\\d{3,4}p$").matches(normalized) ||
        Regex("^\\d{3,4}x\\d{3,4}$").matches(normalized)
}

private fun isSliderTitleLeadingJunk(token: String): Boolean =
    normalizeSliderTitleToken(token) in SLIDER_TITLE_LEADING_JUNK_TOKENS

/** True when a bracketed group like `[Hindi-DD5.1]` or `(WEB-DL)` is pure junk. */
private fun isSliderTitleJunkGroup(group: String): Boolean {
    val inner = group.trim().trim('(', ')', '[', ']')
    if (Regex("(?i)season\\s*\\d+").matches(inner.trim()) ||
        Regex("^\\d{4}$").matches(inner.trim())
    ) {
        return false
    }
    val tokens = inner.split(Regex("[^A-Za-z0-9]+")).filter { it.isNotBlank() }
    return tokens.isNotEmpty() && tokens.all { isSliderTitleJunkToken(it) || it.length <= 2 }
}

/** Cuts the string where the title starts repeating itself (provider-duplicated titles). */
private fun truncateRepeatedSliderTitle(text: String): String {
    val words = text.split(Regex("\\s+")).filter { it.isNotBlank() }
    if (words.size < 8) return text
    val key = words.take(4).joinToString(" ") { normalizeSliderTitleToken(it) }
    for (i in 3 until words.size - 3) {
        val candidate = words.subList(i, i + 4)
            .joinToString(" ") { normalizeSliderTitleToken(it) }
        if (candidate == key && key.isNotBlank()) {
            return words.subList(0, i).joinToString(" ")
        }
    }
    return text
}

/**
 * Shortens a provider title for the slider: strips quality, codec, language and
 * source suffix junk, drops junk-only `|` segments and repeated title copies, so
 * the visible text is the real title. Example:
 * `Pitch To Get Rich (Season 1) JioHotstar Special [Hindi-DD5.1] Series 480p | Official Rogmovies ...`
 * becomes `Pitch To Get Rich (Season 1) JioHotstar Special`.
 * Display truncation itself (ellipsis) is still handled by the TextViews.
 */
internal fun cleanSliderTitle(raw: String): String {
    var text = raw.replace(Regex("<[^>]+>"), " ")
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")

    text = Regex("\\[[^\\]]*]").replace(text) { m ->
        if (isSliderTitleJunkGroup(m.value)) " " else m.value
    }
    text = Regex("\\([^)]*\\)").replace(text) { m ->
        if (isSliderTitleJunkGroup(m.value)) " " else m.value
    }

    val seenSegments = mutableSetOf<String>()
    val keptSegments = mutableListOf<String>()
    for (segment in text.split("|")) {
        val tokens = segment.trim().split(Regex("\\s+"))
            .filter { it.isNotBlank() }.toMutableList()
        if (tokens.isEmpty()) continue

        while (tokens.size > 1 && isSliderTitleLeadingJunk(tokens.first())) {
            tokens.removeAt(0)
        }
        // "<Site> Official <Title...>": the site name rides on the Official marker.
        if (tokens.size > 2 && isSliderTitleLeadingJunk(tokens[1]) &&
            !isSliderTitleJunkToken(tokens[0])
        ) {
            tokens.removeAt(0)
            tokens.removeAt(0)
            while (tokens.size > 1 && isSliderTitleLeadingJunk(tokens.first())) {
                tokens.removeAt(0)
            }
        }
        while (tokens.size > 1 && isSliderTitleJunkToken(tokens.last())) {
            tokens.removeAt(tokens.lastIndex)
        }

        val nonJunkCount = tokens.count { !isSliderTitleJunkToken(it) }
        val hasJunk = tokens.any { isSliderTitleJunkToken(it) }
        if (nonJunkCount == 0) continue
        if (hasJunk && nonJunkCount <= 1) continue

        val joined = tokens.joinToString(" ")
        val key = joined.lowercase().replace(Regex("[^a-z0-9]"), "")
        if (seenSegments.add(key)) keptSegments += joined
    }

    var result = truncateRepeatedSliderTitle(keptSegments.joinToString(" "))
    val resultTokens = result.split(Regex("\\s+"))
        .filter { it.isNotBlank() }.toMutableList()
    while (resultTokens.size > 1 && isSliderTitleJunkToken(resultTokens.last())) {
        resultTokens.removeAt(resultTokens.lastIndex)
    }
    result = resultTokens.joinToString(" ")
        .trim()
        .trimEnd(' ', '|', '•', '·', '-', '–', '—', ':', ',')

    return if (result.isBlank()) raw.trim() else result
}
