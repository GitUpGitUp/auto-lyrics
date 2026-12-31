package com.autolyrics

import android.animation.ValueAnimator
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.AbsoluteSizeSpan
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.View
import android.view.WindowManager
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.autolyrics.media.MediaTracker
import com.autolyrics.model.LyricLine
import com.autolyrics.model.LyricsState
import com.autolyrics.model.LyricsStatus
import kotlinx.coroutines.launch
import kotlin.math.min

class PerformanceActivity : AppCompatActivity() {

    private lateinit var mediaTracker: MediaTracker
    private lateinit var root: FrameLayout
    private lateinit var albumBg: ImageView
    private lateinit var topBar: LinearLayout
    private lateinit var albumArt: ImageView
    private lateinit var trackTitle: TextView
    private lateinit var trackArtist: TextView
    private lateinit var sourceLabel: TextView
    private lateinit var lyricsContainer: LinearLayout
    private lateinit var currentContainer: LinearLayout
    private lateinit var prev2Line: TextView
    private lateinit var prevLine: TextView
    private lateinit var currentLine: TextView
    private lateinit var currentTranslation: TextView
    private lateinit var nextLine: TextView
    private lateinit var next2Line: TextView
    private lateinit var exitHint: TextView

    private var lastRenderedIndex = -1
    private var lastRenderedWord = -1
    private var lastPlainRenderedIndex = -1
    private var lastFittedText: String? = null
    private var lastContainerWidth = 0
    private var lastContainerHeight = 0
    private var isLargeCanvas = false
    private var currentBaseSizePx = 0f
    private var baseTopPaddingPx = 0
    private var wordPopAnimator: ValueAnimator? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_performance)

        enterImmersiveMode()

        mediaTracker = MediaTracker.getInstance(this)

        root = findViewById(R.id.perf_root)
        albumBg = findViewById(R.id.perf_album_bg)
        topBar = findViewById(R.id.perf_top_bar)
        albumArt = findViewById(R.id.perf_album_art)
        trackTitle = findViewById(R.id.perf_track_title)
        trackArtist = findViewById(R.id.perf_track_artist)
        sourceLabel = findViewById(R.id.perf_source)
        lyricsContainer = findViewById(R.id.perf_lyrics_container)
        currentContainer = findViewById(R.id.perf_current_container)
        prev2Line = findViewById(R.id.perf_prev2_line)
        prevLine = findViewById(R.id.perf_prev_line)
        currentLine = findViewById(R.id.perf_current_line)
        currentTranslation = findViewById(R.id.perf_current_translation)
        nextLine = findViewById(R.id.perf_next_line)
        next2Line = findViewById(R.id.perf_next2_line)
        exitHint = findViewById(R.id.perf_exit_hint)

        baseTopPaddingPx = topBar.paddingTop
        currentBaseSizePx = spToPx(48f)

        ViewCompat.setOnApplyWindowInsetsListener(topBar) { view, insets ->
            val cutoutTop = insets.getInsets(WindowInsetsCompat.Type.displayCutout()).top
            view.setPadding(
                view.paddingLeft,
                baseTopPaddingPx + cutoutTop,
                view.paddingRight,
                view.paddingBottom
            )
            insets
        }

        lyricsContainer.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            val w = right - left
            val h = bottom - top
            val oldW = oldRight - oldLeft
            val oldH = oldBottom - oldTop
            if (w > 0 && h > 0 && (w != oldW || h != oldH)) {
                lastContainerWidth = w
                lastContainerHeight = h
                updateResponsiveMetrics(w, h)
                render(mediaTracker.state.value, forceRefit = true)
            }
        }

        root.setOnClickListener { finish() }

        exitHint.animate().alpha(0f).setStartDelay(3000).setDuration(1000).start()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                mediaTracker.state.collect { state -> render(state) }
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        lyricsContainer.post {
            val w = lyricsContainer.width
            val h = lyricsContainer.height
            if (w > 0 && h > 0) {
                lastContainerWidth = w
                lastContainerHeight = h
                updateResponsiveMetrics(w, h)
                render(mediaTracker.state.value, forceRefit = true)
            }
        }
    }

    override fun onDestroy() {
        wordPopAnimator?.cancel()
        wordPopAnimator = null
        super.onDestroy()
    }

    private fun enterImmersiveMode() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowInsetsControllerCompat(window, window.decorView).let { ctrl ->
            ctrl.hide(WindowInsetsCompat.Type.systemBars())
            ctrl.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun updateResponsiveMetrics(widthPx: Int, heightPx: Int) {
        val density = resources.displayMetrics.density
        val heightDp = heightPx / density
        val minDimDp = min(widthPx, heightPx) / density

        // Unfolded Fold 8 and tablets expose a tall & wide canvas (~700-850dp).
        isLargeCanvas = heightDp >= 480f

        val sideVisibility = if (isLargeCanvas) View.VISIBLE else View.GONE
        prev2Line.visibility = sideVisibility
        next2Line.visibility = sideVisibility

        // Scale side lines proportionally between folded phone and unfolded Fold 8.
        val scaleFactor = ((minDimDp - 340f) / (760f - 340f)).coerceIn(0f, 1f)
        val primarySideSp = 20f + scaleFactor * 18f   // 20sp .. 38sp
        val secondarySideSp = 16f + scaleFactor * 12f // 16sp .. 28sp
        val translationSp = 16f + scaleFactor * 12f   // 16sp .. 28sp

        prevLine.setTextSize(TypedValue.COMPLEX_UNIT_SP, primarySideSp)
        nextLine.setTextSize(TypedValue.COMPLEX_UNIT_SP, primarySideSp + 2f)
        prev2Line.setTextSize(TypedValue.COMPLEX_UNIT_SP, secondarySideSp)
        next2Line.setTextSize(TypedValue.COMPLEX_UNIT_SP, secondarySideSp)
        currentTranslation.setTextSize(TypedValue.COMPLEX_UNIT_SP, translationSp)
    }

    private fun render(state: LyricsState, forceRefit: Boolean = false) {
        state.track?.let { track ->
            trackTitle.text = track.title
            trackArtist.text = track.artist.ifBlank { "" }
        }

        state.albumArt?.let { art ->
            albumBg.setImageBitmap(art)
            albumArt.setImageBitmap(art)
            albumArt.visibility = View.VISIBLE
        } ?: run {
            albumBg.setImageDrawable(null)
            albumArt.visibility = View.GONE
        }

        if (state.source.isNotBlank()) {
            sourceLabel.text = state.source
            sourceLabel.visibility = View.VISIBLE
        } else {
            sourceLabel.visibility = View.GONE
        }

        val colors = state.albumColors
        val accentColor = colors?.vibrant ?: DEFAULT_ACCENT

        when (state.status) {
            LyricsStatus.NO_MEDIA -> {
                clearSideLines()
                showStatusText("Play a song")
            }
            LyricsStatus.LOADING -> {
                clearSideLines()
                showStatusText("Loading lyrics…")
            }
            LyricsStatus.NOT_FOUND -> {
                clearSideLines()
                showStatusText("No lyrics found")
            }
            LyricsStatus.ERROR -> {
                clearSideLines()
                showStatusText("Error loading lyrics")
            }
            LyricsStatus.PLAIN_ONLY -> {
                renderPlain(state, forceRefit)
            }
            LyricsStatus.FOUND -> {
                renderSynced(state, accentColor, forceRefit)
            }
        }
    }

    private fun clearSideLines() {
        prev2Line.text = ""
        prevLine.text = ""
        nextLine.text = ""
        next2Line.text = ""
        currentTranslation.text = ""
        currentTranslation.visibility = View.GONE
    }

    private fun showStatusText(text: String) {
        wordPopAnimator?.cancel()
        lastRenderedIndex = -1
        lastRenderedWord = -1
        lastPlainRenderedIndex = -1
        fitCurrentLineText(text, forceRefit = true)
        currentLine.text = text
    }

    private fun renderPlain(state: LyricsState, forceRefit: Boolean) {
        val lines = state.lines
        if (lines.isEmpty()) {
            clearSideLines()
            showStatusText("♪")
            return
        }

        val durationMs = state.track?.durationMs ?: 0
        val posMs = try {
            mediaTracker.getCurrentPositionMs().coerceAtLeast(0)
        } catch (_: Exception) { 0L }

        val idx = if (durationMs > 0) {
            ((posMs.toFloat() / durationMs) * lines.size).toInt()
                .coerceIn(0, lines.size - 1)
        } else 0

        if (!forceRefit && idx == lastPlainRenderedIndex) return
        lastPlainRenderedIndex = idx

        wordPopAnimator?.cancel()
        updateSideLine(prev2Line, lines.getOrNull(idx - 2)?.text)
        updateSideLine(prevLine, lines.getOrNull(idx - 1)?.text)
        updateSideLine(nextLine, lines.getOrNull(idx + 1)?.text)
        updateSideLine(next2Line, lines.getOrNull(idx + 2)?.text)

        val lineText = lines[idx].text.ifBlank { "♪" }
        fitCurrentLineText(lineText, forceRefit)
        currentLine.text = lineText
        updateTranslation(state.translatedLines?.getOrNull(idx))
    }

    private fun renderSynced(state: LyricsState, accentColor: Int, forceRefit: Boolean) {
        val idx = state.currentIndex
        val wordIdx = state.currentWordIndex
        val lines = state.lines

        if (idx < 0 || idx >= lines.size) {
            clearSideLines()
            showStatusText("♪")
            return
        }

        val lineChanged = idx != lastRenderedIndex
        val wordChanged = wordIdx != lastRenderedWord
        if (!forceRefit && !lineChanged && !wordChanged) return

        lastRenderedIndex = idx
        lastRenderedWord = wordIdx

        if (lineChanged || forceRefit) {
            updateSideLine(prev2Line, lines.getOrNull(idx - 2)?.text)
            updateSideLine(prevLine, lines.getOrNull(idx - 1)?.text)
            updateSideLine(nextLine, lines.getOrNull(idx + 1)?.text)
            updateSideLine(next2Line, lines.getOrNull(idx + 2)?.text)
            updateTranslation(state.translatedLines?.getOrNull(idx))
        }

        val line = lines[idx]
        val lineText = line.text.ifBlank { "♪" }
        fitCurrentLineText(lineText, forceRefit || lineChanged)

        val hasKaraoke = line.words.isNotEmpty()
        if (hasKaraoke && wordIdx >= 0) {
            wordPopAnimator?.cancel()

            val baseSizePx = currentBaseSizePx
            val accentBg = setAlpha(accentColor, 0.30f)

            wordPopAnimator = ValueAnimator.ofFloat(1.0f, 1.28f).apply {
                duration = 200
                interpolator = OvershootInterpolator(1.3f)
                addUpdateListener { anim ->
                    val scale = anim.animatedValue as Float
                    val sizePx = (baseSizePx * scale).toInt()
                    currentLine.text = buildKaraokeSpannable(
                        line, wordIdx, sizePx, accentColor, accentBg
                    )
                }
                start()
            }
        } else {
            wordPopAnimator?.cancel()
            currentLine.text = lineText
        }
    }

    private fun updateTranslation(translation: String?) {
        if (!translation.isNullOrBlank()) {
            currentTranslation.text = translation
            currentTranslation.visibility = View.VISIBLE
        } else {
            currentTranslation.text = ""
            currentTranslation.visibility = View.GONE
        }
    }

    private fun fitCurrentLineText(text: String, forceRefit: Boolean) {
        if (!forceRefit && text == lastFittedText) return

        val availWidth = (currentContainer.width.takeIf { it > 0 } ?: lastContainerWidth)
        val availHeight = currentContainer.height.takeIf { it > 0 }
            ?: (lastContainerHeight * 3.0f / 6.4f).toInt()

        if (availWidth <= 0 || availHeight <= 0) {
            lastFittedText = text
            return
        }

        val minPx = spToPx(24f)
        val maxPx = spToPx(if (isLargeCanvas) 108f else 68f)
        val bestPx = computeOptimalTextSizePx(text, availWidth, availHeight, minPx, maxPx)

        currentBaseSizePx = bestPx
        lastFittedText = text
        currentLine.setTextSize(TypedValue.COMPLEX_UNIT_PX, bestPx)
    }

    private fun computeOptimalTextSizePx(
        text: String,
        availWidthPx: Int,
        availHeightPx: Int,
        minPx: Float,
        maxPx: Float
    ): Float {
        if (text.isBlank()) return maxPx

        // Leave minimal horizontal breathing room and vertical headroom for
        // the 1.28x karaoke word pop-out + optional translation line.
        val targetWidth = (availWidthPx * 0.96f).toInt().coerceAtLeast(100)
        val heightFactor = if (currentTranslation.visibility == View.VISIBLE) 0.66f else 0.78f
        val targetHeight = (availHeightPx * heightFactor).toInt().coerceAtLeast(60)

        val paint = TextPaint(currentLine.paint).apply {
            typeface = Typeface.create(currentLine.typeface, Typeface.BOLD)
        }

        var low = minPx
        var high = maxPx
        var best = minPx

        repeat(10) {
            val mid = (low + high) * 0.5f
            paint.textSize = mid
            val layout = StaticLayout.Builder
                .obtain(text, 0, text.length, paint, targetWidth)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setIncludePad(false)
                .setLineSpacing(0f, 1.15f)
                .build()

            if (layout.height <= targetHeight) {
                best = mid
                low = mid
            } else {
                high = mid
            }
        }
        return best
    }

    private fun buildKaraokeSpannable(
        line: LyricLine,
        activeWordIdx: Int,
        activeSizePx: Int,
        accentColor: Int,
        accentBg: Int
    ): SpannableStringBuilder {
        val ssb = SpannableStringBuilder()
        line.words.forEachIndexed { wi, word ->
            val start = ssb.length
            ssb.append(word.text)
            val end = ssb.length

            if (wi == activeWordIdx) {
                ssb.setSpan(AbsoluteSizeSpan(activeSizePx), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                ssb.setSpan(StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                ssb.setSpan(ForegroundColorSpan(accentColor), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                ssb.setSpan(BackgroundColorSpan(accentBg), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }

            if (wi < line.words.size - 1) ssb.append(" ")
        }
        return ssb
    }

    private fun updateSideLine(tv: TextView, text: String?) {
        val newText = text ?: ""
        if (tv.text.toString() == newText) return
        tv.animate().alpha(0f).setDuration(100).withEndAction {
            tv.text = newText
            tv.animate().alpha(1f).setDuration(180).start()
        }.start()
    }

    private fun spToPx(sp: Float): Float {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            sp,
            resources.displayMetrics
        )
    }

    companion object {
        private val DEFAULT_ACCENT = Color.parseColor("#FFD54F")

        private fun setAlpha(color: Int, alpha: Float): Int {
            val a = (alpha * 255).toInt().coerceIn(0, 255)
            return Color.argb(a, Color.red(color), Color.green(color), Color.blue(color))
        }
    }
}
