# Local offline ASR acceptance

| Check | Evidence | Status |
| --- | --- | --- |
| Existing DeepSeek/Doubao selection and credential migration | `ProviderCatalogTest` and credential JSON round trip | Passed in the 143-test unit suite |
| Explicit local mode; unknown provider rejected | `ProviderCatalogTest` | Passed in the 143-test unit suite |
| PCM routed to one selected recognizer | `PlaybackCaptureService` source review | Implemented; full meeting capture E2E remains untested |
| Absolute filesystem model paths initialize SenseVoice JNI | `OfflineAsrTranscription`; isolated host instrumentation and device logcat | Passed: recognizer initialized using `OfflineRecognizer(null, config)` |
| Chinese and English offline recognition | Isolated host instrumentation with public PCM samples; `local-asr-independent-audit.log` | Passed: Chinese 6010 ms audio in 1442 ms; English 5100 ms audio in 1299 ms |
| Bounded serialized recognition and continuation merge | `OfflineAsrTranscription`; boundary-merge unit test and isolated instrumentation | Passed: queue limit 32, overflow observed, worker released |
| Import validation and atomic model replacement | `OfflineAsrModelStore`; pinned model/token hashes and package license pointer | Passed: imported through the app's system file picker; private model and token hashes match the pinned values |
| Stop clears queued PCM and releases native stream/recognizer | `OfflineAsrTranscription`; isolated instrumentation | Passed: worker released after queue overflow |
| No model weights in APK; notices retained | APK content scan and `THIRD_PARTY_LICENSES_OFFLINE_ASR.md` | Passed |
| Unit tests, debug build, lint | `gradlew.bat --offline :app:testDebugUnitTest :app:assembleDebug :app:lintDebug` | Passed in the beta.7 source copy; 143 tests across 21 classes; one existing Java deprecation warning |
| Isolated device instrumentation | `local-asr-independent-audit-result.json` and `local-asr-independent-audit.log` | Passed: 4/4 tests, isolated package, no `INTERNET` permission |
| K50U installed app before beta.7 upgrade | PackageManager | Observed `0.2.0-beta.6` / code 7 |
| Main-app upgrade signing match and installation | Installed base APK certificate compared with beta.7 APK; `adb install -r` | Passed: certificates match; PackageManager reports `0.2.0-beta.7` / code 8 |
| Main-app startup and model readiness after upgrade | Resumed `MainActivity`, live process, in-app model status and private asset hashes | Passed: app remained in foreground; SenseVoice model reports ready and hashes match |
| Existing user configuration hash comparison | `provider_credentials.xml`, `interview_context.xml` before and after settings save | Interview-context hash unchanged; credential-file hash changed after settings serialization, credential values were not inspected |
| Full meeting playback capture E2E | Real meeting capture flow | Not tested |
| Five-minute technical English quality | Extended natural speech sample | Not tested |
| Production release variant and signing | Beta.7 Debug APK and installed certificate | Release variant not built for beta.7; installed APK uses Android Debug certificate; no production signing key is available |
| GitHub PR #3 and CI | [PR #3](https://github.com/tokayye/InterviewAssistantAndroid/pull/3) | Passed: open and unmerged; Gitleaks and both `verify` runs succeeded |
| Beta prerelease | [v0.2.0-beta.7](https://github.com/tokayye/InterviewAssistantAndroid/releases/tag/v0.2.0-beta.7) | Published with APK, SHA256SUMS, third-party notices and runtime license |

Do not mark a device or release check passed without a saved command result. Never use private interview audio for ASR acceptance.

The current candidate is `InterviewAssistantAndroid-0.2.0-beta.7.apk` (versionCode 8), built as a Debug APK. Device and APK signing certificates matched. APK SHA-256: `7c55a4e7dbd9cfde2988d1a826aa57bff6d95c996f161691df2877ed5a37cb32`. This is not a production-signed release.
