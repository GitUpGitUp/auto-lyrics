package com.autolyrics.karaoke

import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.autolyrics.PerformanceActivity
import com.autolyrics.R
import com.autolyrics.media.MediaTracker
import com.autolyrics.model.LyricsStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

class KaraokeActivity : AppCompatActivity() {

    private lateinit var cardPlayer: LinearLayout
    private lateinit var tvKpTitle: TextView
    private lateinit var tvKpArtist: TextView
    private lateinit var tvKpLyric: TextView
    private lateinit var seekKpProgress: SeekBar
    private lateinit var tvKpTime: TextView
    private lateinit var tvKpDuration: TextView
    private lateinit var btnKpPlayPause: Button
    private lateinit var btnKpStop: Button
    private lateinit var btnKpToggleMode: Button
    private lateinit var btnKpEdit: Button

    private enum class Engine { AI_FAST, AI_HQ, DSP }

    private lateinit var btnEngineAiFast: Button
    private lateinit var btnEngineAiHq: Button
    private lateinit var btnEngineDsp: Button
    private lateinit var tvAiModelStatus: TextView
    private lateinit var tvStrengthVal: TextView
    private lateinit var seekStrength: SeekBar
    private lateinit var btnPickAudio: Button
    private lateinit var layoutProgress: LinearLayout
    private lateinit var tvProcessStatus: TextView
    private lateinit var progressKaraoke: ProgressBar
    private lateinit var btnProcessCancel: Button

    private lateinit var layoutYtHeader: LinearLayout
    private lateinit var tvYtArrow: TextView
    private lateinit var layoutYtBody: LinearLayout
    private lateinit var etYtQuery: EditText
    private lateinit var btnYtSearch: Button
    private lateinit var tvYtStatus: TextView
    private lateinit var layoutYtResults: LinearLayout

    private lateinit var tvLibraryEmpty: TextView
    private lateinit var layoutLibraryList: LinearLayout

    private var userSeeking = false
    private var strengthPercent = 100
    private var selectedEngine = Engine.AI_FAST
    private var processJob: Job? = null
    private var ytSearchJob: Job? = null

    private val pickAudioLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) {
                startLocalFileConversion(uri)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_karaoke)

        bindViews()
        setupListeners()
        updateEngineUi()
        refreshLibraryUi()
        observeState()
    }

    private fun bindViews() {
        cardPlayer = findViewById(R.id.card_karaoke_player)
        tvKpTitle = findViewById(R.id.tv_kp_title)
        tvKpArtist = findViewById(R.id.tv_kp_artist)
        tvKpLyric = findViewById(R.id.tv_kp_lyric)
        seekKpProgress = findViewById(R.id.seek_kp_progress)
        tvKpTime = findViewById(R.id.tv_kp_time)
        tvKpDuration = findViewById(R.id.tv_kp_duration)
        btnKpPlayPause = findViewById(R.id.btn_kp_play_pause)
        btnKpStop = findViewById(R.id.btn_kp_stop)
        btnKpToggleMode = findViewById(R.id.btn_kp_toggle_mode)
        btnKpEdit = findViewById(R.id.btn_kp_edit)

        btnEngineAiFast = findViewById(R.id.btn_engine_ai_fast)
        btnEngineAiHq = findViewById(R.id.btn_engine_ai_hq)
        btnEngineDsp = findViewById(R.id.btn_engine_dsp)
        tvAiModelStatus = findViewById(R.id.tv_ai_model_status)
        tvStrengthVal = findViewById(R.id.tv_strength_val)
        seekStrength = findViewById(R.id.seek_strength)
        btnPickAudio = findViewById(R.id.btn_pick_audio)
        layoutProgress = findViewById(R.id.layout_process_progress)
        tvProcessStatus = findViewById(R.id.tv_process_status)
        progressKaraoke = findViewById(R.id.progress_karaoke)
        btnProcessCancel = findViewById(R.id.btn_process_cancel)

        layoutYtHeader = findViewById(R.id.layout_yt_header)
        tvYtArrow = findViewById(R.id.tv_yt_arrow)
        layoutYtBody = findViewById(R.id.layout_yt_body)
        etYtQuery = findViewById(R.id.et_yt_query)
        btnYtSearch = findViewById(R.id.btn_yt_search)
        tvYtStatus = findViewById(R.id.tv_yt_status)
        layoutYtResults = findViewById(R.id.layout_yt_results)

        tvLibraryEmpty = findViewById(R.id.tv_library_empty)
        layoutLibraryList = findViewById(R.id.layout_library_list)
    }

    private fun setupListeners() {
        findViewById<Button>(R.id.btn_karaoke_back).setOnClickListener { finish() }
        findViewById<Button>(R.id.btn_karaoke_perf).setOnClickListener {
            startActivity(Intent(this, PerformanceActivity::class.java))
        }

        btnEngineAiFast.setOnClickListener {
            selectedEngine = Engine.AI_FAST
            updateEngineUi()
        }
        btnEngineAiHq.setOnClickListener {
            selectedEngine = Engine.AI_HQ
            updateEngineUi()
        }
        btnEngineDsp.setOnClickListener {
            selectedEngine = Engine.DSP
            updateEngineUi()
        }

        seekStrength.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                strengthPercent = 40 + progress
                tvStrengthVal.text = "${strengthPercent}%"
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        btnPickAudio.setOnClickListener {
            if (processJob?.isActive == true) {
                Toast.makeText(this, "Wait for current conversion to finish", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            pickAudioLauncher.launch(arrayOf("audio/*"))
        }

        btnProcessCancel.setOnClickListener {
            processJob?.cancel()
        }

        btnKpPlayPause.setOnClickListener { KaraokePlayer.togglePlayPause() }
        btnKpStop.setOnClickListener { KaraokePlayer.stop(this) }
        btnKpToggleMode.setOnClickListener { KaraokePlayer.toggleVocalMode(this) }
        btnKpEdit.setOnClickListener {
            KaraokePlayer.state.value.track?.let { showEditMetadataDialog(it) }
        }

        seekKpProgress.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    tvKpTime.text = formatTime(progress.toLong())
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                userSeeking = true
            }
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                userSeeking = false
                seekBar?.let { KaraokePlayer.seekTo(it.progress.toLong()) }
            }
        })

        layoutYtHeader.setOnClickListener {
            val showing = layoutYtBody.visibility == View.VISIBLE
            layoutYtBody.visibility = if (showing) View.GONE else View.VISIBLE
            tvYtArrow.text = if (showing) "▸" else "▾"
        }

        btnYtSearch.setOnClickListener { runYouTubeSearch() }
        etYtQuery.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                runYouTubeSearch()
                true
            } else {
                false
            }
        }
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    KaraokePlayer.state.collect { pState ->
                        val track = pState.track
                        if (!pState.isActive || track == null) {
                            cardPlayer.visibility = View.GONE
                            return@collect
                        }

                        cardPlayer.visibility = View.VISIBLE
                        tvKpTitle.text = track.title
                        tvKpArtist.text = track.artist.ifBlank { "Unknown Artist" }
                        btnKpPlayPause.text = if (pState.isPlaying) "⏸ Pause" else "▶ Play"
                        btnKpToggleMode.text = if (pState.useKaraokeAudio) {
                            "🎤 Karaoke (No Vocals)"
                        } else {
                            "🎵 Original"
                        }
                        btnKpToggleMode.setTextColor(
                            if (pState.useKaraokeAudio) Color.parseColor("#FFD54F")
                            else Color.parseColor("#CCCCDD")
                        )

                        val dur = pState.durationMs.coerceAtLeast(0L)
                        seekKpProgress.max = dur.toInt().coerceAtLeast(1)
                        tvKpDuration.text = formatTime(dur)
                        if (!userSeeking) {
                            seekKpProgress.progress = pState.positionMs.coerceIn(0L, dur).toInt()
                            tvKpTime.text = formatTime(pState.positionMs)
                        }
                    }
                }

                launch {
                    MediaTracker.getInstance(this@KaraokeActivity).state.collect { lState ->
                        if (!KaraokePlayer.state.value.isActive) return@collect
                        tvKpLyric.text = when (lState.status) {
                            LyricsStatus.LOADING -> "Loading lyrics…"
                            LyricsStatus.NOT_FOUND -> "No lyrics found (try Edit Info)"
                            LyricsStatus.ERROR -> "Error loading lyrics"
                            LyricsStatus.FOUND -> {
                                lState.lines.getOrNull(lState.currentIndex)?.text?.ifBlank { "♪" }
                                    ?: "♪"
                            }
                            LyricsStatus.PLAIN_ONLY -> "No karaoke available (plain lyrics only)"
                            else -> "♪"
                        }
                    }
                }
            }
        }
    }

    private fun startLocalFileConversion(uri: Uri) {
        val strength = strengthPercent / 100f
        val id = UUID.randomUUID().toString()
        val displayName = KaraokeLibrary.getDisplayName(this, uri)

        showProgress("Copying audio file…", 0)
        btnPickAudio.isEnabled = false

        processJob = lifecycleScope.launch {
            var copiedFile: File? = null
            val outWav = File(KaraokeLibrary.getProcessedDir(this@KaraokeActivity), "$id.wav")
            try {
                copiedFile = withContext(Dispatchers.IO) {
                    KaraokeLibrary.copyUriToOriginal(this@KaraokeActivity, uri, id)
                }

                val (title, artist) = withContext(Dispatchers.IO) {
                    VocalRemover.extractTrackMetadata(copiedFile, displayName)
                }

                val result = runSelectedEngine(copiedFile, outWav, title, strength)

                val track = KaraokeTrack(
                    id = id,
                    title = title,
                    artist = artist,
                    originalPath = copiedFile.absolutePath,
                    karaokePath = result.outputFile.absolutePath,
                    durationMs = result.durationMs,
                    strength = strength,
                    createdAt = System.currentTimeMillis(),
                    source = "local"
                )
                KaraokeLibrary.addTrack(this@KaraokeActivity, track)
                refreshLibraryUi()
                KaraokePlayer.loadAndPlay(this@KaraokeActivity, track, useKaraoke = true)

                val msg = if (result.wasMono) {
                    "Created (mono file — lighter vocal attenuation applied)"
                } else {
                    "Karaoke track ready!"
                }
                Toast.makeText(this@KaraokeActivity, msg, Toast.LENGTH_LONG).show()
            } catch (_: CancellationException) {
                copiedFile?.delete()
                outWav.delete()
                Toast.makeText(this@KaraokeActivity, "Conversion cancelled", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                copiedFile?.delete()
                outWav.delete()
                Toast.makeText(
                    this@KaraokeActivity,
                    "Failed: ${e.message ?: "Unknown error"}",
                    Toast.LENGTH_LONG
                ).show()
            } finally {
                hideProgress()
                btnPickAudio.isEnabled = true
            }
        }
    }

    private fun runYouTubeSearch() {
        val query = etYtQuery.text.toString().trim()
        if (query.isEmpty()) return

        ytSearchJob?.cancel()
        layoutYtResults.removeAllViews()
        tvYtStatus.text = "Searching YouTube…"
        tvYtStatus.visibility = View.VISIBLE
        btnYtSearch.isEnabled = false

        ytSearchJob = lifecycleScope.launch {
            try {
                val results = YouTubeHelper.search(query)
                if (results.isEmpty()) {
                    tvYtStatus.text = "No results found."
                } else {
                    tvYtStatus.visibility = View.GONE
                    renderYouTubeResults(results.take(10))
                }
            } catch (_: CancellationException) {
                tvYtStatus.visibility = View.GONE
            } catch (e: Exception) {
                tvYtStatus.text = "Search failed: ${e.message ?: "Check connection"}"
            } finally {
                btnYtSearch.isEnabled = true
            }
        }
    }

    private fun renderYouTubeResults(results: List<YouTubeSearchResult>) {
        layoutYtResults.removeAllViews()
        val pad = dp(8)
        results.forEach { item ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, pad, 0, pad)
            }

            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            textCol.addView(TextView(this).apply {
                text = item.title
                setTextColor(Color.parseColor("#E0E0FF"))
                textSize = 13f
                maxLines = 2
            })

            textCol.addView(TextView(this).apply {
                text = "${item.artist}  ·  ${formatTime(item.durationSec * 1000L)}"
                setTextColor(Color.parseColor("#8888AA"))
                textSize = 11f
                maxLines = 1
            })

            val dlBtn = Button(this).apply {
                text = "Download"
                textSize = 11f
                isAllCaps = false
                setTextColor(Color.parseColor("#FFD54F"))
                backgroundTintList = android.content.res.ColorStateList.valueOf(
                    Color.parseColor("#2A2A3E")
                )
                setOnClickListener { startYouTubeDownloadAndConvert(item) }
            }

            row.addView(textCol)
            row.addView(dlBtn)
            layoutYtResults.addView(row)
        }
    }

    private fun startYouTubeDownloadAndConvert(item: YouTubeSearchResult) {
        if (processJob?.isActive == true) {
            Toast.makeText(this, "Wait for current job to finish", Toast.LENGTH_SHORT).show()
            return
        }

        val strength = strengthPercent / 100f
        val id = UUID.randomUUID().toString()
        val originalsDir = KaraokeLibrary.getOriginalsDir(this)
        val outWav = File(KaraokeLibrary.getProcessedDir(this), "$id.wav")

        showProgress("Downloading audio from YouTube…", 0)
        btnPickAudio.isEnabled = false

        processJob = lifecycleScope.launch {
            var downloadedFile: File? = null
            try {
                val ytEta = ProgressEtaTracker()
                val dl = YouTubeHelper.downloadAudio(
                    url = item.url,
                    outputDir = originalsDir,
                    fileBaseName = id
                ) { pct ->
                    val eta = ytEta.formatSuffix(pct)
                    runOnUiThread {
                        updateProgress("Downloading: ${item.title} ($pct%$eta)", pct)
                    }
                }
                downloadedFile = dl.file

                val result = runSelectedEngine(dl.file, outWav, dl.title, strength)

                val track = KaraokeTrack(
                    id = id,
                    title = dl.title,
                    artist = dl.artist,
                    originalPath = dl.file.absolutePath,
                    karaokePath = result.outputFile.absolutePath,
                    durationMs = result.durationMs,
                    strength = strength,
                    createdAt = System.currentTimeMillis(),
                    source = "youtube"
                )
                KaraokeLibrary.addTrack(this@KaraokeActivity, track)
                refreshLibraryUi()
                KaraokePlayer.loadAndPlay(this@KaraokeActivity, track, useKaraoke = true)

                val msg = if (result.wasMono) {
                    "Downloaded & processed (mono source)"
                } else {
                    "Downloaded & ready to sing!"
                }
                Toast.makeText(this@KaraokeActivity, msg, Toast.LENGTH_LONG).show()
            } catch (_: CancellationException) {
                downloadedFile?.delete()
                outWav.delete()
                Toast.makeText(this@KaraokeActivity, "Cancelled", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                downloadedFile?.delete()
                outWav.delete()
                Toast.makeText(
                    this@KaraokeActivity,
                    "YouTube error: ${e.message ?: "Unable to download"}",
                    Toast.LENGTH_LONG
                ).show()
            } finally {
                hideProgress()
                btnPickAudio.isEnabled = true
            }
        }
    }

    private fun refreshLibraryUi() {
        val tracks = KaraokeLibrary.getTracks(this)
        layoutLibraryList.removeAllViews()
        tvLibraryEmpty.visibility = if (tracks.isEmpty()) View.VISIBLE else View.GONE

        val pad = dp(8)
        tracks.forEach { track ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, pad, 0, pad)
            }

            val info = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            info.addView(TextView(this).apply {
                text = track.title
                setTextColor(Color.parseColor("#E0E0FF"))
                textSize = 14f
                maxLines = 1
            })

            val srcTag = if (track.source == "youtube") "YT" else "File"
            info.addView(TextView(this).apply {
                text = "${track.artist.ifBlank { "Unknown Artist" }}  ·  ${formatTime(track.durationMs)}  ·  $srcTag"
                setTextColor(Color.parseColor("#8888AA"))
                textSize = 11f
                maxLines = 1
            })

            val playBtn = Button(this).apply {
                text = "▶"
                textSize = 12f
                isAllCaps = false
                minWidth = 0
                setPadding(dp(10), 0, dp(10), 0)
                setTextColor(Color.WHITE)
                backgroundTintList = android.content.res.ColorStateList.valueOf(
                    Color.parseColor("#6200EE")
                )
                setOnClickListener {
                    KaraokePlayer.loadAndPlay(this@KaraokeActivity, track, useKaraoke = true)
                }
            }

            val editBtn = Button(this).apply {
                text = "Edit"
                textSize = 11f
                isAllCaps = false
                minWidth = 0
                setPadding(dp(8), 0, dp(8), 0)
                setTextColor(Color.parseColor("#CCCCDD"))
                backgroundTintList = android.content.res.ColorStateList.valueOf(
                    Color.parseColor("#2A2A3E")
                )
                setOnClickListener { showEditMetadataDialog(track) }
            }

            val delBtn = Button(this).apply {
                text = "✕"
                textSize = 12f
                isAllCaps = false
                minWidth = 0
                setPadding(dp(8), 0, dp(8), 0)
                setTextColor(Color.parseColor("#FF8A80"))
                backgroundTintList = android.content.res.ColorStateList.valueOf(
                    Color.parseColor("#2A2A3E")
                )
                setOnClickListener {
                    if (KaraokePlayer.state.value.track?.id == track.id) {
                        KaraokePlayer.stop(this@KaraokeActivity)
                    }
                    KaraokeLibrary.deleteTrack(this@KaraokeActivity, track.id)
                    refreshLibraryUi()
                }
            }

            val lpBtn = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(38)
            ).apply { marginStart = dp(6) }

            row.addView(info)
            row.addView(playBtn, lpBtn)
            row.addView(editBtn, LinearLayout.LayoutParams(lpBtn).apply { marginStart = dp(4) })
            row.addView(delBtn, LinearLayout.LayoutParams(lpBtn).apply { marginStart = dp(4) })
            layoutLibraryList.addView(row)
        }
    }

    private fun showEditMetadataDialog(track: KaraokeTrack) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val p = dp(18)
            setPadding(p, dp(10), p, 0)
        }

        val etTitle = EditText(this).apply {
            hint = "Song title"
            setText(track.title)
        }
        val etArtist = EditText(this).apply {
            hint = "Artist"
            setText(track.artist)
        }
        container.addView(etTitle)
        container.addView(etArtist)

        AlertDialog.Builder(this)
            .setTitle("Edit Track Info (for Lyrics)")
            .setView(container)
            .setPositiveButton("Save") { _, _ ->
                val newTitle = etTitle.text.toString().trim().ifBlank { track.title }
                val newArtist = etArtist.text.toString().trim()
                KaraokeLibrary.updateTrackMeta(this, track.id, newTitle, newArtist)
                KaraokePlayer.updateTrackMetadata(this, track.id, newTitle, newArtist)
                refreshLibraryUi()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun updateEngineUi() {
        val activeTint = android.content.res.ColorStateList.valueOf(Color.parseColor("#3A2F5A"))
        val inactiveTint = android.content.res.ColorStateList.valueOf(Color.parseColor("#2A2A3E"))
        val activeText = Color.parseColor("#FFD54F")
        val inactiveText = Color.parseColor("#AAAACC")

        btnEngineAiFast.backgroundTintList =
            if (selectedEngine == Engine.AI_FAST) activeTint else inactiveTint
        btnEngineAiFast.setTextColor(
            if (selectedEngine == Engine.AI_FAST) activeText else inactiveText
        )
        btnEngineAiHq.backgroundTintList =
            if (selectedEngine == Engine.AI_HQ) activeTint else inactiveTint
        btnEngineAiHq.setTextColor(
            if (selectedEngine == Engine.AI_HQ) activeText else inactiveText
        )
        btnEngineDsp.backgroundTintList =
            if (selectedEngine == Engine.DSP) activeTint else inactiveTint
        btnEngineDsp.setTextColor(
            if (selectedEngine == Engine.DSP) activeText else inactiveText
        )

        when (selectedEngine) {
            Engine.AI_FAST -> {
                val model = AiVocalRemover.AiModel.FAST_KARAOKE
                val ready = AiVocalRemover.isModelDownloaded(this, model)
                tvAiModelStatus.text = if (ready) {
                    "AI Fast ready ✓ (${model.label}) · ~3x faster"
                } else {
                    "AI Fast downloads once on first use (${model.sizeMb} MB) · ~3x faster"
                }
                tvAiModelStatus.setTextColor(
                    Color.parseColor(if (ready) "#81C784" else "#8888AA")
                )
            }
            Engine.AI_HQ -> {
                val model = AiVocalRemover.AiModel.HQ_INSTRUMENTAL
                val ready = AiVocalRemover.isModelDownloaded(this, model)
                tvAiModelStatus.text = if (ready) {
                    "AI HQ ready ✓ (${model.label}) · best quality"
                } else {
                    "AI HQ downloads once on first use (${model.sizeMb} MB) · best quality"
                }
                tvAiModelStatus.setTextColor(
                    Color.parseColor(if (ready) "#81C784" else "#8888AA")
                )
            }
            Engine.DSP -> {
                tvAiModelStatus.text = "DSP mode: instant & offline (best for centered dry vocals)"
                tvAiModelStatus.setTextColor(Color.parseColor("#8888AA"))
            }
        }
    }

    private suspend fun runSelectedEngine(
        inputFile: File,
        outputWav: File,
        title: String,
        strength: Float
    ): VocalRemover.ProcessResult {
        val model = when (selectedEngine) {
            Engine.AI_FAST -> AiVocalRemover.AiModel.FAST_KARAOKE
            Engine.AI_HQ -> AiVocalRemover.AiModel.HQ_INSTRUMENTAL
            Engine.DSP -> null
        }

        if (model != null) {
            if (!AiVocalRemover.isModelDownloaded(this, model)) {
                val dlEta = ProgressEtaTracker()
                updateProgress("Downloading AI model… 0%", 0)
                AiVocalRemover.ensureModelDownloaded(this, model) { pct ->
                    val eta = dlEta.formatSuffix(pct)
                    runOnUiThread {
                        updateProgress("Downloading AI model… $pct%$eta", pct)
                    }
                }
                runOnUiThread { updateEngineUi() }
            }
            val aiEta = ProgressEtaTracker()
            val label = if (selectedEngine == Engine.AI_FAST) "AI Fast" else "AI HQ"
            updateProgress("$label separating vocals: $title", 0)
            return AiVocalRemover.removeVocalsAi(
                context = this,
                inputFile = inputFile,
                outputWavFile = outputWav,
                model = model,
                strength = strength
            ) { pct ->
                val eta = aiEta.formatSuffix(pct)
                runOnUiThread {
                    updateProgress("$label separating vocals: $title ($pct%$eta)", pct)
                }
            }
        } else {
            val dspEta = ProgressEtaTracker()
            updateProgress("Removing vocals (DSP): $title", 0)
            return VocalRemover.removeVocals(
                inputFile = inputFile,
                outputWavFile = outputWav,
                strength = strength,
                preserveBass = true
            ) { pct ->
                val eta = dspEta.formatSuffix(pct)
                runOnUiThread {
                    updateProgress("Removing vocals (DSP): $title ($pct%$eta)", pct)
                }
            }
        }
    }

    private class ProgressEtaTracker {
        private var startMs: Long = SystemClock.elapsedRealtime()
        private var smoothedRemainingMs: Double = -1.0

        fun reset() {
            startMs = SystemClock.elapsedRealtime()
            smoothedRemainingMs = -1.0
        }

        @Synchronized
        fun formatSuffix(pct: Int): String {
            if (pct >= 100) return ""
            val elapsedMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(0L)
            if (pct <= 0) {
                return if (elapsedMs >= 2000L) " · estimating…" else ""
            }
            if (elapsedMs < 1500L && pct < 5) {
                return " · estimating…"
            }

            val rawRemMs = (elapsedMs.toDouble() * (100 - pct)) / pct.toDouble()
            smoothedRemainingMs = if (smoothedRemainingMs < 0.0) {
                rawRemMs
            } else {
                smoothedRemainingMs * 0.65 + rawRemMs * 0.35
            }

            val sec = (smoothedRemainingMs / 1000.0).toLong().coerceAtLeast(0L)
            return when {
                sec < 5L -> " · ~< 5s left"
                sec < 60L -> " · ~${sec}s left"
                else -> {
                    val m = sec / 60L
                    val s = sec % 60L
                    " · ~${m}m ${s}s left"
                }
            }
        }
    }

    private fun showProgress(message: String, pct: Int) {
        layoutProgress.visibility = View.VISIBLE
        tvProcessStatus.text = message
        progressKaraoke.progress = pct
    }

    private fun updateProgress(message: String, pct: Int) {
        layoutProgress.visibility = View.VISIBLE
        tvProcessStatus.text = message
        progressKaraoke.progress = pct
    }

    private fun hideProgress() {
        layoutProgress.visibility = View.GONE
        progressKaraoke.progress = 0
    }

    private fun formatTime(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val min = totalSec / 60
        val sec = totalSec % 60
        return "%d:%02d".format(min, sec)
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }
}
