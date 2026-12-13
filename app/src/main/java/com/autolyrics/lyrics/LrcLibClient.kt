package com.autolyrics.lyrics

import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import com.google.gson.reflect.TypeToken
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

object LrcLibClient {

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private val gson = Gson()
    private const val BASE_URL = "https://lrclib.net/api"
    private const val USER_AGENT = "AutoLyrics v1.0 (https://github.com/user/auto-lyrics)"

    data class LrcLibResponse(
        @SerializedName("id") val id: Int?,
        @SerializedName("trackName") val trackName: String?,
        @SerializedName("artistName") val artistName: String?,
        @SerializedName("albumName") val albumName: String?,
        @SerializedName("duration") val duration: Int?,
        @SerializedName("instrumental") val instrumental: Boolean?,
        @SerializedName("plainLyrics") val plainLyrics: String?,
        @SerializedName("syncedLyrics") val syncedLyrics: String?
    )

    fun getLyrics(
        trackName: String,
        artistName: String,
        albumName: String,
        durationSec: Int
    ): LrcLibResponse? {
        // Priority 1: exact match (with album when we have one)
        val exact = if (durationSec > 0 && albumName.isNotBlank()) {
            getExact(trackName, artistName, albumName, durationSec)
        } else null
        if (exact?.syncedLyrics != null) return exact

        // Priority 2: search for synced lyrics, closest duration wins
        val searchResults = searchAll(trackName, artistName)
        pickBest(searchResults, durationSec, synced = true)?.let { return it }

        // Priority 3: exact match without album for synced lyrics
        val exactNoAlbum = if (durationSec > 0) getExact(trackName, artistName, "", durationSec) else null
        if (exactNoAlbum?.syncedLyrics != null) return exactNoAlbum

        // Priority 4: plain lyrics from exact match, then from search
        if (exact?.plainLyrics != null) return exact
        if (exactNoAlbum?.plainLyrics != null) return exactNoAlbum
        return pickBest(searchResults, durationSec, synced = false)
    }

    /**
     * Free-text search (LRCLIB's `q` parameter), used as a last resort when the
     * title/artist split from the player doesn't line up with LRCLIB's records.
     */
    fun searchFreeText(query: String, durationSec: Int): LrcLibResponse? {
        val url = "$BASE_URL/search".toHttpUrl().newBuilder()
            .addQueryParameter("q", query)
            .build()
        val results = runSearch(url.toString())
        // Free text is loose, so only accept it when the duration confirms the match.
        if (durationSec <= 0) return null
        return pickBest(results, durationSec, synced = true)
            ?: pickBest(results, durationSec, synced = false)
    }

    private fun pickBest(results: List<LrcLibResponse>, durationSec: Int, synced: Boolean): LrcLibResponse? {
        val candidates = results.filter {
            it.instrumental != true &&
                (if (synced) it.syncedLyrics != null else it.plainLyrics != null) &&
                withinDuration(it, durationSec)
        }
        if (durationSec <= 0) return candidates.firstOrNull()
        return candidates.minByOrNull { r ->
            r.duration?.let { kotlin.math.abs(it - durationSec) } ?: Int.MAX_VALUE
        }
    }

    private fun withinDuration(result: LrcLibResponse, durationSec: Int): Boolean {
        if (durationSec <= 0 || result.duration == null) return true
        return kotlin.math.abs(result.duration - durationSec) <= 10
    }

    private fun getExact(
        trackName: String,
        artistName: String,
        albumName: String,
        durationSec: Int
    ): LrcLibResponse? {
        val urlBuilder = "$BASE_URL/get".toHttpUrl().newBuilder()
            .addQueryParameter("track_name", trackName)
            .addQueryParameter("artist_name", artistName)
            .addQueryParameter("album_name", albumName)
            .addQueryParameter("duration", durationSec.toString())

        val request = Request.Builder()
            .url(urlBuilder.build())
            .header("User-Agent", USER_AGENT)
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    gson.fromJson(response.body?.string(), LrcLibResponse::class.java)
                } else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun searchAll(trackName: String, artistName: String): List<LrcLibResponse> {
        val urlBuilder = "$BASE_URL/search".toHttpUrl().newBuilder()
            .addQueryParameter("track_name", trackName)

        if (artistName.isNotBlank()) {
            urlBuilder.addQueryParameter("artist_name", artistName)
        }

        return runSearch(urlBuilder.build().toString())
    }

    private fun runSearch(url: String): List<LrcLibResponse> {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    val type = object : TypeToken<List<LrcLibResponse>>() {}.type
                    gson.fromJson(response.body?.string(), type) ?: emptyList()
                } else emptyList()
            }
        } catch (_: Exception) {
            emptyList()
        }
    }
}
