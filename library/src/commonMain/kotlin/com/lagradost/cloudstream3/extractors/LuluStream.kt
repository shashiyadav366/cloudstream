package com.lagradost.cloudstream3.extractors

import com.fleeksoft.ksoup.Ksoup
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.extractors.helper.JwPlayerHelper
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.INFER_TYPE
import com.lagradost.cloudstream3.utils.getAndUnpack
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import io.ktor.http.Url

class Luluvdoo : LuluStream() {
    override var mainUrl = "https://luluvdoo.com"
}

class Lulustream1 : LuluStream() {
    override val name = "Lulustream"
    override val mainUrl = "https://lulustream.com"
}

class Lulustream2 : LuluStream() {
    override val name = "Lulustream"
    override val mainUrl = "https://kinoger.pw"
}

class Lulust : LuluStream() {
    override val name = "Lulustream"
    override val mainUrl = "https://lulu.st"
}

class Luluvid : LuluStream() {
    override val name = "Lulustream"
    override val mainUrl = "https://luluvid.com"
}

class Luluvids : LuluStream() {
    override val name = "Lulustream"
    override val mainUrl = "https://luluvids.com"
}

class Luluvido : LuluStream() {
    override val name = "Lulustream"
    override val mainUrl = "https://luluvido.com"
}

class LulustCom : LuluStream() {
    override val name = "Lulustream"
    override val mainUrl = "https://lulust.com"
}

class Lplaygo : LuluStream() {
    override val name = "Lulustream"
    override val mainUrl = "https://lplaygo.com"
}

class Streamhihi : LuluStream() {
    override val name = "Lulustream"
    override val mainUrl = "https://streamhihi.com"
}

class D00dsSite : LuluStream() {
    override val name = "Lulustream"
    override val mainUrl = "https://d00ds.site"
}

class CdnTelly : LuluStream() {
    override val name = "Lulustream"
    override val mainUrl = "https://cdntelly.sbs"
}

open class LuluStream : ExtractorApi() {
    override val name = "LuluStream"
    override val mainUrl = "https://luluvdo.com"
    override val requiresReferer = true

    // Newer LuluStream embeds use `sources: {file: ["..."]}` instead of the
    // classic JW Player `sources: [{file: "..."}]` array.
    private val objectSourcesRegex = Regex(
        """sources\s*:\s*\{[^{}]*?file\s*:\s*\[?\s*["']([^"']+)["']""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )
    private val mediaUrlRegex = Regex(
        """["']([^"']+(?:\.m3u8|\.mp4|\.txt)(?:\?[^"']*)?)["']""",
        RegexOption.IGNORE_CASE
    )

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val filecode = url.substringAfterLast("/").substringBefore("?").substringBefore("#")
        val pages = mutableListOf<Pair<String, String>>()

        // Newer embeds are rendered straight from the /e/ page.
        runCatching {
            val response = app.get(url, referer = referer)
            pages += response.text to response.url.toString()
        }
        // The old endpoint is still used by some mirrors.
        if (filecode.isNotBlank()) {
            runCatching {
                val response = app.post(
                    "$mainUrl/dl",
                    data = mapOf(
                        "op" to "embed",
                        "file_code" to filecode,
                        "auto" to "1",
                        "referer" to (referer ?: "")
                    )
                )
                pages += response.text to response.url.toString()
            }
        }

        val emitted = linkedSetOf<String>()
        for ((html, pageUrl) in pages) {
            val scripts = runCatching {
                Ksoup.parse(html).select("script").mapNotNull { it.data() }
            }.getOrDefault(emptyList())

            // P.A.C.K.E.R.-packed JW Player pages need unpacking before
            // `sources` / `file` / `m3u8` can be seen.
            val variants = (scripts + html)
                .filter { it.isNotBlank() }
                .flatMap { listOf(it, getAndUnpack(it)) }
                .distinct()

            for (script in variants) {
                // Classic JW Player array form.
                var emittedByHelper = false
                JwPlayerHelper.extractStreamLinks(
                    script,
                    name,
                    pageUrl,
                    { link ->
                        emittedByHelper = true
                        callback(link)
                    },
                    subtitleCallback
                )
                if (emittedByHelper) return

                // Object form used by the current player.
                objectSourcesRegex.find(script)?.groupValues?.getOrNull(1)
                    ?.let { raw -> emitLink(raw, pageUrl, emitted, callback) }

                mediaUrlRegex.findAll(script).forEach { match ->
                    emitLink(match.groupValues[1], pageUrl, emitted, callback)
                }

                if (emitted.isNotEmpty()) return
            }

            // Wrapper pages (e.g. cdntelly.sbs) embed an official LuluStream
            // player in an iframe. Hand that inner embed to the extractor.
            if (emitted.isEmpty()) {
                val frames = runCatching {
                    Ksoup.parse(html).select("iframe[src],frame[src]").map { it.attr("src") }
                }.getOrDefault(emptyList())
                for (raw in frames) {
                    val inner = resolveUrl(raw, pageUrl) ?: continue
                    if (inner == url) continue
                    if (inner.contains("lulu", true) || inner.contains("lplaygo", true) ||
                        inner.contains("dood", true) || inner.contains("morencius", true)
                    ) {
                        runCatching {
                            loadExtractor(inner, pageUrl, subtitleCallback, callback)
                        }
                    }
                }
            }
        }
    }

    private suspend fun emitLink(
        raw: String,
        pageUrl: String,
        emitted: MutableSet<String>,
        callback: (ExtractorLink) -> Unit,
    ) {
        val link = resolveUrl(raw, pageUrl) ?: return
        if (!emitted.add(link)) return
        val isM3u8 = link.contains(".m3u8", true) || link.contains(".txt", true)
        callback.invoke(
            newExtractorLink(
                name,
                name,
                link,
                if (isM3u8) ExtractorLinkType.M3U8 else INFER_TYPE,
            ) {
                this.referer = pageUrl
            }
        )
    }

    private fun resolveUrl(raw: String, pageUrl: String): String? {
        val value = raw.trim().replace("\\/", "/")
        if (value.isBlank()) return null
        if (value.startsWith("http://", true) || value.startsWith("https://", true)) {
            return value
        }
        if (value.startsWith("//")) return "https:$value"

        val origin = runCatching {
            Url(pageUrl).let { "${it.protocol.name}://${it.host}" }
        }.getOrNull() ?: mainUrl
        return if (value.startsWith("/")) "$origin$value" else "$origin/$value"
    }
}
