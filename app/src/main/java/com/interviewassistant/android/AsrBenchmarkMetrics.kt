package com.interviewassistant.android

import java.text.Normalizer
import kotlin.math.ceil

/**
 * AI-17 / LIVE-18: per-provider ASR benchmark metrics for offline regression and comparison.
 *
 * Privacy / safety contract:
 * - Local, in-memory only. No audio, transcript, or metric is uploaded anywhere.
 * - Never opens a network connection and never triggers a paid ASR request by itself.
 * - Usage intervals are closed explicitly on provider switch/stop; switching to the already-active
 *   provider is a no-op so repeated callbacks cannot double-count time.
 */
internal enum class AsrBenchmarkProvider(val id: String, val displayName: String) {
    LOCAL(LOCAL_ASR_ID, "Local SenseVoice"),
    DOUBAO(DOUBAO_ASR_ID, "Doubao"),
    DEEPSEEK(DEEPSEEK_ASR_ID, "DeepSeek ASR"),
    QWEN_REALTIME(QWEN_ASR_ID, "Qwen3-ASR-Flash-Realtime"),
    FUN_ASR_REALTIME(FUN_ASR_ID, "Fun-ASR-Realtime"),
    TENCENT_REALTIME(TENCENT_ASR_ID, "Tencent Cloud Realtime ASR");

    companion object {
        fun fromId(providerId: String): AsrBenchmarkProvider? =
            entries.firstOrNull { it.id == normalizeProviderId(providerId) }

        fun displayNameFor(providerId: String): String =
            fromId(providerId)?.displayName ?: providerId.trim()

        fun orderIndex(providerId: String): Int =
            entries.indexOfFirst { it.id == normalizeProviderId(providerId) }
                .takeIf { it >= 0 } ?: Int.MAX_VALUE
    }
}

internal fun normalizeProviderId(providerId: String): String = providerId.trim().lowercase()

/** Immutable per-provider metrics snapshot. */
internal data class AsrProviderMetricsSnapshot(
    val providerId: String,
    val usageDurationMs: Long = 0L,
    val firstCharLatencyMs: List<Long> = emptyList(),
    val transcriptAccuracyScore: Double = 0.0,
    val accuracySampleCount: Int = 0,
    val missedAnswers: Int = 0,
    val crossQuestionBleed: Int = 0,
    val duplicateRequests: Int = 0,
    val active: Boolean = false,
) {
    val firstCharLatencyAvgMs: Double?
        get() = firstCharLatencyMs.takeIf { it.isNotEmpty() }?.average()

    val firstCharLatencyP50Ms: Long?
        get() = latencyPercentile(firstCharLatencyMs, 50.0)

    val firstCharLatencyP95Ms: Long?
        get() = latencyPercentile(firstCharLatencyMs, 95.0)
}

/**
 * Thread-safe, clock-injectable accumulator for per-provider ASR usage, latency and quality metrics.
 */
internal class AsrProviderMetricsTracker(
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private data class Accumulator(
        var usageDurationMs: Long = 0L,
        val firstCharLatencyMs: MutableList<Long> = ArrayList(),
        var accuracySum: Double = 0.0,
        var accuracySamples: Int = 0,
        var missedAnswers: Int = 0,
        var crossQuestionBleed: Int = 0,
        var duplicateRequests: Int = 0,
    )

    private val lock = Any()
    private val accumulators = LinkedHashMap<String, Accumulator>()
    private var activeProviderId: String? = null
    private var activeSinceMs: Long? = null

    private fun accumulatorLocked(providerId: String): Accumulator =
        accumulators.getOrPut(normalizeProviderId(providerId)) { Accumulator() }

    /**
     * Closes the previous provider's active usage interval (if any) and starts [providerId]'s interval
     * at the current clock time. Selecting the already-active provider is a no-op.
     */
    fun switchProvider(providerId: String) {
        val next = normalizeProviderId(providerId)
        require(next.isNotEmpty()) { "ASR provider id must not be blank" }
        synchronized(lock) {
            if (activeProviderId == next) return
            val now = clockMs()
            closeActiveLocked(now)
            activeProviderId = next
            activeSinceMs = now
            accumulatorLocked(next)
        }
    }

    /** Closes the active usage interval and leaves no provider active. Idempotent. */
    fun stop() {
        synchronized(lock) {
            closeActiveLocked(clockMs())
            activeProviderId = null
            activeSinceMs = null
        }
    }

    /** Closes the active interval only when it belongs to [providerId]. */
    fun stopProvider(providerId: String) {
        val id = normalizeProviderId(providerId)
        synchronized(lock) {
            if (activeProviderId != id) return
            closeActiveLocked(clockMs())
            activeProviderId = null
            activeSinceMs = null
        }
    }

    private fun closeActiveLocked(nowMs: Long) {
        val current = activeProviderId ?: return
        val since = activeSinceMs ?: return
        val elapsed = (nowMs - since).coerceAtLeast(0L)
        if (elapsed > 0L) accumulatorLocked(current).usageDurationMs += elapsed
        activeSinceMs = nowMs
    }

    fun recordFirstCharLatency(providerId: String, latencyMs: Long) {
        val id = normalizeProviderId(providerId)
        if (id.isEmpty()) return
        synchronized(lock) {
            val samples = accumulatorLocked(id).firstCharLatencyMs
            samples += latencyMs.coerceAtLeast(0L)
            while (samples.size > MAX_LATENCY_SAMPLES) samples.removeAt(0)
        }
    }

    /** Records normalized character/word accuracy against a reference transcript. Returns the score. */
    fun recordTranscriptAccuracy(providerId: String, reference: String, hypothesis: String): Double {
        val score = transcriptAccuracyScore(reference, hypothesis)
        recordTranscriptAccuracyScore(providerId, score)
        return score
    }

    fun recordTranscriptAccuracyScore(providerId: String, score: Double) {
        val id = normalizeProviderId(providerId)
        if (id.isEmpty()) return
        synchronized(lock) {
            val acc = accumulatorLocked(id)
            acc.accuracySum += score.coerceIn(0.0, 1.0)
            acc.accuracySamples += 1
        }
    }

    fun recordMissedAnswer(providerId: String, count: Int = 1) {
        if (count <= 0) return
        val id = normalizeProviderId(providerId)
        if (id.isEmpty()) return
        synchronized(lock) { accumulatorLocked(id).missedAnswers += count }
    }

    fun recordCrossQuestionBleed(providerId: String, count: Int = 1) {
        if (count <= 0) return
        val id = normalizeProviderId(providerId)
        if (id.isEmpty()) return
        synchronized(lock) { accumulatorLocked(id).crossQuestionBleed += count }
    }

    fun recordDuplicateRequest(providerId: String, count: Int = 1) {
        if (count <= 0) return
        val id = normalizeProviderId(providerId)
        if (id.isEmpty()) return
        synchronized(lock) { accumulatorLocked(id).duplicateRequests += count }
    }

    fun snapshot(providerId: String): AsrProviderMetricsSnapshot = synchronized(lock) {
        snapshotLocked(normalizeProviderId(providerId), clockMs())
    }

    /** Snapshots all tracked providers in stable benchmark order (known providers first). */
    fun snapshots(): List<AsrProviderMetricsSnapshot> = synchronized(lock) {
        val now = clockMs()
        accumulators.keys
            .sortedWith(compareBy<String> { AsrBenchmarkProvider.orderIndex(it) }.thenBy { it })
            .map { snapshotLocked(it, now) }
    }

    fun usageDurationsMs(): Map<String, Long> =
        snapshots().associate { it.providerId to it.usageDurationMs }

    fun reset() = synchronized(lock) {
        accumulators.clear()
        activeProviderId = null
        activeSinceMs = null
    }

    private fun snapshotLocked(providerId: String, nowMs: Long): AsrProviderMetricsSnapshot {
        val acc = accumulators[providerId]
        val isActive = activeProviderId == providerId
        val activeElapsed = if (isActive) {
            activeSinceMs?.let { (nowMs - it).coerceAtLeast(0L) } ?: 0L
        } else {
            0L
        }
        val usage = (acc?.usageDurationMs ?: 0L) + activeElapsed
        val accuracy = acc?.takeIf { it.accuracySamples > 0 }?.let { it.accuracySum / it.accuracySamples } ?: 0.0
        return AsrProviderMetricsSnapshot(
            providerId = providerId,
            usageDurationMs = usage,
            firstCharLatencyMs = acc?.firstCharLatencyMs?.toList().orEmpty(),
            transcriptAccuracyScore = accuracy,
            accuracySampleCount = acc?.accuracySamples ?: 0,
            missedAnswers = acc?.missedAnswers ?: 0,
            crossQuestionBleed = acc?.crossQuestionBleed ?: 0,
            duplicateRequests = acc?.duplicateRequests ?: 0,
            active = isActive,
        )
    }

    private companion object {
        const val MAX_LATENCY_SAMPLES = 1_024
    }
}

/** Normalizes text for accuracy comparison: NFKC, case-folded, punctuation/whitespace removed. */
internal fun normalizeTranscriptForAccuracy(text: String): String {
    val normalized = Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase()
    val out = StringBuilder(normalized.length)
    for (ch in normalized) {
        if (ch.isLetterOrDigit()) out.append(ch)
    }
    return out.toString()
}

/** Normalized character/word accuracy in [0.0, 1.0] via Levenshtein similarity. */
internal fun transcriptAccuracyScore(reference: String, hypothesis: String): Double {
    val ref = normalizeTranscriptForAccuracy(reference)
    val hyp = normalizeTranscriptForAccuracy(hypothesis)
    if (ref.isEmpty() && hyp.isEmpty()) return 1.0
    if (ref.isEmpty() || hyp.isEmpty()) return 0.0
    val distance = levenshteinDistance(ref, hyp)
    return (1.0 - distance.toDouble() / maxOf(ref.length, hyp.length)).coerceIn(0.0, 1.0)
}

private fun levenshteinDistance(a: String, b: String): Int {
    if (a == b) return 0
    var previous = IntArray(b.length + 1) { it }
    var current = IntArray(b.length + 1)
    for (i in 1..a.length) {
        current[0] = i
        for (j in 1..b.length) {
            val cost = if (a[i - 1] == b[j - 1]) 0 else 1
            current[j] = minOf(previous[j] + 1, current[j - 1] + 1, previous[j - 1] + cost)
        }
        val swap = previous
        previous = current
        current = swap
    }
    return previous[b.length]
}

/** Nearest-rank percentile (p in 0..100); null for an empty sample set. */
internal fun latencyPercentile(samples: List<Long>, percentile: Double): Long? {
    if (samples.isEmpty()) return null
    val sorted = samples.sorted()
    val clamped = percentile.coerceIn(0.0, 100.0)
    val rank = ceil(clamped / 100.0 * sorted.size).toInt().coerceIn(1, sorted.size)
    return sorted[rank - 1]
}
