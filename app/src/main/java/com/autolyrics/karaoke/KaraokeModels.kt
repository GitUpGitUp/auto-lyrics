package com.autolyrics.karaoke

import java.io.File

data class KaraokeTrack(
    val id: String,
    val title: String,
    val artist: String,
    val originalPath: String,
    val karaokePath: String,
    val durationMs: Long,
    val strength: Float,
    val createdAt: Long,
    val source: String
)

data class YouTubeSearchResult(
    val url: String,
    val title: String,
    val artist: String,
    val durationSec: Long,
    val thumbnailUrl: String?
)

data class DownloadedAudio(
    val file: File,
    val title: String,
    val artist: String,
    val durationMs: Long
)
