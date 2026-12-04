# InterviewAssistant Android

**An Android interview assistant for organizing experience, capturing meeting playback audio on the phone, transcribing questions, and generating editable suggested answers.** The app manages documents and its overlay locally. Speech recognition and AI answers require credentials for services you choose and configure.

[简体中文](README.md) · [中文使用教程](docs/USAGE.zh-CN.md) · [English tutorial](docs/USAGE.en.md)

## Project lineage

This independently maintained Android project builds on the source and interview-assistance capabilities of [pennyzhaozhao/AI-interview-Assistant](https://github.com/pennyzhaozhao/AI-interview-Assistant). This repository adds and maintains the Kotlin/Compose phone UI, on-device Wireless ADB pairing and automatic reconnect, playback capture, document import, and floating overlay. It is not an official Android distribution from upstream. The original copyright and MIT license text are retained in [LICENSE](LICENSE); dependencies are documented in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

## Download a test APK

Download the APK and `SHA256SUMS.txt` from [GitHub Releases](https://github.com/tokayye/InterviewAssistantAndroid/releases). The current package is a Debug test build. An in-place update requires the same signing certificate as the installed app. If Android reports a signature mismatch, back up your data before deciding how to handle the existing installation. Production distribution requires a maintainer-managed release signing key.

Source repository: [github.com/tokayye/InterviewAssistantAndroid](https://github.com/tokayye/InterviewAssistantAndroid)

## Features

- **Capture meeting audio on the phone:** Android 11+ can pair through built-in Wireless ADB and start capture on the phone, without a PC ADB bridge or Shizuku. Shizuku is an explicit fallback. Core app features remain available on Android 10.
- **Capture is separate from online processing:** “Capture Tencent Meeting audio only” checks capture status without starting a transcription provider. “Start assistance” starts continuous transcription and automatic answers.
- **Transcription and answers:** Configure Doubao streaming transcription or DeepSeek audio recognition. Questions can be answered automatically or edited and submitted manually. Recognition and answers require valid service access and may incur charges.
- **Answers intended for speaking:** Ordinary questions request one conclusion and three short bullet points. Explicit coding exercises retain approach, steps, fenced code, and complexity sections.
- **Interview materials:** Import text based PDF, DOCX, TXT, or Markdown resumes and project documents, enter the job description, and switch between Chinese and English answer languages. Project excerpts are retrieved locally before being supplied as context to an answer.
- **Floating answers:** Drag, collapse, and scroll the overlay; adjust its size and background opacity; and enable automatic height. Android overlay permission is required the first time.
- **Optional remote question library:** Off by default, with no endpoint in the default build. It can be enabled only after building with your own HTTPS service configuration. Each lookup sends up to 800 characters of the current question and times out after two seconds before continuing the regular answer flow.
- **Offline preview:** Show a built-in sample answer without calling a cloud API, so you can learn the interface first.

## Quick start

1. Install and open the app on your Android phone. For built-in capture on Android 11+, enable **Wireless debugging** in Developer options and allow app notifications. Follow the [usage tutorial](docs/USAGE.en.md#1-set-up-phone-audio-capture) to pair with Android.
2. On the **Prepare** page, import a resume, enter the job description for this interview, and optionally import project documents. Previewing files, entering materials, local project retrieval, and offline preview do not require API credentials.
3. Open **Service settings** to select built-in DeepSeek or add multiple HTTPS providers compatible with OpenAI Chat Completions. Maintain model names manually. The built-in DeepSeek model defaults to `deepseek-flash`. Interview answers, resume summaries, and project summaries use the selected text provider. Doubao configuration remains separate for transcription; a custom text provider key is never used for DeepSeek ASR. Credentials are stored locally and protected by Android Keystore.
4. Choose **普通话** (Mandarin) or **English**. Use **Capture Tencent Meeting audio only** to check capture first. Tap **Start assistance** when you want live transcription and answers. Online requests may incur provider charges.
5. Review questions and answers on **Live**. Expand the manual input area to edit or submit a question. To view answers above other apps, grant overlay permission and enable the overlay. Tap **End capture and assistance** when finished.

DeepSeek transcription uses the `/v1/tools/asr` endpoint and the separately saved DeepSeek key. Access to a chat model does not necessarily include access to that speech endpoint. Confirm your account supports it, or configure Doubao transcription. Custom providers support only OpenAI Chat Completions-compatible endpoints and do not discover models automatically. The selected text provider receives the resume, job description, question, project material, and conversation context needed for each operation; review its data handling policy before use.

The full [English usage tutorial](docs/USAGE.en.md) covers first-time pairing, manual port fallback, the Shizuku fallback, and troubleshooting.

## Build from source

Requires JDK 21, Android SDK Platform 35, and Android Build Tools 35.0.0. The first Gradle build downloads dependencies; offline builds work only after the dependencies have been cached.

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

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`. Developers can install it with Android Studio or, on a computer configured with Android Platform Tools and an authorized debugging connection, run `adb install -r app/build/outputs/apk/debug/app-debug.apk`. Routine phone pairing, capture, and use do not require a computer connection. See [CONTRIBUTING.md](CONTRIBUTING.md) for build and contribution guidance.

## Verification scope

Android 10 (API 29) is the minimum for core features. In-app Wireless ADB requires Android 11 (API 30) or newer. The latest built-in Wireless ADB beta was exercised on a Redmi K50 Ultra running Android 13 and MIUI 14: uncached discovery, cached reconnection, discovery fallback after the system port changed, and capture-only startup and process cleanup were verified. The user previously confirmed stopping and restarting capture after unplugging USB; that unplugged scenario was not repeated separately on the latest 120-test build. No paid transcription or answer service was started during these checks.

Other phones, Android versions, meeting apps, device reboot, Wi-Fi address changes, extended English transcription, and the end-to-end paid AI flow do not have broad verification results. Wireless debugging must be enabled and confirmed by the user in Android settings; vendor background restrictions may interrupt services. Try **Capture only** on your device first.

## Privacy and costs

Resumes, job descriptions, project documents, and service settings are stored in Android app-private storage. Resume, job description, and project text are not additionally encrypted by the app. API credentials are protected with Android Keystore. A DeepSeek answer request may include the selected resume context, job description, current question, locally retrieved project excerpts, and recent interview context. Explicit resume or project summaries also send the corresponding document text. Audio is sent to the selected transcription service. The optional remote question library receives only the current question. Capture, document import, local project retrieval, and offline preview do not call cloud services.

Provider privacy terms, retention, and fees are determined by each provider. Process only meeting audio and personal information you are authorized to use. Before starting online assistance, ensure participants are informed and follow applicable rules. See [PRIVACY.md](PRIVACY.md).

Read the [security guidance](SECURITY.md) before contributing or filing an issue, and keep real credentials, resumes, and meeting recordings private.

## License

This project carries forward the MIT license and copyright attribution from upstream [AI-interview-Assistant](https://github.com/pennyzhaozhao/AI-interview-Assistant); see [LICENSE](LICENSE). Dependencies and bundled components have their own licenses. In particular, review the LGPL distribution requirements for the SPAKE2 component before redistributing, along with [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) and the license texts in `licenses/`. This repository does not provide a hosted AI service or cloud credentials.
