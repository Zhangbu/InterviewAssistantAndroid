# Offline ASR third party notices

## sherpa-onnx Android runtime 2.0.3

- Source: https://github.com/k2-fsa/sherpa-onnx/tree/v2.0.3
- License: Apache License 2.0; complete text: [`licenses/sherpa-onnx-Apache-2.0.txt`](../licenses/sherpa-onnx-Apache-2.0.txt)
- Android AAR SHA-256: `4c766e2e74c9d33d595338c21fe3b305c73ba45d47e96a235675c33142a2ec50`
- The AAR contains sherpa-onnx JNI and ONNX Runtime binaries for arm64-v8a, armeabi-v7a, x86, and x86_64.

The full Apache License 2.0 text is available at https://www.apache.org/licenses/LICENSE-2.0. The upstream repository's license and notices are authoritative.

## SenseVoiceSmall int8 ONNX model

- Model name: SenseVoiceSmall (converted to ONNX by the sherpa-onnx project)
- Original model: https://www.modelscope.cn/models/iic/SenseVoiceSmall
- Model card: https://huggingface.co/FunAudioLLM/SenseVoiceSmall
- Conversion and model package: https://k2-fsa.github.io/sherpa/onnx/sense-voice/pretrained.html
- Author/source attribution: Tongyi Lab / Alibaba Group; FunASR and SenseVoice projects. The converted ONNX package is published by the sherpa-onnx project.
- Model card license: `other`, linked to the FunASR Model Open Source License Agreement at https://github.com/modelscope/FunASR/blob/main/MODEL_LICENSE.
- Model package: `sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17.tar.bz2`
- Package SHA-256: `7d1efa2138a65b0b488df37f8b89e3d91a60676e416f515b952358d83dfd347e`
- `model.int8.onnx` SHA-256: `c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51`
- `tokens.txt` SHA-256: `f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc`

- `LICENSE` reference SHA-256: `221c6df10b0931a5629adad671ea48fb7747e034c414b6d2bfa275bc3dd4ea17`

The standard APK includes the runtime and supports an explicit HTTPS download or manual import. The optional full APK also includes the official `model.int8.onnx`, `tokens.txt`, and `LICENSE` reference. Both build and app validation check the pinned sizes and hashes in `app/src/main/assets/sensevoice.properties`. The APK includes a copy of the FunASR model agreement. Maintain the SenseVoiceSmall name and the Tongyi Lab / Alibaba Group, FunASR, and sherpa-onnx attribution when redistributing the weights.

## Full model license text

The upstream agreement may be revised by its authors. Its section 2.2 requires attribution and preservation of model names. [FunASR Model Open Source License Agreement](https://github.com/modelscope/FunASR/blob/main/MODEL_LICENSE)

## Build both APKs

Use the same checkout, Android toolchain and debug or CI signing configuration for both builds. The APKs share the app ID and version. Copy the first APK before the second build because both commands use the existing Gradle output path. A clean rebuild with the same Gradle and Android SDK versions uses the same pinned weights.

```sh
./gradlew :app:assembleDebug
mkdir -p dist
cp app/build/outputs/apk/debug/app-debug.apk dist/InterviewAssistantAndroid-0.0.2.apk

# Obtain and extract the pinned official archive outside the repository first.
./gradlew :app:assembleDebug -PofflineModelDir=/absolute/path/to/extracted/sensevoice-directory
cp app/build/outputs/apk/debug/app-debug.apk dist/InterviewAssistantAndroid-0.0.2-offline.apk
```

On Windows use `gradlew.bat` and quote the `-PofflineModelDir=…` argument if the path contains spaces. The explicit full build fails on missing or mismatched files. Add `--offline` when Gradle dependencies are already cached. Downloading the source archive is a separate network step. The full APK stores the 239,233,841-byte ONNX model uncompressed and adds approximately 228 MiB to the standard APK. Keep generated packages and model weights outside Git.
