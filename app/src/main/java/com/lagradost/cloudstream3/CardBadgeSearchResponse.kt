package com.lagradost.cloudstream3

/**
 * Display-only card with a small badge and optional metadata chip.
 * Used by home rows that need a fixed, logo-first thumbnail treatment.
 */
data class CardBadgeSearchResponse(
    override val name: String,
    override val url: String,
    override val apiName: String,
    override var type: TvType? = null,
    override var posterUrl: String? = null,
    val badge: String = "",
    val meta: String = "",
    val teamLeftLogo: String = "",
    val teamRightLogo: String = "",
    val teamLeftName: String = "",
    val teamRightName: String = "",
    val tournamentName: String = "",
    override var id: Int? = null,
    override var quality: SearchQuality? = null,
    override var posterHeaders: Map<String, String>? = null,
    override var score: Score? = null,
) : SearchResponse, SourcePluginAware {
    override var sourcePlugin: String? = null
}
