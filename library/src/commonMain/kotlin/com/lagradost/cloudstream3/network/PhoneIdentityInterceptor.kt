package com.lagradost.cloudstream3.network

import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response

/**
 * Central request interceptor for the phone identity feature.
 *
 * Installed on the shared [com.lagradost.cloudstream3.app] / `insecureApp` clients (and on the
 * app's derived clients), so extensions that use CloudStream-managed networking inherit the
 * identity without any code changes.
 *
 * Eligibility is intentionally narrow: only requests whose User-Agent is one CloudStream owns
 * are rewritten. A provider or extension that supplies its own User-Agent keeps it verbatim,
 * together with all of its other headers. Authentication, cookies, referer, origin, range,
 * content type and signed URL query parameters are never touched.
 */
class PhoneIdentityInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (!DeviceIdentity.forcePhoneIdentity || !DeviceIdentity.isManagedUserAgent(request.header(USER_AGENT_HEADER))) {
            return chain.proceed(request)
        }

        val documentRequest = request.method == "GET" && isDocumentRequest(request)
        val rewritten = request.newBuilder()
            .header(USER_AGENT_HEADER, DeviceIdentity.MOBILE_USER_AGENT)

        // Client hints are added for page-like requests, and always replaced when already
        // present so a stale desktop hint cannot contradict the phone User-Agent. They are not
        // added to API/stream/download calls, where providers may sign or validate headers.
        if (documentRequest || request.header(SEC_CH_UA_MOBILE_HEADER) != null) {
            rewritten.header(SEC_CH_UA_MOBILE_HEADER, DeviceIdentity.SEC_CH_UA_MOBILE)
        }
        if (documentRequest || request.header(SEC_CH_UA_PLATFORM_HEADER) != null) {
            rewritten.header(SEC_CH_UA_PLATFORM_HEADER, DeviceIdentity.SEC_CH_UA_PLATFORM)
        }
        if (documentRequest || request.header(SEC_CH_UA_HEADER) != null) {
            rewritten.header(SEC_CH_UA_HEADER, DeviceIdentity.SEC_CH_UA)
        }

        if (documentRequest && request.header(ACCEPT_HEADER) == null) {
            rewritten.header(ACCEPT_HEADER, DeviceIdentity.MOBILE_ACCEPT)
        }

        return chain.proceed(rewritten.build())
    }

    private fun isDocumentRequest(request: Request): Boolean {
        val lastSegment = request.url.encodedPath.substringAfterLast('/', "")
        if (lastSegment.isEmpty()) return true
        val extension = lastSegment.substringAfterLast('.', "")
        if (extension.isEmpty()) return true
        // Manifests, media segments, images, JSON APIs and subtitles keep their own semantics.
        return extension.equals("html", ignoreCase = true) ||
                extension.equals("htm", ignoreCase = true) ||
                extension.equals("php", ignoreCase = true)
    }

    private companion object {
        const val USER_AGENT_HEADER = "User-Agent"
        const val ACCEPT_HEADER = "Accept"
        const val SEC_CH_UA_HEADER = "Sec-CH-UA"
        const val SEC_CH_UA_MOBILE_HEADER = "Sec-CH-UA-Mobile"
        const val SEC_CH_UA_PLATFORM_HEADER = "Sec-CH-UA-Platform"
    }
}
