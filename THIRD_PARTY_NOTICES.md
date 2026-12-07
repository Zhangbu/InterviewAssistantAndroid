# Third party notices

InterviewAssistant Android is derived from [AI-interview-Assistant](https://github.com/pennyzhaozhao/AI-interview-Assistant), licensed under MIT. The repository-level `LICENSE` retains the upstream copyright notice. This extraction does not change the license of upstream contributions.

The app packages the following third-party code or depends on the following projects. Versions below match the Android Gradle configuration or bundled asset.

| Component | Version | License | Source |
| --- | --- | --- | --- |
| scrcpy server asset | 5.0.1 | Apache-2.0 | [Genymobile/scrcpy](https://github.com/Genymobile/scrcpy), corresponding source tag `v5.0.1`; license text in `licenses/scrcpy-5.0.1-Apache-2.0.txt` |
| Shizuku API and provider | 13.1.5 | MIT | [RikkaApps/Shizuku-API](https://github.com/RikkaApps/Shizuku-API); published Maven POMs declare MIT; license text in `licenses/shizuku-api-MIT.txt` |
| LibADB Android | 3.1.1 (`c849886ebc6d48e7b46d967e78a6bb65c90c3b74`) | Apache-2.0 option selected; BSD-3-Clause and MIT notices also apply to marked files | [MuntashirAkon/libadb-android](https://github.com/MuntashirAkon/libadb-android/tree/3.1.1); source in `app/src/main/java/io/github/muntashirakon/adb`, with local changes for TLS-only connections, timeout/close, identity rotation and log redaction; license texts in `licenses/` |
| SPAKE2 Android / JNI | 2.2.1 | LGPL-3.0; native SPAKE2/Ed25519 includes ISC-style Google code and MIT fiat-crypto; glibc SHA-512 is LGPL-2.1-or-later | [SPAKE2 Java and JNI](https://github.com/MuntashirAkon/spake2-java/tree/7615ddd680b990e14513ebb66eac4cb0dbf82464), [pinned SPAKE2 C submodule and file notices](https://github.com/MuntashirAkon/spake2-c/tree/0d15933e5ba3e662cb01245a7ac0dc9fca3eac31); `licenses/spake2-LGPL-3.0.txt` and `licenses/GPL-3.0.txt` |
| Conscrypt Android | 2.5.3 | Apache-2.0; native BoringSSL has separate notices | [Conscrypt](https://github.com/google/conscrypt/tree/2.5.3), [native source notices](https://github.com/google/conscrypt/blob/2.5.3/NOTICE); local ADB TLS provider only |
| OkHttp | 4.12.0 | Apache-2.0 | [square/okhttp](https://github.com/square/okhttp); copied upstream license in `licenses/okhttp-Apache-2.0.txt` |
| Apache Commons Compress | 1.28.0 | Apache-2.0 | [Apache Commons Compress](https://commons.apache.org/proper/commons-compress/), Copyright 2002–2025 The Apache Software Foundation. This product includes software developed at The Apache Software Foundation (https://www.apache.org/). [Apache License 2.0](https://www.apache.org/licenses/LICENSE-2.0) |
| PDFBox Android | 2.0.27.0 | Apache-2.0 | [TomRoush/PdfBox-Android](https://github.com/TomRoush/PdfBox-Android); copied upstream license and NOTICE in `licenses/pdfbox-android-LICENSE.txt` and `licenses/pdfbox-android-NOTICE.txt` |
| Bouncy Castle | 1.72 (PDFBox Android transitive dependency) | MIT-style Bouncy Castle license | [bcgit/bc-java](https://github.com/bcgit/bc-java), release tag `r1rv72`; license text in `licenses/bouncycastle-MIT.html` |
| AndroidX Compose, Activity, Lifecycle | versions resolved from Compose BOM 2025.02.00 and pinned declarations in `app/build.gradle.kts` | Apache-2.0 | [AndroidX](https://github.com/androidx/androidx); Google Maven artifacts |
| JUnit | 4.13.2 | EPL-1.0 | [junit-team/junit4](https://github.com/junit-team/junit4) (tests only) |
| JSON-java | 20240303 | Public Domain | [Version-specific license](https://github.com/stleary/JSON-java/blob/20240303/LICENSE) (tests only) |
| sherpa-onnx Android runtime | 2.0.3 | Apache-2.0 | [k2-fsa/sherpa-onnx v2.0.3](https://github.com/k2-fsa/sherpa-onnx/tree/v2.0.3); official Android AAR at `app/libs/sherpa-onnx-2.0.3.aar`; license at `licenses/sherpa-onnx-Apache-2.0.txt`; ABI and digest details in [offline ASR notices](docs/THIRD_PARTY_LICENSES_OFFLINE_ASR.md) |
| ML Kit Text Recognition, Chinese and Latin bundled SDKs | 16.0.1 | ML Kit Terms of Service | [Official Android guide](https://developers.google.com/ml-kit/vision/text-recognition/v2/android); Google Maven POMs point to [ML Kit Terms](https://developers.google.com/ml-kit/terms), which incorporate Google APIs Terms. Models are bundled in the app; on-device input/output are not sent to Google, though SDK metrics and update/compatibility traffic may contact Google. |

Gradle resolves dependencies from Google Maven, Maven Central, and JitPack (SPAKE2 only); the official sherpa-onnx Android AAR is checked in to pin its JNI/native ABI version. Before public APK redistribution, review the native notices and satisfy the LGPL combined-work requirements, including access to the matching sources and a supported way to rebuild the application against a modified SPAKE2 library. For a test build, the pinned Android SPAKE2 dependency in `app/build.gradle.kts` is the substitution point for a rebuilt AAR; a locally rebuilt debug APK can be installed with its own debug signature.

The app uses the names DeepSeek and Doubao to describe optional services. Their trademarks and service terms belong to their respective owners. This repository does not include their SDKs or API credentials.

Shizuku Manager is a separately installed application, not bundled here. Its Apache-2.0 license is distinct from the MIT license of the Shizuku API/provider libraries used by this project.
