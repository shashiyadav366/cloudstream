package com.lagradost.cloudstream3.ui.browser

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HostedLinkResolverTest {

    @Test
    fun movieLinkDirectStreamsAreNotHostedPages() {
        val hls = "https://watch.movielink.tv/m/abc123xyz"
        val mp4 = "https://fsl.movielink.tv/p/abc123xyz"

        assertTrue(HostedLinkResolver.isDirectStreamUrl(hls))
        assertTrue(HostedLinkResolver.isDirectStreamUrl(mp4))
        assertFalse(HostedLinkResolver.isHostedMediaUrl(hls))
        assertFalse(HostedLinkResolver.isHostedMediaUrl(mp4))
    }

    @Test
    fun movieLinkSharePagesStayHosted() {
        val share = "https://movielinkbd.at/abc123xyz"
        val download = "https://fsl.movielink.tv/d/abc123xyz"

        assertFalse(HostedLinkResolver.isDirectStreamUrl(share))
        assertFalse(HostedLinkResolver.isDirectStreamUrl(download))
        assertTrue(HostedLinkResolver.isHostedMediaUrl(share))
        assertTrue(HostedLinkResolver.isHostedMediaUrl(download))
    }

    @Test
    fun directMediaFilesAreNotHostedPagesEvenOnKnownHosts() {
        val file = "https://movielinkbd.at/files/movie.mkv"

        assertTrue(HostedLinkResolver.isDirectStreamUrl(file))
        assertFalse(HostedLinkResolver.isHostedMediaUrl(file))
    }

    @Test
    fun externalDirectFilesStayDirect() {
        val file = "https://square-tree-1b87.bykaru.workers.dev/1795169163/token/Movie.mkv"

        assertTrue(HostedLinkResolver.isDirectStreamUrl(file))
        assertFalse(HostedLinkResolver.isHostedMediaUrl(file))
    }
}
