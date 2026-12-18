# Realtime ASR Comparison & Regression (AI-17 / LIVE-18)

## Scope

This guide covers the offline same-sample regression suite and the optional, user-authorized
real-audio comparison workflow for the realtime ASR providers:

- Local offline SenseVoice (`local`)
- Doubao (`doubao`)
- Qwen3-ASR-Flash-Realtime (`qwen_realtime`)
- Fun-ASR-Realtime (`fun_asr_realtime`)
- Tencent Cloud Realtime ASR (`tencent_realtime`)

The benchmark metrics tracker also supports DeepSeek ASR (`deepseek`) for completeness. Metrics
are local-only, in-memory, and never uploaded. The tracker never opens a network connection and
never triggers a paid ASR request by itself.

## Offline same-sample regression suite

The deterministic suite lives in
`app/src/test/java/com/interviewassistant/android/AsrProviderComparisonRegressionTest.kt`.
It replays the exact same synthetic interview samples through each provider's real protocol
parser using fake WebSocket transports:

1. English technical question (distributed lock / Redis).
2. Chinese-English mixed question with technical terms (Kubernetes / Redis / Spring Boot / SQL).
3. Multi-turn follow-up separated by pause boundaries (JVM garbage collection → follow-up).
4. Transient reconnect and duplicate-final injection (Kafka message ordering).

Finalized outputs from `TranscriptStore` are fed through the real `QuestionQueue` and
`SpokenQuestionSession` pipeline. The suite asserts, separately per provider:

- normalized transcript accuracy against the reference transcript;
- first-character latency samples (p50 / p95 / average);
- missed answers == 0;
- cross-question bleed == 0;
- duplicate answer requests == 0;
- per-provider usage duration isolated across provider switches;
- Markdown and plain-text comparison report generation.

Run it with:

```bash
./gradlew testDebugUnitTest --tests "com.interviewassistant.android.AsrProviderComparisonRegressionTest"
```

To run the full unit test suite:

```bash
./gradlew testDebugUnitTest
```

The tests are fully offline: no real keys are required, no audio leaves the JVM, and no paid API
is contacted.

## Metrics recorded per provider

`AsrProviderMetricsTracker` (`AsrBenchmarkMetrics.kt`) records for each provider id:

| Metric | Meaning |
| --- | --- |
| `usageDurationMs` | Active usage interval accumulated on provider start/switch/stop; switching to the same provider is a no-op and stopped trackers never keep counting. |
| `firstCharLatencyMs` | Per-utterance first partial/final latency samples, with nearest-rank p50/p95 and average. |
| `transcriptAccuracyScore` | Normalized character/word accuracy (NFKC, case-folded, punctuation/whitespace removed, Levenshtein similarity) averaged over recorded samples. |
| `missedAnswers` | Questions expected from the shared samples that did not produce an answer request. |
| `crossQuestionBleed` | Answer requests or prompts that picked up a topic from a different turn. |
| `duplicateRequests` | Duplicate final events that reached the answer-request pipeline. |

`LiveDiagnosticsSnapshot` exposes `providerUsageDurationMs` and
`LiveDiagnosticsRecorder.providerMetricsSnapshots()` for local inspection. The exported
`live-diagnostics-v1` manifest schema is unchanged; provider metrics are not added to the export
manifest.

## Optional user-authorized real-audio comparison

Real-audio comparison is **optional** and must be explicitly initiated by the user. Follow these
rules:

1. **No parallel uploads.** Run one provider at a time. Switching providers must stop the
   previous realtime session first; never keep two paid WebSocket sessions open for the same
   comparison run.
2. **No automatic paid switching.** The app never enables, switches to, or falls back to another
   paid ASR provider automatically. Each provider must be selected explicitly in Settings with
   its own credentials.
3. **Use your own credentials and quota.** Configure only the provider you intend to test, verify
   its free-tier/quota/billing state in the provider console, and never commit real keys or audio.
4. **Same sample set.** Use the same short interview recording or live read-aloud script for each
   provider so accuracy and latency are comparable.
5. **Inspect locally.** Use the local diagnostics screen to compare provider usage durations and
   export diagnostics only when you explicitly choose to. Nothing is uploaded automatically.

Recommended comparison procedure:

1. Start with the offline regression suite above to verify protocol/pipeline behavior.
2. For one provider, configure its ASR credentials in Settings and select it explicitly.
3. Record or play the shared sample script, then stop the session and note transcript accuracy,
   first-character latency, missed answers, cross-question bleed, and duplicate requests.
4. Fully stop the session before selecting the next provider; confirm the previous usage interval
   closed in local diagnostics.
5. Repeat for each provider you are authorized to test and compare the resulting snapshots.
