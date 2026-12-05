# Dynamic model discovery acceptance

| Check | Evidence | Status |
| --- | --- | --- |
| OpenAI-compatible model listing and cursor pagination | `ModelDirectoryTest` mocked HTTPS responses, Bearer auth, and `after` cursor | Passed |
| Anthropic model listing and cursor pagination | `ModelDirectoryTest` verifies `/v1/models`, `x-api-key`, `anthropic-version`, and `after_id` | Passed |
| Gemini model listing and page-token pagination | `ModelDirectoryTest` verifies `x-goog-api-key`, `pageToken`, and filters out non-generation models | Passed |
| No guessed or cross-host credential forwarding | HTTPS, placeholder, embedded-credential, and cross-host response checks in `ModelDirectoryTest`; production redirects disabled | Passed |
| Cached models stay isolated by service address and API key | Provider catalog cache-key checks in `ModelDirectoryTest` | Passed |
| Failed refresh preserves the existing cache and selection | Refresh result is applied only on success; `ModelDirectoryTest` checks cache and selected model | Passed |
| Legacy provider models and separate ASR key survive JSON migration | Credential JSON round-trip in `ModelDirectoryTest` | Passed |
| Full desktop unit suite | `gradlew.bat --offline --rerun-tasks :app:testDebugUnitTest :app:assembleDebug :app:lintDebug`; 156 tests in 22 suites | Passed, 0 failures |
| Debug build and lint | Same Gradle invocation; 0 lint errors, 47 warnings across existing project sources | Passed |
| beta.8 debug APK | `app/build/outputs/apk/debug/app-debug.apk`; versionCode 9; SHA-256 recorded in task result | Built; Android Debug certificate |
| Main-app device upgrade and configuration preservation | Prohibited by `DEVICE-TEST-SAFETY-BLOCK.txt` for this task | Not tested |
| Private remote question-library health endpoint | Read-only request with 2-second timeout and redirects disabled | Timed out; private local BaseURL restored but not committed |
| Local secret scanner | Gitleaks binary unavailable in this environment | Not run; CI secret scan remains required |

The app requests a model directory only after an explicit refresh. Directory calls do not send interview content or invoke inference. Successful responses are saved with the existing encrypted provider credentials. A custom compatible service without a directory endpoint can use manually entered model IDs.
