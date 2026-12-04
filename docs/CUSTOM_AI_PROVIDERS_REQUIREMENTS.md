# 自定义 AI 服务商需求与验收

## 范围

- 本地模型目录按服务商分组，可搜索模型 ID 和名称，显示选中标记和凭证状态。支持豆包方舟、DeepSeek、通义千问、OpenAI、Claude、Gemini 与自定义服务商。
- 面试回答、简历摘要、项目摘要均使用当前选中的服务商和模型。
- 内置 DeepSeek 保持默认服务商及原模型体验；现有豆包语音配置继续独立工作。
- ASR 使用已有豆包或独立 DeepSeek 配置。自定义文本服务商的密钥不得用于 DeepSeek ASR。
- Claude 使用原生 Anthropic Messages。Gemini 及其他预设使用各自的兼容 Chat Completions 接口。应用不自动发现模型。

## 数据和请求

- 自定义服务商包含稳定 ID、显示名称、HTTPS Base URL、API Key、可手动维护的模型列表及所选模型。
- 凭证继续由 Android Keystore AES-GCM 加密保存在应用私有存储；已有数据升级后保留 DeepSeek、豆包及用户资料。
- Base URL 支持带版本前缀（如 `/v1`），请求拼接 `/chat/completions` 且不重复路径；拒绝 HTTP、userinfo、query、fragment 及无效字段。
- 不自动探测模型；打开设置不发网络请求。切换服务商时清楚显示当前模型。
- 编辑器保存先更新设置草稿。外层保存才写入凭证；取消时丢弃该层改动。请求开始时固定服务商和模型快照，文本生成期间禁止持久化更改。
- 所选服务商将接收其请求所需的简历、JD、问题、项目资料或对话上下文。设置界面说明此数据流向。

## 验收

- [ ] 搜索预设与自定义模型，确认分组、勾选和配置状态。关闭列表后保留草稿选中项。
- [ ] 配置所选模型，确认密钥遮罩和 HTTPS 校验。新增、编辑和删除自定义服务商，验证各级取消和外层保存。
- [ ] 确认兼容请求使用所选模型与 Bearer Key。Claude 使用 `x-api-key`、顶层 `system` 和 Messages SSE 文本事件。
- [ ] 覆盖升级保留资料和凭证。完整旧豆包配置沿用豆包，其余沿用 DeepSeek ASR。编辑文本 Key 不改变 ASR Key。
- [ ] 运行离线测试、构建和 lint。真机验收仅操作设置，不启动转写或文本生成。

预设接口参考。[火山方舟](https://www.volcengine.com/docs/82379/1494384) · [DeepSeek](https://api-docs.deepseek.com/api/create-chat-completion/) · [阿里云百炼](https://help.aliyun.com/zh/model-studio/qwen-api-via-openai-chat-completions) · [OpenAI](https://platform.openai.com/docs/api-reference/chat/create) · [Anthropic](https://platform.claude.com/docs/en/api/messages) · [Gemini](https://ai.google.dev/gemini-api/docs/openai)
