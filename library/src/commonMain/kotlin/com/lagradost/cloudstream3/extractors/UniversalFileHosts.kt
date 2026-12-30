package com.lagradost.cloudstream3.extractors

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.getAndUnpack
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import io.ktor.http.Url
import io.ktor.http.decodeURLPart

open class UniversalFileHostExtractor(
    override val name: String,
    override val mainUrl: String,
) : ExtractorApi() {
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val source = clean(url) ?: return
        if (emitResolved(source, callback, referer)) return

        val response = runCatching { app.get(source) }.getOrNull() ?: return
        val html = runCatching { getAndUnpack(response.text) }.getOrDefault(response.text)
        val candidates = linkedSetOf<String>()

        runCatching { response.document }.getOrNull()?.let { document ->
            document.select("a[href],area[href],video[src],source[src],iframe[src]").forEach { element ->
                listOf("href", "src").forEach { attribute ->
                    element.attr(attribute).takeIf { it.isNotBlank() }?.let { raw ->
                        absolute(source, raw)?.let(candidates::add)
                    }
                }
            }
        }

        Regex("""https?://[^\s"'<>\\]+""", RegexOption.IGNORE_CASE)
            .findAll(html)
            .forEach { match -> clean(match.value)?.let(candidates::add) }

        Regex("""(?:url|link|file|src|download|wurl|video)\s*[:=]\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .findAll(html)
            .forEach { match -> absolute(source, match.groupValues[1])?.let(candidates::add) }

        Regex("""[?&](?:link|url|file|download|redirect|u)=([^&#]+)""", RegexOption.IGNORE_CASE)
            .findAll(source)
            .forEach { match ->
                runCatching { match.groupValues[1].decodeURLPart() }
                    .getOrNull()
                    ?.let { clean(it) }
                    ?.let(candidates::add)
            }

        candidates.forEach { candidate ->
            if (candidate == source) return@forEach
            if (emitResolved(candidate, callback, referer)) return@forEach
            if (isNestedExtractor(candidate) && !isSameFamily(candidate, source)) {
                runCatching { loadExtractor(candidate, source, subtitleCallback, callback) }
            }
        }
    }

    private suspend fun emitResolved(
        url: String,
        callback: (ExtractorLink) -> Unit,
        pageReferer: String?,
    ): Boolean {
        val host = hostOf(url)

        val googleId = Regex("""/(?:file/d/|open\?id=|uc\?.*?id=|id=)([\w-]{20,})""")
            .find(url)?.groupValues?.getOrNull(1)
        if (googleId != null && (host.contains("drive.google.com") || host.contains("docs.google.com"))) {
            emit("Google Drive", "https://drive.google.com/uc?export=download&confirm=t&id=$googleId", url, callback)
            return true
        }

        if (host.contains("dropbox.com") && url.contains("dl=0", ignoreCase = true)) {
            emit("Dropbox", url.replace("dl=0", "dl=1", ignoreCase = true), url, callback)
            return true
        }

        if (host.contains("movielink.tv") && url.contains("/d/", ignoreCase = true)) {
            emit("FSL Server", url, url, callback)
            return true
        }

        // MovieLinkBD serves extensionless HLS manifests from this worker. The CDN rejects a bare
        // request, so attach the page that exposed it. The site changes TLD, so only trust a page
        // whose host still contains `movielinkbd`; never invent a domain. The worker moved from
        // `mlbd-hls.fsldownload-worker.workers.dev/hls/…` to `mlbd-hls-nbd.edge-*.workers.dev`
        // with `/m/…` masters and `/hly/…` variants (served as `image/jpeg`); `/s/*.jpg` are
        // byte-range segment slices of one MP4 and must never be emitted as playlists.
        val path = runCatching { Url(url).encodedPath.lowercase() }.getOrDefault("")
        if (host == "mlbd-hls.fsldownload-worker.workers.dev" ||
            (host.endsWith(".fsldownload-worker.workers.dev") && path.startsWith("/hls/")) ||
            (host.endsWith(".workers.dev") && host.contains("mlbd") &&
                (path.startsWith("/m/") || path.startsWith("/hly/")))
        ) {
            val sitePage = pageReferer?.takeIf { hostOf(it).contains("movielinkbd", ignoreCase = true) }
                ?: ""
            emit(
                "MovieLinkBD",
                url,
                sitePage,
                callback,
                ExtractorLinkType.M3U8,
            )
            return true
        }

        if (isDirectMedia(url) || host.endsWith("r2.dev") ||
            host.contains("googleusercontent.com") || host.contains("pixeldrain")
        ) {
            emit(name, url, url, callback)
            return true
        }

        return false
    }

    private suspend fun emit(
        sourceName: String,
        link: String,
        pageUrl: String,
        callback: (ExtractorLink) -> Unit,
        type: ExtractorLinkType? = null,
    ) {
        val quality = Regex("(2160|1440|1080|720|480|360)[pP]").find(link)
            ?.groupValues?.getOrNull(1)?.toIntOrNull()
        callback(
            newExtractorLink(
                sourceName,
                sourceName,
                link,
                type,
            ) {
                this.referer = pageUrl
                this.quality = when (quality) {
                    2160 -> Qualities.P2160.value
                    1440 -> Qualities.P1440.value
                    1080 -> Qualities.P1080.value
                    720 -> Qualities.P720.value
                    480 -> Qualities.P480.value
                    360 -> Qualities.P360.value
                    else -> Qualities.Unknown.value
                }
            }
        )
    }

    private fun isDirectMedia(url: String): Boolean {
        val path = url.substringBefore('?').lowercase()
        return listOf("mp4", "mkv", "webm", "m4v", "avi", "mov", "m3u8", "mpd", "ts", "mpg", "mpeg")
            .any { path.endsWith(".$it") }
    }

    private fun isNestedExtractor(url: String): Boolean {
        val lower = url.lowercase()
        return listOf(
            "mixdrop", "gofile", "pixeldrain", "hubcloud", "streamtape", "doodstream",
            "dood.", "doodcdn", "dooodster", "lulu", "lplaygo", "streamhihi", "d00ds",
            "d0o0d", "do0od", "cdntelly", "morencius", "d-s.io", "ds2play", "ds2video", "dsvplay", "myvidplay",
            "vidply", "playmogo", "all3do", "do7go", "doply", "vide0.net",
            "fembed", "vcdn", "m3u8", ".mpd", "youtube", "youtu.be", "fsl",
            "movielinkbd", "freshlink", "hubdrive", "hubcdn", "gdirect", "drive.google",
            "dropbox", "r2.dev", "fast-dl.one", "vcloud", "v-drive", "vegadrive",
            "filepress", "filebee"
        ).any(lower::contains)
    }

    private fun isSameFamily(url: String, source: String): Boolean {
        val target = hostOf(url)
        val origin = hostOf(source)
        if (target.isBlank() || origin.isBlank()) return false
        return target == origin || target.removePrefix("www.") == origin.removePrefix("www.")
    }

    private fun hostOf(url: String): String = runCatching { Url(url).host.lowercase() }.getOrDefault("")

    private fun absolute(base: String, raw: String): String? {
        val value = clean(raw) ?: return null
        if (value.contains("://")) return value
        val parsed = runCatching { Url(base) }.getOrNull() ?: return null
        return when {
            value.startsWith("//") -> "${parsed.protocol.name}:$value"
            value.startsWith("/") -> "${parsed.protocol.name}://${parsed.host}${value}"
            else -> "${parsed.protocol.name}://${parsed.host}/$value"
        }
    }

    private fun clean(raw: String): String? {
        var value = raw.trim()
            .replace("\\/", "/")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .trim('"', '\'')
        if (value.startsWith("//")) value = "https:$value"
        return value.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
    }
}

class RapidGatorHost : UniversalFileHostExtractor("RapidGator", "https://rapidgator")
class TrbtHost : UniversalFileHostExtractor("TRBT", "https://trbt")
class VikingFileHost : UniversalFileHostExtractor("VikingFile", "https://vikingfile")
class OneFichierHost : UniversalFileHostExtractor("1Fichier", "https://1fichier")
class DailyUploadsHost : UniversalFileHostExtractor("DailyUploads", "https://dailyuploads")
class GDirectHost : UniversalFileHostExtractor("G-Direct", "https://gdirect")
class GDirectDashHost : UniversalFileHostExtractor("G-Direct", "https://g-direct")
class FastDlHost : UniversalFileHostExtractor("G-Direct", "https://fast-dl.one")
class VCloudHost : UniversalFileHostExtractor("V-Cloud", "https://vcloud")
class VDriveHost : UniversalFileHostExtractor("V-Drive", "https://vegadrive.app")
class FilePressHost : UniversalFileHostExtractor("FilePress", "https://filepress")
class FileBeeHost : UniversalFileHostExtractor("FilePress", "https://filebee")
class VgmLinksHost : UniversalFileHostExtractor("VGMLinks", "https://vgmlinks")
class GDriveShareHost : UniversalFileHostExtractor("GDrive", "https://drive.google.com")
class HubDriveHost : UniversalFileHostExtractor("HubDrive", "https://hubdrive")
class HubCdnHost : UniversalFileHostExtractor("HubCDN", "https://hubcdn")
class InstantDownloadHost : UniversalFileHostExtractor("Instant Download", "https://instant")
class FslServerHost : UniversalFileHostExtractor("FSL Server", "https://fsl")
class PixelServerHost : UniversalFileHostExtractor("PixelServer", "https://pixelserver")
class ShortLink111477Host : UniversalFileHostExtractor("111477", "https://a.111477.xyz")
class GdFlixHost : UniversalFileHostExtractor("GDFLIX", "https://gdflix")
class SlowCloudHost : UniversalFileHostExtractor("SlowCloud", "https://slowcloud")
class DriveNextHost : UniversalFileHostExtractor("Drivenext", "https://drivenext")
class BuzzDownloadHost : UniversalFileHostExtractor("Buzz Download", "https://buzzdownload")
class MediatorPageHost : UniversalFileHostExtractor("Mediator", "https://mediator")
class Direct10GbpsHost : UniversalFileHostExtractor("10Gbps", "https://10gbps")
class SendspaceHost : UniversalFileHostExtractor("Sendspace", "https://sendspace")
class KatfileHost : UniversalFileHostExtractor("KatFile", "https://katfile")
class TurbobitHost : UniversalFileHostExtractor("Turbobit", "https://turbobit")
class HitfileHost : UniversalFileHostExtractor("HitFile", "https://hitfile")
class Keep2ShareHost : UniversalFileHostExtractor("Keep2Share", "https://keep2share")
class NitroflareHost : UniversalFileHostExtractor("Nitroflare", "https://nitroflare")
class UploadedHost : UniversalFileHostExtractor("Uploaded", "https://uploaded")
class FilefactoryHost : UniversalFileHostExtractor("FileFactory", "https://filefactory")
class DepositfilesHost : UniversalFileHostExtractor("DepositFiles", "https://depositfiles")
class FilejokerHost : UniversalFileHostExtractor("FileJoker", "https://filejoker")
class UptoboxHost : UniversalFileHostExtractor("Uptobox", "https://uptobox")
class UploadhavenHost : UniversalFileHostExtractor("UploadHaven", "https://uploadhaven")
class SendcmHost : UniversalFileHostExtractor("SendCM", "https://sendcm")
class FourSharedHost : UniversalFileHostExtractor("4Shared", "https://4shared")
class MegaNzHost : UniversalFileHostExtractor("Mega", "https://mega.nz")
class DropboxHost : UniversalFileHostExtractor("Dropbox", "https://dropbox")
class WorkuploadHost : UniversalFileHostExtractor("WorkUpload", "https://workupload")
class FilerioHost : UniversalFileHostExtractor("FileRio", "https://filerio")
class BayfilesHost : UniversalFileHostExtractor("BayFiles", "https://bayfiles")
// Only `movielinkbd` is stable; the TLD changes, so keep the match domain-agnostic.
class MovieLinkBdHost : UniversalFileHostExtractor("MovieLinkBD", "https://movielinkbd")
class FreshLinksHost : UniversalFileHostExtractor("FreshLinks", "https://freshlinks")
