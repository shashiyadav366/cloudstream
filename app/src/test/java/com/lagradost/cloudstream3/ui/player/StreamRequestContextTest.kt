package com.lagradost.cloudstream3.ui.player

import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@Suppress("DEPRECATION")
private fun testLink(
    url: String = "https://cdn.example.com/live/master.m3u8?token=secret",
    referer: String = "",
    headers: Map<String, String> = emptyMap(),
    name: String = "Provider",
    source: String = "TestProvider",
    type: ExtractorLinkType = ExtractorLinkType.M3U8,
) = ExtractorLink(source, name, url, referer, 1080, headers, null, type)

class StreamRequestContextTest {

    @Test
    fun `adds the link referer when the provider did not set one`() {
        val context = StreamRequestContext.from(testLink(referer = "https://provider.example/in"))

        assertEquals("https://provider.example/in", context.referer)
        assertEquals("https://provider.example/in", context.headers["referer"])
    }

    @Test
    fun `keeps the provider referer header without duplicating it`() {
        val context = StreamRequestContext.from(
            testLink(
                referer = "https://ignored.example/",
                headers = mapOf("Referer" to "https://provider.example/"),
            )
        )

        assertEquals(
            mapOf("Referer" to "https://provider.example/"),
            context.headers
        )
        assertEquals(1, context.headers.keys.count { it.equals("referer", ignoreCase = true) })
    }

    @Test
    fun `does not add a referer when the link has none`() {
        val context = StreamRequestContext.from(testLink())

        assertNull(context.referer)
        assertFalse(context.headers.keys.any { it.equals("referer", ignoreCase = true) })
    }

    @Test
    fun `extracts user agent origin and cookie from provider headers`() {
        val context = StreamRequestContext.from(
            testLink(
                headers = mapOf(
                    "User-Agent" to "ProviderApp/1.0",
                    "Origin" to "https://www.provider.example",
                    "Cookie" to "session=abc",
                )
            )
        )

        assertEquals("ProviderApp/1.0", context.userAgent)
        assertEquals("https://www.provider.example", context.origin)
        assertEquals("session=abc", context.cookies)
    }

    @Test
    fun `merge is case-insensitive and the override wins exactly once`() {
        val merged = StreamRequestContext.mergeHeaders(
            base = mapOf("Authorization" to "Bearer old"),
            override = mapOf("authorization" to "Bearer new"),
        )

        assertEquals(mapOf("Authorization" to "Bearer new"), merged)
        assertEquals(1, merged.keys.size)
    }

    @Test
    fun `per-request headers win over the context and missing ones are kept`() {
        val context = StreamRequestContext.from(
            testLink(headers = mapOf("Authorization" to "Bearer context"))
        )

        val merged = context.mergedRequestHeaders(
            mapOf("Authorization" to "Bearer request", "Range" to "bytes=0-")
        )

        assertEquals("Bearer request", merged["Authorization"])
        assertEquals("bytes=0-", merged["Range"])

        val untouched = context.mergedRequestHeaders(emptyMap())
        assertEquals("Bearer context", untouched["Authorization"])
    }

    @Test
    fun `merge falls back to whichever side is empty`() {
        val context = StreamRequestContext.from(testLink())

        assertEquals(
            mapOf("a" to "1"),
            StreamRequestContext.mergeHeaders(emptyMap(), mapOf("a" to "1"))
        )
        assertEquals(
            mapOf("a" to "1"),
            StreamRequestContext.mergeHeaders(mapOf("a" to "1"), emptyMap())
        )
    }

    @Test
    fun `safeTarget strips the query string`() {
        assertEquals(
            "https://cdn.example.com/live/master.m3u8",
            StreamRequestContext.safeTarget("https://cdn.example.com/live/master.m3u8?sig=abc")
        )
        assertEquals(
            "https://cdn.example.com/live/master.m3u8",
            StreamRequestContext.safeTarget("https://cdn.example.com/live/master.m3u8")
        )
    }

    @Test
    fun `redactUrls removes urls with their query strings from free text`() {
        val message =
            "failed loading https://cdn.example.com/v2/master.m3u8?token=secret at 12s"
        assertEquals(
            "failed loading <url> at 12s",
            StreamRequestContext.redactUrls(message)
        )
        assertNull(StreamRequestContext.redactUrls(null))
        assertEquals("plain text", StreamRequestContext.redactUrls("plain text"))
    }

    @Test
    fun `userInfoFrom extracts credentials from the uri authority only`() {
        assertEquals("user:pass", StreamRequestContext.userInfoFrom("http://user:pass@host:8080/api"))
        assertEquals("user", StreamRequestContext.userInfoFrom("rtsp://user@host/stream"))
        assertEquals("user:pass", StreamRequestContext.userInfoFrom("http://user:pass@host?x=1"))
        assertEquals("user", StreamRequestContext.userInfoFrom("https://user@host#frag"))

        assertNull(StreamRequestContext.userInfoFrom("https://cdn.example.com/master.m3u8"))
        assertNull(StreamRequestContext.userInfoFrom("https://host/path@notuserinfo"))
        assertNull(StreamRequestContext.userInfoFrom("https://host/a?b=c@d"))
        assertNull(StreamRequestContext.userInfoFrom("https://host/#a@b"))
        assertNull(StreamRequestContext.userInfoFrom("https://@host/")) // empty user-info
        assertNull(StreamRequestContext.userInfoFrom("not a url"))
        assertNull(StreamRequestContext.userInfoFrom(""))
    }

    @Test
    fun `moveUserInfoToBasicAuth strips the credentials and adds a Basic header`() {
        val (uri, headers) = StreamRequestContext.moveUserInfoToBasicAuth(
            rawUri = "http://user:pass@receiver.local:8080/api",
            userInfo = "user:pass",
            headers = emptyMap(),
        )

        assertEquals("http://receiver.local:8080/api", uri)
        assertEquals(mapOf("Authorization" to "Basic dXNlcjpwYXNz"), headers)
    }

    @Test
    fun `moveUserInfoToBasicAuth removes only the first occurrence and keeps other headers`() {
        val (uri, headers) = StreamRequestContext.moveUserInfoToBasicAuth(
            rawUri = "http://user:pass@host/user:pass@tail",
            userInfo = "user:pass",
            headers = mapOf("Cookie" to "session=abc"),
        )

        assertEquals("http://host/user:pass@tail", uri)
        assertEquals("session=abc", headers["Cookie"])
        assertEquals("Basic dXNlcjpwYXNz", headers["Authorization"])
    }

    @Test
    fun `moveUserInfoToBasicAuth overrides an existing Authorization keeping key spelling`() {
        val (uri, headers) = StreamRequestContext.moveUserInfoToBasicAuth(
            rawUri = "http://admin:s3cr3t@receiver.local/api",
            userInfo = "admin:s3cr3t",
            headers = mapOf("authorization" to "Bearer provider-token", "Accept" to "*/*"),
        )

        assertEquals("http://receiver.local/api", uri)
        assertEquals(mapOf("authorization" to "Basic YWRtaW46czNjcjN0", "Accept" to "*/*"), headers)
        assertEquals(1, headers.keys.count { it.equals("authorization", ignoreCase = true) })
    }

    @Test
    fun `inheritSignedQuery does not copy path-bound tokens onto other rendition or segment urls`() {
        val source =
            "https://moon.goldenkite.top/vd/TOKEN/master.m3u8?s=s1.1795109216.4.signature"
        val variant = "https://moon.goldenkite.top/vd/TOKEN/sd/4/index.m3u8"
        val segment = "https://moon.goldenkite.top/vd/TOKEN/sd/4/1.ts"

        // Provider-specific `s=...signature` tokens are path-bound. The original player never
        // rewrites relative playlist URLs, so a quality switch must not inherit them.
        assertEquals(variant, StreamRequestContext.inheritSignedQuery(source, variant))
        assertEquals(segment, StreamRequestContext.inheritSignedQuery(source, segment))
        assertEquals(
            "$segment?token=abc",
            StreamRequestContext.inheritSignedQuery(source, "$segment?token=abc"),
        )
        // Only an exact same-path request gets the original query restored.
        assertEquals(
            source,
            StreamRequestContext.inheritSignedQuery(source, source.substringBefore('?')),
        )
    }

    @Test
    fun `inheritSignedQuery keeps existing params and never attaches tokens to foreign urls`() {
        val source = "https://cdn.example.com/live/master.m3u8?s=secret&e=123"

        assertEquals(
            "https://cdn.example.com/live/seg1.ts?s=custom",
            StreamRequestContext.inheritSignedQuery(
                source,
                "https://cdn.example.com/live/seg1.ts?s=custom",
            )
        )
        assertEquals(
            "https://other.example.com/live/seg1.ts",
            StreamRequestContext.inheritSignedQuery(
                source,
                "https://other.example.com/live/seg1.ts",
            )
        )
        assertEquals(
            "https://cdn.example.com/other/seg1.ts",
            StreamRequestContext.inheritSignedQuery(
                source,
                "https://cdn.example.com/other/seg1.ts",
            )
        )
        assertEquals(
            "http://cdn.example.com/live/seg1.ts",
            StreamRequestContext.inheritSignedQuery(
                source,
                "http://cdn.example.com/live/seg1.ts",
            )
        )
        assertEquals(
            "not a url",
            StreamRequestContext.inheritSignedQuery(source, "not a url")
        )
    }

    @Test
    fun `moveUserInfoToBasicAuth treats user-info literally, not as a regex`() {
        // `+`, `.` and `()` are regex metacharacters: a regex-based replaceFirst would
        // either fail to strip the credentials or throw PatternSyntaxException.
        val (uri, headers) = StreamRequestContext.moveUserInfoToBasicAuth(
            rawUri = "http://user+tag:p.a(s)s@host/live.m3u8",
            userInfo = "user+tag:p.a(s)s",
            headers = emptyMap(),
        )

        assertEquals("http://host/live.m3u8", uri)
        assertTrue(headers["Authorization"]?.startsWith("Basic ") == true)
    }

    @Test
    fun `inheritSignedQuery only copies signatures that are safe for the target path`() {
        val cloudFront =
            "https://cdn.example.com/live/master.m3u8?Expires=1795230900&Signature=abc&Key-Pair-Id=K1"

        // Path-bound signatures cannot be reused on a different rendition.
        assertEquals(
            "https://cdn.example.com/live/720p/index.m3u8",
            StreamRequestContext.inheritSignedQuery(
                cloudFront,
                "https://cdn.example.com/live/720p/index.m3u8",
            )
        )
        // Same path still needs the query restored if Media3 dropped it.
        assertEquals(
            cloudFront,
            StreamRequestContext.inheritSignedQuery(
                cloudFront,
                "https://cdn.example.com/live/master.m3u8",
            )
        )

        val akamai =
            "https://cdn.example.com/live/master.m3u8?hdnea=st=1~exp=2~acl=/*~hmac=x"
        assertEquals(
            "https://cdn.example.com/live/720p/index.m3u8?hdnea=st=1~exp=2~acl=/*~hmac=x",
            StreamRequestContext.inheritSignedQuery(
                akamai,
                "https://cdn.example.com/live/720p/index.m3u8",
            )
        )
    }
}
