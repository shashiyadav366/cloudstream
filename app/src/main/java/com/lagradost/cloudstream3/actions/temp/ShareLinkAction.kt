package com.lagradost.cloudstream3.actions.temp

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import androidx.core.content.FileProvider
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.actions.VideoClickAction
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.ui.result.LinkLoadingResult
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.utils.downloader.DownloadUtils.getImageBitmapFromUrl
import com.lagradost.cloudstream3.utils.txt
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Shares the selected stream/download link together with the card poster and
 * title. WhatsApp and most other apps accept an image plus a text caption, so
 * the poster is attached as the image and the title/link become the caption.
 */
class ShareLinkAction : VideoClickAction() {
    override val name = txt(R.string.share_stream_source)

    override val oneSource = true

    // Share is a one-off action: always let the user pick a fresh link.
    override val rememberSource = false

    // Share is useless without a link, so retry once when the first load is empty.
    override val retryOnEmptyLinks = true

    override fun shouldShow(context: Context?, video: ResultEpisode?) = true

    override suspend fun runAction(
        context: Context?,
        video: ResultEpisode,
        result: LinkLoadingResult,
        index: Int?
    ) {
        if (context == null || index == null) return
        val link = result.links.getOrNull(index) ?: return

        val title = when {
            video.name.isNullOrBlank() -> video.headerName
            video.name == video.headerName -> video.headerName
            else -> "${video.headerName} - ${video.name}"
        }
        // Some providers name the stream after the card itself. Showing both
        // lines then looks like the title was duplicated in the shared message.
        val streamLabel = link.name.normalizedLabel()
        val showStreamLabel = streamLabel.isNotEmpty() &&
            !streamLabel.equals(title.normalizedLabel(), ignoreCase = true) &&
            !streamLabel.equals(video.headerName.normalizedLabel(), ignoreCase = true) &&
            !streamLabel.equals(video.name?.normalizedLabel(), ignoreCase = true)

        val caption = buildString {
            append(title)
            if (showStreamLabel) {
                append("\n")
                append(streamLabel)
            }
            append("\n\nStream/Download Link: ")
            append(link.url)
        }

        val posterUrl = video.parentPoster ?: video.poster
        val imageUri = posterUrl?.let { url ->
            runCatching {
                cleanupOldShareFiles(context)
                val bitmap = context.getImageBitmapFromUrl(
                    url,
                    video.parentPosterHeaders,
                    1024
                ) ?: return@runCatching null
                val file = File(
                    context.cacheDir,
                    "$SHARE_FILE_PREFIX${System.currentTimeMillis()}.jpg"
                )
                file.outputStream().use { output ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 90, output)
                }
                FileProvider.getUriForFile(
                    context,
                    context.applicationContext.packageName + ".provider",
                    file
                )
            }.onFailure { logError(it) }.getOrNull()
        }

        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            putExtra(Intent.EXTRA_SUBJECT, title)
            putExtra(
                Intent.EXTRA_TEXT,
                if (imageUri == null && posterUrl != null) {
                    "Thumbnail: $posterUrl\n\n$caption"
                } else {
                    caption
                }
            )

            if (imageUri != null) {
                type = "image/*"
                putExtra(Intent.EXTRA_STREAM, imageUri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } else {
                type = "text/plain"
            }
        }

        launch(Intent.createChooser(sendIntent, context.getString(R.string.share_stream_source)))
    }

    private fun String.normalizedLabel(): String =
        trim().replace(Regex("\\s+"), " ")

    private fun cleanupOldShareFiles(context: Context) {
        val cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1)
        context.cacheDir.listFiles()
            ?.filter { it.name.startsWith(SHARE_FILE_PREFIX) && it.lastModified() < cutoff }
            ?.forEach { it.delete() }
    }

    private companion object {
        const val SHARE_FILE_PREFIX = "share_poster_"
    }
}
