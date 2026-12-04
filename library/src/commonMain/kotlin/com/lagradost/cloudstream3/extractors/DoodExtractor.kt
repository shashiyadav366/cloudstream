package com.lagradost.cloudstream3.extractors

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.newExtractorLink
import io.ktor.http.Url
import kotlin.time.Clock

class Doodspro : DoodLaExtractor() {
    override var mainUrl = "https://doods.pro"
}

class Dsvplay : DoodLaExtractor() {
    override var mainUrl = "https://dsvplay.com"
}

class D0000d : DoodLaExtractor() {
    override var mainUrl = "https://d0000d.com"
}

class D000dCom : DoodLaExtractor() {
    override var mainUrl = "https://d000d.com"
}

class DoodstreamCom : DoodLaExtractor() {
    override var mainUrl = "https://doodstream.com"
}

class DoodStreamCo : DoodLaExtractor() {
    override var mainUrl = "https://doodstream.co"
}

class Dooood : DoodLaExtractor() {
    override var mainUrl = "https://dooood.com"
}

class Dooodster : DoodLaExtractor() {
    override var mainUrl = "https://dooodster.com"
}

class Doodle : DoodLaExtractor() {
    override var mainUrl = "https://dood.stream"
}

class DoodWork : DoodLaExtractor() {
    override var mainUrl = "https://dood.work"
}

class DoodWfExtractor : DoodLaExtractor() {
    override var mainUrl = "https://dood.wf"
}

class DoodCxExtractor : DoodLaExtractor() {
    override var mainUrl = "https://dood.cx"
}

class DoodShExtractor : DoodLaExtractor() {
    override var mainUrl = "https://dood.sh"
}
class DoodWatchExtractor : DoodLaExtractor() {
    override var mainUrl = "https://dood.watch"
}

class DoodPmExtractor : DoodLaExtractor() {
    override var mainUrl = "https://dood.pm"
}

class DoodToExtractor : DoodLaExtractor() {
    override var mainUrl = "https://dood.to"
}

class DoodSoExtractor : DoodLaExtractor() {
    override var mainUrl = "https://dood.so"
}

class DoodWsExtractor : DoodLaExtractor() {
    override var mainUrl = "https://dood.ws"
}

class DoodYtExtractor : DoodLaExtractor() {
    override var mainUrl = "https://dood.yt"
}

class DoodLiExtractor : DoodLaExtractor() {
    override var mainUrl = "https://dood.li"
}

class DoodReExtractor : DoodLaExtractor() {
    override var mainUrl = "https://dood.re"
}

class D0o0dCom : DoodLaExtractor() {
    override var mainUrl = "https://d0o0d.com"
}

class Do0odCom : DoodLaExtractor() {
    override var mainUrl = "https://do0od.com"
}

class Ds2play : DoodLaExtractor() {
    override var mainUrl = "https://ds2play.com"
}

class Ds2video : DoodLaExtractor() {
    override var mainUrl = "https://ds2video.com"
}

class DsIo : DoodLaExtractor() {
    override var mainUrl = "https://d-s.io"
}

class Vide0Net: DoodLaExtractor() {
    override var mainUrl = "https://vide0.net"
}

class Vvide0 : DoodLaExtractor() {
    override var mainUrl = "https://vvide0.com"
}

class MyVidPlay : DoodLaExtractor() {
    override var mainUrl = "https://myvidplay.com"
}

class Vidply : DoodLaExtractor() {
    override var mainUrl = "https://vidply.com"
}

class Playmogo : DoodLaExtractor() {
    override var mainUrl = "https://playmogo.com"
}

class All3do : DoodLaExtractor() {
    override var mainUrl = "https://all3do.com"
}

class Do7go : DoodLaExtractor() {
    override var mainUrl = "https://do7go.com"
}

class Doply : DoodLaExtractor() {
    override var mainUrl = "https://doply.net"
}

class DoodCdn : DoodLaExtractor() {
    override var mainUrl = "https://doodcdn.io"
}

open class DoodLaExtractor : ExtractorApi() {
    override var name = "DoodStream"
    override var mainUrl = "https://dood.la"
    override val requiresReferer = false

    private val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
    private val passMd5Regex = Regex("""/pass_md5/[^"'\s\\]+""", RegexOption.IGNORE_CASE)
    private val hotkeysRegex = Regex(
        """dsplayer\.hotkeys[^']+'([^']+).+?function\s*makePlay.+?return[^?]+([^"]+)""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )
    private val mediaUrlRegex = Regex(
        """["']([^"']+(?:\.m3u8|\.mp4)(?:\?[^"']*)?)["']""",
        RegexOption.IGNORE_CASE
    )

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val embedUrl = url.replace("/d/", "/e/")
        val req = app.get(embedUrl)
        val host = getBaseUrl(req.url.toString())
        val pageUrl = req.url.toString()
        val response0 = req.text
        val quality = Regex("\\d{3,4}[pP]")
            .find(response0.substringAfter("<title>").substringBefore("</title>"))
            ?.groupValues
            ?.getOrNull(0)

        val links = linkedSetOf<String>()

        // Current player: the embed page exposes a pass_md5 path and, in the
        // makePlay() script, the playback token used to sign the CDN URL.
        val hotkeysMatch = hotkeysRegex.find(response0)
        val hotkeysPass = hotkeysMatch?.groupValues?.getOrNull(1)
            ?.takeIf { it.contains("pass_md5", ignoreCase = true) }
        val passPath = (
                hotkeysPass
                    ?: passMd5Regex.find(response0)?.value
                )?.replace("\\/", "/")

        if (passPath != null) {
            val passUrl = resolveUrl(passPath, host, pageUrl)
            if (passUrl != null) {
                val body = runCatching {
                    app.get(passUrl, referer = pageUrl).text.trim()
                }.getOrNull()
                if (!body.isNullOrBlank() && body.startsWith("http", true)) {
                    if (body.contains("cloudflarestorage.", true)) {
                        // Cloudflare R2 links are already self-contained.
                        links += body
                    } else {
                        val htmlToken = Regex("""token=([^&\s'"]+)""")
                            .find(response0)?.groupValues?.getOrNull(1)
                        val playerToken = hotkeysMatch?.groupValues?.getOrNull(2)
                            ?.substringAfter("token=")
                            ?.substringBefore("&")
                        val token = htmlToken
                            ?: playerToken
                            ?: passPath.substringAfterLast("/").substringBefore("?")

                        // Mirrors the DoodStream player: CDN prefix + 10 random
                        // characters + signed query.
                        links += buildString {
                            append(body)
                            append(createHashTable())
                            append("?token=")
                            append(token)
                            append("&expiry=")
                            append(Clock.System.now().toEpochMilliseconds())
                        }
                    }
                }
            }
        }

        // Some mirrors serve an ordinary HLS/MP4 source directly in the embed page.
        if (links.isEmpty()) {
            mediaUrlRegex.findAll(response0).forEach { match ->
                resolveUrl(match.groupValues[1], host, pageUrl)?.let { links::add }
            }
        }

        links.forEach { trueUrl ->
            callback.invoke(
                newExtractorLink(
                    this.name,
                    this.name,
                    trueUrl,
                ) {
                    this.referer = pageUrl
                    this.quality = getQualityFromName(quality)
                }
            )
        }
    }

    private fun createHashTable(): String {
        return buildString {
            repeat(10) {
                append(alphabet.random())
            }
        }
    }

    private fun getBaseUrl(url: String): String {
        return Url(url).let { "${it.protocol.name}://${it.host}" }
    }

    private fun resolveUrl(raw: String, host: String, pageUrl: String): String? {
        val value = raw.trim().replace("\\/", "/")
        if (value.isBlank()) return null
        if (value.startsWith("http://", true) || value.startsWith("https://", true)) {
            return value
        }
        if (value.startsWith("//")) return "https:$value"
        return if (value.startsWith("/")) "$host$value" else "$host/$value"
    }
}
