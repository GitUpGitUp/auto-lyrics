package com.autolyrics.karaoke

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.io.File
import java.io.FileOutputStream

/**
 * Persists locally created karaoke tracks under `filesDir/karaoke/`.
 */
object KaraokeLibrary {

    private val gson = Gson()
    private val listType = object : TypeToken<List<KaraokeTrack>>() {}.type

    fun getBaseDir(context: Context): File = File(context.filesDir, "karaoke").apply { mkdirs() }
    fun getOriginalsDir(context: Context): File = File(getBaseDir(context), "originals").apply { mkdirs() }
    fun getProcessedDir(context: Context): File = File(getBaseDir(context), "processed").apply { mkdirs() }
    private fun getIndexFile(context: Context): File = File(getBaseDir(context), "tracks.json")

    @Synchronized
    fun getTracks(context: Context): List<KaraokeTrack> {
        val file = getIndexFile(context)
        if (!file.exists()) return emptyList()
        return try {
            val json = file.readText()
            val parsed: List<KaraokeTrack>? = gson.fromJson(json, listType)
            parsed?.filter {
                File(it.karaokePath).exists() || File(it.originalPath).exists()
            }?.sortedByDescending { it.createdAt } ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    @Synchronized
    fun addTrack(context: Context, track: KaraokeTrack) {
        val updated = getTracks(context).toMutableList()
        updated.removeAll { it.id == track.id }
        updated.add(0, track)
        save(context, updated)
    }

    @Synchronized
    fun updateTrackMeta(context: Context, id: String, title: String, artist: String): KaraokeTrack? {
        val updated = getTracks(context).toMutableList()
        val idx = updated.indexOfFirst { it.id == id }
        if (idx < 0) return null
        val newTrack = updated[idx].copy(title = title.trim(), artist = artist.trim())
        updated[idx] = newTrack
        save(context, updated)
        return newTrack
    }

    @Synchronized
    fun deleteTrack(context: Context, id: String) {
        val updated = getTracks(context).toMutableList()
        val target = updated.firstOrNull { it.id == id } ?: return
        try { File(target.originalPath).delete() } catch (_: Exception) { }
        try { File(target.karaokePath).delete() } catch (_: Exception) { }
        updated.removeAll { it.id == id }
        save(context, updated)
    }

    fun getDisplayName(context: Context, uri: Uri): String {
        try {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null, null, null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val name = cursor.getString(idx)
                        if (!name.isNullOrBlank()) return name
                    }
                }
            }
        } catch (_: Exception) { }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "audio_track.mp3"
    }

    fun copyUriToOriginal(context: Context, uri: Uri, id: String): File {
        val displayName = getDisplayName(context, uri)
        val ext = displayName.substringAfterLast('.', missingDelimiterValue = "")
            .lowercase()
            .takeIf { it.matches(Regex("[a-z0-9]{2,5}")) } ?: "mp3"
        val destFile = File(getOriginalsDir(context), "$id.$ext")
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("Unable to open selected audio file")
        input.use { ins ->
            FileOutputStream(destFile).use { outs ->
                ins.copyTo(outs, bufferSize = 16 * 1024)
            }
        }
        return destFile
    }

    private fun save(context: Context, tracks: List<KaraokeTrack>) {
        val file = getIndexFile(context)
        file.writeText(gson.toJson(tracks))
    }
}
