# Source publication checks / 源码发布检查

Date / 日期：2026-12-04

## 中文

- 使用 Gitleaks 8.30.1 检查工作目录、最终暂存文件快照及可达 Git 历史，并人工核对服务配置、端点和发布文件清单。扫描输出均脱敏，原始审计文件不放入仓库。
- 发布检查未发现真实 API Key、Token、私钥或签名凭证。一处确定性的单元测试会话字符串被扫描器命中，已改为明显的运行时构造示例；没有整体忽略测试目录或关闭检测规则。
- 默认云服务凭证为空，真实凭证由使用者在手机上填写。默认 RAG 地址为空，示例使用保留的无效域名。真实简历、会议录音、设备导出、服务配置、签名密钥和本地构建产物不在提交中。
- 完整离线检查：120 项单元测试通过，Debug APK 构建通过，Lint 0 错误；现有 45 项警告仍需后续维护。未调用收费识别或回答 API。
- 中英 README、教程及相对文档链接已检查。仓库包含持续 Git 历史密钥扫描和 Android 构建检查工作流；远端运行结果以 GitHub Actions 为准。
- 这是一份源码发布检查记录，不是完整漏洞审计，也不能保证扫描器发现所有敏感内容。真机功能验证范围和已知限制见 [README](../README.md) 与[设备验收记录](EMBEDDED_ADB_BETA_ACCEPTANCE.md)。

## English

- Gitleaks 8.30.1 scans cover the working directory, final staged-file snapshot, and reachable Git history, supplemented by manual configuration, endpoint, and publication-inventory checks. Scanner output is redacted; raw audit files remain outside this repository.
- The publication checks found no real API keys, tokens, private keys, or signing credentials. One deterministic unit-test session string triggered a scanner rule and was changed to an obvious runtime-constructed fixture. No whole test directory or detection rule was excluded.
- Cloud credentials and the RAG endpoint are blank by default. Users enter credentials on their phones; the RAG example uses a reserved invalid domain. Real resumes, meeting recordings, device exports, service settings, signing keys, and local build artifacts are not included in the commit.
- Full offline verification passed: 120 unit tests, Debug APK assembly, and lint with zero errors. The existing 45 warnings remain maintenance work. No paid recognition or answer API was called.
- Both READMEs, tutorials, and relative documentation links were checked. Git history secret scanning and Android build workflows are included; GitHub Actions is authoritative for remote run results.
- This is a source-publication check, not a complete vulnerability audit or a guarantee that scanners detect every sensitive value. See the [README](../README.en.md) and [device acceptance record](EMBEDDED_ADB_BETA_ACCEPTANCE.md) for tested functionality and limitations.

## 0.0.1 正式版本检查（2026-12-06）

- 版本：`versionName` 0.0.1，`versionCode` 13（仅高于当时仓库的 12；低于已装机测试包的 18，不能据此保证覆盖安装）。
- 基本功能已实现：手机端无线 ADB 采集会议音频、云端与本机离线（SenseVoice）转写、AI 建议回答与悬浮窗、简历/JD/项目资料管理、岗位 JD 截图导入（本机 OCR 与多模型 AI 识图）。
- 检查：247 项单元测试通过，Debug APK 构建通过，Lint 0 错误（以 GitHub Actions 在 main 上的运行结果为准）；持续密钥扫描（gitleaks）通过。
- 签名：与此前版本相同的稳定 Debug 证书（SHA-256 指纹见 README「签名配置」），可覆盖安装；不是 Google Play 发布签名。
- 发布方式：带 `-beta` 等后缀的版本号为预发布，无后缀的正式版本号（如 0.0.1）为正式发布。

## 0.0.1 formal release checks (2026-12-06)

- Version: `versionName` 0.0.1, `versionCode` 13 (higher than the repository's previous code 12, but lower than device-test code 18; this does not guarantee an upgrade over those builds).
- Core features complete: on-phone wireless-ADB meeting-audio capture, cloud and on-device offline (SenseVoice) transcription, AI suggested answers with overlay, resume/JD/project material management, and JD screenshot import (on-device OCR plus multi-model AI vision).
- Checks: 247 unit tests pass, Debug APK assembly passes, lint reports zero errors (per GitHub Actions runs on main); continuous secret scanning (gitleaks) passes.
- Signing: the same stable Debug certificate as earlier builds (SHA-256 fingerprint in the README signing section), so overlay installs work; not a Google Play release signing key.
- Release kinds: versions with a suffix such as `-beta` publish as prereleases; versions without a suffix (such as 0.0.1) publish as formal releases.


## 0.0.1 发布结果 / Publication outcome

- `0.0.1 / 13` 已于 2026-12-06 正式发布，标签 `v0.0.1` 指向 `5317d9cb72af1653c4d74dcf35753774ed473b7a`。发布任务已实际成功，APK、校验文件、许可证和构建信息均已核对；旧版本 Release 与标签已按维护者授权清理。
- 发布记录：[Release](https://github.com/tokayye/InterviewAssistantAndroid/releases/tag/v0.0.1) · [成功运行](https://github.com/tokayye/InterviewAssistantAndroid/actions/runs/47652008850)。
- 此 PR 保持 `0.0.1 / 13`，不触发重新发布。已装测试包 `0.2.0-beta.17 / 18` 的设备无法直接用版本码 13 覆盖；本次未卸载、清数据或降级用户手机。
- 后续 Release 标题只用标签名，例如 `v0.0.2`；标题简化不改变版本、APK 文件名、签名或已有 Release。

- `0.0.1 / 13` was formally published on 2026-12-06. Tag `v0.0.1` points to `5317d9cb72af1653c4d74dcf35753774ed473b7a`; publication succeeded and the required assets, checksums, certificate and build metadata were verified. Older releases and tags were removed with maintainer authorization.
- This PR keeps `0.0.1 / 13` and does not republish it. A device running test build `0.2.0-beta.17 / 18` cannot upgrade to version code 13. No user device was uninstalled, cleared or downgraded.
- Future Release titles use only the tag, such as `v0.0.2`. This naming convention does not change APK filenames, versions, certificates or existing releases.

## v0.0.2 正式版 / Formal release

- 发布分支 `release/v0.0.2` 基于 `eddd283b1eb2c1018afee815b1282a5d7191b67a`，包含 PR #20 的应用内更新。标准包和内置 SenseVoice 模型的完整包均使用版本 `0.0.2`、版本码 `25` 和稳定 Debug 测试证书。
- 对于 `0.0.5 / 24` 候选版，更新器使用 `build-info.txt` 的 `version_code` 判断是否可升级。两份 APK 的摘要见 `SHA256SUMS.txt`，相关许可随发布提供。本次发布核验涵盖构建、元数据与附件，真机升级单独验收。
- Branch `release/v0.0.2` is based on `eddd283b1eb2c1018afee815b1282a5d7191b67a`, which includes in-app updates from PR #20. Both the standard APK and the full APK bundling SenseVoice use version `0.0.2`, version code `25`, and the stable Debug test certificate.
- The updater on candidate `0.0.5 / 24` uses `version_code` in `build-info.txt` to determine update eligibility. `SHA256SUMS.txt` lists both APK digests, and the release includes third-party license files. Device upgrade acceptance is separate from build, metadata, and asset verification.

## v0.0.3 本地权限复核 / Local permission verification

- 基线为已发布的 v0.0.2（`6cf7e82`，版本提交在 `release/v0.0.2`，包含 `eddd283` 的应用功能）。v0.0.2 两份 APK 都含有 `READ_EXTERNAL_STORAGE`、`WRITE_EXTERNAL_STORAGE` 和 `READ_PHONE_STATE`。合并报告将写存储和读手机状态归因于 SPAKE2 Android AAR 的旧目标 SDK 兼容规则，读存储由写存储连带引入。
- `:app:verifyDebugManifestPermissions` 检查构建生成的合并清单。检查在旧清单上报出三项权限，加入移除声明后通过。另用 `aapt dump permissions` 复核标准和完整 APK。真机资料导入、会议采集和模型推理需分别验证。
- The baseline is published v0.0.2 (`6cf7e82` on `release/v0.0.2`), which includes the app functionality from `eddd283`. Both v0.0.2 APKs contained `READ_EXTERNAL_STORAGE`, `WRITE_EXTERNAL_STORAGE`, and `READ_PHONE_STATE`. The merger report attributes storage write and phone state to the SPAKE2 Android AAR's legacy target SDK compatibility rules. Storage write in turn implied storage read.
- `:app:verifyDebugManifestPermissions` checks the generated merged manifest. It reported all three permissions on the original manifest and passed after adding the removal declarations. Use `aapt dump permissions` to verify both packaged APKs. Device imports, meeting capture, and model inference require separate checks.
