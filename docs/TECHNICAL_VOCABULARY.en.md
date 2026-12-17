# Local Technical Vocabulary & Conservative Post-ASR Correction (Standalone Module)

## 1. Scope and Boundaries

This standalone module implements **built-in standard technical vocabulary + local session material candidate extraction + user-managed custom terms and confirmed aliases**, with **original transcripts always preserved**:

- **Post-ASR text layer only**: It is NOT SenseVoice model-level hotword injection and does not swap or alter the offline ASR model.
- **Strictly offline & zero paid APIs**: Never calls LLMs or network endpoints, and never uploads or logs resumes, JDs, project materials, or transcripts.
- **Original transcript preserved**: `TechnicalVocabularyCorrectionResult` always returns `originalText`, `suggestedText`, and structured `matches` (original span, replacement, match basis, and same-sentence technical context evidence).
- **No automatic error learning**: Built-in seed entries ship with `aliases: []`. Material candidates default to `PENDING_CONFIRMATION` and never participate in correction until explicitly confirmed by the user.

## 2. Seed Audit (158 Terms) & Provenance Scope

Bundled asset: [`app/src/main/assets/technical_vocabulary_seed.json`](../app/src/main/assets/technical_vocabulary_seed.json)

- **Counts by category**: 158 terms total (`ai`: 32, `backend`: 38, `cloud`: 29, `database`: 19, `frontend`: 17, `mobile`: 23).
- **Audit summary**:
  - Case-insensitive deduplication: 0 duplicates; 158 unique deterministic IDs.
  - Canonical casing preserved across standard technical forms (`MySQL`, `Spring Boot`, `gRPC`, `pgvector`, `vLLM`, `sherpa-onnx`, `Node.js`, `B+ Tree`, `CI/CD`).
  - Ambiguity tagging: 35 terms overlapping with ordinary English words or short acronyms (`Go`, `Rust`, `Room`, `Spring`, `Flow`, `REST`, `SQL`, `Service`, `Secret`, `Pod`, `React`, `Agent`, `Whisper`, `ACID`, `AI`, `RAG`, etc.) are explicitly flagged `ambiguous: true` to block blind prose replacements.
  - Default aliases: empty (`[]`) on all 158 built-in entries.
- **Provenance notice**: Compiled from the coordinator seed list and common domain naming across 6 technical categories, with reference links scoped to:
  - `https://spring.io/projects/spring-cloud/`
  - `https://redis.io/docs/latest/develop/data-types/`
  - `https://kubernetes.io/docs/concepts/overview/components/`
  - We explicitly do **not** claim that all 158 entries were individually web-verified.

## 3. Storage & Safety Guarantees

- **App-private atomic persistence**: Stored under `Context.filesDir/technical_vocabulary/vocabulary_v1.json` (completely isolated from API keys, resumes, ADB keys, project library, and history).
- **Atomic save / preserve-old-on-failure**: Writes to `.tmp` with `fd.sync()`, copies prior valid file to `.bak`, and atomically swaps; validation or IO failures never overwrite existing valid user data.
- **Bounded schema (v1)**: Enforces maximum JSON payload size (`512 KB`), maximum user entries (`500`), maximum aliases per term (`12`), and field lengths.
- **Safe import/export**: Operates on bounded in-memory JSON strings only (no arbitrary file path access). Imports always validate and produce a `TechnicalVocabularyImportPreview` requiring explicit user confirmation before writing.

## 4. Integration Contract for OpenCode

The Prepare screen exposes a Local Technical Vocabulary entry backed by one application-scoped controller. The live transcript collector applies active entries and the legacy normalizer to the copy submitted to the answer queue. `TranscriptState.finalized` remains the original ASR text. Candidates extracted from resume, JD, or project material require explicit user confirmation before they can affect correction.

- **Management Screen Entrypoint**: `TechnicalVocabularyScreen(controller, sessionMaterialText, onBack, onExportJsonToExternal, onRequestExternalImportJson)`
- **Post-ASR Normalization Entrypoint**: `TechnicalVocabularyIntegration.normalizeTranscript(text, entries, contextHints)` or `TechnicalVocabularyIntegration.normalizeWithOptionalLegacy(text, entries, contextHints, ::normalizeTechnicalTerms)`

### 4.1 Spoken technical terms, self-introduction and manual correction

- Conservative aliases normalize `JUC`, `J U C`, and `j.u.c` to canonical `JUC` within word boundaries while keeping the original raw transcript (`TranscriptState.finalized` and raw correction text) inspectable. Word-boundary guards prevent rewriting ordinary English words such as `true` or `Jack` into `JUC`.
- When recognition is low-confidence or a correction is wrong, edit the question in the Live **transcription and manual input** area and submit it; manual submission prefers the newest typed question and is not overridden by an old transcript or previous question.
- Spoken opening requests such as `Self-introduction`, `The first question, please do a self-introduction in English.`, and `Please introduce yourself in English.` are recognized as general/project questions so they are not ignored and manually re-submitted against an old question.

## 5. Known Limits

1. Local post-ASR conservative corrections only; no hotwords are injected into the SenseVoice model. Phonetic aliases require user confirmation and technical context.
2. The integrated candidate passed offline compilation, unit tests, assemble, and lint; it has not been installed on a device, and `connectedAndroidTest` was not run. The JUC/self-introduction changes were verified by JVM regressions and compilation only; real-device/accents ASR output and a full paid answer flow after manual correction have not been verified on a physical device.
