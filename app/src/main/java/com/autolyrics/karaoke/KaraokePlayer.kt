package com.autolyrics.karaoke

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import com.autolyrics.media.MediaTracker
import com.autolyrics.model.TrackInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

data class KaraokePlayerState(
    val track: KaraokeTrack? = null,
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val useKaraokeAudio: Boolean = true,
    val isActive: Boolean = false
)

/**
 * Singleton local audio player for Karaoke Studio.
 * Supports seamless switching between the vocal-removed WAV and original audio
 * at the same playback position while syncing lyrics via [MediaTracker].
 */
object KaraokePlayer {

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val _state = MutableStateFlow(KaraokePlayerState())
    val state: StateFlow<KaraokePlayerState> = _state.asStateFlow()

    private var mediaPlayer: MediaPlayer? = null
    private var audioManager: AudioManager? = null
    private var focusRequest: AudioFocusRequest? = null
    private var appContext: Context? = null
    private var pollJob: Job? = null

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> pause()
        }
    }

    fun loadAndPlay(context: Context, track: KaraokeTrack, useKaraoke: Boolean = true) {
        val ctx = context.applicationContext
        appContext = ctx
        ensureAudioManager(ctx)

        val targetPath = resolveAudioPath(track, useKaraoke) ?: return
        val actualUseKaraoke = useKaraoke && targetPath == track.karaokePath

        releasePlayerOnly()

        _state.value = KaraokePlayerState(
            track = track,
            isPlaying = false,
            positionMs = 0L,
            durationMs = track.durationMs,
            useKaraokeAudio = actualUseKaraoke,
            isActive = true
        )

        MediaTracker.getInstance(ctx).startLocalTrack(
            track = TrackInfo(
                title = track.title,
                artist = track.artist,
                album = "Karaoke Studio",
                durationMs = track.durationMs
            ),
            positionMs = 0L,
            isPlaying = false
        )

        preparePlayer(ctx, targetPath, seekToMs = 0L, autoStart = true)
    }

    fun toggleVocalMode(context: Context) {
        val current = _state.value
        val track = current.track ?: return
        val wantKaraoke = !current.useKaraokeAudio
        val targetPath = resolveAudioPath(track, wantKaraoke) ?: return
        if (wantKaraoke && targetPath != track.karaokePath) return

        val ctx = context.applicationContext
        appContext = ctx
        val posMs = (mediaPlayer?.currentPosition?.toLong() ?: current.positionMs).coerceAtLeast(0L)
        val wasPlaying = current.isPlaying

        releasePlayerOnly()
        _state.value = current.copy(useKaraokeAudio = wantKaraoke, positionMs = posMs)
        preparePlayer(ctx, targetPath, seekToMs = posMs, autoStart = wasPlaying)
    }

    fun togglePlayPause() {
        if (_state.value.isPlaying) pause() else play()
    }

    fun play() {
        val mp = mediaPlayer ?: return
        val ctx = appContext
        if (ctx != null) {
            requestFocus(ctx)
        }
        try {
            mp.start()
            val pos = mp.currentPosition.toLong().coerceAtLeast(0L)
            _state.value = _state.value.copy(isPlaying = true, positionMs = pos)
            ctx?.let { MediaTracker.getInstance(it).updateLocalPlayback(pos, true) }
            startPolling()
        } catch (_: Exception) { }
    }

    fun pause() {
        val mp = mediaPlayer ?: return
        try {
            if (mp.isPlaying) mp.pause()
            val pos = mp.currentPosition.toLong().coerceAtLeast(0L)
            _state.value = _state.value.copy(isPlaying = false, positionMs = pos)
            appContext?.let { MediaTracker.getInstance(it).updateLocalPlayback(pos, false) }
            stopPolling()
        } catch (_: Exception) { }
    }

    fun seekTo(positionMs: Long) {
        val mp = mediaPlayer ?: return
        val clamped = positionMs.coerceIn(0L, _state.value.durationMs.coerceAtLeast(0L))
        try {
            mp.seekTo(clamped.toInt())
            _state.value = _state.value.copy(positionMs = clamped)
            appContext?.let {
                MediaTracker.getInstance(it).updateLocalPlayback(clamped, _state.value.isPlaying)
            }
        } catch (_: Exception) { }
    }

    fun updateTrackMetadata(context: Context, id: String, title: String, artist: String) {
        val cur = _state.value
        val track = cur.track ?: return
        if (track.id != id) return
        val updated = track.copy(title = title.trim(), artist = artist.trim())
        _state.value = cur.copy(track = updated)
        MediaTracker.getInstance(context.applicationContext).updateLocalTrackMetadata(
            TrackInfo(
                title = updated.title,
                artist = updated.artist,
                album = "Karaoke Studio",
                durationMs = cur.durationMs
            )
        )
    }

    fun stop(context: Context) {
        stopPolling()
        releasePlayerOnly()
        abandonFocus()
        _state.value = KaraokePlayerState()
        MediaTracker.getInstance(context.applicationContext).stopLocalTrack()
    }

    private fun resolveAudioPath(track: KaraokeTrack, useKaraoke: Boolean): String? {
        val preferred = if (useKaraoke) track.karaokePath else track.originalPath
        val fallback = if (useKaraoke) track.originalPath else track.karaokePath
        return when {
            File(preferred).exists() -> preferred
            File(fallback).exists() -> fallback
            else -> null
        }
    }

    private fun preparePlayer(
        ctx: Context,
        path: String,
        seekToMs: Long,
        autoStart: Boolean
    ) {
        try {
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                setDataSource(path)
                setOnPreparedListener { player ->
                    val dur = player.duration.toLong().coerceAtLeast(0L)
                    if (seekToMs > 0L) {
                        player.seekTo(seekToMs.coerceAtMost(dur).toInt())
                    }
                    _state.value = _state.value.copy(durationMs = dur, positionMs = seekToMs)
                    if (autoStart) {
                        requestFocus(ctx)
                        player.start()
                        _state.value = _state.value.copy(isPlaying = true)
                        MediaTracker.getInstance(ctx).updateLocalPlayback(seekToMs, true)
                        startPolling()
                    } else {
                        MediaTracker.getInstance(ctx).updateLocalPlayback(seekToMs, false)
                    }
                }
                setOnCompletionListener { player ->
                    val dur = player.duration.toLong().coerceAtLeast(_state.value.durationMs)
                    stopPolling()
                    _state.value = _state.value.copy(isPlaying = false, positionMs = dur)
                    MediaTracker.getInstance(ctx).updateLocalPlayback(dur, false)
                }
                setOnErrorListener { _, _, _ ->
                    stopPolling()
                    _state.value = _state.value.copy(isPlaying = false)
                    true
                }
                prepareAsync()
            }
            mediaPlayer = mp
        } catch (_: Exception) {
            _state.value = _state.value.copy(isPlaying = false)
        }
    }

    private fun startPolling() {
        pollJob?.cancel()
        pollJob = scope.launch {
            while (isActive) {
                val mp = mediaPlayer
                if (mp != null && _state.value.isPlaying) {
                    val pos = try {
                        mp.currentPosition.toLong().coerceAtLeast(0L)
                    } catch (_: Exception) {
                        _state.value.positionMs
                    }
                    _state.value = _state.value.copy(positionMs = pos)
                    appContext?.let {
                        MediaTracker.getInstance(it).updateLocalPlayback(pos, true)
                    }
                }
                delay(100L)
            }
        }
    }

    private fun stopPolling() {
        pollJob?.cancel()
        pollJob = null
    }

    private fun releasePlayerOnly() {
        stopPolling()
        try {
            mediaPlayer?.stop()
        } catch (_: Exception) { }
        try {
            mediaPlayer?.release()
        } catch (_: Exception) { }
        mediaPlayer = null
    }

    private fun ensureAudioManager(ctx: Context) {
        if (audioManager == null) {
            audioManager = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        }
    }

    private fun requestFocus(ctx: Context) {
        ensureAudioManager(ctx)
        val req = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setOnAudioFocusChangeListener(focusListener)
            .build()
            .also { focusRequest = it }
        audioManager?.requestAudioFocus(req)
    }

    private fun abandonFocus() {
        focusRequest?.let { req ->
            audioManager?.abandonAudioFocusRequest(req)
        }
    }
}
