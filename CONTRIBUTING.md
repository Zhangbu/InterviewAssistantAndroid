# Contributing

Contributions are welcome. Keep changes focused, preserve upstream attribution and third-party licenses, and do not add private resumes, meeting recordings, credentials, device identifiers, local paths, generated builds, or APKs.

## Build and verify

Use JDK 21 and Android SDK Platform 35 with Build Tools 35.0.0. The first build downloads Gradle dependencies. To build the debug APK, run on Windows:

```powershell
& "$PWD\gradlew.bat" :app:assembleDebug
```

On macOS/Linux use `bash ./gradlew :app:assembleDebug`. No provider credentials are required to build. Remote question retrieval is optional; its URL can be entered in app settings. HTTP is unencrypted and should be used only on a trusted network. Keep local endpoint configuration private.

Please describe the behavior changed and the verification run in your pull request. Do not contribute API keys, `.env` files, local configuration, resumes, meeting audio, transcripts, logs containing personal information, signing keys, generated builds, or APKs. Preserve upstream attribution and third-party license requirements described in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

Pull-request builds and version releases are described in the “Continuous integration and releases” section of [README.md](README.md) and [README.en.md](README.en.md). A pull request produces a downloadable test APK; a version is published by pushing a `v<versionName>` tag, which must match `versionName` in `app/build.gradle.kts`.
