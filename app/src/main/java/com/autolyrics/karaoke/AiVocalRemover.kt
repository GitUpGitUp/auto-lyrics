package com.autolyrics.karaoke

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * On-device neural vocal separator running official UVR-MDX-NET ONNX models
 * via ONNX Runtime Android with XNNPACK ARM acceleration.
 *
 * Verified official parameters from UVR `model_data.json`:
 * - FAST_KARAOKE (`UVR_MDXNET_KARA.onnx`, md5 `2f5501189a2f6db6349916fabe8c90de`):
 *   n_fft=6144, hop=1024, dim_f=2048, dim_t=256, compensate=1.035, primary_stem="Vocals"
 * - HQ_INSTRUMENTAL (`UVR-MDX-NET-Inst_HQ_3.onnx`, md5 `55657dd70583b0fedfba5f67df11d711`):
 *   n_fft=6144, hop=1024, dim_f=3072, dim_t=256, compensate=1.022, primary_stem="Instrumental"
 */
object AiVocalRemover {

    enum class AiModel(
        val fileName: String,
        val url: String,
        val sizeMb: Int,
        val minValidBytes: Long,
        val dimF: Int,
        val compensate: Float,
        val outputsVocals: Boolean,
        val label: String
    ) {
        FAST_KARAOKE(
            fileName = "UVR_MDXNET_KARA.onnx",
            url = "https://github.com/TRvlvr/model_repo/releases/download/all_public_uvr_models/UVR_MDXNET_KARA.onnx",
            sizeMb = 30,
            minValidBytes = 25_000_000L,
            dimF = 2048,
            compensate = 1.035f,
            outputsVocals = true,
            label = "UVR-MDX-NET Karaoke (~30 MB)"
        ),
        HQ_INSTRUMENTAL(
            fileName = "UVR-MDX-NET-Inst_HQ_3.onnx",
            url = "https://github.com/TRvlvr/model_repo/releases/download/all_public_uvr_models/UVR-MDX-NET-Inst_HQ_3.onnx",
            sizeMb = 67,
            minValidBytes = 50_000_000L,
            dimF = 3072,
            compensate = 1.022f,
            outputsVocals = false,
            label = "UVR-MDX-NET Inst HQ 3 (~67 MB)"
        )
    }

    private const val TARGET_SAMPLE_RATE = 44100
    private const val N_FFT = 6144
    private const val SUB_FFT = 2048 // N_FFT = 3 * SUB_FFT
    private const val HOP_LENGTH = 1024
    private const val DIM_T = 256
    private const val TRIM = N_FFT / 2 // 3072
    private const val CHUNK_SIZE = HOP_LENGTH * (DIM_T - 1) // 261120
    private const val GEN_SIZE = CHUNK_SIZE - 2 * TRIM // 254976
    private const val PADDED_LEN = CHUNK_SIZE + 2 * TRIM // 267264

    private val SQRT3_OVER_2 = (sqrt(3.0) / 2.0).toFloat()

    private val downloadClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    fun getModelFile(context: Context, model: AiModel): File {
        val dir = File(KaraokeLibrary.getBaseDir(context), "models").apply { mkdirs() }
        return File(dir, model.fileName)
    }

    fun isModelDownloaded(context: Context, model: AiModel): Boolean {
        val f = getModelFile(context, model)
        return f.exists() && f.length() > model.minValidBytes
    }

    fun deleteModel(context: Context, model: AiModel) {
        try {
            val f = getModelFile(context, model)
            if (f.exists()) f.delete()
        } catch (_: Exception) { }
    }

    suspend fun ensureModelDownloaded(
        context: Context,
        model: AiModel,
        onProgress: (Int) -> Unit = {}
    ): File = withContext(Dispatchers.IO) {
        val target = getModelFile(context, model)
        if (target.exists() && target.length() > model.minValidBytes) {
            onProgress(100)
            return@withContext target
        }

        val partFile = File(target.parentFile, "${model.fileName}.part")
        var completed = false
        try {
            val req = Request.Builder()
                .url(model.url)
                .get()
                .build()

            downloadClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IllegalStateException("Model download failed (HTTP ${resp.code})")
                }
                val body = resp.body ?: throw IllegalStateException("Empty model response")
                val totalBytes = body.contentLength()
                var readTotal = 0L
                var lastPct = -1
                val buf = ByteArray(32 * 1024)

                body.byteStream().use { ins ->
                    FileOutputStream(partFile).use { outs ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = ins.read(buf)
                            if (n <= 0) break
                            outs.write(buf, 0, n)
                            readTotal += n
                            if (totalBytes > 0L) {
                                val pct = ((readTotal * 100L) / totalBytes).toInt().coerceIn(0, 100)
                                if (pct != lastPct) {
                                    lastPct = pct
                                    onProgress(pct)
                                }
                            }
                        }
                    }
                }
            }

            if (partFile.length() <= model.minValidBytes) {
                throw IllegalStateException("Downloaded model file is incomplete")
            }

            if (target.exists()) target.delete()
            if (!partFile.renameTo(target)) {
                partFile.copyTo(target, overwrite = true)
                partFile.delete()
            }
            onProgress(100)
            completed = true
            target
        } finally {
            if (!completed && partFile.exists()) {
                partFile.delete()
            }
        }
    }

    suspend fun removeVocalsAi(
        context: Context,
        inputFile: File,
        outputWavFile: File,
        model: AiModel = AiModel.FAST_KARAOKE,
        strength: Float = 1.0f,
        onProgress: (Int) -> Unit = {}
    ): VocalRemover.ProcessResult = withContext(Dispatchers.Default) {
        val modelFile = getModelFile(context, model)
        if (!modelFile.exists() || modelFile.length() <= model.minValidBytes) {
            throw IllegalStateException("AI model not downloaded")
        }

        val clampedStrength = strength.coerceIn(0f, 1f)
        val dimF = model.dimF
        val chStride = dimF * DIM_T

        val env = OrtEnvironment.getEnvironment()
        val opts = OrtSession.SessionOptions()
        var session: OrtSession? = null
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var raf: RandomAccessFile? = null
        var succeeded = false

        try {
            val threads = Runtime.getRuntime().availableProcessors().coerceIn(4, 8)
            opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            // Enable XNNPACK for noticeably faster ARM64 float32 conv inference.
            try {
                opts.addXnnpack(mapOf("intra_op_num_threads" to threads.toString()))
                opts.setIntraOpNumThreads(1) // avoid thread-pool contention with XNNPACK
            } catch (_: Exception) {
                opts.setIntraOpNumThreads(threads)
            }

            // Load directly from disk so the model doesn't sit in JVM heap.
            session = env.createSession(modelFile.absolutePath, opts)
            val inputName = session.inputNames.first()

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

            var sampleRate = trackFormat.getIntegerSafe(MediaFormat.KEY_SAMPLE_RATE, TARGET_SAMPLE_RATE)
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
            val estimatedTotalOutFrames = if (durationUs > 0L) {
                ((durationUs * TARGET_SAMPLE_RATE) / 1_000_000L).coerceAtLeast(1L)
            } else {
                0L
            }

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(trackFormat, null, null, 0)
            codec.start()

            raf = RandomAccessFile(outputWavFile, "rw")
            raf.setLength(0L)
            VocalRemover.writeWavHeader(raf, TARGET_SAMPLE_RATE, 2, 0L)

            val stft = MdxStft(dimF)
            val inputTensor = FloatArray(4 * chStride)
            val outputTensor = FloatArray(4 * chStride)
            val tensorShape = longArrayOf(1L, 4L, dimF.toLong(), DIM_T.toLong())

            val ringL = FloatArray(CHUNK_SIZE)
            val ringR = FloatArray(CHUNK_SIZE)
            val outL = FloatArray(CHUNK_SIZE)
            val outR = FloatArray(CHUNK_SIZE)
            // Start with TRIM leading zeros so the first middle slice aligns at input frame 0.
            var ringFill = TRIM

            val outPcmBytes = ByteArray(GEN_SIZE * 4)

            var totalInputFrames = 0L
            var totalOutputFrames = 0L
            var wasMono = channelCount == 1
            var lastReportedPct = -1

            // Streaming linear resampler state (active whenever sampleRate != 44100)
            var inputFrameIdx = -1L
            var resamplePos = 0.0
            var prevL = 0f
            var prevR = 0f
            var hasPrevFrame = false

            fun writeCleanMiddle(maxFramesToWrite: Long) {
                val count = maxFramesToWrite.coerceIn(0L, GEN_SIZE.toLong()).toInt()
                if (count <= 0) return

                var bi = 0
                if (model.outputsVocals) {
                    val vocGain = model.compensate * clampedStrength
                    for (i in 0 until count) {
                        val idx = TRIM + i
                        val l = ringL[idx] - outL[idx] * vocGain
                        val r = ringR[idx] - outR[idx] * vocGain
                        val ls = VocalRemover.softClipToPcm16(l)
                        val rs = VocalRemover.softClipToPcm16(r)
                        outPcmBytes[bi++] = (ls.toInt() and 0xFF).toByte()
                        outPcmBytes[bi++] = ((ls.toInt() shr 8) and 0xFF).toByte()
                        outPcmBytes[bi++] = (rs.toInt() and 0xFF).toByte()
                        outPcmBytes[bi++] = ((rs.toInt() shr 8) and 0xFF).toByte()
                    }
                } else {
                    val mixGain = 1f - clampedStrength
                    val instGain = model.compensate * clampedStrength
                    for (i in 0 until count) {
                        val idx = TRIM + i
                        val l = ringL[idx] * mixGain + outL[idx] * instGain
                        val r = ringR[idx] * mixGain + outR[idx] * instGain
                        val ls = VocalRemover.softClipToPcm16(l)
                        val rs = VocalRemover.softClipToPcm16(r)
                        outPcmBytes[bi++] = (ls.toInt() and 0xFF).toByte()
                        outPcmBytes[bi++] = ((ls.toInt() shr 8) and 0xFF).toByte()
                        outPcmBytes[bi++] = (rs.toInt() and 0xFF).toByte()
                        outPcmBytes[bi++] = ((rs.toInt() shr 8) and 0xFF).toByte()
                    }
                }
                raf?.write(outPcmBytes, 0, count * 4)
                totalOutputFrames += count
            }

            suspend fun runChunk(maxFramesToWrite: Long) {
                currentCoroutineContext().ensureActive()
                stft.forward(ringL, ringR, inputTensor)

                val tensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(inputTensor), tensorShape)
                val results = session!!.run(mapOf(inputName to tensor))
                try {
                    val outOnnx = results[0] as OnnxTensor
                    val fb = outOnnx.floatBuffer
                    fb.rewind()
                    fb.get(outputTensor)
                } finally {
                    results.close()
                    tensor.close()
                }

                stft.inverse(outputTensor, outL, outR)
                writeCleanMiddle(maxFramesToWrite)

                // Shift trailing 2 * TRIM samples so chunks stitch cleanly at GEN_SIZE boundaries.
                System.arraycopy(ringL, GEN_SIZE, ringL, 0, 2 * TRIM)
                System.arraycopy(ringR, GEN_SIZE, ringR, 0, 2 * TRIM)
                ringFill = 2 * TRIM

                if (estimatedTotalOutFrames > 0L) {
                    val pct = ((totalOutputFrames * 98L) / estimatedTotalOutFrames)
                        .toInt()
                        .coerceIn(0, 98)
                    if (pct != lastReportedPct) {
                        lastReportedPct = pct
                        onProgress(pct)
                    }
                }
            }

            suspend fun pushTargetSample(l: Float, r: Float) {
                ringL[ringFill] = l
                ringR[ringFill] = r
                ringFill++
                totalInputFrames++
                if (ringFill == CHUNK_SIZE) {
                    runChunk(GEN_SIZE.toLong())
                }
            }

            suspend fun pushDecodedSample(l: Float, r: Float) {
                if (sampleRate == TARGET_SAMPLE_RATE) {
                    pushTargetSample(l, r)
                    return
                }

                inputFrameIdx++
                if (!hasPrevFrame) {
                    prevL = l
                    prevR = r
                    hasPrevFrame = true
                    pushTargetSample(l, r)
                    resamplePos = sampleRate.toDouble() / TARGET_SAMPLE_RATE.toDouble()
                    return
                }

                val step = sampleRate.toDouble() / TARGET_SAMPLE_RATE.toDouble()
                while (resamplePos <= inputFrameIdx.toDouble()) {
                    val frac = (resamplePos - (inputFrameIdx - 1L).toDouble())
                        .toFloat()
                        .coerceIn(0f, 1f)
                    val outSampleL = prevL + (l - prevL) * frac
                    val outSampleR = prevR + (r - prevR) * frac
                    pushTargetSample(outSampleL, outSampleR)
                    resamplePos += step
                }
                prevL = l
                prevR = r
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
                                    pushDecodedSample(l, r)
                                }
                            } else {
                                val shortBuf = outBuf.asShortBuffer()
                                val frames = shortBuf.remaining() / ch
                                for (f in 0 until frames) {
                                    val base = f * ch
                                    val l = shortBuf.get(base) / 32768f
                                    val r = if (ch >= 2) shortBuf.get(base + 1) / 32768f else l
                                    pushDecodedSample(l, r)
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

            // Zero-pad and flush final chunk(s) until every input frame is written.
            while (totalOutputFrames < totalInputFrames) {
                currentCoroutineContext().ensureActive()
                for (i in ringFill until CHUNK_SIZE) {
                    ringL[i] = 0f
                    ringR[i] = 0f
                }
                val remaining = totalInputFrames - totalOutputFrames
                runChunk(remaining)
            }

            val dataBytes = totalOutputFrames * 4L
            raf.seek(0L)
            VocalRemover.writeWavHeader(raf, TARGET_SAMPLE_RATE, 2, dataBytes)
            raf.close()
            raf = null

            val finalDurationMs = (totalOutputFrames * 1000L) / TARGET_SAMPLE_RATE
            onProgress(100)
            succeeded = true
            VocalRemover.ProcessResult(
                outputFile = outputWavFile,
                durationMs = finalDurationMs,
                sampleRate = TARGET_SAMPLE_RATE,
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
            try {
                session?.close()
            } catch (_: Exception) { }
            try {
                opts.close()
            } catch (_: Exception) { }
            if (!succeeded && outputWavFile.exists()) {
                outputWavFile.delete()
            }
        }
    }

    private fun MediaFormat.getIntegerSafe(key: String, default: Int): Int {
        return try {
            if (containsKey(key)) getInteger(key) else default
        } catch (_: Exception) {
            default
        }
    }

    /**
     * Exact PyTorch-compatible STFT / ISTFT for n_fft = 6144, hop = 1024, configurable dim_f.
     * Uses a 3 x 2048 mixed-radix FFT with precomputed twiddle tables and periodic Hann window.
     */
    private class MdxStft(private val dimF: Int) {
        private val chStride = dimF * DIM_T

        private val hannWindow = FloatArray(N_FFT) { i ->
            (0.5 - 0.5 * cos(2.0 * PI * i / N_FFT)).toFloat()
        }

        private val cosTable = FloatArray(N_FFT) { i -> cos(2.0 * PI * i / N_FFT).toFloat() }
        private val sinTable = FloatArray(N_FFT) { i -> sin(2.0 * PI * i / N_FFT).toFloat() }

        private val bitRev = IntArray(SUB_FFT)
        private val padded = FloatArray(PADDED_LEN)
        private val olaBuf = FloatArray(PADDED_LEN)
        private val winSum = FloatArray(PADDED_LEN)

        private val frameR = FloatArray(N_FFT)
        private val frameI = FloatArray(N_FFT)
        private val r0 = FloatArray(SUB_FFT)
        private val i0 = FloatArray(SUB_FFT)
        private val r1 = FloatArray(SUB_FFT)
        private val i1 = FloatArray(SUB_FFT)
        private val r2 = FloatArray(SUB_FFT)
        private val i2 = FloatArray(SUB_FFT)

        init {
            var j = 0
            for (i in 1 until SUB_FFT) {
                var bit = SUB_FFT shr 1
                while ((j and bit) != 0) {
                    j = j xor bit
                    bit = bit shr 1
                }
                j = j xor bit
                bitRev[i] = j
            }

            for (t in 0 until DIM_T) {
                val off = t * HOP_LENGTH
                for (i in 0 until N_FFT) {
                    val w = hannWindow[i]
                    winSum[off + i] += w * w
                }
            }
            for (i in 0 until PADDED_LEN) {
                if (winSum[i] < 1e-8f) winSum[i] = 1e-8f
            }
        }

        fun forward(inL: FloatArray, inR: FloatArray, outTensor: FloatArray) {
            forwardChannel(inL, outTensor, chReal = 0, chImag = 1)
            forwardChannel(inR, outTensor, chReal = 2, chImag = 3)
        }

        fun inverse(inTensor: FloatArray, outL: FloatArray, outR: FloatArray) {
            inverseChannel(inTensor, chReal = 0, chImag = 1, outL)
            inverseChannel(inTensor, chReal = 2, chImag = 3, outR)
        }

        private fun forwardChannel(src: FloatArray, outTensor: FloatArray, chReal: Int, chImag: Int) {
            for (i in 0 until TRIM) {
                padded[TRIM - 1 - i] = src[i + 1]
                padded[TRIM + CHUNK_SIZE + i] = src[CHUNK_SIZE - 2 - i]
            }
            System.arraycopy(src, 0, padded, TRIM, CHUNK_SIZE)

            val realBase = chReal * chStride
            val imagBase = chImag * chStride

            for (t in 0 until DIM_T) {
                val off = t * HOP_LENGTH
                for (i in 0 until N_FFT) {
                    frameR[i] = padded[off + i] * hannWindow[i]
                    frameI[i] = 0f
                }

                fft6144(inverse = false)

                // Zero bins 0..2 per UVR MDX-Net convention
                outTensor[realBase + t] = 0f
                outTensor[imagBase + t] = 0f
                outTensor[realBase + DIM_T + t] = 0f
                outTensor[imagBase + DIM_T + t] = 0f
                outTensor[realBase + 2 * DIM_T + t] = 0f
                outTensor[imagBase + 2 * DIM_T + t] = 0f

                for (k in 3 until dimF) {
                    val idx = k * DIM_T + t
                    outTensor[realBase + idx] = frameR[k]
                    outTensor[imagBase + idx] = frameI[k]
                }
            }
        }

        private fun inverseChannel(inTensor: FloatArray, chReal: Int, chImag: Int, dst: FloatArray) {
            olaBuf.fill(0f)
            val realBase = chReal * chStride
            val imagBase = chImag * chStride

            for (t in 0 until DIM_T) {
                // Zero full spectrum first so bins >= dimF stay zero for models with dimF < N_FFT/2.
                frameR.fill(0f)
                frameI.fill(0f)

                frameR[0] = inTensor[realBase + t]
                frameI[0] = 0f

                for (k in 1 until dimF) {
                    val idx = k * DIM_T + t
                    val vr = inTensor[realBase + idx]
                    val vi = inTensor[imagBase + idx]
                    frameR[k] = vr
                    frameI[k] = vi
                    val mirror = N_FFT - k
                    frameR[mirror] = vr
                    frameI[mirror] = -vi
                }

                fft6144(inverse = true)

                val off = t * HOP_LENGTH
                for (i in 0 until N_FFT) {
                    olaBuf[off + i] += frameR[i] * hannWindow[i]
                }
            }

            for (i in 0 until CHUNK_SIZE) {
                dst[i] = olaBuf[TRIM + i] / winSum[TRIM + i]
            }
        }

        private fun fft6144(inverse: Boolean) {
            var s = 0
            for (m in 0 until SUB_FFT) {
                r0[m] = frameR[s]; i0[m] = frameI[s]
                r1[m] = frameR[s + 1]; i1[m] = frameI[s + 1]
                r2[m] = frameR[s + 2]; i2[m] = frameI[s + 2]
                s += 3
            }

            fft2048(r0, i0, inverse)
            fft2048(r1, i1, inverse)
            fft2048(r2, i2, inverse)

            val w3R = -0.5f
            val w3I = if (inverse) SQRT3_OVER_2 else -SQRT3_OVER_2
            val w32R = -0.5f
            val w32I = -w3I

            for (k in 0 until SUB_FFT) {
                val t1r = cosTable[k]
                val t1i = if (inverse) sinTable[k] else -sinTable[k]
                val k2 = k shl 1
                val t2r = cosTable[k2]
                val t2i = if (inverse) sinTable[k2] else -sinTable[k2]

                val ar = r0[k]; val ai = i0[k]
                val br = r1[k] * t1r - i1[k] * t1i
                val bi = r1[k] * t1i + i1[k] * t1r
                val cr = r2[k] * t2r - i2[k] * t2i
                val ci = r2[k] * t2i + i2[k] * t2r

                frameR[k] = ar + br + cr
                frameI[k] = ai + bi + ci

                frameR[k + SUB_FFT] = ar + (br * w3R - bi * w3I) + (cr * w32R - ci * w32I)
                frameI[k + SUB_FFT] = ai + (br * w3I + bi * w3R) + (cr * w32I + ci * w32R)

                frameR[k + 2 * SUB_FFT] = ar + (br * w32R - bi * w32I) + (cr * w3R - ci * w3I)
                frameI[k + 2 * SUB_FFT] = ai + (br * w32I + bi * w32R) + (cr * w3I + ci * w3R)
            }

            if (inverse) {
                val invN = 1f / N_FFT
                for (i in 0 until N_FFT) {
                    frameR[i] *= invN
                    frameI[i] *= invN
                }
            }
        }

        private fun fft2048(re: FloatArray, im: FloatArray, inverse: Boolean) {
            for (i in 1 until SUB_FFT) {
                val j = bitRev[i]
                if (i < j) {
                    val tr = re[i]; re[i] = re[j]; re[j] = tr
                    val ti = im[i]; im[i] = im[j]; im[j] = ti
                }
            }

            var len = 2
            var stride = N_FFT / 2
            while (len <= SUB_FFT) {
                val half = len shr 1
                var i = 0
                while (i < SUB_FFT) {
                    var tblIdx = 0
                    for (k in 0 until half) {
                        val wr = cosTable[tblIdx]
                        val wi = if (inverse) sinTable[tblIdx] else -sinTable[tblIdx]
                        val u = i + k
                        val v = u + half
                        val ur = re[u]; val ui = im[u]
                        val vr = re[v] * wr - im[v] * wi
                        val vi = re[v] * wi + im[v] * wr
                        re[u] = ur + vr; im[u] = ui + vi
                        re[v] = ur - vr; im[v] = ui - vi
                        tblIdx += stride
                    }
                    i += len
                }
                len = len shl 1
                stride = stride shr 1
            }
        }
    }
}
