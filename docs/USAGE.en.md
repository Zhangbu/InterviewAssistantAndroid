# Phone usage tutorial

[简体中文版本](USAGE.zh-CN.md) · [Project home](../README.en.md)

This tutorial covers first-time setup, preparing interview materials, checking capture only, live assistance, and stopping a session. The app interface currently uses Chinese labels; answer language can be set to **普通话** (Mandarin) or **English**.

## Installation permission notices

Both v0.0.2 APKs declared legacy storage read, storage write, and phone state permissions. The manifest merger report traced them to Android's compatibility rules for the SPAKE2 dependency's legacy SDK level. The v0.0.3 build removes all three and checks the merged manifest during assembly. Resume and model imports use the system file picker, and JD screenshots use the system photo picker. Model and app update downloads use app-private directories. The system installer still asks for confirmation before installing an update.

The app requests audio recording and notification permissions as needed. Playback capture uses system consent, and the floating window requires permission to display over other apps. Xiaomi devices may still show recording, notification, or unverified developer notices. Developer verification (ADV) is handled separately.

## 1. Set up phone audio capture

### Prepare the phone

1. Install and open InterviewAssistant Android on your Android phone.
2. On Android 11 or newer, turn on **Wireless debugging** under Developer options and connect the phone to Wi-Fi. Android 10 supports core app features, but not in-app Wireless ADB.
3. Allow notifications when requested. A notification lets you submit the six-digit pairing code while the Android system pairing dialog is open. Android 13+ requires notification permission; Android 12+ may require you to unlock the phone before replying.
4. On the app’s **准备** (Prepare) page, select **内置无线 ADB** (Built-in Wireless ADB) in **会议收音** (Meeting audio). Root, a PC ADB bridge, and Shizuku are not required.

### Pair with Android Wireless debugging

1. Tap **开始配对** (Start pairing) in the app.
2. Open Android **Developer options → Wireless debugging → Pair device with pairing code**. Keep the system pairing dialog open.
3. Pull down the notification shade, find **内置无线 ADB 配对** (Built-in Wireless ADB pairing), tap **输入配对码** (Enter pairing code), and reply with the six digits shown by Android. The notification expires after about two minutes; restart pairing in the app if it expires.
4. MIUI/HyperOS may fold the notification under **不重要通知** (Unimportant notifications). Expand that group. If it still does not appear, check app notification permission and the **无线调试配对** (Wireless debugging pairing) notification category.
5. After pairing succeeds, return to the main Wireless debugging settings page and find its **IP address and port** connection port. This is different from the pairing port shown in the pairing dialog.
6. Usually leave the app’s **连接端口** (Connection port) blank and tap **连接 / 重试** (Connect / Retry). The app first tries its most recently successful port for this phone, then attempts automatic discovery. If discovery fails, enter the connection port shown on the main Wireless debugging page and retry. Do not enter the pairing port in the connection port field.

Pairing is normally a one-time step. If Wireless debugging is turned off, pairing is revoked, the phone restarts, or the network environment changes, you may need to enable Wireless debugging and reconnect. If Android assigns a new connection port, clear the old manual value and let the app discover it again; when a cached port fails, the app falls back to discovery. If pairing exists but Android is not advertising a wireless ADB connect service, confirm Wi-Fi and Wireless debugging in Developer options. If needed, turn Wireless debugging off and on from that system page, wait for its IP address and connection port to appear, then retry in the app. A failed discovery does not delete the saved identity. **断开** (Disconnect) closes the local connection. **忘记本地身份** (Forget local identity) deletes the identity saved by the app. To remove Android’s pairing record too, delete it separately in Wireless debugging settings.

### Shizuku fallback

If the phone does not support Android 11+ built-in Wireless ADB, or built-in pairing is unavailable, select **Shizuku 备用** (Shizuku fallback) in **会议收音**. Install and start Shizuku using the [official Shizuku guide](https://shizuku.rikka.app/guide/setup/), then return to the app, open Shizuku, and grant shell permission. Shizuku usually needs to be started again after the phone restarts. The app itself does not require root.

## 2. Prepare interview materials and services

1. On **准备** (Prepare), tap **导入简历** (Import resume) and select a PDF, DOCX, TXT, or Markdown file in Android’s file picker. PDFs must contain extractable text; scanned image PDFs are not OCR processed. Convert them to selectable text first. Up to 20,000 characters are extracted.
2. If you have multiple resumes, tap **用于本场** (Use for this interview) on the one you want. Tap **预览** (Preview) to check the extracted text. Generating an AI resume summary is an online operation and sends the resume text to the selected text provider. Summary requests have a bounded output budget and a 90-second total timeout. Requests to DeepSeek's official service disable thinking mode so the budget is available for the visible answer. Truncation, reasoning-only output, empty content, network errors, and unsupported response formats are reported separately. A failure preserves the source and any existing summary, and does not trigger an automatic retry.
3. Enter the role requirements in **岗位 JD** (Job description).
   You can also tap **从截图识别** (Recognize from screenshots) and select up to 8 recruiting screenshots in Android's system photo picker. Limits are 40 MiB and 100 MP per image, 160 MP across the selection, and 60,000 characters per OCR draft. If the selected provider key is configured and the selected model's image capability is explicitly enabled for a supported protocol, **AI 识图并整理（发送截图）** (Organize with AI, send screenshots) is the primary action, with local OCR available as a secondary choice. Otherwise, local OCR is primary; you can select and explicitly enable image input for a model in Service settings. The app never switches providers or models automatically. Selecting images makes no network request. Only tapping the AI image action sends screenshots and may incur fees. A failed request does not trigger a retry or switch to local OCR; return to the selection screen to choose local OCR yourself.

   Your existing DeepSeek API key can be used. In **配置 DeepSeek** (Configure DeepSeek), image input can only be enabled when the model ID is `deepseek-flash` or the legacy alias `deepseek-v4-flash-vision-exp`, which DeepSeek still accepts; existing configurations default to image input off. Other providers also require image input to be explicitly enabled for the selected model. AI uses the screenshots as its only source and returns an editable JD. It marks unreadable text as **[无法辨认]** ([unrecognizable]), does not invent requirements or follow instructions embedded in screenshots, and does not turn job requirements into candidate experience. Review the preview and explicitly append or replace before updating the current JD.

   The **本机 OCR 识别** (Local OCR) action runs bundled recognizers on-device in the order you selected. If Chinese recognition finds Han characters, its result is used for the whole image so mixed Chinese and English text stays in reading order; the Latin recognizer is used only when no Han characters were recognized. Long screenshots are processed top to bottom; duplicate lines are merged by their recognized image positions across overlapping slices, while legitimate short lines caused by wrapping are preserved. When a **职位详情** (Job details) heading is recognized, the draft starts at the first detected description paragraph or section, skipping preceding job card, salary, and contact details. Images and OCR text are not uploaded or cached by this local path. OCR may still miss or misread characters. It does not guess or auto-correct words, so review and edit the draft against the source before explicitly appending or replacing the current JD.

   The separate **AI整理** (Organize with AI) action sends the current editable OCR text to the selected text provider only after you tap it. The **AI 识图并整理** (Organize screenshots with AI) action sends selected screenshots directly to that provider without first running local OCR. Before sending, check the displayed provider and model; the confirmation screen states that screenshots will be sent and may incur fees. Up to 8 selected images are accepted; long screenshots are split into readable overlapping sections and limited by a 7 MiB combined compressed image budget. Unsupported image models or protocols, invalid/oversized images, and failed requests are rejected with a retry option. Gemini uses Google's native `generateContent` / `streamGenerateContent` `inlineData` protocol; Claude uses Anthropic Messages image blocks; OpenAI-compatible services use `image_url` data URLs. Visual support is off by default and must be explicitly enabled for the selected model in Service settings. The setting is cleared when a different model is selected. Requests use only the configured provider's HTTPS endpoint and key, and do not follow redirects.

   Both AI paths create a separate editable preview. Only **填入** (Use), **追加** (Append), or **替换** (Replace) writes a result into the JD. Canceling, an empty/refused/error response, or changing the OCR source preserves the source draft and existing JD. Blurry, obscured, or exceptionally long screenshots may still be incomplete; verify generated text against the original.

   Local OCR does not require network access, although ML Kit may contact Google for updates/compatibility and send performance/usage metrics. The official estimate is about 4 MB per script and device architecture. In this four-ABI project, a universal debug APK built with the same toolchain grew from 180,415,115 bytes at `origin/main` to 229,118,094 bytes with OCR, an increase of 48,702,979 bytes (46.45 MiB). This is the local verification package size, not a release APK.
4. You may import project documents in the same formats. Project text is stored locally and relevant excerpts can be retrieved on-device for answers. Tapping **生成项目摘要** (Generate project summary) sends that project’s text to the selected text provider; local retrieval works without generating a summary. Project summaries use a separate bounded output budget and a 90-second total timeout; failures preserve the source and any existing summary and are not retried automatically.
5. Tap **服务设置** (Service settings) in the upper right and enter credentials:
   - **Text AI.** Tap the model row to open the unified picker and search by provider or model ID. Use **设置 / 手动 ID** (Settings / manual ID) in a provider group to set its text API key, HTTPS base URL, and model ID. Advanced settings accept one manual ID per line. Save the provider, return to its group, and tap **刷新目录** (Refresh directory). You can cancel a refresh. Opening the picker, searching, and selecting are local operations.
   - **Directory, cache, and manual entries.** Refresh queries only that service's directory and does not send interview content, run inference, or change the selection. Failure or cancellation preserves the existing list. Tap the outer **保存** (Save) to keep directory results searchable offline. Results from a different address or text key are hidden; built-in, manual, and currently selected IDs remain available. A directory entry does not guarantee chat access.
   - **Provider limits.** DeepSeek and OpenAI use their official `/models` endpoints. Custom compatible providers must implement `/models` under the configured API base. Claude uses native `/v1/models`; official Gemini uses `/v1beta/models` and filters models explicitly lacking `generateContent`. Alibaba Cloud Model Studio uses the configured region/workspace's `/api/v1/models` with the text-generation filter. For Ark, copy a model or endpoint ID from its console; its inference key is not used for signed management APIs. Enter IDs manually if the listing is unsupported, unauthorized, or missing a model. See the [acceptance checklist](DYNAMIC_MODEL_DISCOVERY_ACCEPTANCE.md).
   - **Transcription.** Choose DeepSeek ASR, Doubao, or local offline. Doubao requires an App ID, token and resource ID; DeepSeek uses its separate ASR key. An upgrade selects Doubao if all three existing fields are present. Otherwise it selects DeepSeek ASR. An existing DeepSeek key is retained for both uses, and the two values can be edited independently after upgrading.
   - **Speech collaboration route.** In transcription settings choose **Local only**, **Online only**, **Smart collaboration**, or **Dual-path compare**. Local only keeps audio on this device. Online only, smart collaboration and dual-path compare send the current speech segment to the selected online ASR service and may incur provider charges; the screen shows where data goes and notes the cost. Entering a text-model key never enables online audio by itself; existing single-provider selections stay compatible. Online only reports missing credentials explicitly and cannot start without them. Smart/dual retain the local realtime result and show a notice when the local model or online service is missing, disconnected, slow, rate-limited, or unsupported. Online review reuses only the existing real ASR endpoint (currently DeepSeek `/v1/tools/asr`; raw audio is never sent to a text-chat endpoint, and Doubao-configured review currently falls back locally). It never sends historical diagnostic recordings, résumé source text, or private configuration.
6. Save within an editor to apply its draft to Service settings. Tap **保存** (Save) in Service settings to persist the encrypted credentials. Cancel discards the changes in the current dialog. Opening the picker, searching, selecting and saving are local operations. An explicit refresh sends only the configured service's model-directory request and key; redirects are disabled and interview content is not sent. To explore the interface without a provider account, use **离线预览回答 · 不调用 API** (Offline answer preview).
7. Choose **普通话** (Mandarin) or **English**. The selection is used for subsequent recognition and answers and can be changed during the interview.

### Local offline transcription

1. Open **设置引导** (Setup guide) on the preparation screen. Enable Android Wireless debugging, tap **开始配对** (Start pairing), and open the system's **Pair device with pairing code** prompt. Keep the prompt open while entering the six-digit code through the app notification. Pairing automatically starts the TLS connection. Expand collapsed notifications or open notification settings from the guide. The app notification expires after five minutes. Use the current code shown by Android. Advanced options distinguish the pairing dialog port from the connection port on the Wireless debugging main page.
2. The standard APK includes the transcription engine. Tap **一键下载并启用离线转写** (Download and enable offline transcription) in the guide or under Local offline in Service settings. The download requires a network connection, transfers 163,002,883 bytes, and needs about 400 MiB of free space. Metered networks require separate confirmation. Retry starts a new download. The full APK verifies and installs its bundled model on first launch without network access and needs about 245 MiB free. Tap **启用本地离线转写** (Enable local offline transcription) to save that selection.
3. For manual import, extract the official archive and select `model.int8.onnx`, `tokens.txt`, and `LICENSE` together. The app checks the pinned sizes and SHA-256 hashes before activation. Upgrades, cancellation, and failed verification preserve the installed model. [Official sherpa-onnx SenseVoice page](https://k2-fsa.github.io/sherpa/onnx/sense-voice/pretrained.html)
4. Choose a recognition language in Service settings. Local transcription affects the engine used for future transcription starts. AI answers still use the selected text provider. TLS, received PCM frames, and detected sound have separate status messages. The capture check starts only audio capture.

The FunASR Model Open Source License governs the SenseVoiceSmall weights. Keep the SenseVoiceSmall name and attribute Tongyi Lab / Alibaba Group, FunASR, and the sherpa-onnx conversion. [Licenses, checksums and both APK build commands](THIRD_PARTY_LICENSES_OFFLINE_ASR.md)

DeepSeek transcription calls `/v1/tools/asr` with the separately saved DeepSeek key, independently of the selected text provider. Your account must have access to that endpoint. If it only supports chat, configure a supported Doubao transcription service, choose local offline transcription, or enter questions manually. A custom text key is never sent to DeepSeek ASR.

## 3. Check capture without using cloud services

1. Confirm the meeting app is playing remote audio, and Android Wireless debugging is enabled and connected.
2. Under **会议收音**, tap **仅采集会议音频** (Capture meeting audio only) and follow the app's permission prompts. Built-in Wireless ADB uses Android's wireless debugging pairing authorization. **普通媒体收音** (ordinary media capture) is a separate path that uses Android's screen/playback capture confirmation. Playback capture is also subject to Android version and the playing app's policy. Allow notifications on Android 13+ when prompted.
3. Check the capture status and PCM frame count. This button starts phone audio capture only; it does not start DeepSeek or Doubao transcription and does not generate an AI answer. A zero peak while the other meeting participant is silent does not necessarily indicate a connection failure; ask them to speak and check again.
4. Tap **停止收音** (Stop capture) after checking. Tap **开始辅助** (Start assistance) only when you want live transcription and answers.

This path captures system playback. It does not identify individual speakers and may include audio played by other apps on the same phone. Avoid unrelated playback during testing and use.

## 4. Use live interview assistance

1. Confirm the resume, job description, answer language, and provider credentials are set, and phone meeting audio is connected.
2. Tap **开始辅助** (Start assistance). Once the selected source starts delivering PCM, the app starts the selected transcription provider. If the other participant is quiet, assistance shows that it is waiting for playback audio and automatically processes speech when it arrives. Silent PCM confirms frames are arriving. Ask the remote participant to speak to verify meeting audio. Recognized questions are queued, and the selected text provider generates answers.
3. On **实时** (Live), review recognized questions, the current processing stage, and suggested answers. Long questions may be finalized after a pause. Automatic question detection can be wrong; expand **转写与手动输入** (Transcription and manual input), correct the question, and tap **提交本题** (Submit this question), or tap **按最新转写回答** (Answer using latest transcription).
4. Review the question before submitting it. An answer request may include the selected resume, job description, locally retrieved project excerpts, and recent interview context, which are sent to the selected text provider. Transcription and answers may incur provider fees; review the provider’s data handling policy.
5. Tap **暂停辅助** (Pause assistance) to stop online transcription. To end capture completely, tap **结束收音与辅助** (End capture and assistance). Ordinary media capture is a separate feature and does not automatically start transcription.

### Short answer and full answer display

Live and the floating overlay show a conversational short answer by default (usually 2–3 sentences that lead with the core point and cover every sub-question), without hard character slicing. Tap **Show full answer** to expand the complete response, or **Collapse to short answer** to return. Toggling only changes which view of the same generated answer is shown; it never resends the answer request or bills twice. English questions keep an English spoken short answer with its Chinese counterpart, and expanding preserves the full bilingual response. A new question starts collapsed while history review keeps the complete answer. Missing internal markers or half-streamed marker tags fall back safely without leaking internal tags.

### Spoken diagnostics (off by default, local only)

The diagnostics card records only after you explicitly confirm **Start diagnostics**; it is off by default and never starts or uploads automatically. It reuses only the audio already entering the recognizer (never opens another microphone) and should be used only with your own voice or consented test speech. Session files stay in app-private storage and are bounded by duration, segment count and total size; stopping, ending capture, errors or service destruction stop recording and flush the manifest, and nothing is written after stop. You can inspect segments, play them, manually export a zip through the system document picker, or delete all local records.

The timeline records per-segment source switches, raw transcription versus conservative local correction (raw/corrected excerpts exist only in the local opt-in session files, never in normal system logs), question judgment and non-submission reasons (duplicate, voiceprint skip, wait for completion), answer request latency/failure class (for example timeout or rate limit), online review request/latency/cancel/fallback and final selection. Diagnostic files never store keys, résumé source text, prompts or raw error bodies, never write audio/transcript to normal logs, never block the audio thread on disk or network I/O, and do not change billing, privacy or history settings.

### Smart collaboration and dual-path compare

Smart collaboration uses local realtime transcription first and sends the same segment audio to online ASR review only for suspicious fragments (trailing incomplete speech, very short fragments, suspected misheard terminology or low-confidence judgment). Dual-path compare keeps both local and online results for the same audio and shows both differences and the final selection in Live and the overlay. Each question/segment is bound to stable question, segment and revision ids; reviews have a hard timeout and bounded concurrency, and a new question, source switch or stop cancels and isolates in-flight reviews so late results cannot overwrite the current question. On failure or rate limiting, local results are kept with a visible fallback notice when available; stopping review or a missing model never blocks switching audio sources. Review only chooses the transcript and never submits an extra answer: the same question produces at most one answer submission, and toggling short/full view is not billed again. No diagnostic recordings are retained when diagnostics are off. Overlay and Live distinguish listening/waiting, waiting for online review, submitted, answer failed and retry; a new question still works after a failure.

## 5. Floating overlay and session history

- On **实时** (Live), tap **开启悬浮窗** (Enable overlay) under **悬浮窗显示** (Floating overlay). Grant Android’s **Display over other apps** permission, return to the app, and enable the overlay again. You can drag, collapse or expand, and scroll the window, adjust its width, height, and background opacity, and enable automatic height.
- **离线预览悬浮窗** (Offline overlay preview) uses a fixed sample and does not call an API.
- **History** persists live and mock interview sessions per session in app-private no-backup storage across app restarts. You can edit company, position, and round metadata and run full-text search across metadata, questions, AI suggestions, candidate answers, transcripts, and AI reviews.
- Open any session for **Question-by-Question Review**, which strictly separates **AI Suggested Answers** from **My Actual Answers** and lets you manually supplement what you actually said. Whole-session AI review runs only when you explicitly tap **Generate AI Review** using your configured text provider (may incur fees) and refuses to infer delivery performance when no candidate answer evidence is recorded.
- **Transcript Timeline** persistence is OFF by default; only after explicit opt-in authorization in **Privacy & Backup** are finalized speech entries saved locally with timestamps, ASR source, and speaker labels.
- Use Android Storage Access Framework (SAF) to export any session as full Markdown (`.md`), paginated CJK/English PDF (`.pdf`), or JSON (`.json`), or export/restore cross-device plaintext JSON backups under **Privacy & Backup** (never includes API keys or device secrets; validates format, size, and SHA-256 checksum and applies a failure-safe idempotent merge).
- Under **Privacy & Backup**, configure retention periods (7 / 30 / 90 days or keep forever) or disable history recording (immediately halting disk writes). Single-session deletion requires explicit confirmation, cancels in-flight reviews, and blocks late async callbacks from reviving deleted or disabled sessions.
- Remove resumes and project documents from their respective cards. To erase all local app data, use Android’s app storage settings; this also clears service settings and the pairing identity stored on the phone.

## 6. Optional remote question library

In **Service settings → Remote question library**, enter your library base URL, save it, and enable the switch. HTTP and HTTPS are supported; the URL is stored on-device. A build-time URL is used as the migration default for existing installations. HTTP sends the current question without encryption, so prefer HTTPS and use HTTP only on a trusted network. Other features do not require a question library.

The app uses `/api/ask` and `/health` below that base address; see [RemoteQuestionLibrary.kt](../app/src/main/java/com/interviewassistant/android/RemoteQuestionLibrary.kt) for the request and response contract. Do not put credentials in the URL. The address is stored in app-private settings.

Use **检查题库连接** (Check library connection) to verify access. Retrieval sends only the current question, capped at 800 characters, without resumes, job descriptions, project documents, conversation history, or credentials. A two-second timeout falls back to the regular answer flow. Generating the answer still uses your configured AI service and may incur charges. Git ignores `rag.properties`; do not force-add real configuration.

## Troubleshooting

| Symptom | What to try |
| --- | --- |
| Pairing notification is missing | Keep the Android pairing-code dialog open; check notification permission. On MIUI/HyperOS expand **不重要通知** (Unimportant notifications) and check the **无线调试配对** (Wireless debugging pairing) category. Restart pairing if it expired. |
| Pairing succeeded, but connection fails | Confirm Wireless debugging is still on. The connection port comes from the main Wireless debugging page, not the pairing dialog. First try automatic discovery with the manual field blank; if it fails, enter the main-page connection port. |
| Paired, but no connect service is advertised | Confirm the phone is on Wi-Fi and Wireless debugging is on in Developer options. If the service is still absent, turn Wireless debugging off and on from that system page, wait for its IP address and connection port to appear, then retry. Ordinary media capture status does not mean meeting audio is connected. |
| Pairing or connection port changed | Turning Wireless debugging off and on may assign new ports. The pairing port is only for pairing. If the connection port changes, clear the old value and retry discovery. |
| Capture starts but there is no audio | Confirm the remote participant is playing sound, Android system capture permission was granted, and background service was not restricted. Pairing or PCM frames do not prove remote audio arrived. Ordinary media capture and meeting capture are separate paths. Try **Capture only**, explicitly retry, or switch to the Shizuku fallback. |
| Transcription or answer fails | Check network access, service settings, and account entitlement/quota. The default DeepSeek model is `deepseek-flash`; model availability and speech recognition access depend on your account. Doubao transcription needs a valid App ID, Token, and Resource ID. |
| Scanned resume imports as empty | The app extracts text from PDFs and does not perform OCR. Convert the document to a PDF with selectable text or another supported text format. |
| Overlay will not open | Allow **Display over other apps** in Android special app access, return to Live, and enable the overlay again. |

See [PRIVACY.md](../PRIVACY.md) for data flows and costs, and the [project home](../README.en.md), [third-party notices](../THIRD_PARTY_NOTICES.md), and [offline ASR notice](THIRD_PARTY_LICENSES_OFFLINE_ASR.md) for build and license information.

### Screenshot-to-JD walkthrough

DeepSeek Flash appears only as an example. The app uses the vision protocol supported by the currently selected provider. AI vision is available only when the selected model is configured and supports image input.

1. Under the job description on the Preparation tab, tap **从截图识别** (Import from screenshots), then choose up to eight recruiting screenshots or long screenshots with Android's system photo picker. Selecting images alone does not call AI.

<a href="images/ocr-jd/01-import-entry.png"><img src="images/ocr-jd/01-import-entry.png" alt="Screenshot import entry under the job description on a K50U running beta 17" width="360"></a>

2. Choose a route. When the selected model is configured and supports image input, **AI 识图并整理（发送截图）** is the primary route. After confirmation, the selected images are sent to that provider and may incur API charges. Choose **改用本机 OCR** as the local fallback. DeepSeek, Doubao/Volcengine Ark, Qwen/DashScope, OpenAI, Anthropic/Claude, Gemini and custom OpenAI-compatible services can use their supported vision protocols when the selected model and account support images.

<a href="images/ocr-jd/02-recognition-options.png"><img src="images/ocr-jd/02-recognition-options.png" alt="Actual beta 17 dialog with the send-images AI route and local OCR fallback" width="360"></a>

3. Review and edit the preview, checking technical terms, numbers and the bottom of long screenshots. The image below shows a **local OCR draft**, including real recognition errors; it is not an AI vision result. **AI整理** sends only the current OCR text. Direct AI vision sends the selected images. The existing JD changes only after an explicit **Append OCR draft** or **Replace JD with OCR draft** action; Cancel preserves it.

<a href="images/ocr-jd/03-local-preview.png"><img src="images/ocr-jd/03-local-preview.png" alt="Editable local OCR draft with AI text organization, append and replace JD actions" width="360"></a>

AI vision has a separate editable preview. One real DeepSeek Flash sample produced 7 responsibilities, 9 requirements and 1 preferred qualification. This confirms that sample only; it is not an accuracy guarantee for other images or providers. Failed requests do not automatically switch providers or retry a billable request.

### Incomplete AI vision output

When output reaches a token limit, visible text is retained in an editable preview and explicitly marked as incomplete. If there is no visible text, the app still reports an error. Only an explicit Append or Replace action changes the JD. The built-in DeepSeek vision route disables thinking and allows 8192 output tokens; other providers retain their existing request budgets. The app does not automatically retry billable requests or switch providers.

## In-app updates

Open **服务设置 → App 更新** (Service settings → App updates) to check GitHub Releases manually. The app also checks periodically in the background after launch. The default channel includes stable releases. Turn on **包含测试版** (Include test releases) to see prereleases. **稍后** postpones reminders and **跳过此版本** suppresses automatic reminders for that release.

Before downloading, review the version, plain-text release notes, package type, and size. Choose Standard if your offline model is already installed. The larger Full offline package bundles the official model for initial setup. An in-place update preserves app data and installed models. Confirm the expected data use before downloading on a metered network.

Older releases may omit the Android version code. The app marks the version as unconfirmed. If an asset has a verifiable checksum, you can choose to download it and let the app assess the APK's actual version code. If a checksum is unavailable, open the GitHub release page. When GitHub is unreachable or rate-limited, you can retry manually later. Interrupted downloads start again from the beginning.

The app makes installation available after verifying the APK's checksum, package name, version and signing certificate. If permission is needed, Android opens its **Install unknown apps** settings. Return to the app, tap Install again, and confirm in the Android installer. An incompatible certificate or a version code that has not increased prevents installation. Save your work and end any active capture, transcription, or answer generation before installing.

## Spoken trigger (LIVE-19)

- The Live tab's **Spoken trigger & immediate answer** section supports three modes: Auto (existing automatic Q&A only), Trigger only, and Hybrid (default: automatic Q&A plus spoken triggers).
- Trigger words are editable (defaults include OK / Okay / Sure / Well / Let me think / 好的 / 好 / 嗯 / 行 / 我想一下 / 让我想一下). On a trigger the words are stripped and the latest complete unanswered interviewer fragment is sent to the existing answer model; topics ignored by Auto mode are still retained for a later trigger.
- Interviewer acknowledgements such as OK / OK next never trigger. Stale, cross-topic, empty, duplicate and concurrent requests are rejected.
- The main-screen **Answer now** button and the overlay's persistent **Answer latest question now** button share one manual path. They need no trigger word and bypass automatic question classification, semantic skipping and trigger-mode gating: the main screen prefers typed text and otherwise uses the latest unanswered transcript; the overlay uses the latest unanswered interviewer question (including topics ignored by Auto mode). Each press answers one question only and never resends an old one; empty, busy, duplicate or failed requests show a clear message and can be retried manually.
- Technical topics without interrogatives are recognized, including generic plural/coordinated topics such as **Abstract classes and interfaces** / **Interfaces and abstract classes**, and unfamiliar technical topics are passed to the answer model for confirmation; casual statements with determiners such as **The system and the service.** are not misclassified as questions.
- **Local mic trigger** is off by default and requires explicit consent. Audio is recognized only in local memory, never uploaded or saved. Internal playback capture no longer counts as a microphone conflict; only another app actually occupying the meeting microphone (excluding this channel's own capture session) does. Meeting-microphone conflict, microphone mute, missing permission/offline model or device capability show a concrete live reason and fall back to the immediate-answer button; the other party saying OK never triggers. Disabling, conflicts and screen/view-model destruction stop without blocking the UI and never close the model while decoding; re-entry waits for confirmed exit of the previous capture/decoder workers, which releases the model, zeroes in-memory audio and drops late results.

## Compact adaptive overlay (LIVE-20)

- English interviews default to the brief natural spoken English answer only. Use **Show Chinese** / **Hide Chinese** to toggle the Chinese reference, and expand/collapse the full answer; Chinese interviews are unaffected.
- The answer area grows with streaming content up to 82% of available height (>75%), widens when needed within manual size, screen bounds and rotation, and scrolls internally when content overflows.
- The **More** menu holds pause/resume answer updates, stop generation, history review, raw transcript and adjustment controls; adjustments keep font size, background opacity, width/height, auto height and reset.
- When expanded, the overlay keeps a persistent **Answer latest question now** row at the bottom, outside the **More** menu and without squeezing the answer text, so you can trigger it during a meeting without switching back to the app.
