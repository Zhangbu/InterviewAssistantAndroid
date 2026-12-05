# 动态模型目录验收 / Model directory acceptance

## 目录协议 / Directory protocols

| 服务 / Service | 查询方式与限制 / Query and limits |
| --- | --- |
| [DeepSeek](https://api-docs.deepseek.com/api/list-models) | `GET /models`，仅使用文本 Bearer Key / Text Bearer key only; filter non-text input/output when declared. |
| [OpenAI](https://platform.openai.com/docs/api-reference/models/list) / custom compatible | `GET /models` under the API base, Bearer auth, `data[].id`. Explicit `has_more` / `last_id` cursor extension supported for compatible gateways; directory capability metadata may be absent. |
| [Anthropic](https://platform.claude.com/docs/en/api/models/list) | `GET /v1/models`, `x-api-key`, `anthropic-version`, `after_id`. |
| [Gemini](https://ai.google.dev/api/models) | Official host, `GET /v1beta/models`, `x-goog-api-key`, `pageToken`; resource name supplies the model ID, `supportedGenerationMethods` filters non-generative models when available. |
| [百炼 / Model Studio](https://www.alibabacloud.com/help/en/model-studio/list-models) | 同地域、同工作空间 / Same region and workspace: `GET /api/v1/models`, Bearer auth, `capabilities=TG`, `page_no` / `page_size`, `output.models[].model` and text modality metadata. Listing is not proof of inference permission. |
| [豆包方舟 / Ark](https://www.volcengine.com/docs/82379/1330310) | 复制模型或接入点 ID。官方 [管理 SDK](https://github.com/volcengine/volcengine-python-sdk/blob/master/volcenginesdkark/api/ark_api.py) 的 `ListEndpoints` 使用签名管理凭据。/ Use manual model or endpoint IDs; no probing with the inference key. |

## K50U 用户验收 / User acceptance

以下各项待同签覆盖安装后由用户验证。目录查询本身不运行文本推理或 ASR。/ Run after a signature-matched, data-preserving update. Listing does not run inference or ASR.

| 操作 / Action | 预期 / Expected | 结果 / Result |
| --- | --- | --- |
| 打开选择器并搜索 / Open and search the picker | 已有供应商、手动模型和当前选项可用；未自动刷新 / Existing providers, manual IDs and selection remain without auto-refresh. | 待测 / Pending |
| 对已配置的各项点「刷新目录」 / Explicitly refresh each configured provider | 返回结果标为目录缓存；选择不变；无权限或无接口时提示并可手填 / Results labeled as cached; selection unchanged; helpful errors and manual fallback. | 待测 / Pending |
| 保存，离线重开并搜索 / Save, reopen offline, and search | 找到此前目录结果，同时可选手动 ID / Cached and manual IDs remain selectable. | 待测 / Pending |
| 断网刷新，或刷新期间取消 / Refresh offline or cancel a running request | 原列表与选择保留，不显示部分结果 / Prior list and selection survive; no partial results. | 待测 / Pending |
| 使用另一已配置服务或测试账号 / Switch to another configured service or test account | 旧地址或旧 Key 的目录项不混入；没有目录仍可手动配置 / No directory results cross addresses or keys; manual setup remains available. | 待测 / Pending |
| 核对升级前后已有资料和离线 ASR 状态 / Compare existing data and offline ASR status before and after upgrade | 资料、文本/ASR 配置、离线模型与收音设置保留；不查看 Key 原文 / Existing data, independent text and ASR settings, offline model, and capture settings remain; no plaintext key inspection. | 待测 / Pending |

桌面测试使用模拟响应与回环 HTTP，不访问已配置账号。/ Desktop tests use fixtures and loopback HTTP without accessing configured accounts.
