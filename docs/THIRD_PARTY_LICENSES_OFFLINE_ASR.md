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

The app does not bundle model weights. Users import the official exported `model.int8.onnx`, `tokens.txt`, and its `LICENSE` reference file. The importer checks the pinned model/token hashes and preserves the source license reference. Model weights are governed by the model card's license, separately from the FunASR toolkit's MIT license and sherpa-onnx runtime license. Keep the SenseVoiceSmall name and attribution when using or sharing the weights.

## Full model license text

The upstream agreement is maintained at https://github.com/modelscope/FunASR/blob/main/MODEL_LICENSE and may be revised by its authors. Read that source before redistributing model weights. The model package itself carries a pointer to the agreement rather than a copy of its full text.
