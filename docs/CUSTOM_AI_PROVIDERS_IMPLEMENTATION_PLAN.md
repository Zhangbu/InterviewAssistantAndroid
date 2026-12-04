# Custom AI Providers Implementation Plan

> **For agentic workers:** This plan is being executed inline by the authorized OpenCode implementer on `feature/custom-ai-providers`.

**Goal:** Add encrypted, selectable text provider profiles and model choices across all text AI features. The searchable catalog, native Claude route and explicit ASR migration in beta.2 extend the initial implementation steps below. See [current requirements and acceptance](CUSTOM_AI_PROVIDERS_REQUIREMENTS.md).

**Architecture:** Extend the existing encrypted credential JSON with custom profiles and active selection while retaining legacy DeepSeek and Doubao fields. Build and validate immutable OpenAI-compatible request snapshots centrally; route interview, resume, and project requests through that boundary. Keep ASR selection separate and guard settings mutations while any text generation is active.

**Tech Stack:** Kotlin, Android Keystore AES/GCM, Compose Material 3, OkHttp, org.json, JUnit.

---

## Files and responsibilities

- `CredentialStore.kt`: persisted legacy and custom profiles, validation and safe profile representation.
- `InterviewAnswer.kt`: generic request snapshot, URL normalization, headers/body, SSE errors.
- `InterviewViewModel.kt`: credential normalization, active profile gating, snapshots for interview/resume, busy state.
- `ProjectLibraryViewModel.kt`: selected profile for summaries and request lifecycle.
- `PlaybackCaptureService.kt`: independent ASR readiness and DeepSeek-only credential use.
- `MainActivity.kt`: grouped profile/model editor and privacy disclosure.
- `app/src/test/...`: focused offline store/model/network/routing tests using constructed credentials.
- `README.md`, `README.en.md`, `docs/USAGE.zh-CN.md`, `docs/USAGE.en.md`: supported setup and data-flow documentation.
- `docs/CUSTOM_AI_PROVIDERS_REQUIREMENTS.md`: acceptance criteria.

## Sequence

1. Add pure provider/profile/request configuration types and endpoint validation; cover valid versioned URLs and invalid URLs with unit tests.
2. Extend encrypted JSON persistence without changing the Android Keystore key; cover legacy read, round-trip, custom profile/model selection and deletion fallback.
3. Generalize request creation and SSE handling; test headers, endpoint, model/body, and omission of DeepSeek-only fields.
4. Route interview answer, resume summary, and project summary through selected profile snapshots; validate text setup independently of ASR configuration.
5. Fix ASR readiness so Doubao can work without a DeepSeek text key and custom text credentials are never forwarded to DeepSeek transcription.
6. Add settings UI for provider CRUD/model selection with disabled mutation during text work, masked API keys, clear validation, and privacy disclosure.
7. Update Chinese/English user documentation and run the authorized offline/build/lint/security checks; prepare feature branch commit and PR for review.

## Verification

Use local fake credentials and mocked request construction only. Run focused unit tests, then `testDebugUnitTest`, `assembleDebug`, and `lintDebug` in the specified sanitized temporary build copy. Scan the working tree and commit history for secrets before pushing. Do not merge the PR.
