# Local offline ASR acceptance

| Check | Evidence | Status |
| --- | --- | --- |
| Existing DeepSeek/Doubao selection and credential migration | `ProviderCatalogTest` and credential JSON round trip | Passed: all 139 unit tests passed |
| Explicit local mode; unknown provider rejected | `ProviderCatalogTest` | Passed: all 139 unit tests passed |
| PCM routed to one selected recognizer | `PlaybackCaptureService` source review | Implemented; device exercise pending |
| Bounded serialized recognition and continuation merge | `OfflineAsrTranscription`; boundary-merge unit test | Passed in unit suite; device exercise pending |
| Import validation and atomic model replacement | `OfflineAsrModelStore`; pinned model/token hashes and package license pointer | Source and hash checks complete; device import pending |
| Stop clears queued PCM and releases native stream/recognizer | `OfflineAsrTranscription`; device lifecycle test | Source review complete; device lifecycle test blocked by device lock |
| No model weights in APK; notices retained | APK content scan and `THIRD_PARTY_LICENSES_OFFLINE_ASR.md` | Passed |
| Unit tests, debug/release builds, lint | `gradlew.bat --offline :app:testDebugUnitTest :app:assembleDebug :app:assembleRelease :app:lintDebug` | Passed: 139 tests; lint has existing Java TLS/shared preference warnings |
| K50U install | PackageManager reports `0.2.0-beta.5` / code 6; signing certificate matches previous install | Passed; Debug APK installed with `adb install -r` |
| K50U local recognition | Public/synthetic SenseVoice sample | Blocked: device is at fingerprint lock screen; no audio recognition claimed |
| Release build and signing check | Release variant built unsigned; installed APK uses Android Debug certificate | Build passed; no release signing key available |
| GitHub PR, CI, prerelease | Authenticated GitHub route required | Blocked by GitHub network connectivity |

Do not mark a device or release check passed without a saved command result. Never use private interview audio for ASR acceptance.

The locally retained debug APK is `InterviewAssistantAndroid-0.2.0-beta.5.apk` (versionCode 6), signed with the Android Debug certificate. SHA-256: `0ef3827907bee70f39f25bc55d67a647878540c9c0ffe0db3f992f285122d795`. It is not a signed production release.

The locally retained debug APK is `InterviewAssistantAndroid-0.2.0-beta.5.apk` (versionCode 6), signed with the Android Debug certificate. SHA-256: `0ef3827907bee70f39f25bc55d67a647878540c9c0ffe0db3f992f285122d795`. It is not a signed production release.
