<div align="center">

# InterviewAssistant Android

**Your phone listens to the questions and drafts the answers — an Android interview assistant that captures meeting audio, transcribes questions, and generates editable suggested answers, all on the phone.**

</div>

## ⚡ Get a first result in three steps

1. **Install**: [Download the latest APK](https://github.com/tokayye/InterviewAssistantAndroid/releases/latest), install it on an Android 10+ phone, and open the app.
2. **Open the demo**: On **Prepare**, tap **Offline preview answer · No API call** in the **Live Interview Assist** card.
3. **See the result**: The app switches to **实时** (Live) and displays a sample answer with one conclusion and three talking points.

This route needs no API key, resume, or meeting pairing. It shows a fixed sample, not an AI-generated response, and makes no AI service call.

**Ready for a real interview session?** Import a resume, add a job description, and configure a text model and transcription mode. On-phone meeting capture needs Android 11+ and Wireless debugging pairing. Follow the [English tutorial](docs/USAGE.en.md); online AI requests may incur charges.

<div align="center">

![InterviewAssistant Android](docs/assets/banner.png)

[![Android CI](https://github.com/tokayye/InterviewAssistantAndroid/actions/workflows/android.yml/badge.svg)](https://github.com/tokayye/InterviewAssistantAndroid/actions/workflows/android.yml)
[![Release automation](https://github.com/tokayye/InterviewAssistantAndroid/actions/workflows/release.yml/badge.svg)](https://github.com/tokayye/InterviewAssistantAndroid/actions/workflows/release.yml)
[![Secret scan](https://github.com/tokayye/InterviewAssistantAndroid/actions/workflows/secrets.yml/badge.svg)](https://github.com/tokayye/InterviewAssistantAndroid/actions/workflows/secrets.yml)
[![Release](https://img.shields.io/github/v/release/tokayye/InterviewAssistantAndroid?include_prereleases)](https://github.com/tokayye/InterviewAssistantAndroid/releases)
[![Downloads](https://img.shields.io/github/downloads/tokayye/InterviewAssistantAndroid/total)](https://github.com/tokayye/InterviewAssistantAndroid/releases)
[![Stars](https://img.shields.io/github/stars/tokayye/InterviewAssistantAndroid)](https://github.com/tokayye/InterviewAssistantAndroid)
[![License: MIT](https://img.shields.io/github/license/tokayye/InterviewAssistantAndroid)](LICENSE)
![Android 10+](https://img.shields.io/badge/Android-10%2B-3DDC84?logo=android&logoColor=white)
![Kotlin](https://img.shields.io/badge/Kotlin-2.1.10-7F52FF?logo=kotlin&logoColor=white)

[📥 Download the APK](https://github.com/tokayye/InterviewAssistantAndroid/releases) · [📖 English tutorial](docs/USAGE.en.md) · [简体中文](README.md)

</div>

---

## ✨ What it does

No more scrambling to note down questions mid-interview: the phone captures meeting playback audio → transcribes each question in real time → generates an editable suggested answer grounded in your resume and the job description, shown in a floating overlay you can read and tweak at any moment. Documents and the overlay are managed locally on the phone; speech recognition and AI answers use service credentials you configure yourself.

## 📱 Screen guide

- **Prepare** shows capture and transcription status. Start live assistance, open the offline demo, or choose **Mock Interview** to practice one question at a time and review your answers. You can also open **Screenshot Q&A** to pick gallery screenshots and analyze algorithm, SQL, code-review, and architecture questions with local OCR or a vision model (v0.0.12 formal release), or open **Job Analysis** to manage multiple jobs with a compact interview-progress dropdown, auto-fill job and company details from an explicit URL or screenshot action, and view resume–job match, skill gaps, predicted technical questions, self-introductions in different lengths, smart questions to ask, and real-project STAR material via local offline or AI analysis (v0.0.13 in development).
- **Live** shows transcribed questions and suggested answers. You can edit and resubmit a question or turn on the floating overlay.
- **History** persists live and mock interview sessions on-device across restarts, with editable company/position/round metadata, full-text search, question-by-question review (strictly separating AI suggestions from your actual answers with manual supplement support), user-triggered whole-session AI review, opt-in timestamped/source-attributed transcript timelines, SAF exports (Markdown, paginated PDF, JSON), cross-device backup & idempotent restore, and retention/deletion/recording controls.

On **Prepare**, look under **Preparation & connection**. Open **Session materials** to add your resume, job description, and project files. Use **Meeting capture & connection diagnostics** to test audio and **Model config** to choose text, vision, and transcription models.

## 🚀 Highlights

- 🎧 **Capture meeting audio on the phone:** Android 11+ can pair through built-in Wireless ADB and start capture on the phone, without a PC ADB bridge or Shizuku. Shizuku is an explicit fallback. Core app features remain available on Android 10.
- 🎛️ **Meeting capture is separate from online processing:** “Capture meeting audio only” checks phone playback capture without starting a transcription provider. “Start assistance” starts the selected transcription and answer flow.
- 📝 **Voice Engine 2.0 (offline & online ASR + semantic detection + personal read-aloud calibration):** Choose on-device SenseVoice, Doubao streaming transcription, or DeepSeek audio recognition. Includes mixed Chinese-English technical hotword correction, local dynamic candidate extraction from resume/JD/project materials (pending explicit user confirmation), conservative context-bounded post-ASR correction (preserving low-confidence text and guarding names, ordinary English, acronyms, and code while always keeping raw transcripts inspectable), smart fragment merging with timeout, semantic question detection with anti-false-trigger guards, short follow-up context inheritance (“Why?”, “How is that implemented?”), and zero-extra-cost Chinese meaning for English questions piggybacked on the first line of the existing answer request (preserving the original English question). Technical Vocabulary also includes lightweight personal read-aloud calibration reusing only local offline SenseVoice ASR after explicit mic permission (zero network/paid APIs, zero saved recordings, not model training and not guaranteed for other speakers, isolated from live Q&A and voiceprints), extracting reliable Chinese-anchored differences into the editable/deletable local vocabulary only after per-item user confirmation.
- 🎙️ **Optional on-device voiceprint & local ASR model management:** Optionally authorize and enroll or one-tap clear your voiceprint locally using compact numeric acoustic features only (zero upload of audio or voiceprints, zero persistent raw recordings) to classify Self / Other / Uncertain in mixed audio while ensuring Uncertain speech never drops questions. Local ASR supports switching between the default SenseVoice INT8 weights and manually SAF-imported official FP32 `model.onnx` weights reusing verified `tokens.txt` (verified locally by exact byte size, SHA-256, and runtime load check with automatic fallback to INT8 on error; no untrusted auto-downloads).
- 🗂️ **Interview History & Post-Interview Review (HIS-01–10):** Persists live and mock sessions per session in app-private no-backup storage across restarts, with editable company, position, and round metadata. Transcript timeline storage is opt-in (off by default) and records timestamps, ASR source, and speaker only after explicit authorization. Question-by-question review strictly separates **AI Suggested Answers** from **My Actual Answers** (supporting manual entry/supplement); user-triggered whole-session AI reviews use your configured text model and forbid inferring delivery when candidate answer evidence is absent. Includes full-text search across all history, SAF export to full Markdown, paginated CJK/English PDF, and JSON, cross-device plaintext backup with privacy warning, size/format/checksum validation, and failure-safe idempotent merge, plus confirmed single-session delete, retention periods, recording-off enforcement, and async anti-revival guards.
- 🗣️ **Answers intended for speaking:** Ordinary questions request one conclusion and three short bullet points — ready to say out loud. Explicit coding exercises retain approach, steps, fenced code, and complexity sections.
- 📂 **Interview materials:** Import text-based PDF, DOCX, TXT, or Markdown resumes and project documents, enter the job description, and switch between Chinese and English answer languages. Project excerpts are retrieved locally before being supplied as context to an answer.
- 🪟 **Floating answers:** Drag, collapse, and scroll the overlay; adjust its size and background opacity; and enable automatic height. Android overlay permission is required the first time. Expanded overlays show a persistent compact live-transcript row (partial/final and latest other-party speech while ignored, answering, or after failure; tap to expand/collapse) and a local-mic status/on-off entry at the bottom (unauthorized by default, foreground-only, showing concrete permission/model/conflict/mute/route-change reasons with the immediate-answer fallback).
- 🔁 **Answer reliability:** Recoverable network interruptions, timeouts, 429 and 5xx retry automatically at most twice with backoff and Retry-After; cancellation, topic changes, pause and permanent errors never retry. Partial answers stay visible during retries and are replaced rather than duplicated when new tokens arrive; failures keep received text, and diagnostics use content-free classes. Spoken technical terms normalize JUC/J U C without touching true/Jack, and spoken self-introduction requests enter the normal answer flow.
- 🧠 **Bring your own providers:** Doubao Ark, DeepSeek (defaults to `deepseek-flash`), Qwen, OpenAI, Claude, Gemini, or your own OpenAI-compatible providers. Transcription and text answers are configured separately; Android Keystore protects credentials stored on the device.
- 📚 **Optional remote question library:** Off by default, with no endpoint in the default build. It can be enabled only after building with your own HTTPS service configuration. Regular question generation waits at most two seconds; the Prepare page offers an explicit, cancellable question-bank preparation that can wait up to 120 seconds. Failures distinguish connectivity, HTTP, malformed-response, and timeout cases. Valid hits are reused only within the matching interview session and configuration.
- 👀 **Offline preview:** Show a built-in sample answer without calling a cloud API, so you can learn the interface first.

## 🎯 Mock interview (MOCK-01–11, v0.0.11 formal release)

> **Release status:** the complete mock-interview flow (MOCK-01–11, Jira AI-69–AI-79) is formally released with [`v0.0.11`](https://github.com/tokayye/InterviewAssistantAndroid/releases/tag/v0.0.11) (`versionCode` 39) and is available from [GitHub Releases](https://github.com/tokayye/InterviewAssistantAndroid/releases); release assets, digests, and build metadata are authoritative on the Release page. `v0.0.10` was delivered by a separate question-bank repository, so the Android app upgrades directly from `v0.0.9` (`versionCode` 38) to `v0.0.11` (`versionCode` 39).

**v0.0.11 formal release summary:** adds the complete mock-interview flow (MOCK-01–11), including a dedicated entry, local question bank and filtering, resume-grounded question generation, AI adaptive follow-ups and local knowledge retrieval, TTS read-aloud, local offline voice answers with original-audio replay, safe-finish cleanup, and startup fallback cleanup after abnormal exit.

**Start a mock interview in three steps**

1. On **Prepare**, open **Mock Interview**. Enter a target role, choose 5/10/20 questions and the interview language, and add a job description or select an existing resume/project document (imports are also available in the screen).
2. Optionally choose the interviewer role (technical interviewer / HR / hiring manager / peer engineer), difficulty (junior / intermediate / senior), normal or pressure style, TTS read-aloud, and full-voice mode. After confirming a text model is configured, tap **Generate questions**.
3. Answer each question by typing or with voice input, then confirm. For a voice answer, tapping **Stop recording** flushes the tail audio and local transcription queue and shows a preview of this take; you can append it to an existing draft (preserving existing text without overwriting), keep editing, or type manually. Empty recognition, ASR failures, and timeouts show a reason with retry/record-again/manual-entry hints and keep the original audio replayable. **Replay this answer (local only)** and **Stop replay** are mutually exclusive with recording; results and previews are bound to the current question, so question changes and late callbacks cannot leak into another question. In full-voice mode, stopping also stays on the current question with the visible preview, replay, and editing, and the next question's read-aloud/listening starts only after you explicitly confirm. Confirmation can trigger an adaptive follow-up based on your answer (1 per root in normal mode, 2 in pressure mode, at most 60 questions per session). If you keep editing, clear, or append voice transcript to a confirmed answer, any in-flight follow-up request built from the old answer is invalidated and cancelled; a late old result never inserts, steals focus, or affects other questions, and you can confirm the new answer again (duplicate confirmation of the same pending answer is still suppressed), while the 60-question session cap and per-root follow-up limits remain enforced. When finished, tap **Finish and generate report** to see the overall score, overall and per-question four-dimension scores (technical accuracy, logic/structure, communication, job fit), per-question feedback, expression feedback in English sessions, and weaknesses with targeted-training actions. If recording is active when finishing, confirmation stops it first and preserves the recognized tail. Without a configured text model or with no usable answers, the button reads **Finish session**; confirming ends safely, keeps all drafts, makes no evaluation call, and never fabricates a score report, and the report page allows re-evaluation after configuring a model. Mock sessions and reports are stored in the **History** tab separately from formal meeting history.

**Capabilities and limits**

- Question generation, adaptive follow-ups, evaluation, and weakness training all call the currently selected online text model and may incur provider fees. Without a configured text model, new generation and evaluation requests cannot start. If the model returns invalid JSON or out-of-range values (for example, a four-dimension score that is not an integer from 0 to 100), the app never fabricates a score and preserves existing answer drafts.
- Multi-source generation combines the selected resume, project documents, job description, local knowledge libraries, and the optional remote question bank, and labels each question's source. The remote question bank is off by default and its endpoint is absent from default builds; it is available only after building with your own HTTPS service configuration. Local knowledge retrieval runs on-device.
- Local microphone voice answers reuse the on-device offline ASR model that is already installed and only transcribe answers into drafts. If the model is missing, microphone permission is denied, formal meeting capture is running, or recognition is empty, you can keep typing or fall back to text mode. TTS and full-voice rotation depend on the system TTS engine and local ASR; in full-voice mode microphone listening starts automatically only after a normal completion (`onDone`). Read-aloud failures, missing permission, stopped/interrupted utterances, or audio-focus loss fall back safely to text mode without opening the microphone, while explicit user stop-speaking and interrupt-to-listen keep their original behavior. Whether TTS works offline depends on the device's system TTS engine and voice data. TTS failures distinguish missing engines, missing Chinese/English voice data, playback errors, and interrupted playback, showing the reason with **Retry reading** and **TTS settings** actions (Android 11+ declares TTS service visibility through `<queries>`). Stop, timeout, re-record, finish, question change, backgrounding, exit, or session switch release players/capture and delete temporary audio. If starting a recording fails while preparing the offline model/capture, allocating or protecting the temporary file, or opening the WAV file, the app stops and releases any acquired microphone and ASR resources and cleans up this attempt's temporary file and protection state; a single cleanup failure never blocks other releases or masks the original error and never deletes unrelated files, and the UI returns to a non-recording error state with drafts kept so the user can retry, type manually, or finish safely. If a crash or force-stop bypasses that cleanup, the next app startup scans only direct children of the app-private cache directory `mock_interview_voice/`, safely deletes leftover files with the exact `answer-*.wav` naming shape, skips active recordings, directories/symlinks, and unrelated files, and never traverses or touches other cache or private directories.
- A confirmed answer remains editable while its follow-up is pending: editing, clearing, or appending transcript cancels only that question's old follow-up request and allows re-confirming the new answer. Late callbacks are dropped by request identity and answer snapshot without affecting other concurrent roots, the 60-question cap, per-root limits, or same-answer deduplication.
- The mock-interview microphone and formal meeting audio capture are mutually exclusive, and recording is mutually exclusive with same-question replay; TTS failures, stops, or audio-focus loss only fall back to text mode and keep the microphone closed. v0.0.11 has passed the full unit-test suite, `lintDebug`/`assembleDebug` builds, and the designated acceptance real-device test; however, not all vendor device models or paid online models have been tested on-device.

**Privacy notes**

- Mock settings (role/JD), answer drafts, reports, selected resume/project IDs, and retrieved excerpts and source labels are stored in app-private mock-interview storage and are not written into formal meeting history. The app does not additionally encrypt this text. API credentials remain protected by Android Keystore.
- When you tap generate, follow-up, evaluate, or weakness training, the app sends the role, job description, selected resume/project text, selected local-knowledge excerpts and safe source labels (document title, library name, source type, if any), questions, and answers to the configured text model. Local source locations such as file paths, `path`/`sourcePath`, `sourceUri`, `locator`, and `attribution` are never sent; legacy location fields in cached history are also stripped before saving and sending. Follow-up requests carry the answer snapshot captured when they were started; editing the answer cancels a stale request, but a request already sent may already have reached the provider. When the remote question bank is enabled, preparation/retrieval sends only the role and allowlisted technical keywords extracted from the JD. Process only materials you are authorized to use.
- Local knowledge retrieval and offline speech recognition run on-device; mock-interview original audio is written only to a temporary WAV in the app-private cache directory for same-question local replay, is never uploaded or persisted long-term, and is deleted on re-record, finish, question change, backgrounding, exit, or session switch. If a crash or force-stop leaves files behind, the next app startup deletes only old temporary originals under `mock_interview_voice/` whose names strictly match `answer-*.wav`, skips active recordings and unrelated files, and never traverses other private content. Transcripts enter only on-device drafts and report storage. When read-aloud is stopped or loses audio focus, the app only falls back to local text mode and does not start the microphone automatically. Whether system TTS uses the network is determined by the device's TTS engine. See [PRIVACY.md](PRIVACY.md).

## 🖼️ Screenshot Q&A (IMG-01–09, v0.0.12 formal release)

> **Release status:** Screenshot Q&A (IMG-01–09, Jira AI-80–AI-88) is formally released with [`v0.0.12`](https://github.com/tokayye/InterviewAssistantAndroid/releases/tag/v0.0.12) (`versionCode` 40) and is available from [GitHub Releases](https://github.com/tokayye/InterviewAssistantAndroid/releases); release assets, digests, and build metadata are authoritative on the Release page. `v0.0.12` supports an in-place, same-signing upgrade from `v0.0.11` (`versionCode` 39) and earlier same-signed builds while retaining the stable Debug signature and preserving local data.

**v0.0.12 formal release summary:** adds the complete Screenshot Q&A flow (IMG-01–09), including picking up to 8 screenshots from the gallery, local OCR or explicitly confirmed vision-model recognition, Algorithm/SQL analysis/Code review/Architecture focus, multi-image joint analysis, concise speakable answers, lossless verbatim display, and code blocks with language labels, line numbers, lightweight highlighting, copy, and horizontal scrolling.

**Entry and steps**

1. On **Prepare**, tap the **Screenshot Q&A** card to open a dedicated full-screen page. The top shows the current text model, vision model, and privacy/data-flow summary, with a shortcut to model settings.
2. Tap **Pick from gallery** to choose up to 8 images. Multiple images appear as **Image 1…N** in the selected order and can be moved up/down or removed. Changing images, order, or question type clears stale recognition output and invalidates any pending upload consent.
3. Choose the recognition mode:
   - **Local OCR** (default): reuses the existing on-device OCR (long screenshots are sliced automatically) and never uploads screenshots. After recognition you can proofread and edit the text, then tap **Analyze text only** to send only that text to the current text model. Recognized text is limited to 12,000 characters: OCR output or edits over the limit show an explicit error and keep the full editable text; nothing is silently truncated or sent, and you can analyze only after trimming back within the limit.
   - **Vision model**: first checks whether the selected vision provider/model is available. Tapping **Recognize with vision model (confirm upload)** only opens a confirmation dialog listing the provider/model (`name · model`), the target service endpoint (the concrete request URL), image count, order, and question type. Screenshots are compressed and sent only after you tap **Upload and analyze**. Confirmation binds the concrete target endpoint, provider identity, model, protocol, focus, and image order — not just the display name; changing model settings/base URL before or after confirmation, or switching to a same-named provider at another address, invalidates the old confirmation and refuses to send until you confirm again. Tapping **Cancel (do not upload)**, dismissing the dialog, or changing images/order/question type/mode never encodes or sends images. Every vision upload requires a fresh confirmation; a confirmed authorization is consumed once the request starts and cannot be reused after completion.
4. Choose a question-type focus: Auto / Algorithm / SQL / Code review / Architecture. Local OCR and vision share the same concise answering rules: give the key conclusion directly in speakable form, list only minimal points when necessary, never restate the question or material, never add question-recognition/proofreading sections, and never produce a full document or long derivation; answer multiple questions one by one by number without dropping any; algorithm answers keep the core approach, runnable code, and time/space complexity; SQL keeps key issues, optimized SQL, and index/execution-plan points; code review lists issues by severity with fixes; architecture gives core components, data flow, trade-offs, risks, and countermeasures. Required code/SQL stays complete and copyable and is never mechanically truncated. The display layer performs no lossy Markdown stripping and shows prose exactly as the model emitted it (including leading-space comparisons, `> x`, `>= 10`, `> 0`, `>>`, inline code, power expressions such as `2**3**2`, question numbers, and Markdown markers), while fenced code blocks stay complete; conciseness is enforced only by the prompt, never by display-side rewriting or truncation. Both paths get the concise key answer directly from the selected model: local OCR sends only recognized text to the current text model, and vision sends the confirmed screenshots to the current vision model; no second summarization or extra model request is added, and conciseness depends on how well the selected model follows the prompt. Multi-image prompts ask the model to analyze images jointly in the shown order, handling continuations, overlaps, and conflicts without inventing missing content.
5. While a request runs you can cancel it and keep selected images and generated content. Leaving the Screenshot Q&A page, opening model settings, or the app entering the background (`onStop`, including launching the system photo picker) cancels active local OCR or network requests and invalidates both pending and already-confirmed upload consent; late callbacks can never restore results. Returning from or cancelling the system photo picker keeps the current images, OCR draft, and existing content. Failures keep partial output and show a redacted reason with retry. Code blocks show the language label, line numbers, lightweight syntax highlighting, a per-block **Copy code** button (copies the complete, untruncated code), and horizontal scrolling for long lines.

**Limits and failure handling**

- Up to 8 screenshots per selection. Exceeding the limit shows an error without replacing the current selection; an empty selection keeps existing content. Image URIs are kept only for this page session; if the process is reclaimed, pick the images again.
- Concise answers are produced directly by the selected model following the prompt: no second summarization model call is added and answers are never mechanically truncated; actual length depends on how well the model follows the prompt. The display layer performs no lossy stripping or truncation: prose and fenced code blocks are shown verbatim (including leading comparison operators/variables, `>=`, `> 0`, `>>`, inline code, and power expressions), and unclosed streaming code fences are kept as code blocks.
- Vision recognition requires a configured credential and a model explicitly marked as supporting image input. Missing keys, disabled vision capability, or unsupported protocols show guidance to use local OCR and never encode or send images.
- Vision requests are subject to compressed payload-size and slice limits; exceeding them recommends local OCR. Vision/text failures, empty OCR text, or image decode failures show the reason and keep images/generated content; late OCR or model callbacks after cancellation are ignored.
- Syntax highlighting is lightweight and does not cover every grammar of every language, but copying is always complete.

**Verification scope**

- `v0.0.12` has passed the offline full JVM unit-test run (909/909, including Screenshot Q&A display-fidelity, concise-prompt, consent-binding, lifecycle-cancellation, request, and endpoint regressions), `:app:lintDebug` (0 errors), the offline `:app:assembleDebug` build, `git diff --check`, the `gitleaks` secret scan (0 leaks), and the designated acceptance real-device test. The real-device test used the acceptance build package and is not equivalent to a formal tagged release artifact or formal-signature real-device test; the signature, digests, and build metadata of the formal release artifact are authoritative on the GitHub Release page and in `build-info.txt`. Not all vendor device models, all paid online models, or all real provider/large-image/multi-image combinations have been tested.

**Privacy and data flow**

- Local OCR runs entirely on-device and never uploads screenshots.
- Text analysis sends only the visible, editable recognized text plus the focus and system prompt to the current text model; screenshots are not sent. Over-limit text (more than 12,000 characters) is flagged explicitly and kept in full; truncated content is never sent.
- Vision analysis sends the confirmed screenshots (in the confirmed order and count) and prompt to the provider/model and concrete target endpoint shown in the confirmation dialog only after explicit confirmation; the dialog never shows the API key. Consent binds the concrete target endpoint, provider identity, model, protocol, focus, and image order; editing a base URL or switching to a same-named provider at a different address is refused and requires a fresh confirmation, and each confirmation is single-use. Changing images, order, question type, or recognition mode, cancelling, leaving the page, opening model settings, or the app entering the background (`onStop`) invalidates pending and confirmed consent and cancels active OCR/network requests; late results are ignored while images and OCR drafts are preserved.
- Screenshots may contain personal information; process only images you are authorized to use. Online requests may incur provider fees. The app does not log or print image content, recognized text, API keys, or model responses. See [PRIVACY.md](PRIVACY.md).

## 🧭 Job Analysis (JOB-01–08, v0.0.13 in development)

> **Release status:** Job Analysis (JOB-01–08, Jira AI-89–AI-96) is integrated on the `v0.0.13` development branch; the app display version remains `v0.0.12` (`versionCode` 40) and has not been released. It awaits post-integration incremental independent review, real-device installation verification, and item-by-item user acceptance. Release assets and digests are authoritative on GitHub Releases.

**Scope (JOB-01–08)**

- **JOB-01 Multiple jobs & interview progress:** Save up to 20 jobs with title, interview progress (Saved / Applied / Screening / Interview 1 / Interview 2 / Final interview / HR interview / Offer / Closed), and notes; interview progress is a single-line **Interview progress** label with a compact current-stage dropdown badge that opens the full 9-stage list for easy, clearly readable selection; switch between jobs and delete the current job (with confirmation).
- **JOB-02 Company details, public sources & auto-fill:** Manually record company name, industry, location, size, source note, and talking points offline by default. On the **Job** tab you can also explicitly tap **Fetch URL and auto-fill** or choose **1–3 screenshots** to auto-fill. Auto-fill only updates non-empty fields recognized by the model (job title, company name, industry, location, company size, focus areas, job description); unrecognized fields and existing notes/analysis results are never cleared. The public URL is appended to the source note while preserving existing text; the fields updated in this run are listed explicitly, and failures, cancellation or late callbacks never overwrite or clear existing fields. For common public job pages it also extracts embedded JSON-LD `JobPosting` and OpenGraph/description metadata and merges them with the visible body, deduplicated.
- **JOB-03 Resume–job match:** Compare the selected resume with this job's JD for a 0–100 match score, matched skills, gap skills, and gap explanations/suggestions.
- **JOB-04 Skill gaps:** List skills required by the JD but not evidenced in the resume, with prioritized suggestions to close them.
- **JOB-05 Predicted technical questions:** Predict technical interview questions from the JD and resume with key answer points.
- **JOB-06 Self-introductions in different lengths:** Generate about 30-second, 1-minute, and 2-minute introductions using only real facts from the selected resume; no experience is invented.
- **JOB-07 Smart questions to ask:** Suggest questions for the interviewer based on the role, company notes, JD, and current interview stage (with purpose/stage hints).
- **JOB-08 Real-project STAR material:** Build STAR stories only from excerpts of the selected resume and project materials; missing fields are explicitly marked as not stated in the source. No experience, numbers, or results are invented. AI results are verified field by field: the evidence quote must match the original materials verbatim, and every non-empty STAR field (Situation/Task/Action/Result) must appear verbatim in the matched source with exact letter case and internal whitespace preserved (only leading/trailing edge whitespace may be trimmed), otherwise it is downgraded to not stated. The project/source name comes only from a real local resume or project material that actually contains the verified evidence; fabricated model sources are rejected, and entries with no verifiable field are dropped.

**Entry and steps**

1. On **Prepare**, tap the **Job Analysis** card to open a dedicated full-screen page. The top shows the current text model and privacy/data-flow summary, with a shortcut to model settings. First import and select a resume and optionally project materials under **Materials**; Match, Intro, and STAR use only those materials.
2. Tap **New job** and fill in the title, interview progress (a single-line compact dropdown menu containing all 9 stages), company details (manual offline notes by default), and JD (up to 20,000 characters; you can fill it from the current session JD) on the **Job** tab, plus notes as needed. All edits are saved automatically to app-private storage on this device. You can also enter a public http/https page URL in the **Auto-fill from URL or screenshots** card and tap **Fetch URL and auto-fill**, or tap **Choose 1–3 screenshots** to pick images from the gallery; the card clearly states the external data flow, public-only restrictions, and screenshot privacy.
3. Switch to the **Match / Tech Qs / Intro / Ask / STAR** tabs. Each section offers:
   - **Local offline analysis (no upload):** Runs entirely on-device using the built-in skill catalog and rules; no network request is made and no provider quota is consumed.
   - **AI analysis (sends selected materials):** Only after an explicit tap, sends the current job's title, company details, JD, interview stage, selected resume, and project materials to the currently configured text model; configure a text model first, otherwise only local offline analysis is available. Generated results are validated/evidence-checked locally before saving; failures, cancellation, or failed validation never overwrite previous results.
4. While a request or auto-fill runs you can tap **Cancel request / Cancel auto-fill**; editing is locked during auto-fill, while switching jobs, deleting a job, or the app entering the background (`onStop`) cancels auto-fill and drops late callbacks. During AI analysis, editing and switching jobs are temporarily locked. Leaving the page, opening model settings, or the app entering the background (`onStop`) cancels active requests, and late callbacks are ignored. Each section's result can be copied or cleared independently.

**Limitations and boundaries**

- Company details and public sources are manual offline notes by default, with no built-in company database. You are responsible for the source and accuracy of company information.
- URL auto-fill runs only after an explicit tap and accepts only public http/https pages: URLs with credentials, loopback/private/link-local/multicast/reserved/unspecified addresses (both IPv4 and IPv6), and local hostnames are rejected; DNS resolution must also return public addresses only; redirects are re-validated hop by hop with a redirect limit; system proxies whose actual destination cannot be verified are refused fail-closed; requests enforce connect/read/total timeouts and a response body byte cap, and extracted text is length-limited. HTTP errors, sign-in walls, CAPTCHA/anti-bot checks, empty bodies, timeouts, and oversized responses stop with a clear error and guide you to use screenshot recognition or paste manually. For common public job pages (such as AshbyHQ-style React SPA pages), even when the visible body is very short, the app also parses embedded `application/ld+json` (schema.org `JobPosting`) and OpenGraph/description metadata (`og:title`, `og:description`, `name="description"`), cleans HTML descriptions, and merges/deduplicates them with the visible body before sending the text to the model; sign-in/anti-bot walls and purely client-rendered pages without any metadata remain unsupported.
- Screenshot auto-fill accepts 1–3 clear screenshots at a time and prefers the configured vision model that is confirmed to support image input; when no vision model is configured, it runs local offline OCR first and sends the recognized text to the configured text model. Screenshots may contain personal information; only process images you have the right to use. Online requests may incur provider fees. When no usable model is configured, no external request is made and the app tells you to configure a model first.
- Auto-fill results depend on how well the selected model follows instructions and on network conditions, and online requests may incur provider fees. Only non-empty extracted fields are updated, unrecognized fields are never cleared, and the fields filled in this run are listed afterwards. You remain responsible for reviewing auto-filled content and its accuracy.
- Local offline analysis uses a built-in skill catalog and rules covering common technical skills and is for preparation reference only. AI analysis depends on how well the selected model follows prompts and on network conditions, and online requests may incur provider fees.
- STAR material and self-introductions never invent experience, numbers, or results; missing content is explicitly marked and must be completed with real facts. You remain responsible for the truthfulness of your final interview answers.
- Job data is stored only in app-private storage on this device (excluded from system backup); uninstalling or clearing app data deletes it. There is currently no separate import/export for job analysis data. If locally stored job data is corrupted or unreadable, the page clearly reports the read failure and pauses saving, creating, and other writes so damaged data is never treated as an empty list and overwritten; back up anything you need, then explicitly confirm **Reset local job data** to clear the corrupted data and start fresh.
- The version name/code stays `0.0.12` / `versionCode` 40 without a bump; Job Analysis, encrypted config migration (AI-121 / CFG-01), and the update rate-limit fix are integrated on the `v0.0.13` development branch and are not part of the `v0.0.12` formal release.

**Privacy and data flow**

- Jobs, company details, interview progress, resume/project references, and analysis results are stored only in app-private storage on this device; they are not logged or uploaded to the cloud.
- Local offline analysis runs entirely on-device and sends no data.
- Only when the user taps **AI analysis** does the app send the current job's title, company details, JD, interview stage, selected resume text, project material text, and system prompt to the current text model; it does not send API keys and does not read or upload other jobs or unselected materials. Online requests may incur provider fees.
- Only when the user taps **Fetch URL and auto-fill** does the app fetch that public page and send its URL and extracted text to the currently configured text model; it does not attach cookies, Authorization headers, or local credentials. Only when the user taps **Choose 1–3 screenshots** and picks images does the app send them to the configured vision model, or send locally OCR-recognized text to the configured text model. During auto-fill, other jobs, resumes, and project materials are not sent to the model; after cancellation, switching or deleting a job, or `onStop`, late callbacks are dropped and never written back.
- Source notes in company details are plain text; apart from an explicitly triggered URL auto-fill, the app never visits links in them. Avoid entering unnecessary sensitive personal information in jobs, company details, or notes.

**Verification scope**

- After integration, passed the offline full JVM unit-test run (990/990, including Job Analysis codec, corrupt-storage protection and explicit reset, bounds/truncation, skill extraction, local match/gaps/predicted questions/intros/ask/STAR, AI parsing with per-evidence/per-field/per-source verification plus negative regressions rejecting case and internal-whitespace changes, controller state machine, cancellation and late callbacks, persistence-failure regressions, the default ViewModel factory contract, and encrypted-config-migration and update-rate-limit regressions), `:app:lintDebug` (0 errors), the offline `:app:assembleDebug` build, and `git diff --check`.
- Not verified: real-device installation and UI testing, real paid online model calls, and compatibility across all providers/models; these await independent review and acceptance arrangements.

## 🔐 Encrypted config migration (CFG-01, planned for v0.0.13)

> **Release status:** Encrypted config migration (CFG-01, Jira AI-121) is planned for `v0.0.13` and integrated on the development branch, and **has not been released yet**. The current formal release remains [`v0.0.12`](https://github.com/tokayye/InterviewAssistantAndroid/releases/tag/v0.0.12) (`versionCode` 40), and its release record is unchanged. This capability is not included in the `v0.0.12` formal release.

**Entry and steps**

1. On **Prepare**, open **Model config** and find the **Encrypted Config Migration** card. Export uses the configuration already saved on this device; save pending edits first.
2. Enter and confirm an export passphrase (at least 8 characters). **Include API keys and access tokens (default off)** is unchecked by default; the exported file contains API keys and access tokens only when you explicitly check it. When unchecked, only non-secret service configuration is exported, with keys and key-derived model catalogs/caches removed.
3. Tap **Export encrypted file** and save the `.iacfg` encrypted file through the system file picker (default filename `interview-config-<time>.iacfg`). Cancelling or a failed export does not change the current configuration.
4. On the target device, open the same card, enter the import passphrase, and tap **Choose encrypted file and preview**. After the passphrase is verified and the file passes validation, an in-memory import preview shows the export time, app version, whether secrets are included, text model, vision model, custom provider count and names, and speech provider/route/recognition language; nothing is applied yet.
5. Review the preview and tap **Apply import** to merge, atomically save through the Android Keystore-protected credential store on this device, and reload the UI. On first use (no saved configuration on this device), the imported configuration is applied directly; when a configuration already exists, it is read safely and merged first. Cancelling, dismissing the preview, a wrong passphrase, tampering or damage, unsupported format or version, an oversized file, an invalid decrypted payload, read/write failure, or save failure never changes the existing configuration. If the existing on-device configuration cannot be read, decrypted, or parsed, import stops immediately without calling save (zero writes and the existing configuration is preserved) and shows only a safe message containing no exception details or sensitive information.

**Passphrase protection and file format**

- Export passphrases must be at least 8 characters and both entries must match; passphrases cannot be recovered, so choose one you can remember that is not easy to guess.
- Files derive the key with `PBKDF2-HMAC-SHA256` (16-byte random salt, 210,000 iterations by default, with import validation accepting 100,000–1,000,000) and use `AES-256-GCM` (12-byte random nonce, 128-bit authentication tag, envelope header as AAD) authenticated encryption; every export generates a fresh random salt and nonce.
- Exported files contain only the ciphertext envelope and no plaintext configuration. Passphrases and decrypted configuration stay in memory only and are never written to logs or transmitted over the network.

**Migration scope and security notes**

- Migration covers only text, vision, and speech service configuration: model providers, service endpoints, model lists and current selections, speech routes, and online ASR service settings. It excludes device keys, pairing identities, interview sessions, resumes, and personal profile data, and does not migrate other app data.
- When secrets are not included, import brings in no API keys or tokens; the target device keeps its existing keys only for a provider whose endpoint and protocol are both unchanged. If the endpoint or protocol changed, keys are cleared and key-derived model catalogs/caches are dropped so keys cannot be sent to a changed address.
- Checking the include-secrets option exports API keys and access tokens: anyone who has both the file and the passphrase can recover those credentials. Migrate only between trusted devices, keep or delete extra copies safely after use, and do not share config files or passphrases through public channels.
- A wrong passphrase or a tampered/damaged file never applies a partial configuration; export again and verify the passphrase. Before migrating, confirm the target device's existing configuration and keep a working configuration if needed.

**Verification status (development branch)**

- After integration, the offline full JVM unit-test run (990/990, including 16 encrypted-config-migration tests covering fake-data round trips, wrong passphrase/tampering/format failures, cancellation and save failures without changing the configuration, confirmation aborting without saving when the existing configuration cannot be read, first-run empty configuration, normal merge, and not retaining keys on endpoint changes in secret-free imports), `:app:lintDebug` (0 errors), and the offline `:app:assembleDebug` build passed. It has not yet completed post-integration incremental independent review, real-device installation verification, or user acceptance, and has not been formally released.

## 🔄 In-app updates

> **Release status:** the update rate-limit fix is integrated on the `v0.0.13` development branch and **has not been released yet**. The current formal release remains [`v0.0.12`](https://github.com/tokayye/InterviewAssistantAndroid/releases/tag/v0.0.12) (`versionCode` 40).

Open **服务设置 → App 更新** (Service settings → App updates) to check GitHub Releases manually; the app also runs a rate-limited background check after launch. The default channel checks stable releases only; turn on **包含测试版** (Include test releases) to check prereleases. Manual checks are locally throttled to one every 5 seconds. Short-lived caches, metadata caching, and same-channel concurrency deduplication reduce repeated requests; each check evaluates only the newest candidate in the selected channel, so an up-to-date user never triggers one metadata request per older release.

- **Rate-limit and 403 classification:** GitHub API rate limits, attachment/download rate limits, and ordinary 403 responses are handled separately; an ordinary 403 is not treated as a rate limit. On 429 or a 403 carrying rate-limit signals, the app honors `Retry-After` (seconds or HTTP date) and `X-RateLimit-Reset`, records a local cooldown capped at 24 hours, and sends no further request on that channel during the cooldown. If no valid time is provided, the default cooldown is 60 seconds. No GitHub token is built in and no third-party service is introduced.
- **Stable-release fallback under API limits:** when the stable release-list API is rate-limited, the app tries the same repository's official latest-stable channel (`releases/latest/download/build-info.txt`, fixed-tag `SHA256SUMS.txt`, and versioned APKs). It strictly verifies source and redirects, size, version, SHA-256, package name, and signing certificate before offering a download/install. If verification fails or the stable version is not newer than the installed build, it never falsely reports “up to date” and never retries the rate-limited API.
- **Prerelease channel and fallback entry:** with **包含测试版** enabled, an API rate limit is reported explicitly instead of silently falling back to stable and missing a prerelease. Whenever a check fails, fallback verification fails, or an asset is unavailable, the update dialog always offers an entry to the official GitHub Releases page for manual review and download.
- **Limits:** the fallback can verify only the official latest stable release and requires access to GitHub web/asset download hosts; attachment rate limits are not bypassed through the API or third-party mirrors. In-app updates do not push or auto-install anything; Android's system installer confirmation is still required.

**Verification status (development branch)**

- After integration, the offline full JVM unit-test run (990/990, including update rate-limit and 403 classification, cooldown, stable-release fallback, prerelease channel, cancellation, and serialized cache-commit regressions), `:app:lintDebug` (0 errors), the offline `:app:assembleDebug` build, and `git diff --check` passed. It has not yet completed post-integration incremental independent review, real-device installation verification, or user acceptance, and has not been formally released.

## 📥 Download the APK

Download the APK and `SHA256SUMS.txt` from [GitHub Releases](https://github.com/tokayye/InterviewAssistantAndroid/releases). Formal releases and prereleases both ship a Debug-signed APK (same stable signing key); an in-place update requires the same signing certificate as the installed app. If Android reports a signature mismatch, back up your data before deciding how to handle the existing installation. Production distribution requires a maintainer-managed release signing key.

> **Release status:** GitHub Releases is the only source of published versions. The current formal release is [`v0.0.12`](https://github.com/tokayye/InterviewAssistantAndroid/releases/tag/v0.0.12) (`versionCode` 40), with release assets `InterviewAssistantAndroid-0.0.12.apk`, `InterviewAssistantAndroid-0.0.12-offline.apk`, `build-info.txt`, `SHA256SUMS.txt`, `third-party-licenses.zip`, and `THIRD_PARTY_NOTICES.md`; after downloading, verify the APK against `SHA256SUMS.txt` or the digest shown on the Release page. `v0.0.12` upgrades directly from `v0.0.11` (`versionCode` 39) with the same signing key and local data preserved (`v0.0.10` was delivered by a separate question-bank repository). `v0.0.13` is still a planned version and has not been released; Job Analysis (JOB-01–08), encrypted config migration (CFG-01, Jira AI-121), and the update rate-limit fix are integrated on the `v0.0.13` development branch and are not included in the current `v0.0.12` formal release.

An upgrade also requires a higher `versionCode` than the installed build. Changing display-version numbering must not reset this counter. Check the version code and certificate before proceeding; do not uninstall or clear data to work around a lower version code.

`v0.0.12` is the current formal release display version, with `versionCode` 40. It supports an in-place, same-signing upgrade from `v0.0.11` (`versionCode` 39) while retaining the stable Debug signature (certificate SHA-256 fingerprint `FD:4A:E7:F9:76:1B:0E:8D:09:CC:95:E0:9E:21:C4:7C:E3:2F:00:55:CC:D3:19:E9:07:8D:37:ED:F5:63:63:11`, i.e. `fd4ae7f9...6311`) and preserving local data, and can also overlay `v0.0.9` (code 38), `v0.0.8` (code 37), and earlier same-signed builds. Android determines in-place upgrades by strictly increasing `versionCode` and matching signing certificate; actual release assets, digests, and build metadata are authoritative on GitHub Releases.

## ⚙️ Configure a real interview session

1. Install and open the app on your Android phone. For built-in capture on Android 11+, enable **Wireless debugging** in Developer options and allow app notifications. Follow the [usage tutorial](docs/USAGE.en.md#1-set-up-phone-audio-capture) to pair with Android.
2. Open **Prepare → Session materials**, import a resume, enter the job description for this interview, and optionally import project documents. Previewing files, entering materials, local project retrieval, and offline preview do not require API credentials.
3. In **Model config**, use the model picker to search Doubao Ark, DeepSeek, Qwen, OpenAI, Claude, Gemini, or your own OpenAI-compatible providers. Interview answers, resume summaries, and project summaries use the selected text provider. Transcription has a separate provider choice and credentials. Android Keystore protects credentials stored on the device.
4. Choose Mandarin or English under **Answer language & HTTPS meeting link**. In **Meeting capture & connection diagnostics**, tap **Capture meeting audio only** to check capture first. Return to **Prepare** and tap **Start assist** when you want live transcription and answers. Online requests may incur provider charges.
5. Review questions and answers on **Live**. Expand the manual input area to edit or submit a question. To view answers above other apps, grant overlay permission and enable the overlay. Tap **Stop capture & assist** when finished.
6. The foreground capture service keeps an active assistance session running when you switch apps or rotate the screen. If an answer is interrupted, **Live** keeps the text already received and shows the reason. Transcription continues and queues new questions. Tap **重试本题** (Retry this question) or submit another question manually.

> ⚠️ DeepSeek transcription uses the `/v1/tools/asr` endpoint and the separately saved DeepSeek key. Access to a chat model does not necessarily include access to that speech endpoint. Confirm your account supports it, or configure Doubao transcription. Refresh the model directory explicitly in **Model config**. If a compatible service does not expose a model-list endpoint, enter the model ID manually. The selected text provider receives the resume, job description, question, project material, and conversation context needed for each operation; review its data handling policy before use.

The full [English usage tutorial](docs/USAGE.en.md) covers first-time pairing, manual port fallback, the Shizuku fallback, and troubleshooting.

## 🛠️ Tech stack

| Component | Details |
| --- | --- |
| Language / UI | Kotlin 2.1.10 · Jetpack Compose (Material 3) |
| Networking | OkHttp |
| On-device capture | Built-in Wireless ADB pairing with automatic reconnect (SPAKE2), Shizuku fallback |
| System requirements | Android 10 (API 29)+; in-app Wireless ADB requires Android 11 (API 30)+ |
| Build | JDK 21 · Android SDK Platform 35 · Build Tools 35.0.0 |

## 🔨 Build from source

Get the source first:

```sh
git clone https://github.com/tokayye/InterviewAssistantAndroid.git
cd InterviewAssistantAndroid
```

Windows PowerShell:

```powershell
& "$PWD\gradlew.bat" :app:assembleDebug
```

macOS / Linux:

```sh
bash ./gradlew :app:assembleDebug
```

The first Gradle build downloads dependencies; offline builds work only after the dependencies have been cached. The APK is written to `app/build/outputs/apk/debug/app-debug.apk`. Developers can install it with Android Studio or, on a computer configured with Android Platform Tools and an authorized debugging connection, run `adb install -r app/build/outputs/apk/debug/app-debug.apk`. Routine phone pairing, capture, and use do not require a computer connection. See [CONTRIBUTING.md](CONTRIBUTING.md) for build and contribution guidance.

## 🤖 Continuous integration and releases

### PR test builds

Every pull request automatically runs unit tests, lint, and a Debug APK build:

- Open the PR → **Checks** → **Android CI** → **Artifacts**, and download `InterviewAssistantAndroid-<versionName>-<short-sha>` (contains the renamed APK, `build-info.txt`, and `SHA256SUMS.txt`).
- Artifacts are kept for **14 days**; after expiry, re-run the build.
- `build-info.txt` records the source commit, version, signing mode, APK SHA-256, and signing-certificate fingerprint, so you can confirm the build uses the same signature as the app installed on the phone.
- If the repository has no signing secrets configured, the PR build uses a temporary debug key generated on the runner and **cannot be installed over** the existing app (signature mismatch). Only builds signed with the stable key support overlay installs.

### Publishing a version with a tag

1. Bump `versionName` (for example `0.2.0-beta.3`) and `versionCode` (+1 per release) in `app/build.gradle.kts` and merge to main.
2. Create and push the tag: `git tag v<versionName>`, for example `git tag v0.2.0-beta.3`, then `git push origin v0.2.0-beta.3`.
3. GitHub Actions verifies the tag matches the Gradle version, builds the APK from that exact commit, and creates a release (a prerelease when the version carries a suffix such as `-beta`, a formal release otherwise) with the versioned APK, `SHA256SUMS.txt`, `third-party-licenses.zip`, `THIRD_PARTY_NOTICES.md`, and `build-info.txt`.
4. The release and the phone install use the **same APK**: the release pipeline builds once and publishes that exact artifact.

Version rules:

- The tag must equal `v` + `versionName` (for example `v0.2.0-beta.3`); a mismatch fails the workflow and no release is created.
- A version with a suffix such as `-beta` or `-rc` is published as a prerelease; a version without a suffix (for example `0.0.1`) is published as a formal release.
- If a release already exists for the tag, the workflow refuses to overwrite it; do not delete an existing release to republish the same tag.
- `versionCode` must increase with every release, or Android may refuse the overlay install.

### Signing setup (maintainer)

The test build installed on the phone is signed with a long-lived Android Debug certificate, SHA-256 fingerprint `FD:4A:E7:F9:76:1B:0E:8D:09:CC:95:E0:9E:21:C4:7C:E3:2F:00:55:CC:D3:19:E9:07:8D:37:ED:F5:63:63:11` (valid 2026-07-16 to 2056-07-08). For CI to produce overlay-installable builds, it must sign with the **same keystore**. Configure these secrets under **Settings → Secrets and variables → Actions**:

| Secret | Contents |
| --- | --- |
| `ANDROID_KEYSTORE_BASE64` | Base64 encoding of that keystore file |
| `ANDROID_KEYSTORE_PASSWORD` | Keystore password |
| `ANDROID_KEY_ALIAS` | Key alias |
| `ANDROID_KEY_PASSWORD` | Key password |

The default credentials for a local debug keystore are `android` / `androiddebugkey` / `android`; verify your keystore actually uses them. Check the fingerprint first (Windows PowerShell, with `keytool` available):

```powershell
keytool -list -v -keystore "$env:USERPROFILE\.android\debug.keystore" -alias androiddebugkey -storepass android
```

The SHA-256 fingerprint must match the one above; if it does not, that keystore did not sign the app on the phone — do not use it for the secrets. Base64-encode it with:

```powershell
[Convert]::ToBase64String([IO.File]::ReadAllBytes("$env:USERPROFILE\.android\debug.keystore"))
```

### Known limitations

- All current releases use a **Debug signature** (the long-lived stable test signing key), not Google Play release signing. Switching to a new release key later would require uninstalling and reinstalling (losing app data), so do not change the signing key lightly.
- Without signing secrets, the release workflow fails outright and **never** publishes a temporarily signed APK.
- Pull requests from external forks receive no signing or release secrets; their builds use a temporary debug signature.
- The release pipeline can only be fully verified with a real tag; do not create version tags or republish just for testing.
- **Mock interview (v0.0.11 formal release)** has passed the full offline JVM unit-test run (859/859, including 2 startup factory-contract regressions verifying creation of `MockInterviewViewModel` through the production AndroidX default factory, plus 128 MockInterview tests, including 27 `MockInterviewVoiceRepairTest` cases covering TTS service visibility, locale fallback, typed failures with settings/retry, recording tail flush/timeouts, local original-answer replay and cleanup, startup cleanup of crash residue, concurrent active-recording protection, unrelated-file protection, explicit confirmation after a full-voice stop, and safe finish/evaluation isolation; 6 `MockInterviewMicrophoneStartCleanupTest` cases covering microphone/ASR release at each production recording-start failure point, per-step cleanup isolation, temporary-file and protection cleanup, unrelated-file preservation, same-instance retry and stop call counts, and ViewModel error rollback/kept drafts/late-callback dropping/retry/manual-entry/safe-finish; they also cover production ViewModel edit/clear/transcript invalidation and out-of-order follow-up callbacks, and `AndroidMockInterviewSpeaker` active `onStop`, late-callback, and audio-focus-loss TTS callback paths), `:app:lintDebug` (0 errors), the offline `:app:assembleDebug` build, and the designated acceptance real-device test; however, not all vendor device models or paid online models have been tested on-device, and opt-in capabilities such as the remote question bank still require verification under their actual configuration; see the **Mock interview** section above.
- **Screenshot Q&A (v0.0.12 formal release)** has passed the offline full JVM unit-test run (909/909), `:app:lintDebug` (0 errors), the offline `:app:assembleDebug` build, `git diff --check`, the `gitleaks` secret scan (0 leaks), and the designated acceptance real-device test. The real-device test used the acceptance build package and is not equivalent to a formal tagged release artifact or formal-signature real-device test; the signature, digests, and build metadata of the formal release artifact are authoritative on the GitHub Release page and in `build-info.txt`. Not all vendor device models, all paid online models, or all real provider/large-image/multi-image combinations have been tested; see the **Screenshot Q&A** section above.

## ✅ Verification scope

The latest built-in Wireless ADB beta was exercised on a Redmi K50 Ultra running Android 13 and MIUI 14: uncached discovery, cached reconnection, discovery fallback after the system port changed, and capture-only startup and process cleanup were verified. The user previously confirmed stopping and restarting capture after unplugging USB; that unplugged scenario was not repeated separately on the latest 247-test build. No paid transcription or answer service was started during these checks.

Other phones, Android versions, meeting apps, device reboot, Wi-Fi address changes, extended English transcription, and the end-to-end paid AI flow do not have broad verification results. Wireless debugging must be enabled and confirmed by the user in Android settings; vendor background restrictions may interrupt services. Try **Capture only** on your device first.

The v0.0.8 wrap-up changes (bounded answer retry and partial-answer retention, overlay live-transcript/mic-status rows, JUC and self-introduction recognition, local-mic foreground restriction and input-route safe stop) were verified only by offline compilation, full JVM unit tests, and a local build. Real-device wired/Bluetooth/USB input-route switching, vendor-specific foreground/background behavior, real paid-provider retry/Retry-After behavior, and on-device recording or privacy data-upload tests were not verified. `v0.0.9` (`versionCode` 38) has been formally published through GitHub Releases; `v0.0.11` (`versionCode` 39) builds on `v0.0.9` to deliver the complete mock-interview flow (MOCK-01–11) and has passed the offline full JVM unit tests (859/859), `:app:lintDebug` (0 errors), the offline `:app:assembleDebug` build, the `gitleaks` secret scan (0 leaks), and the designated acceptance real-device test, with the pre-release version bump and bilingual READMEs synchronized; however, not all vendor device models or paid online models have been tested on-device, and unverified items such as the remote question bank remain subject to actual configuration and testing. Its release assets, digests, and build metadata are authoritative on the Release page. This sync paired the Chinese and English READMEs for the `v0.0.11` version and asset links, the same-sign in-place upgrade path from `v0.0.9` (code 38) (retaining the stable Debug signature `fd4ae7f9...6311` and preserving local data; `v0.0.10` was released by the separate question-bank repository), privacy flow, and verification scope, and synchronized the follow-up edit invalidation/re-confirm behavior, TTS stop/focus-loss callback safety notes, voice-answer stop/tail-flush/replay/temporary-audio-cleanup, next-startup cleanup timing for abnormal-exit residue with active-recording/unrelated-file protection, release of acquired microphone/ASR resources and temporary-file/protection cleanup on recording-start failure with retry/manual-entry/safe-finish rollback, and safe-finish-without-fabricated-report notes. `v0.0.12` (`versionCode` 40) builds on `v0.0.11` to add the complete Screenshot Q&A flow (IMG-01–09) and has passed the offline full JVM unit tests (909/909), `:app:lintDebug` (0 errors), the offline `:app:assembleDebug` build, `git diff --check`, the `gitleaks` secret scan (0 leaks), and the designated acceptance real-device test, with the pre-release version bump and bilingual READMEs synchronized; the real-device test used the acceptance build package and is not equivalent to a formal tagged release artifact or formal-signature real-device test, and release assets, digests, signatures, and build metadata are authoritative on the Release page; not all vendor device models, all paid online models, or all real provider/large-image/multi-image combinations have been tested.

## 🔒 Privacy and costs

Resumes, job descriptions, project documents, and service settings are stored in Android app-private storage. Resume, job description, and project text are not additionally encrypted by the app. API credentials are protected with Android Keystore. Local technical vocabulary extraction, post-ASR context correction, optional voiceprint verification, and local SenseVoice (INT8/FP32) inference run entirely on-device without uploading audio or voiceprint profiles and without persisting raw recordings. Chinese meanings for English questions reuse the existing single answer request with no extra translation service. Answer requests may include the selected resume context, job description, current question, locally retrieved project excerpts, and recent interview context. Explicit resume or project summaries also send the corresponding document text. Online transcription audio is sent only to the explicitly selected provider. The optional remote question library receives only the current question. Capture, document import, local project retrieval, and offline preview do not call cloud services.

Provider privacy terms, retention, and fees are determined by each provider. Process only meeting audio and personal information you are authorized to use. Before starting online assistance, ensure participants are informed and follow applicable rules. Mock interview has its own privacy and data-flow notes in **Mock interview → Privacy notes** above: its drafts and reports live in app-private mock storage rather than formal meeting history, and recordings are not persisted. Screenshot Q&A (v0.0.12 formal release) never uploads screenshots for local OCR; text analysis sends only editable recognized text (over-limit text above 12,000 characters is flagged explicitly and never truncated/sent); vision analysis uploads selected screenshots only after the user confirms the provider/model/concrete target endpoint, image count, and order, and same-named provider address changes or edited base URLs require fresh confirmation, while changing images or question type, cancelling, leaving the page, opening model settings, or backgrounding the app invalidates pending and confirmed consent; see **Screenshot Q&A → Privacy and data flow** above. Job Analysis (v0.0.13 in development) stores jobs, company details, interview progress, and analysis results only in app-private storage on this device; local offline analysis sends no data; only tapping **AI analysis** sends the current job's JD, company details, interview stage, selected resume, and project materials to the current text model; only an explicit URL auto-fill tap fetches a public http/https page and sends its URL and extracted text to the current text model; only explicitly picking 1–3 screenshots sends them to the configured vision model or sends locally OCR-recognized text to the text model after local offline OCR; failures, cancellation, or late callbacks never clear existing fields; see **Job Analysis → Privacy and data flow** above. See [PRIVACY.md](PRIVACY.md).

Read the [security guidance](SECURITY.md) before contributing or filing an issue, and keep real credentials, resumes, and meeting recordings private.

## 🙏 Project lineage and thanks

This independently maintained Android project builds on the source and interview-assistance capabilities of [pennyzhaozhao/AI-interview-Assistant](https://github.com/pennyzhaozhao/AI-interview-Assistant). This repository adds and maintains the Kotlin/Compose phone UI, on-device Wireless ADB pairing and automatic reconnect, playback capture, document import, and floating overlay. It is not an official Android distribution from upstream. The original copyright and MIT license text are retained in [LICENSE](LICENSE); dependencies are documented in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

## ⭐ Star History

<div align="center">

[![Star History Chart](https://api.star-history.com/svg?repos=tokayye/InterviewAssistantAndroid&type=Date)](https://star-history.com/#tokayye/InterviewAssistantAndroid&Date)

**If you find this useful, leave a Star ⭐ — every Star helps more people preparing for interviews discover this project.**

</div>

## 📄 License

This project carries forward the MIT license and copyright attribution from upstream [AI-interview-Assistant](https://github.com/pennyzhaozhao/AI-interview-Assistant); see [LICENSE](LICENSE). Dependencies and bundled components have their own licenses. In particular, review the LGPL distribution requirements for the SPAKE2 component before redistributing, along with [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) and the license texts in `licenses/`. This repository does not provide a hosted AI service or cloud credentials.
