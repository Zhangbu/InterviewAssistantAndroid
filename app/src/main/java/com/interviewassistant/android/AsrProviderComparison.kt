package com.interviewassistant.android

import java.util.Locale

/**
 * AI-17 / LIVE-18: formatted same-sample ASR provider comparison report.
 * Pure formatting over [AsrProviderMetricsSnapshot]; never touches audio or network.
 */
internal fun formatAsrProviderComparisonReport(
    snapshots: List<AsrProviderMetricsSnapshot>,
    title: String = "Realtime ASR Provider Comparison (Offline Same-Sample Regression)",
): String = buildString {
    appendLine("# $title")
    appendLine()
    appendLine(
        "| Provider | Usage (ms) | First-char p50 (ms) | First-char p95 (ms) | " +
            "First-char avg (ms) | Accuracy | Missed answers | Cross-question bleed | Duplicate requests |",
    )
    appendLine("| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |")
    snapshots.forEach { snapshot ->
        val p50 = snapshot.firstCharLatencyP50Ms?.toString() ?: "-"
        val p95 = snapshot.firstCharLatencyP95Ms?.toString() ?: "-"
        val avg = snapshot.firstCharLatencyAvgMs?.let { String.format(Locale.US, "%.1f", it) } ?: "-"
        val accuracy = if (snapshot.accuracySampleCount == 0) {
            "-"
        } else {
            String.format(Locale.US, "%.3f", snapshot.transcriptAccuracyScore)
        }
        appendLine(
            "| ${AsrBenchmarkProvider.displayNameFor(snapshot.providerId)} (`${snapshot.providerId}`) " +
                "| ${snapshot.usageDurationMs} | $p50 | $p95 | $avg | $accuracy " +
                "| ${snapshot.missedAnswers} | ${snapshot.crossQuestionBleed} | ${snapshot.duplicateRequests} |",
        )
    }
}

internal fun formatAsrProviderComparisonText(
    snapshots: List<AsrProviderMetricsSnapshot>,
    title: String = "Realtime ASR Provider Comparison (Offline Same-Sample Regression)",
): String = buildString {
    appendLine(title)
    appendLine(
        "provider | usage_ms | first_char_p50_ms | first_char_p95_ms | first_char_avg_ms | " +
            "accuracy | missed | bleed | duplicate",
    )
    snapshots.forEach { snapshot ->
        val p50 = snapshot.firstCharLatencyP50Ms?.toString() ?: "-"
        val p95 = snapshot.firstCharLatencyP95Ms?.toString() ?: "-"
        val avg = snapshot.firstCharLatencyAvgMs?.let { String.format(Locale.US, "%.1f", it) } ?: "-"
        val accuracy = if (snapshot.accuracySampleCount == 0) {
            "-"
        } else {
            String.format(Locale.US, "%.3f", snapshot.transcriptAccuracyScore)
        }
        appendLine(
            "${snapshot.providerId} | ${snapshot.usageDurationMs} | $p50 | $p95 | $avg | $accuracy | " +
                "${snapshot.missedAnswers} | ${snapshot.crossQuestionBleed} | ${snapshot.duplicateRequests}",
        )
    }
}
