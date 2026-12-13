package com.interviewassistant.android

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Arrays
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

internal enum class SpeakerIdentity(val key: String) {
    SELF("self"),
    OTHER("other"),
    UNCERTAIN("uncertain"),
}

/**
 * Conservative multi-segment speaker merge: only returns SELF when segments agree on SELF;
 * mixed SELF+OTHER degrades to UNCERTAIN so interviewer questions are never dropped.
 */
internal fun mergeSpeakerIdentity(previous: SpeakerIdentity, next: SpeakerIdentity): SpeakerIdentity = when {
    previous == SpeakerIdentity.UNCERTAIN -> next
    next == SpeakerIdentity.UNCERTAIN -> previous
    previous == next -> previous
    else -> SpeakerIdentity.UNCERTAIN
}

internal data class SpeakerVerificationResult(
    val identity: SpeakerIdentity,
    val similarity: Float,
    val voicedMillis: Int,
)

/**
 * Compact numeric acoustic speaker profile stored strictly on-device.
 * Contains ONLY statistical MFCC/spectral/pitch summaries — never raw audio or waveforms.
 */
internal data class VoiceprintProfile(
    val version: Int = PROFILE_VERSION,
    val enrolledAtEpochMs: Long,
    val voicedMillis: Int,
    val featureMean: FloatArray,
    val featureStd: FloatArray,
    val medianPitchHz: Float,
    val pitchIqrHz: Float,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is VoiceprintProfile) return false
        return version == other.version &&
            enrolledAtEpochMs == other.enrolledAtEpochMs &&
            voicedMillis == other.voicedMillis &&
            featureMean.contentEquals(other.featureMean) &&
            featureStd.contentEquals(other.featureStd) &&
            medianPitchHz == other.medianPitchHz &&
            pitchIqrHz == other.pitchIqrHz
    }

    override fun hashCode(): Int {
        var result = version
        result = 31 * result + enrolledAtEpochMs.hashCode()
        result = 31 * result + voicedMillis
        result = 31 * result + featureMean.contentHashCode()
        result = 31 * result + featureStd.contentHashCode()
        result = 31 * result + medianPitchHz.hashCode()
        result = 31 * result + pitchIqrHz.hashCode()
        return result
    }

    companion object {
        const val PROFILE_VERSION: Int = 1
    }
}

/**
 * Real on-device 16 kHz mono PCM acoustic feature extractor and speaker verifier (ASR-07).
 *
 * Signal processing pipeline:
 * 1. Pre-emphasis (0.97) + 25 ms Hamming window (400 samples), 10 ms hop (160 samples).
 * 2. Energy-based voice activity detection so silence/noise frames are excluded.
 * 3. 512-point Radix-2 FFT -> 24-band Mel filterbank (80 Hz - 7600 Hz) -> log Mel -> 12 MFCCs (c1..c12).
 * 4. Frame spectral centroid, 85% rolloff, zero-crossing rate, and autocorrelation F0 pitch (75-380 Hz).
 * 5. Pooled mean + std vector (30 dims) + pitch statistics for three-way classification: SELF / OTHER / UNCERTAIN.
 *
 * Privacy guarantee: operates purely on transient in-memory PCM and never uploads or persists raw audio.
 */
internal object SpeakerVoiceprintEngine {
    const val SAMPLE_RATE: Int = 16_000
    private const val FRAME_SIZE: Int = 400 // 25 ms
    private const val HOP_SIZE: Int = 160 // 10 ms
    private const val FFT_SIZE: Int = 512
    private const val NUM_MEL_FILTERS: Int = 24
    private const val NUM_MFCC: Int = 12
    const val BASE_FEATURE_DIM: Int = NUM_MFCC + 3 // 12 MFCC + centroid + rolloff + zcr
    const val FEATURE_DIM: Int = BASE_FEATURE_DIM * 2 // mean + std = 30 dims

    private const val MIN_VOICED_RMS: Float = 0.008f
    const val MIN_ENROLL_VOICED_MS: Int = 1_600
    const val MIN_VERIFY_VOICED_MS: Int = 380

    private const val SELF_THRESHOLD: Float = 0.78f
    private const val OTHER_THRESHOLD: Float = 0.58f

    private val hammingWindow: FloatArray by lazy {
        FloatArray(FRAME_SIZE) { i ->
            (0.54 - 0.46 * cos(2.0 * PI * i / (FRAME_SIZE - 1))).toFloat()
        }
    }

    private val melFilterbank: Array<FloatArray> by lazy { buildMelFilterbank() }
    private val dctMatrix: Array<FloatArray> by lazy { buildDctMatrix() }

    private data class AcousticDescriptor(
        val voicedMillis: Int,
        val meanAndStd: FloatArray,
        val frameFeatures: List<FloatArray>,
        val medianPitchHz: Float,
        val pitchIqrHz: Float,
    )

    fun enrollFromPcmBytes(pcmBytes: ByteArray, nowEpochMs: Long = System.currentTimeMillis()): Result<VoiceprintProfile> {
        if (pcmBytes.size < FRAME_SIZE * 2) {
            return Result.failure(IllegalArgumentException("录音过短，请清晰朗读 3 秒以上"))
        }
        val samples = pcmBytesToShorts(pcmBytes)
        return try {
            enrollFromPcm(samples, nowEpochMs)
        } finally {
            Arrays.fill(samples, 0.toShort())
        }
    }

    fun enrollFromPcm(samples: ShortArray, nowEpochMs: Long = System.currentTimeMillis()): Result<VoiceprintProfile> {
        val descriptor = extractDescriptor(samples)
        if (descriptor.voicedMillis < MIN_ENROLL_VOICED_MS) {
            return Result.failure(
                IllegalArgumentException("有效人声不足（需至少 ${MIN_ENROLL_VOICED_MS / 1000.0} 秒），请在安静环境下清晰朗读"),
            )
        }

        // Compute intra-speaker variability across overlapping sub-windows (~60 frames = 600 ms)
        val subVectors = ArrayList<FloatArray>()
        val frames = descriptor.frameFeatures
        val windowFrames = 60
        val stepFrames = 30
        if (frames.size >= windowFrames) {
            var start = 0
            while (start + windowFrames <= frames.size) {
                subVectors.add(poolFrameStats(frames.subList(start, start + windowFrames)))
                start += stepFrames
            }
        }
        val featureStd = FloatArray(FEATURE_DIM) { dim ->
            if (subVectors.size >= 2) {
                var sum = 0.0
                for (vec in subVectors) sum += vec[dim]
                val mean = sum / subVectors.size
                var sq = 0.0
                for (vec in subVectors) {
                    val d = vec[dim] - mean
                    sq += d * d
                }
                sqrt(sq / subVectors.size).toFloat().coerceAtLeast(0.18f)
            } else {
                0.35f
            }
        }

        return Result.success(
            VoiceprintProfile(
                version = VoiceprintProfile.PROFILE_VERSION,
                enrolledAtEpochMs = nowEpochMs,
                voicedMillis = descriptor.voicedMillis,
                featureMean = descriptor.meanAndStd,
                featureStd = featureStd,
                medianPitchHz = descriptor.medianPitchHz,
                pitchIqrHz = descriptor.pitchIqrHz,
            ),
        )
    }

    fun verify(pcmBytes: ByteArray, profile: VoiceprintProfile?): SpeakerVerificationResult {
        if (profile == null || pcmBytes.size < FRAME_SIZE * 2) {
            return SpeakerVerificationResult(SpeakerIdentity.UNCERTAIN, 0f, 0)
        }
        val samples = pcmBytesToShorts(pcmBytes)
        return try {
            verifySamples(samples, profile)
        } finally {
            Arrays.fill(samples, 0.toShort())
        }
    }

    fun verifySamples(samples: ShortArray, profile: VoiceprintProfile?): SpeakerVerificationResult {
        if (profile == null || profile.featureMean.size != FEATURE_DIM || profile.featureStd.size != FEATURE_DIM) {
            return SpeakerVerificationResult(SpeakerIdentity.UNCERTAIN, 0f, 0)
        }
        val descriptor = extractDescriptor(samples)
        if (descriptor.voicedMillis < MIN_VERIFY_VOICED_MS) {
            return SpeakerVerificationResult(SpeakerIdentity.UNCERTAIN, 0f, descriptor.voicedMillis)
        }

        val mfccCosine = cosineSimilarity(
            descriptor.meanAndStd,
            profile.featureMean,
            offset = 0,
            length = NUM_MFCC,
        )
        // Map cosine [-1, 1] -> [0, 1] with steep emphasis on high vocal tract similarity
        val mfccCosineScore = ((mfccCosine + 1f) * 0.5f).coerceIn(0f, 1f)

        var weightedSqDist = 0.0
        for (i in 0 until FEATURE_DIM) {
            val denom = max(profile.featureStd[i], 0.20f)
            val diff = (descriptor.meanAndStd[i] - profile.featureMean[i]) / denom
            weightedSqDist += (diff * diff).coerceAtMost(25.0f)
        }
        val rmsZ = sqrt(weightedSqDist / FEATURE_DIM)
        val distributionScore = exp(-(rmsZ * rmsZ) / 6.5).toFloat().coerceIn(0f, 1f)

        val hasValidPitch = profile.medianPitchHz in 70f..400f && descriptor.medianPitchHz in 70f..400f
        val combinedSimilarity = if (hasValidPitch) {
            val semitoneDiff = abs(12.0 * log2(descriptor.medianPitchHz.toDouble() / profile.medianPitchHz.toDouble()))
            val pitchTolerance = max(3.5, (profile.pitchIqrHz.toDouble() / max(profile.medianPitchHz, 1f).toDouble()) * 18.0)
            val pitchScore = exp(-(semitoneDiff / pitchTolerance) * (semitoneDiff / pitchTolerance)).toFloat().coerceIn(0f, 1f)
            (0.45f * mfccCosineScore + 0.25f * distributionScore + 0.30f * pitchScore).coerceIn(0f, 1f)
        } else {
            (0.62f * mfccCosineScore + 0.38f * distributionScore).coerceIn(0f, 1f)
        }

        val identity = when {
            combinedSimilarity >= SELF_THRESHOLD -> SpeakerIdentity.SELF
            combinedSimilarity <= OTHER_THRESHOLD -> SpeakerIdentity.OTHER
            else -> SpeakerIdentity.UNCERTAIN
        }
        return SpeakerVerificationResult(
            identity = identity,
            similarity = combinedSimilarity,
            voicedMillis = descriptor.voicedMillis,
        )
    }

    fun voicedMillisEstimate(samples: ShortArray, count: Int = samples.size): Int {
        var voicedFrames = 0
        var offset = 0
        while (offset + FRAME_SIZE <= count) {
            var energy = 0.0
            for (i in 0 until FRAME_SIZE) {
                val v = samples[offset + i] / 32768.0
                energy += v * v
            }
            if (sqrt(energy / FRAME_SIZE) >= MIN_VOICED_RMS) voicedFrames++
            offset += HOP_SIZE
        }
        return voicedFrames * 10
    }

    private fun extractDescriptor(samples: ShortArray): AcousticDescriptor {
        if (samples.size < FRAME_SIZE) {
            return AcousticDescriptor(0, FloatArray(FEATURE_DIM), emptyList(), 0f, 0f)
        }
        val frameFeatures = ArrayList<FloatArray>()
        val pitches = ArrayList<Float>()
        val real = DoubleArray(FFT_SIZE)
        val imag = DoubleArray(FFT_SIZE)
        val powerSpec = DoubleArray(FFT_SIZE / 2 + 1)
        val melEnergies = DoubleArray(NUM_MEL_FILTERS)
        val rawFrame = FloatArray(FRAME_SIZE)

        var offset = 0
        while (offset + FRAME_SIZE <= samples.size) {
            var energySum = 0.0
            var zcrCount = 0
            for (i in 0 until FRAME_SIZE) {
                val sample = samples[offset + i] / 32768.0f
                rawFrame[i] = sample
                energySum += sample * sample
                if (i > 0 && ((rawFrame[i] >= 0f) != (rawFrame[i - 1] >= 0f))) zcrCount++
            }
            val rms = sqrt(energySum / FRAME_SIZE).toFloat()
            if (rms >= MIN_VOICED_RMS) {
                // Pre-emphasis + Hamming window into FFT buffer
                Arrays.fill(real, 0.0)
                Arrays.fill(imag, 0.0)
                real[0] = (rawFrame[0] * hammingWindow[0]).toDouble()
                for (i in 1 until FRAME_SIZE) {
                    val pre = rawFrame[i] - 0.97f * rawFrame[i - 1]
                    real[i] = (pre * hammingWindow[i]).toDouble()
                }
                fftRadix2(real, imag)

                var totalPower = 0.0
                var weightedFreqSum = 0.0
                for (bin in 0..FFT_SIZE / 2) {
                    val p = real[bin] * real[bin] + imag[bin] * imag[bin]
                    powerSpec[bin] = p
                    totalPower += p
                    weightedFreqSum += bin * p
                }

                // Spectral centroid & 85% rolloff normalized to [0, 1]
                val halfBins = (FFT_SIZE / 2).toFloat()
                val centroid = if (totalPower > 1e-12) ((weightedFreqSum / totalPower) / halfBins).toFloat() else 0f
                var cumulative = 0.0
                var rolloffBin = 0
                val rolloffTarget = totalPower * 0.85
                for (bin in 0..FFT_SIZE / 2) {
                    cumulative += powerSpec[bin]
                    if (cumulative >= rolloffTarget) {
                        rolloffBin = bin
                        break
                    }
                }
                val rolloff = rolloffBin / halfBins
                val zcr = zcrCount.toFloat() / FRAME_SIZE

                // Log Mel energies
                for (m in 0 until NUM_MEL_FILTERS) {
                    var sum = 0.0
                    val filter = melFilterbank[m]
                    for (bin in filter.indices) {
                        val w = filter[bin]
                        if (w != 0f) sum += powerSpec[bin] * w
                    }
                    melEnergies[m] = ln(sum + 1e-10)
                }

                // DCT-II -> MFCC c1..c12 (skip c0 which is pure loudness/gain!)
                val feat = FloatArray(BASE_FEATURE_DIM)
                for (k in 0 until NUM_MFCC) {
                    var acc = 0.0
                    val row = dctMatrix[k]
                    for (m in 0 until NUM_MEL_FILTERS) {
                        acc += melEnergies[m] * row[m]
                    }
                    feat[k] = acc.toFloat()
                }
                feat[NUM_MFCC] = centroid
                feat[NUM_MFCC + 1] = rolloff
                feat[NUM_MFCC + 2] = zcr
                frameFeatures.add(feat)

                val f0 = estimatePitchHz(rawFrame)
                if (f0 > 0f) pitches.add(f0)
            }
            offset += HOP_SIZE
        }

        val voicedMillis = frameFeatures.size * 10
        if (frameFeatures.isEmpty()) {
            return AcousticDescriptor(0, FloatArray(FEATURE_DIM), emptyList(), 0f, 0f)
        }
        val pooled = poolFrameStats(frameFeatures)
        val (medianPitch, iqrPitch) = if (pitches.size >= 5) {
            pitches.sort()
            val q25 = pitches[pitches.size / 4]
            val q50 = pitches[pitches.size / 2]
            val q75 = pitches[(pitches.size * 3) / 4]
            q50 to (q75 - q25).coerceAtLeast(8f)
        } else {
            0f to 0f
        }

        return AcousticDescriptor(
            voicedMillis = voicedMillis,
            meanAndStd = pooled,
            frameFeatures = frameFeatures,
            medianPitchHz = medianPitch,
            pitchIqrHz = iqrPitch,
        )
    }

    private fun poolFrameStats(frames: List<FloatArray>): FloatArray {
        val out = FloatArray(FEATURE_DIM)
        val count = frames.size.toDouble()
        for (d in 0 until BASE_FEATURE_DIM) {
            var sum = 0.0
            for (f in frames) sum += f[d]
            val mean = sum / count
            var sq = 0.0
            for (f in frames) {
                val delta = f[d] - mean
                sq += delta * delta
            }
            out[d] = mean.toFloat()
            out[BASE_FEATURE_DIM + d] = sqrt(sq / count).toFloat()
        }
        return out
    }

    private fun estimatePitchHz(frame: FloatArray): Float {
        // Vocal pitch range: 75 Hz (lag ~213) .. 380 Hz (lag ~42) at 16 kHz
        val minLag = SAMPLE_RATE / 380
        val maxLag = min(SAMPLE_RATE / 75, FRAME_SIZE - 40)
        var energy0 = 0.0
        for (i in frame.indices) energy0 += frame[i] * frame[i]
        if (energy0 < 1e-6) return 0f

        var bestLag = -1
        var bestCorr = 0.0
        for (lag in minLag..maxLag) {
            var num = 0.0
            var denomA = 0.0
            var denomB = 0.0
            val limit = FRAME_SIZE - lag
            for (i in 0 until limit) {
                val a = frame[i].toDouble()
                val b = frame[i + lag].toDouble()
                num += a * b
                denomA += a * a
                denomB += b * b
            }
            val denom = sqrt(denomA * denomB)
            if (denom > 1e-9) {
                val corr = num / denom
                if (corr > bestCorr) {
                    bestCorr = corr
                    bestLag = lag
                }
            }
        }
        return if (bestLag > 0 && bestCorr >= 0.42) SAMPLE_RATE.toFloat() / bestLag else 0f
    }

    private fun cosineSimilarity(a: FloatArray, b: FloatArray, offset: Int, length: Int): Float {
        var dot = 0.0
        var normA = 0.0
        var normB = 0.0
        for (i in offset until offset + length) {
            val av = a[i].toDouble()
            val bv = b[i].toDouble()
            dot += av * bv
            normA += av * av
            normB += bv * bv
        }
        val denom = sqrt(normA * normB)
        return if (denom > 1e-12) (dot / denom).toFloat().coerceIn(-1f, 1f) else 0f
    }

    private fun pcmBytesToShorts(pcmBytes: ByteArray): ShortArray {
        val sampleCount = pcmBytes.size / 2
        val buffer = ByteBuffer.wrap(pcmBytes, 0, sampleCount * 2).order(ByteOrder.LITTLE_ENDIAN)
        return ShortArray(sampleCount) { buffer.short }
    }

    private fun fftRadix2(real: DoubleArray, imag: DoubleArray) {
        val n = real.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = real[i]; real[i] = real[j]; real[j] = tr
                val ti = imag[i]; imag[i] = imag[j]; imag[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2.0 * PI / len
            val wLenRe = cos(ang)
            val wLenIm = sin(ang)
            var i = 0
            while (i < n) {
                var wRe = 1.0
                var wIm = 0.0
                for (k in 0 until len / 2) {
                    val uRe = real[i + k]
                    val uIm = imag[i + k]
                    val vRe = real[i + k + len / 2] * wRe - imag[i + k + len / 2] * wIm
                    val vIm = real[i + k + len / 2] * wIm + imag[i + k + len / 2] * wRe
                    real[i + k] = uRe + vRe
                    imag[i + k] = uIm + vIm
                    real[i + k + len / 2] = uRe - vRe
                    imag[i + k + len / 2] = uIm - vIm
                    val nextRe = wRe * wLenRe - wIm * wLenIm
                    wIm = wRe * wLenIm + wIm * wLenRe
                    wRe = nextRe
                }
                i += len
            }
            len = len shl 1
        }
    }

    private fun hzToMel(hz: Double): Double = 2595.0 * kotlin.math.log10(1.0 + hz / 700.0)
    private fun melToHz(mel: Double): Double = 700.0 * (Math.pow(10.0, mel / 2595.0) - 1.0)

    private fun buildMelFilterbank(): Array<FloatArray> {
        val lowMel = hzToMel(80.0)
        val highMel = hzToMel(7600.0)
        val melPoints = DoubleArray(NUM_MEL_FILTERS + 2) { i ->
            lowMel + (highMel - lowMel) * i / (NUM_MEL_FILTERS + 1)
        }
        val binPoints = IntArray(NUM_MEL_FILTERS + 2) { i ->
            val hz = melToHz(melPoints[i])
            ((FFT_SIZE + 1) * hz / SAMPLE_RATE).toInt().coerceIn(0, FFT_SIZE / 2)
        }
        return Array(NUM_MEL_FILTERS) { m ->
            val filter = FloatArray(FFT_SIZE / 2 + 1)
            val left = binPoints[m]
            val center = binPoints[m + 1]
            val right = binPoints[m + 2]
            if (center > left) {
                for (bin in left until center) {
                    filter[bin] = (bin - left).toFloat() / (center - left)
                }
            }
            if (right > center) {
                for (bin in center until right) {
                    filter[bin] = (right - bin).toFloat() / (right - center)
                }
            }
            filter
        }
    }

    private fun buildDctMatrix(): Array<FloatArray> = Array(NUM_MFCC) { k ->
        // c1..c12 (index k -> cepstral order k+1)
        val order = k + 1
        DoubleArray(NUM_MEL_FILTERS) { m ->
            cos(PI * order * (m + 0.5) / NUM_MEL_FILTERS)
        }.map { it.toFloat() }.toFloatArray()
    }
}
