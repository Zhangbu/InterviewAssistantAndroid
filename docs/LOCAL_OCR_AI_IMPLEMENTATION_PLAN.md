# OCR + AI 整理与截图 AI 识图实施计划

**目标：** 在原 `feature/local-ocr-jd` 同一分支完成两条独立、可恢复的岗位 JD 导入链路，并让 JD 只在用户明确确认后更新。

**架构：** 本地 OCR 预览加入显式 AI 文字整理请求；截图选择预览加入显式 AI 视觉请求，两者保留输入草稿并产生独立可编辑结果。统一请求层按实际 provider protocol 构造图文载荷、限制目标 HTTPS host 与图片预算，流式请求可取消，所有回调以请求代际和来源快照校验；未显式启用视觉能力的模型拒绝发送。

**技术栈：** Kotlin、Android Photo Picker/ContentResolver、Compose、ViewModel、OkHttp、现有 ProviderProfile / InterviewNetwork、JUnit 与本机 MockWebServer。

---

## 文件职责

- `JdOcrState.kt`：截图选择、本地 OCR、AI 整理、AI 识图与独立预览状态。
- `InterviewViewModel.kt`、`MainActivity.kt`：请求生命周期、模式选择、进度/错误/设置入口、结果编辑和显式追加/替换。
- `CredentialStore.kt`、`ProviderCatalog.kt`、`ProviderSettings.kt`：持久化模型级视觉能力声明及可见选择状态；不影响 ASR 凭证。
- `InterviewAnswer.kt` 与新建的 `JdImageRequest.kt`：复用文字请求解析/错误通路，构建 OpenAI-compatible、Anthropic Messages、Gemini 原生 `generateContent` 图文请求；严格使用已选择 provider 的 HTTPS host 和 Key，关闭重定向。
- 新建 `JdVisionImageEncoder.kt`：按序读取最多 8 张、校验尺寸/字节数，应用 EXIF 方向，把长图渲染成有重叠的限额 JPEG 条带；不缓存输入或输出。
- 对应 `app/src/test/...`：provider 能力、图文请求 JSON/header/host、图像预算、空/错误/取消/过期状态、草稿与既有资料保全的离线回归。
- `docs/local-ocr-jd-scope.md`、`docs/USAGE.zh-CN.md`、`docs/USAGE.en.md`：双链路数据流、费用与隐私提示、视觉协议矩阵、待真机与真实模型验收。

## 任务

1. 在 provider 与 JSON builder 测试中先覆盖视觉能力默认关闭、OpenAI image_url、Anthropic base64 image block、Gemini 原生 inlineData 与 Key/host 隔离；观察失败后实现明确能力状态与纯请求构造器。
2. 为视觉图片编码与条带预算先写测试；实现 EXIF 方向、最多 8 张用户图片、单图/总请求字节限制、长图切片及边界重叠，并在超限时发送前失败。长图条带总数不超过 32，服务请求采用 7 MiB 压缩图片总预算。
3. 为 A/B 预览状态写 ViewModel/纯逻辑回归；接入按钮、设置入口、模型显示、流式进度与取消；失败/空正文/切图/重复请求/旧 callback 不触碰 JD 和简历。
4. 使用拦截器 mock HTTP 和合成招聘截图验证完整图文 request body、provider host/Key 边界、重定向拒绝、错误与取消；不调用真实服务。
5. 更新中英说明、官方文档链接、能力矩阵及验收表；运行既有 OCR 验证、指定单测/构建/lint/Gitleaks，不打正式包、不操作手机、不推送/PR。

## 交付边界

- A：系统图片选择 → 本地 OCR → 可编辑原始草稿 → 用户点“AI整理”才发送文字 → 独立可编辑整理结果 → 用户明确填入/追加/替换 JD。
- B：系统图片选择 → 显示当前选择的服务商/模型及上传费用提示 → 用户点“AI识图并整理”才按真实图文协议发送截图 → 独立可编辑结果 → 用户明确填入/追加/替换 JD；不先走本地 OCR。
- 非用户点击不请求 AI。视觉模型未被明确标记或协议不支持时不发送图片；不自动切换 provider/Key/域名。
- 不声称任何预设模型账号必然具备视觉能力；用户必须对当前所选模型显式启用图片输入。Gemini 原生协议只允许连接 `generativelanguage.googleapis.com` 的 HTTPS `v1beta` API 根地址。
- 所有模型效果、物理设备、安装与用户验收均留待用户实测；没有真实收费 API 验证。

## 协议依据

- OpenAI 图片输入：<https://platform.openai.com/docs/guides/images-vision>（Chat Completions `image_url` data URL）。
- Anthropic 图片输入：<https://docs.anthropic.com/en/docs/build-with-claude/vision>（Messages API base64 image block）。
- Gemini 图片理解：<https://ai.google.dev/gemini-api/docs/image-understanding>；原生 REST `generateContent` / `streamGenerateContent` 使用 `inlineData` 和 `x-goog-api-key`。Gemini OpenAI 兼容入口不用于此处图片请求。
