package com.autolyrics.karaoke

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import com.autolyrics.lyrics.MetadataCleaner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.tanh

/**
 * On-device STFT spectral center-channel vocal suppressor.
 *
 * Uses a 2048-point FFT with 512-sample hop (75% overlap-add) and periodic Hann
 * windows to isolate and attenuate center-panned energy in the vocal band while
 * preserving sub-bass/bass (<140–220 Hz) and high-end air/cymbals (>7–9.5 kHz).
 *
 * For mono input files, applies gentler vocal-formant band attenuation and flags
 * `wasMono = true` so the UI can notify the user.
 */
object VocalRemover {

    private const val FFT_SIZE = 2048
    private const val HOP_SIZE = 512
    private const val HALF_FFT = FFT_SIZE / 2
    private const val OLA_NORM = 1f / 1.5f

    data class ProcessResult(
        val outputFile: File,
        val durationMs: Long,
        val sampleRate: Int,
        val wasMono: Boolean
    )

    private val hannWindow = FloatArray(FFT_SIZE) { i ->
        (0.5 - 0.5 * cos(2.0 * PI * i / FFT_SIZE)).toFloat()
    }

    suspend fun removeVocals(
        inputFile: File,
        outputWavFile: File,
        strength: Float = 0.88f,
        preserveBass: Boolean = true,
        onProgress: (Int) -> Unit = {}
    ): ProcessResult = withContext(Dispatchers.Default) {
        val clampedStrength = strength.coerceIn(0f, 1f)
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var raf: RandomAccessFile? = null
        var succeeded = false

        try {
            outputWavFile.parentFile?.mkdirs()
            extractor.setDataSource(inputFile.absolutePath)

            var audioTrackIdx = -1
            var trackFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    audioTrackIdx = i
                    trackFormat = fmt
                    break
                }
            }

            if (audioTrackIdx < 0 || trackFormat == null) {
                throw IllegalArgumentException("No audio track found in file")
            }

            extractor.selectTrack(audioTrackIdx)
            val mime = trackFormat.getString(MediaFormat.KEY_MIME)
                ?: throw IllegalArgumentException("Audio track missing MIME type")

            var sampleRate = trackFormat.getIntegerSafe(MediaFormat.KEY_SAMPLE_RATE, 44100)
            var channelCount = trackFormat.getIntegerSafe(MediaFormat.KEY_CHANNEL_COUNT, 2)
            var pcmEncoding = trackFormat.getIntegerSafe(
                MediaFormat.KEY_PCM_ENCODING,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val durationUs = if (trackFormat.containsKey(MediaFormat.KEY_DURATION)) {
                trackFormat.getLong(MediaFormat.KEY_DURATION)
            } else {
                0L
            }

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(trackFormat, null, null, 0)
            codec.start()

            raf = RandomAccessFile(outputWavFile, "rw")
            raf.setLength(0L)
            // Reserve 44-byte RIFF/WAVE header (patched once total bytes are known)
            writeWavHeader(raf, sampleRate, 2, 0L)

            val stft = StftProcessor(sampleRate, clampedStrength, preserveBass)
            var totalFramesWritten = 0L
            var lastReportedProgress = -1
            var wasMono = channelCount == 1

            // Reusable input ring buffers for planar L/R floats
            val ringL = FloatArray(FFT_SIZE)
            val ringR = FloatArray(FFT_SIZE)
            var ringFill = 0

            val outPcmBytes = ByteArray(HOP_SIZE * 4) // 2 channels * 16-bit LE

            fun flushFrameToWav(leftHop: FloatArray, rightHop: FloatArray) {
                var bi = 0
                for (i in 0 until HOP_SIZE) {
                    val ls = softClipToPcm16(leftHop[i])
                    val rs = softClipToPcm16(rightHop[i])
                    outPcmBytes[bi++] = (ls.toInt() and 0xFF).toByte()
                    outPcmBytes[bi++] = ((ls.toInt() shr 8) and 0xFF).toByte()
                    outPcmBytes[bi++] = (rs.toInt() and 0xFF).toByte()
                    outPcmBytes[bi++] = ((rs.toInt() shr 8) and 0xFF).toByte()
                }
                raf?.write(outPcmBytes)
                totalFramesWritten += HOP_SIZE
            }

            fun pushStereoSample(l: Float, r: Float, isMono: Boolean) {
                ringL[ringFill] = l
                ringR[ringFill] = r
                ringFill++
                if (ringFill == FFT_SIZE) {
                    val (outL, outR) = stft.processFrame(ringL, ringR, isMono)
                    flushFrameToWav(outL, outR)
                    System.arraycopy(ringL, HOP_SIZE, ringL, 0, FFT_SIZE - HOP_SIZE)
                    System.arraycopy(ringR, HOP_SIZE, ringR, 0, FFT_SIZE - HOP_SIZE)
                    ringFill = FFT_SIZE - HOP_SIZE
                }
            }

            val bufferInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false

            while (!outputDone) {
                currentCoroutineContext().ensureActive()

                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(
                                    inIdx, 0, 0, 0L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputDone = true
                            } else {
                                val ptsUs = extractor.sampleTime.coerceAtLeast(0L)
                                codec.queueInputBuffer(inIdx, 0, sampleSize, ptsUs, 0)
                                extractor.advance()

                                if (durationUs > 0L) {
                                    val pct = ((ptsUs * 98L) / durationUs).toInt().coerceIn(0, 98)
                                    if (pct != lastReportedProgress) {
                                        lastReportedProgress = pct
                                        onProgress(pct)
                                    }
                                }
                            }
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(bufferInfo, 10_000L)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFmt = codec.outputFormat
                        sampleRate = outFmt.getIntegerSafe(MediaFormat.KEY_SAMPLE_RATE, sampleRate)
                        channelCount = outFmt.getIntegerSafe(MediaFormat.KEY_CHANNEL_COUNT, channelCount)
                        pcmEncoding = outFmt.getIntegerSafe(
                            MediaFormat.KEY_PCM_ENCODING,
                            AudioFormat.ENCODING_PCM_16BIT
                        )
                        wasMono = channelCount == 1
                        stft.updateSampleRate(sampleRate)
                    }
                    outIdx >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && bufferInfo.size > 0) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            outBuf.order(ByteOrder.LITTLE_ENDIAN)

                            val ch = channelCount.coerceAtLeast(1)
                            if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
                                val floatBuf = outBuf.asFloatBuffer()
                                val frames = floatBuf.remaining() / ch
                                for (f in 0 until frames) {
                                    val base = f * ch
                                    val l = floatBuf.get(base).coerceIn(-1f, 1f)
                                    val r = if (ch >= 2) floatBuf.get(base + 1).coerceIn(-1f, 1f) else l
                                    pushStereoSample(l, r, wasMono)
                                }
                            } else {
                                val shortBuf = outBuf.asShortBuffer()
                                val frames = shortBuf.remaining() / ch
                                for (f in 0 until frames) {
                                    val base = f * ch
                                    val l = shortBuf.get(base) / 32768f
                                    val r = if (ch >= 2) shortBuf.get(base + 1) / 32768f else l
                                    pushStereoSample(l, r, wasMono)
                                }
                            }
                        }

                        codec.releaseOutputBuffer(outIdx, false)

                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                }
            }

            // Flush trailing partial window with zero padding
            repeat(FFT_SIZE) {
                pushStereoSample(0f, 0f, wasMono)
            }

            val dataBytes = totalFramesWritten * 4L
            raf.seek(0L)
            writeWavHeader(raf, sampleRate, 2, dataBytes)
            raf.close()
            raf = null

            val finalDurationMs = if (sampleRate > 0) {
                (totalFramesWritten * 1000L) / sampleRate
            } else {
                durationUs / 1000L
            }

            onProgress(100)
            succeeded = true
            ProcessResult(
                outputFile = outputWavFile,
                durationMs = finalDurationMs,
                sampleRate = sampleRate,
                wasMono = wasMono
            )
        } finally {
            try {
                codec?.stop()
            } catch (_: Exception) { }
            try {
                codec?.release()
            } catch (_: Exception) { }
            try {
                extractor.release()
            } catch (_: Exception) { }
            try {
                raf?.close()
            } catch (_: Exception) { }
            if (!succeeded && outputWavFile.exists()) {
                outputWavFile.delete()
            }
        }
    }

    /**
     * Reads embedded title/artist tags from an audio file, falling back to
     * parsing `"Artist - Title"` from the filename.
     */
    fun extractTrackMetadata(file: File, fallbackName: String): Pair<String, String> {
        var title: String? = null
        var artist: String? = null
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            title = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                ?.trim()
                ?.takeIf { it.isNotBlank() }
            artist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                ?.trim()
                ?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
        } finally {
            try {
                retriever.release()
            } catch (_: Exception) { }
        }

        if (title != null) {
            return MetadataCleaner.cleanTitle(title) to MetadataCleaner.cleanArtist(artist ?: "")
        }

        val base = fallbackName.substringBeforeLast('.')
            .replace('_', ' ')
            .trim()
        val splitParts = base.split(" - ", limit = 2)
        return if (splitParts.size == 2) {
            val cleanedArtist = MetadataCleaner.cleanArtist(splitParts[0].trim())
            val cleanedTitle = MetadataCleaner.cleanTitle(splitParts[1].trim())
            cleanedTitle to cleanedArtist
        } else {
            MetadataCleaner.cleanTitle(base.ifBlank { "Untitled Track" }) to
                MetadataCleaner.cleanArtist(artist ?: "")
        }
    }

    private fun MediaFormat.getIntegerSafe(key: String, default: Int): Int {
        return try {
            if (containsKey(key)) getInteger(key) else default
        } catch (_: Exception) {
            default
        }
    }

    private fun softClipToPcm16(sample: Float): Short {
        val limited = if (sample > 0.95f || sample < -0.95f) {
            tanh(sample.toDouble()).toFloat()
        } else {
            sample
        }
        return (limited.coerceIn(-1f, 1f) * 32767f).toInt().toShort()
    }

    private fun writeWavHeader(
        raf: RandomAccessFile,
        sampleRate: Int,
        channels: Int,
        dataBytes: Long
    ) {
        val byteRate = sampleRate * channels * 2
        val blockAlign = channels * 2
        val chunkSize = (36L + dataBytes).coerceAtMost(UInt.MAX_VALUE.toLong()).toInt()
        val dataSize = dataBytes.coerceAtMost(UInt.MAX_VALUE.toLong()).toInt()

        val header = ByteArray(44)
        // "RIFF"
        header[0] = 'R'.code.toByte(); header[1] = 'I'.code.toByte()
        header[2] = 'F'.code.toByte(); header[3] = 'F'.code.toByte()
        writeIntLE(header, 4, chunkSize)
        // "WAVE"
        header[8] = 'W'.code.toByte(); header[9] = 'A'.code.toByte()
        header[10] = 'V'.code.toByte(); header[11] = 'E'.code.toByte()
        // "fmt "
        header[12] = 'f'.code.toByte(); header[13] = 'm'.code.toByte()
        header[14] = 't'.code.toByte(); header[15] = ' '.code.toByte()
        writeIntLE(header, 16, 16) // PCM fmt chunk size
        writeShortLE(header, 20, 1) // PCM format = 1
        writeShortLE(header, 22, channels.toShort())
        writeIntLE(header, 24, sampleRate)
        writeIntLE(header, 28, byteRate)
        writeShortLE(header, 32, blockAlign.toShort())
        writeShortLE(header, 34, 16.toShort()) // bits per sample
        // "data"
        header[36] = 'd'.code.toByte(); header[37] = 'a'.code.toByte()
        header[38] = 't'.code.toByte(); header[39] = 'a'.code.toByte()
        writeIntLE(header, 40, dataSize)

        raf.write(header)
    }

    private fun writeIntLE(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xFF).toByte()
        buf[offset + 1] = ((value shr 8) and 0xFF).toByte()
        buf[offset + 2] = ((value shr 16) and 0xFF).toByte()
        buf[offset + 3] = ((value shr 24) and 0xFF).toByte()
    }

    private fun writeShortLE(buf: ByteArray, offset: Int, value: Short) {
        val v = value.toInt()
        buf[offset] = (v and 0xFF).toByte()
        buf[offset + 1] = ((v shr 8) and 0xFF).toByte()
    }

    private class StftProcessor(
        private var sampleRate: Int,
        private val strength: Float,
        private val preserveBass: Boolean
    ) {
        private val realL = FloatArray(FFT_SIZE)
        private val imagL = FloatArray(FFT_SIZE)
        private val realR = FloatArray(FFT_SIZE)
        private val imagR = FloatArray(FFT_SIZE)

        private val olaL = FloatArray(FFT_SIZE)
        private val olaR = FloatArray(FFT_SIZE)
        private val outHopL = FloatArray(HOP_SIZE)
        private val outHopR = FloatArray(HOP_SIZE)

        private val stereoBandWeights = FloatArray(HALF_FFT + 1)
        private val monoBandWeights = FloatArray(HALF_FFT + 1)

        init {
            rebuildBandWeights()
        }

        fun updateSampleRate(newRate: Int) {
            if (newRate > 0 && newRate != sampleRate) {
                sampleRate = newRate
                rebuildBandWeights()
            }
        }

        private fun rebuildBandWeights() {
            for (k in 0..HALF_FFT) {
                val freqHz = k * sampleRate.toFloat() / FFT_SIZE

                // Smooth cosine ramp for stereo vocal suppression
                val bassFactor = if (!preserveBass) {
                    1f
                } else when {
                    freqHz <= 140f -> 0f
                    freqHz >= 220f -> 1f
                    else -> {
                        val t = (freqHz - 140f) / 80f
                        (0.5 - 0.5 * cos(PI * t)).toFloat()
                    }
                }

                val highFactor = when {
                    freqHz <= 7000f -> 1f
                    freqHz >= 9500f -> 0.25f
                    else -> {
                        val t = (freqHz - 7000f) / 2500f
                        1f - 0.75f * (0.5 - 0.5 * cos(PI * t)).toFloat()
                    }
                }

                stereoBandWeights[k] = bassFactor * highFactor

                // Mono fallback targets classic vocal formant band (300 - 3400 Hz)
                monoBandWeights[k] = when {
                    freqHz < 200f || freqHz > 4200f -> 0f
                    freqHz < 300f -> {
                        val t = (freqHz - 200f) / 100f
                        (0.5 - 0.5 * cos(PI * t)).toFloat()
                    }
                    freqHz > 3400f -> {
                        val t = (freqHz - 3400f) / 800f
                        (0.5 + 0.5 * cos(PI * t)).toFloat()
                    }
                    else -> 1f
                }
            }
        }

        fun processFrame(
            inL: FloatArray,
            inR: FloatArray,
            isMono: Boolean
        ): Pair<FloatArray, FloatArray> {
            for (i in 0 until FFT_SIZE) {
                val w = hannWindow[i]
                realL[i] = inL[i] * w
                imagL[i] = 0f
                realR[i] = inR[i] * w
                imagR[i] = 0f
            }

            fft(realL, imagL, inverse = false)
            if (isMono) {
                for (k in 0..HALF_FFT) {
                    val gain = 1f - monoBandWeights[k] * strength * 0.72f
                    realL[k] *= gain
                    imagL[k] *= gain
                    if (k in 1 until HALF_FFT) {
                        val mirror = FFT_SIZE - k
                        realL[mirror] = realL[k]
                        imagL[mirror] = -imagL[k]
                    }
                }
                imagL[0] = 0f
                imagL[HALF_FFT] = 0f
                fft(realL, imagL, inverse = true)
                System.arraycopy(realL, 0, realR, 0, FFT_SIZE)
            } else {
                fft(realR, imagR, inverse = false)

                for (k in 0..HALF_FFT) {
                    val lr = realL[k]
                    val li = imagL[k]
                    val rr = realR[k]
                    val ri = imagR[k]

                    val mr = (lr + rr) * 0.5f
                    val mi = (li + ri) * 0.5f
                    val sr = (lr - rr) * 0.5f
                    val si = (li - ri) * 0.5f

                    val magM = hypot(mr, mi)
                    val magS = hypot(sr, si)
                    val centerness = ((magM - magS).coerceAtLeast(0f)) / (magM + magS + 1e-6f)
                    val suppress = (centerness * centerness) * stereoBandWeights[k] * strength

                    val midGain = 1f - suppress * 0.97f
                    val sideGain = 1f + suppress * 0.15f

                    val outLr = mr * midGain + sr * sideGain
                    val outLi = mi * midGain + si * sideGain
                    val outRr = mr * midGain - sr * sideGain
                    val outRi = mi * midGain - si * sideGain

                    realL[k] = outLr
                    imagL[k] = outLi
                    realR[k] = outRr
                    imagR[k] = outRi

                    if (k in 1 until HALF_FFT) {
                        val mirror = FFT_SIZE - k
                        realL[mirror] = outLr
                        imagL[mirror] = -outLi
                        realR[mirror] = outRr
                        imagR[mirror] = -outRi
                    }
                }

                imagL[0] = 0f
                imagL[HALF_FFT] = 0f
                imagR[0] = 0f
                imagR[HALF_FFT] = 0f

                fft(realL, imagL, inverse = true)
                fft(realR, imagR, inverse = true)
            }

            // Synthesis window + overlap-add
            for (i in 0 until FFT_SIZE) {
                val w = hannWindow[i] * OLA_NORM
                olaL[i] += realL[i] * w
                olaR[i] += realR[i] * w
            }

            System.arraycopy(olaL, 0, outHopL, 0, HOP_SIZE)
            System.arraycopy(olaR, 0, outHopR, 0, HOP_SIZE)

            System.arraycopy(olaL, HOP_SIZE, olaL, 0, FFT_SIZE - HOP_SIZE)
            System.arraycopy(olaR, HOP_SIZE, olaR, 0, FFT_SIZE - HOP_SIZE)
            for (i in (FFT_SIZE - HOP_SIZE) until FFT_SIZE) {
                olaL[i] = 0f
                olaR[i] = 0f
            }

            return outHopL to outHopR
        }

        private fun fft(real: FloatArray, imag: FloatArray, inverse: Boolean) {
            val n = real.size
            // Bit-reversal permutation
            var j = 0
            for (i in 1 until n) {
                var bit = n shr 1
                while ((j and bit) != 0) {
                    j = j xor bit
                    bit = bit shr 1
                }
                j = j xor bit
                if (i < j) {
                    val tr = real[i]; real[i] = real[j]; real[j] = tr
                    val ti = imag[i]; imag[i] = imag[j]; imag[j] = ti
                }
            }

            val dir = if (inverse) 1.0 else -1.0
            var len = 2
            while (len <= n) {
                val ang = dir * 2.0 * PI / len
                val wLenR = cos(ang).toFloat()
                val wLenI = sin(ang).toFloat()
                val half = len / 2
                var i = 0
                while (i < n) {
                    var wR = 1f
                    var wI = 0f
                    for (k in 0 until half) {
                        val uIdx = i + k
                        val vIdx = uIdx + half
                        val uR = real[uIdx]
                        val uI = imag[uIdx]
                        val vR = real[vIdx] * wR - imag[vIdx] * wI
                        val vI = real[vIdx] * wI + imag[vIdx] * wR
                        real[uIdx] = uR + vR
                        imag[uIdx] = uI + vI
                        real[vIdx] = uR - vR
                        imag[vIdx] = uI - vI

                        val nextWR = wR * wLenR - wI * wLenI
                        wI = wR * wLenI + wI * wLenR
                        wR = nextWR
                    }
                    i += len
                }
                len = len shl 1
            }

            if (inverse) {
                val invN = 1f / n
                for (i in 0 until n) {
                    real[i] *= invN
                    imag[i] *= invN
                }
            }
        }
    }
}
