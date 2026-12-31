package com.autolyrics.karaoke

import com.autolyrics.lyrics.MetadataCleaner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

/**
 * Optional YouTube search & audio download helper backed by NewPipeExtractor v0.27.1.
 */
object YouTubeHelper {

    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:128.0) Gecko/20100101 Firefox/128.0"

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    @Volatile
    private var initialized = false

    @Synchronized
    private fun ensureInit() {
        if (initialized) return
        NewPipe.init(OkHttpDownloader(httpClient))
        initialized = true
    }

    suspend fun search(query: String): List<YouTubeSearchResult> = withContext(Dispatchers.IO) {
        ensureInit()
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return@withContext emptyList()

        val extractor = ServiceList.YouTube.getSearchExtractor(trimmed)
        extractor.fetchPage()

        extractor.initialPage.items
            .filterIsInstance<StreamInfoItem>()
            .filter { it.duration > 0L }
            .take(15)
            .map { item ->
                val thumb = item.thumbnails.firstOrNull()?.url
                YouTubeSearchResult(
                    url = item.url,
                    title = item.name ?: "Untitled",
                    artist = cleanUploaderName(item.uploaderName ?: ""),
                    durationSec = item.duration,
                    thumbnailUrl = thumb
                )
            }
    }

    suspend fun downloadAudio(
        url: String,
        outputDir: File,
        fileBaseName: String,
        onProgress: (Int) -> Unit = {}
    ): DownloadedAudio = withContext(Dispatchers.IO) {
        ensureInit()
        outputDir.mkdirs()

        val extractor = ServiceList.YouTube.getStreamExtractor(url)
        extractor.fetchPage()

        val candidates = extractor.audioStreams.filter { it.isUrl && !it.content.isNullOrBlank() }
        if (candidates.isEmpty()) {
            throw IllegalStateException("No downloadable audio streams found for this video")
        }

        // Prefer M4A (AAC) for universal Android MediaCodec decoding; fallback to highest bitrate.
        val chosen = candidates
            .filter { it.format == MediaFormat.M4A }
            .maxByOrNull { it.averageBitrate }
            ?: candidates
                .filter { it.format == MediaFormat.WEBMA_OPUS || it.format == MediaFormat.WEBMA }
                .maxByOrNull { it.averageBitrate }
            ?: candidates.maxByOrNull { it.averageBitrate }
            ?: candidates.first()

        val ext = chosen.format?.suffix?.takeIf { it.isNotBlank() } ?: "m4a"
        val outFile = File(outputDir, "$fileBaseName.$ext")

        val req = okhttp3.Request.Builder()
            .url(chosen.content)
            .header("User-Agent", USER_AGENT)
            .get()
            .build()

        var completed = false
        try {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IllegalStateException("Download failed (HTTP ${resp.code})")
                }
                val body = resp.body ?: throw IllegalStateException("Empty download response")
                val totalBytes = body.contentLength()
                var bytesReadTotal = 0L
                var lastPct = -1
                val buffer = ByteArray(16 * 1024)

                body.byteStream().use { input ->
                    FileOutputStream(outFile).use { output ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            bytesReadTotal += read
                            if (totalBytes > 0L) {
                                val pct = ((bytesReadTotal * 100L) / totalBytes)
                                    .toInt()
                                    .coerceIn(0, 100)
                                if (pct != lastPct) {
                                    lastPct = pct
                                    onProgress(pct)
                                }
                            }
                        }
                    }
                }
            }
            onProgress(100)
            completed = true
        } finally {
            if (!completed && outFile.exists()) {
                outFile.delete()
            }
        }

        val rawTitle = extractor.name ?: "YouTube Track"
        val rawUploader = extractor.uploaderName ?: ""
        val (title, artist) = parseTitleAndArtist(rawTitle, rawUploader)
        val durationMs = (extractor.length.coerceAtLeast(0L)) * 1000L

        DownloadedAudio(
            file = outFile,
            title = title,
            artist = artist,
            durationMs = durationMs
        )
    }

    private fun parseTitleAndArtist(rawTitle: String, rawUploader: String): Pair<String, String> {
        val parts = rawTitle.split(" - ", limit = 2)
        return if (parts.size == 2) {
            MetadataCleaner.cleanTitle(parts[1].trim()) to
                MetadataCleaner.cleanArtist(parts[0].trim())
        } else {
            MetadataCleaner.cleanTitle(rawTitle.trim()) to
                MetadataCleaner.cleanArtist(cleanUploaderName(rawUploader))
        }
    }

    private fun cleanUploaderName(name: String): String {
        return name
            .replace(Regex("\\s*-\\s*Topic$", RegexOption.IGNORE_CASE), "")
            .replace(Regex("VEVO$", RegexOption.IGNORE_CASE), "")
            .trim()
    }

    private class OkHttpDownloader(private val client: OkHttpClient) : Downloader() {
        override fun execute(request: Request): Response {
            val httpMethod = request.httpMethod()
            val url = request.url()
            val headers = request.headers()
            val dataToSend = request.dataToSend()

            // OkHttp forbids non-null request bodies on GET and HEAD requests.
            val body = if (httpMethod.equals("GET", ignoreCase = true) ||
                httpMethod.equals("HEAD", ignoreCase = true)
            ) {
                null
            } else {
                (dataToSend ?: ByteArray(0)).toRequestBody(null)
            }

            val builder = okhttp3.Request.Builder()
                .url(url)
                .method(httpMethod, body)
                .header("User-Agent", USER_AGENT)

            headers?.forEach { (name, values) ->
                builder.removeHeader(name)
                values?.forEach { value ->
                    builder.addHeader(name, value)
                }
            }

            client.newCall(builder.build()).execute().use { okResp ->
                val respBody = okResp.body?.string() ?: ""
                return Response(
                    okResp.code,
                    okResp.message,
                    okResp.headers.toMultimap(),
                    respBody,
                    okResp.request.url.toString()
                )
            }
        }
    }
}
