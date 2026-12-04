# Security / 安全

不要把真实 API Key、Token、签名密钥、配对码、个人简历、会议音频或含敏感信息的日志提交到仓库、Issue 或 Pull Request。服务凭证在手机应用的「服务设置」填写，不能写入源码或示例文件。`rag.properties` 和本机构建配置已被忽略。

如果怀疑密钥已泄露，先在服务商处撤销并更换密钥。删除文件或新增提交并不能清除旧 Git 历史中的凭证。请通过私下渠道联系维护者，不要在公开 Issue 中粘贴凭证或原始个人资料。

仓库包含脱敏的 Gitleaks 历史扫描 CI。安装 [Gitleaks](https://github.com/gitleaks/gitleaks) 后也可在本地运行：

```sh
gitleaks dir . --redact=100 --no-banner
gitleaks git . --log-opts="--all" --redact=100 --no-banner
```

扫描不能保证发现所有敏感内容；发布前还需人工检查配置、文档、提交历史和二进制附件。不要为了消除告警而整体忽略测试或配置目录。

## English

Never commit real API keys, tokens, signing keys, pairing codes, personal resumes, meeting audio, or sensitive logs to this repository, issues, or pull requests. Enter service credentials in the phone app's settings. Do not put them in source code or examples. Local build settings and `rag.properties` are ignored.

If a credential may have leaked, revoke and rotate it at the provider first. Deleting a file or adding a new commit does not remove credentials from older Git history. Contact the maintainer privately without posting credentials or personal material in a public issue.

The repository includes a redacted Gitleaks history scan in CI. The commands above scan the working directory and reachable history locally. Scanners cannot guarantee that all sensitive content will be detected; manually review configuration, documentation, history, and binary attachments before publishing. Do not silence findings by excluding entire test or configuration directories.
