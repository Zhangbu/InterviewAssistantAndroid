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
