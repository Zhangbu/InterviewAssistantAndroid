# Resume and project summary reliability acceptance

This fix branch is based on beta.9 commit `8bbaf02`, the current head of the separately reviewed meeting-audio PR #5. The beta.10 APK built from this branch contains those base commits, so it is retained locally for review and will not be published while PR #5 remains under review.

| Area | Acceptance | Evidence |
| --- | --- | --- |
| Root cause | DeepSeek's documented default thinking mode can consume the existing 1,200-token completion budget before visible `content`; `finish_reason=length` was ignored. | Official [thinking mode guide](https://api-docs.deepseek.com/guides/thinking_mode/) and [Chat Completions reference](https://api-docs.deepseek.com/api/create-chat-completion/); synthetic reasoning-only/length fixture. |
| DeepSeek summary request | Keep the user's selected model and credentials; send documented `thinking.type=disabled` only to the built-in DeepSeek provider for resume/project summaries. | Request body unit fixtures verify DeepSeek opt-out and that ordinary interview requests and custom providers do not receive the DeepSeek field. |
| Resource bounds | Resume and project summaries have separate fixed output budgets and a 90-second call timeout. No retry or unbounded token increase. | `AnswerPurpose` assertions and request body fixtures. |
| Response handling | Process SSE frames with CRLF, multiple `data` lines, `[DONE]`, and a final frame at EOF. Accept OpenAI-compatible and Anthropic JSON response shapes. Report output truncation, reasoning-only, empty body, unsupported format, HTTP/network failure distinctly. | Synthetic protocol fixtures in `InterviewPromptTest`; no live API credentials or user data. |
| Privacy and persistence | Never display `reasoning_content`; never include response bodies or credentials in errors. A failed/canceled resume summary does not call persistence, so source and previous summary remain. Project summary failures do not call persistence and clear the busy state. | Synthetic error fixtures and pure resume/project update tests cover failure preservation and successful summary-only updates; no private material used. |
| Shared-path regression | Keep regular interview request budget/parameters and provider-native protocol fields unchanged. | Unit fixtures cover the regular DeepSeek request, custom OpenAI-compatible summary request, and Anthropic JSON output. |
| Device/online scope | No connected Android tests, install, uninstall, data clear, or paid model/ASR calls. | Desktop-only test/build/lint evidence will be recorded in the PR; device verification is blocked by `DEVICE-TEST-SAFETY-BLOCK.txt`. |

## 中文验收表

| 范围 | 验收条件 | 证据 |
| --- | --- | --- |
| 根因 | DeepSeek 官方默认思考模式可能先消耗现有 1200 token 输出上限，导致正文没有预算；旧代码忽略 `finish_reason=length`。 | [思考模式文档](https://api-docs.deepseek.com/guides/thinking_mode/)、[Chat Completions API](https://api-docs.deepseek.com/api/create-chat-completion/) 与模拟 reasoning-only/length fixture。 |
| DeepSeek 摘要请求 | 保留用户所选模型和凭证；仅内置 DeepSeek 服务的简历/项目摘要发送官方支持的 `thinking.type=disabled`。 | 请求体单测验证 DeepSeek 关闭思考模式，普通面试和自定义服务商不带 DeepSeek 特有字段。 |
| 资源上限 | 简历摘要和项目摘要使用各自固定输出预算及 90 秒总超时；不自动重试、不无限增加 token。 | `AnswerPurpose` 与请求体 fixture。 |
| 响应处理 | SSE 支持 CRLF、多行 `data`、`[DONE]` 和 EOF 最后一帧；支持 OpenAI 兼容及 Anthropic JSON 响应；分别报告截断、仅思考、空正文、格式不支持、HTTP/网络错误。 | `InterviewPromptTest` 中的模拟协议 fixture；不使用真实 API 凭证或用户资料。 |
| 隐私与持久化 | 不显示 `reasoning_content`，错误不含响应正文或凭证。简历摘要失败/取消不会调用持久化，原文与旧摘要保留；项目摘要失败不持久化并清除忙碌状态。 | 模拟错误 fixture 与简历/项目纯数据更新测试覆盖失败保护和成功时只更新摘要；未使用私人资料。 |
| 共享链路回归 | 普通面试请求参数和其它服务商原生协议保持原有语义。 | 普通 DeepSeek 面试请求、自定义 OpenAI 兼容项目摘要、Anthropic JSON fixture。 |
| 设备/在线范围 | 不运行 connected Android tests，不安装/卸载/清数据，不调用收费模型或 ASR。 | PR 记录桌面单测/build/lint；`DEVICE-TEST-SAFETY-BLOCK.txt` 禁止当前设备验证。 |
