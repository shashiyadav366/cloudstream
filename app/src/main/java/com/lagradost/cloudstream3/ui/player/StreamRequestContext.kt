package com.lagradost.cloudstream3.ui.player

import android.net.Uri
import androidx.media3.datasource.DataSpec
import com.lagradost.cloudstream3.utils.ExtractorLink
import okio.ByteString.Companion.encodeUtf8

/**
 * Immutable, stream-scoped HTTP request context for every request the Media3 HLS/DASH
 * lifecycle makes for one playing stream: master/manifest playlist, variant playlists,
 * live refreshes, media segments, encryption keys and (through the same factory) DRM
 * license requests.
 *
 * The context is created once per stream in `CS3IPlayer.createVideoSource` and is only
 * referenced by that stream's `ResolvingDataSource` wrapper, so it is released together
 * with the player/source factory — it is never global and never outlives the stream.
 *
 * Header precedence is deterministic (highest wins), comparison is case-insensitive:
 *  1. headers already present on the [DataSpec] (set by the playlist parser or upstream)
 *  2. this context (provider-supplied headers from [ExtractorLink] + its referer)
 *  3. factory defaults (`OkHttpDataSource` default request properties / user agent)
 *
 * The context only ever carries headers the provider put on the link — no header is
 * invented, injected globally, or persisted anywhere.
 */
data class StreamRequestContext(
    val uri: String,
    val headers: Map<String, String>,
    val userAgent: String?,
    val referer: String?,
    val origin: String?,
    val cookies: String?,
) {
    /**
     * Merges [perRequestHeaders] (highest precedence) over this context's headers.
     * The override value wins per header name, the first-seen key spelling is kept so a
     * header is never sent twice under different casings.
     */
    fun mergedRequestHeaders(perRequestHeaders: Map<String, String>): Map<String, String> =
        mergeHeaders(base = headers, override = perRequestHeaders)

    /**
     * Applies this context to [dataSpec] without clobbering headers already set on it.
     * Additionally performs the reference player's per-request credential rewrite: URI
     * user-info (`scheme://user:pass@host/...`) is moved to an `Authorization: Basic`
     * header and stripped from the URI. Signed HLS/DASH query parameters are re-attached
     * only when the target request is the same path or the token is path-agnostic.
     * Returns the same instance when nothing changes.
     */
    fun applyTo(dataSpec: DataSpec): DataSpec {
        val existing = dataSpec.httpRequestHeaders
        val merged = mergedRequestHeaders(existing)
        val originalUri = dataSpec.uri.toString()
        // Signed HLS/DASH CDNs may put the token only on the manifest URL. Only re-attach it
        // when the target is the same path or the token is explicitly path-agnostic.
        val signedUri = inheritSignedQuery(uri, originalUri)
        val userInfo = userInfoFrom(signedUri)
        if (userInfo != null) {
            val (cleanedUri, withAuth) = moveUserInfoToBasicAuth(signedUri, userInfo, merged)
            return dataSpec.buildUpon()
                .setUri(Uri.parse(cleanedUri))
                .setHttpRequestHeaders(withAuth)
                .build()
        }
        if (merged == existing && signedUri == originalUri) return dataSpec
        return dataSpec.buildUpon()
            .setUri(if (signedUri == originalUri) dataSpec.uri else Uri.parse(signedUri))
            .setHttpRequestHeaders(merged)
            .build()
    }

    companion object {
        /**
         * Matches scheme-qualified URLs inside free text (e.g. exception messages) so
         * signed query strings never end up in logs.
         */
        private val URL_IN_TEXT =
            Regex("""(?:https?|rtmps?|wss?)://[^\s"'<>]+""", RegexOption.IGNORE_CASE)

        /**
         * Builds the context for one stream from the provider's [link]. Same semantics as
         * [ExtractorLink.getAllHeaders]: the provider's headers win and the referer is only
         * added when the provider did not set one itself.
         */
        fun from(link: ExtractorLink): StreamRequestContext {
            val headers = link.getAllHeaders()
            return StreamRequestContext(
                uri = link.url,
                headers = headers,
                userAgent = findHeader(headers, "User-Agent"),
                referer = findHeader(headers, "Referer"),
                origin = findHeader(headers, "Origin"),
                cookies = findHeader(headers, "Cookie"),
            )
        }

        /** Case-insensitive merge; values in [override] win over [base]. */
        fun mergeHeaders(
            base: Map<String, String>,
            override: Map<String, String>,
        ): Map<String, String> {
            if (base.isEmpty()) return override
            if (override.isEmpty()) return base

            val merged = LinkedHashMap<String, String>(base.size + override.size)
            val canonicalKeyByLowercase = HashMap<String, String>(base.size + override.size)

            for ((key, value) in base) {
                merged[key] = value
                canonicalKeyByLowercase[key.lowercase()] = key
            }
            for ((key, value) in override) {
                val canonical = canonicalKeyByLowercase[key.lowercase()]
                if (canonical != null) {
                    merged[canonical] = value
                } else {
                    merged[key] = value
                    canonicalKeyByLowercase[key.lowercase()] = key
                }
            }
            return merged
        }

        fun findHeader(headers: Map<String, String>, name: String): String? =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

        /**
         * User-info (credentials) embedded in a URI authority:
         * `scheme://user:pass@host/path`. Returns the raw user-info, or null when the
         * URI carries none — or an empty one (`scheme://@host`), which the reference
         * player also leaves untouched. Only the authority component is scanned, so
         * `@` in a path or query never matches. Pure string logic, unit-testable.
         */
        internal fun userInfoFrom(rawUri: String): String? {
            val schemeEnd = rawUri.indexOf("://")
            if (schemeEnd < 0) return null
            val authorityStart = schemeEnd + 3
            if (authorityStart >= rawUri.length) return null
            var authorityEnd = rawUri.length
            for (i in authorityStart until rawUri.length) {
                val c = rawUri[i]
                if (c == '/' || c == '?' || c == '#') {
                    authorityEnd = i
                    break
                }
            }
            if (authorityEnd <= authorityStart) return null
            val authority = rawUri.substring(authorityStart, authorityEnd)
            val at = authority.lastIndexOf('@')
            if (at <= 0) return null
            return authority.substring(0, at)
        }

        /**
         * Copies signed query parameters from the stream's original URL onto a related request
         * that lost them during playlist resolution. Only same-scheme/same-origin paths under
         * the stream's own directory are touched, and parameters already present on the target win.
         */
        internal fun inheritSignedQuery(sourceUri: String, targetUri: String): String {
            val sourcePath = splitUri(sourceUri) ?: return targetUri
            val targetPath = splitUri(targetUri) ?: return targetUri
            if (!sourcePath.authority.equals(targetPath.authority, ignoreCase = true)) {
                return targetUri
            }
            if (!sourcePath.scheme.equals(targetPath.scheme, ignoreCase = true)) return targetUri

            val sourceParams = parseQuery(sourcePath.query)
            if (sourceParams.isEmpty()) return targetUri
            val targetParams = parseQuery(targetPath.query)
            val missing = sourceParams.filter { (key, _) ->
                targetParams.none { (targetKey, _) -> targetKey == key }
            }
            if (missing.isEmpty()) return targetUri

            // Keep the token inside the stream's own directory tree. This prevents signed
            // parameters from being attached to a different stream on the same host.
            val sourceDir = sourcePath.path.substringBeforeLast('/', "")
            if (sourceDir.isBlank()) return targetUri
            val targetInTree = targetPath.path == sourceDir ||
                targetPath.path.startsWith("$sourceDir/")
            if (!targetInTree) return targetUri
            if (!canInheritSignature(sourceParams, sourcePath.path, targetPath.path)) return targetUri

            val suffix = buildString {
                append(if (targetPath.query.isNullOrBlank()) "?" else "&")
                missing.forEachIndexed { index, (key, value) ->
                    if (index > 0) append('&')
                    append(key)
                    if (value.isNotEmpty()) append("=$value")
                }
            }
            return targetUri.substringBefore('#') + suffix +
                targetUri.substringAfter('#', "").let { if (it.isEmpty()) "" else "#$it" }
        }

        /**
         * Signed query parameters may only be copied when their signature is not bound to the
         * exact request path. CloudFront (`Expires`/`Signature`/`Key-Pair-Id`) and nginx
         * (`expires`/`md5`) signatures cover the path they were generated for, so reusing them
         * on a variant playlist or segment returns 403 and looks like an expired link.
         *
         * Akamai `hdnea`/`hdnts` tokens with a wildcard ACL are path-agnostic and must still be
         * inherited, otherwise HLS rendition switches lose authorization.
         */
        private fun canInheritSignature(
            sourceParams: List<Pair<String, String>>,
            sourcePath: String,
            targetPath: String,
        ): Boolean {
            if (sourcePath == targetPath) return true

            val akamai = sourceParams.firstOrNull { (key, _) ->
                key.equals("hdnea", ignoreCase = true) || key.equals("hdnts", ignoreCase = true)
            }
            if (akamai != null) {
                val acl = tokenValue(akamai.second, "acl")
                return acl.isNullOrEmpty() || acl.contains('*')
            }

            // CloudFront, nginx and provider-specific tokens such as `s=...signature` are
            // path-bound. The original player never rewrites relative playlist URLs, so do
            // not inherit them onto a different path.
            return false
        }

        private fun tokenValue(token: String, name: String): String? {
            token.split('~', '|', '&', ';').forEach { part ->
                val trimmed = part.trim()
                if (trimmed.startsWith("$name=", ignoreCase = true)) {
                    return trimmed.substringAfter('=')
                }
            }
            return null
        }

        private data class UriParts(
            val scheme: String,
            val authority: String,
            val path: String,
            val query: String?,
        )

        private fun splitUri(rawUri: String): UriParts? {
            val schemeEnd = rawUri.indexOf("://")
            if (schemeEnd <= 0) return null
            val authorityStart = schemeEnd + 3
            var authorityEnd = authorityStart
            while (authorityEnd < rawUri.length) {
                val c = rawUri[authorityEnd]
                if (c == '/' || c == '?' || c == '#') break
                authorityEnd++
            }
            if (authorityEnd <= authorityStart) return null
            val rest = rawUri.substring(authorityEnd)
            val fragment = rest.substringBefore('#', "")
            val path = fragment.substringBefore('?')
            val query = if ('?' in fragment) fragment.substringAfter('?') else null
            return UriParts(
                scheme = rawUri.substring(0, schemeEnd),
                authority = rawUri.substring(authorityStart, authorityEnd),
                path = path,
                query = query,
            )
        }

        /**
         * Splits a query into its raw name=value pairs. Values are deliberately not decoded:
         * signed tokens are already URL-safe, and decoding/re-encoding can corrupt them.
         */
        private fun parseQuery(query: String?): List<Pair<String, String>> =
            query?.split('&')
                ?.map { part -> part.substringBefore('=') to part.substringAfter('=', "") }
                ?.filter { it.first.isNotEmpty() }
                ?: emptyList()

        /**
         * Reference player's per-request credential rewrite ("Enigma2 intercept"):
         * strips `user:pass@` from [rawUri] and sets
         * `Authorization: Basic base64(user:pass)` in the request headers. The header
         * value overrides any existing Authorization (the reference player overwrites it
         * unconditionally as well), case-insensitively, keeping the first-seen key
         * spelling so exactly one Authorization entry is sent. Pure, unit-testable.
         */
        internal fun moveUserInfoToBasicAuth(
            rawUri: String,
            userInfo: String,
            headers: Map<String, String>,
        ): Pair<String, Map<String, String>> {
            // Literal removal: user-info may contain regex metacharacters (e.g. `+`, `.`,
            // `(`), so it must not be interpreted as a pattern.
            val cleanedUri = rawUri.replaceFirst(Regex.fromLiteral("$userInfo@"), "")
            val encoded = userInfo.encodeUtf8().base64()
            val withAuth = mergeHeaders(
                base = headers,
                override = mapOf("Authorization" to "Basic $encoded"),
            )
            return cleanedUri to withAuth
        }

        /** Host + path of [rawUri] with the query string removed — safe to log. */
        fun safeTarget(rawUri: String): String = rawUri.substringBefore('?')

        /** Replaces URLs inside free text with `<url>` so tokens stay out of logs. */
        fun redactUrls(text: String?): String? = text?.replace(URL_IN_TEXT, "<url>")
    }
}
