<div align="center">

# InterviewAssistant Android

**手机自己听题、自己答 —— 在手机上完成会议音频采集、问题转写与 AI 建议回答的 Android 面试辅助工具。**

</div>

## ⚡ 三步看到首个结果

1. **安装**：[下载最新版 APK](https://github.com/tokayye/InterviewAssistantAndroid/releases/latest)，在 Android 10+ 手机上安装并打开。
2. **打开示例**：在「准备」页的「实时面试辅助」卡片中点击「离线预览回答 · 不调用 API」。
3. **看到结果**：应用会切到「实时」页，显示一句结论和三条要点的示例回答。

这条体验路径无需 API Key、简历或会议配对，展示的是固定示例，不会调用 AI 服务。

**开始真实面试辅助？** 先导入简历、填写岗位 JD，再配置文字模型与转写方式；手机会议收音需 Android 11+ 和无线调试配对。按[中文使用教程](docs/USAGE.zh-CN.md)完成设置，在线 AI 请求可能产生费用。

<div align="center">

![InterviewAssistant Android](docs/assets/banner.png)

[![Android CI](https://github.com/tokayye/InterviewAssistantAndroid/actions/workflows/android.yml/badge.svg)](https://github.com/tokayye/InterviewAssistantAndroid/actions/workflows/android.yml)
[![Release automation](https://github.com/tokayye/InterviewAssistantAndroid/actions/workflows/release.yml/badge.svg)](https://github.com/tokayye/InterviewAssistantAndroid/actions/workflows/release.yml)
[![Secret scan](https://github.com/tokayye/InterviewAssistantAndroid/actions/workflows/secrets.yml/badge.svg)](https://github.com/tokayye/InterviewAssistantAndroid/actions/workflows/secrets.yml)
[![Release](https://img.shields.io/github/v/release/tokayye/InterviewAssistantAndroid?include_prereleases)](https://github.com/tokayye/InterviewAssistantAndroid/releases)
[![Downloads](https://img.shields.io/github/downloads/tokayye/InterviewAssistantAndroid/total)](https://github.com/tokayye/InterviewAssistantAndroid/releases)
[![Stars](https://img.shields.io/github/stars/tokayye/InterviewAssistantAndroid)](https://github.com/tokayye/InterviewAssistantAndroid)
[![License: MIT](https://img.shields.io/github/license/tokayye/InterviewAssistantAndroid)](LICENSE)
![Android 10+](https://img.shields.io/badge/Android-10%2B-3DDC84?logo=android&logoColor=white)
![Kotlin](https://img.shields.io/badge/Kotlin-2.1.10-7F52FF?logo=kotlin&logoColor=white)

[📥 下载 APK](https://github.com/tokayye/InterviewAssistantAndroid/releases) · [📖 中文使用教程](docs/USAGE.zh-CN.md) · [English](README.en.md)

</div>

---

## ✨ 它能做什么

面试时不用再手忙脚乱记问题：手机采集会议播放音频 → 实时转写成问题 → 结合你的简历与岗位 JD 生成可编辑的建议回答，悬浮窗里随时看、随时改。资料与悬浮窗都在手机本机管理；语音识别和 AI 回答使用你自行配置的服务凭证。

## 📱 页面导览

- **准备**：查看收音和转写状态，开始实时辅助，或打开离线示例。想先练习，可以进入「模拟面试」逐题作答并复盘；也可以从「截图问答」入口选择相册截图，用本机 OCR 或视觉模型识题并分析算法、SQL、代码审查和架构图题目（v0.0.12 拟议范围，开发中，尚未发布）。
- **实时**：查看转写的问题和建议回答，也可以手动修改问题、重新提交或开启悬浮窗。
- **历史**：按场次持久保存实战与模拟面试记录（重启不丢失），支持编辑公司/岗位/轮次、全文搜索、逐题回顾（严格区分 AI 建议与本人实际回答并支持补录）、手动触发整场 AI 复盘、显式授权后保存带时间与来源的转写时间线、SAF 导出 Markdown/分页中文 PDF/JSON，以及跨设备备份恢复与保留期限/删除/停用记录控制。

在「准备」页的「会前准备与连接」中，打开「本场资料」导入简历、岗位 JD 和项目资料，进入「会议收音与连接诊断」测试收音，或在「模型配置」中选择文字、视觉和转写模型。

## 🚀 功能亮点

- 🎧 **手机端采集会议音频**：Android 11 及以上可通过内置无线 ADB 配对并在手机上启动采集，无需电脑 ADB 桥接或 Shizuku；Shizuku 可作为显式备用。Android 10 仍可使用应用的基础功能。
- 🎛️ **分离会议收音与在线处理**：「仅采集会议音频」可检查手机播放采集状态，不启动转写服务；「开始辅助」才启动已选择的转写和回答流程。
- 📝 **语音引擎 2.0（本地与在线转写 + 语义判题 + 个人朗读校准）**：支持本地 SenseVoice、豆包流式转写和 DeepSeek 音频识别。提供中英文混合技术热词纠错、从简历/JD/项目自动提取待确认动态热词、结合对话上下文的保守纠错（低置信保留原文，防误改人名/普通英文/缩写/代码，界面始终保留并可查看原始转写）、分段缓冲合并与超时降级、语义判题防误答、短追问（如「为什么」「具体怎么实现」）自动继承上一题上下文，以及英文问题在同一次回答请求首行同步输出中文释义（保留原问题、不产生额外费用）。技术词库内提供轻量个人朗读校准，显式授权麦克风后仅复用本机离线 SenseVoice 识别（不联网、不调用收费 API、不留录音、非模型训练且不保证对其他说话者生效、不触发回答且不混用声纹），按中文锚点提取可靠差异，经逐条确认后写入可编辑删除的本机词库。
- 🎙️ **可选本机声纹识别与多模型切换**：可在设置中本机授权注册或一键清除本人声纹，仅保存本机数值声学特征（绝不上传音频/声纹、不持久保存原始录音），混合音频场景下区分本人/他人/不确定，且不确定说话人绝不丢题。本地离线模型支持在默认 SenseVoice INT8 与通过系统文件选择器（SAF）手动导入的官方 FP32 `model.onnx`（复用已校验的 `tokens.txt`，精确校验字节数与 SHA-256 及本地加载自检，异常自动回退 INT8，禁止不可信自动下载）之间真实切换。
- 🗂️ **面试历史与复盘（HIS-01～10）**：按场次持久化保存实战与模拟面试记录（应用私有不备份目录，重启保留），可随时编辑公司、岗位、轮次；转写时间线默认关闭，仅在明确授权后附带时间戳、转写来源与说话人落盘；支持逐题回顾，严格区分「AI 建议回答」与「本人实际回答」，允许补录本人实际回答，用户主动触发已配置模型整场 AI 复盘时对无本人作答证据的题目禁止推断发挥；支持历史全文搜索、通过 SAF 导出完整 Markdown / 分页中文 PDF / JSON、带明文隐私提示与大小/格式/校验和检查的跨设备幂等合并备份恢复（失败不损坏旧数据），以及确认删除单场、保留期限自动清理、关闭记录立即停止落盘与防异步回调复活。
- 🗣️ **为口述而写的回答**：普通问题要求一句结论加三条简短要点，开口就能说；明确的编程题保留思路、步骤、代码块和复杂度格式。
- 📂 **面试资料**：导入含文本的 PDF、DOCX、TXT 或 Markdown 简历和项目资料，填写岗位 JD，并在中文与英文之间切换回答语言。项目资料先在本机检索，再为回答提供相关片段。
- 🪟 **悬浮回答**：可拖动、收起、滚动、调整大小和背景透明度，并可启用自动增高，盖在会议应用上方也不挡操作。首次使用需授予 Android 悬浮窗权限。展开后顶部常驻紧凑的实时转写行（展示临时/定稿及被忽略、回答中、失败时的最新对方话语，可点击展开收起），底部显示本地麦克风状态与开启入口（默认未授权，仅前台可用，显示缺失权限/模型、冲突、静音、路由切换等具体原因并保留立即回答降级）。
- 🔁 **回答可靠性**：面试回答遇到可恢复的网络中断、超时、429 或 5xx 时最多自动重试 2 次，遵守 Retry-After 与退避；取消、切题、暂停或永久错误不重试。重试期间保留部分回答并显示状态，替代内容到达后替换而非拼接重复，失败仍保留原文，诊断分类脱敏。技术词支持 JUC/J U C 归一且不误改 true/Jack，口语自我介绍请求会正常进入回答流程。
- 🧠 **多服务商自由选**：豆包方舟、DeepSeek（默认 `deepseek-flash`）、通义千问、OpenAI、Claude、Gemini，或自定义 OpenAI 兼容服务商；转写与文本回答可分别选择，凭证由 Android Keystore 保护后保存在本机。
- 📚 **可选远程题库**：默认关闭且默认构建不含服务地址。自行构建并配置 HTTPS 服务后才可启用；普通出题只等待 2 秒，准备页可主动启动最长 120 秒且可取消的题库准备。检索失败会区分连接、HTTP、响应格式与超时，命中结果按本场会话和配置复用。
- 👀 **离线预览**：用内置示例显示回答，不调用云端 API，适合先熟悉界面。

## 🎯 模拟面试（MOCK-01～11，v0.0.11 正式版）

> **发布状态**：模拟面试全流程（MOCK-01～11，Jira AI-69～AI-79）随 [`v0.0.11`](https://github.com/tokayye/InterviewAssistantAndroid/releases/tag/v0.0.11)（`versionCode` 39）正式发布，可通过 [GitHub Releases](https://github.com/tokayye/InterviewAssistantAndroid/releases) 下载；发布附件、摘要与构建信息以 Release 页面为准。`v0.0.10` 为独立题库仓交付，Android 端由 `v0.0.9`（`versionCode` 38）直接升级到 `v0.0.11`（`versionCode` 39）。

**v0.0.11 正式版变更摘要**：新增模拟面试全流程（MOCK-01～11），包括独立入口、本地题库与筛选、基于简历/项目/JD 的出题、AI 动态追问与本地知识库检索、TTS 朗读、本地离线语音作答与原声回听、安全结束清理，以及异常退出后的启动兜底清理。

**三步开始模拟面试**

1. 在「准备」页进入「模拟面试」，填写目标岗位、选择 5/10/20 题和面试语言，并填写岗位 JD 或选择已有简历、项目资料（也可在页面内导入）。
2. 按需选择面试官角色（技术面试官 / HR / 招聘经理 / 同级工程师）、难度（初级 / 中级 / 高级）、常规或压力面试，以及 TTS 朗读与全语音模式；确认当前文字模型已配置后点击「生成题目」。
3. 逐题输入或语音作答并确认。语音作答点击「停止录音」后会先排空尾帧与本地转写队列，并显示本次转写预览；可追加到已有草稿（保留原文字不覆盖）后继续编辑确认，也可只保留预览或手动修改草稿。识别为空、失败或超时时会显示原因与重试/补录/手填提示，并保留本题原声；「回听本题原声（仅本机临时）」/「停止回听」与录音互斥，结果与预览只绑定当前题目，切题与迟到回调不会串题；全语音模式停止录音同样停留在当前题展示预览并可回听/编辑，显式确认后才继续朗读并监听下一题。确认后应用会基于本场回答生成动态追问（常规模式每题 1 次、压力模式 2 次，单场最多 60 题）；确认后若继续编辑、清空或追加语音转写，尚未返回的旧追问请求会失效并取消，迟到的旧结果不会插入、抢占焦点或影响其他题目，可按新答案重新确认（相同答案请求等待中仍防重），单场 60 题与每题追问上限继续生效。完成后点击「结束并生成报告」，查看综合评分、整体与逐题四维评分（技术准确性、逻辑与结构、表达与沟通、岗位匹配度）、逐题反馈、英文场次的表达反馈和弱项，并可针对弱项发起专项训练；若正在录音，结束确认会先停止录音并保留已识别尾句。未配置文字模型或暂无有效答案时，结束按钮显示为「结束本次面试」，确认后安全结束并保存草稿，不调用评估、不伪造评分报告，配置模型后可在报告页重新评估。模拟场次与报告保存在「历史」标签页，独立于正式会议历史。

**能力与限制**

- 出题、动态追问、报告评估和弱项专项训练都会调用当前选定的线上文字模型，可能产生服务商费用；未配置文字模型时不能发起新的生成或评估。模型返回无效 JSON 或超出范围（例如四维分数不在 0～100 的整数）时不会伪造分数，并保留已有作答草稿。
- 多来源出题组合当前选中的简历、项目资料、岗位 JD、本地知识库和可选远程题库，并为题目标注来源。远程题库默认关闭且默认构建不包含服务地址，只有自行构建并配置 HTTPS 服务后才可启用；本地知识库检索在设备端完成。
- 本地麦克风语音作答复用设备端已安装的离线 ASR 模型，只用于把回答转写进草稿；未安装模型、未授予麦克风权限、正式会议收音正在运行或识别为空时，可继续打字或回退文字模式。TTS 与全语音轮转依赖系统 TTS 引擎和本地 ASR；仅系统 TTS 正常朗读完成（`onDone`）后才会在全语音模式自动开始监听；朗读失败、权限缺失、被停止或打断、音频焦点丢失等不可用场景会自动回退文字模式且不会误开麦克风，用户主动停止朗读与打断转听保持原语义。TTS 是否离线取决于设备上的系统语音引擎与语音数据。朗读不可用时会区分未找到 TTS 引擎、缺少中文/英文语音数据、播放失败与被打断等原因，提供「重试朗读」与「朗读设置」入口（Android 11+ 通过 `<queries>` 声明 TTS 服务可见性）。停止、超时、重录、结束、切题、退后台、退出或切换场次会释放播放器/录音并删除临时原声。开始录音时若离线模型/音频采集、临时文件分配或保护、WAV 文件打开失败，会停止并释放已取得的麦克风与 ASR、回收本次临时文件和保护状态；单项清理失败不会阻断其他资源释放或掩盖原始错误，也不会删除无关文件，界面回到非录音错误状态并保留草稿，可重试、手动输入或安全结束。崩溃或强杀可能来不及执行上述清理；下一次应用启动时仅扫描应用私有缓存 `mock_interview_voice/` 目录下直接且严格匹配 `answer-*.wav` 命名的遗留文件并安全删除，跳过当前进程活跃录音、目录/符号链接与无关文件，不遍历或触碰其他缓存及私有目录。
- 已确认答案在等待追问期间仍可继续作答：编辑、清空或追加转写会取消对应题目的旧追问请求并允许按新答案重新确认，迟到回调按请求身份与答案快照丢弃，不影响其他并发题目、60 题总上限、每题追问上限和同答案防重。
- 模拟面试麦克风与正式会议音频采集互斥，录音与本题原声回听互斥；TTS 失败、被停止或音频焦点丢失时只回退文字模式并保持麦克风关闭。v0.0.11 已完成全量单元测试、`lintDebug`/`assembleDebug` 构建及指定验收真机实测通过；但未覆盖所有厂商机型与付费在线模型实测。

**隐私说明**

- 模拟场次的角色/JD 设置、作答草稿、报告、选中的简历/项目 ID 以及检索命中的摘录和来源标签保存在应用私有的模拟面试存储中，不写入正式会议历史；应用不会额外加密这些正文。API 凭证仍由 Android Keystore 保护。
- 点击生成、追问、评估或专项训练时，会向当前文字模型发送岗位、JD、所选简历/项目内容、已选本地知识库的命中摘录与安全来源标签（文档标题、知识库名称、来源类型，如有）、题目和回答；本地来源的文件路径、`path`/`sourcePath`、`sourceUri`、`locator`、`attribution` 等定位元数据不会发送，历史缓存中的旧定位字段在保存和发送前也会被清理。追问请求携带发起时的答案快照；随后修改答案会取消旧请求，但已发出的请求可能仍已到达服务商。启用远程题库时，准备或检索仅发送岗位与 JD 中筛出的技术关键词。请只处理你有权使用的资料。
- 本地知识库检索与离线语音识别在设备端运行；模拟面试原声仅写入应用私有缓存目录中的临时 WAV，用于本题本人回听，不上传、不永久保存，并在重录、结束、切题、退后台、退出或切换场次时删除；若崩溃或强杀导致残留，下一次应用启动仅清理 `mock_interview_voice/` 目录下严格匹配 `answer-*.wav` 命名的旧临时原声，跳过当前活跃录音与无关文件，不遍历其他私有内容；转写结果仅进入本机草稿与报告存储。朗读被停止或音频焦点丢失时只回退本地文字模式，不会自动开启麦克风。系统 TTS 的联网行为由设备上的 TTS 引擎决定。详见 [隐私说明](PRIVACY.md)。

## 🖼️ 截图问答（IMG-01～09，v0.0.12 拟议范围，开发中，尚未发布）

> **发布状态**：截图问答对应 Jira AI-80～AI-88（IMG-01～09），属于 `v0.0.12` 拟议范围，当前仅在开发分支实现，尚未随任何正式版发布；当前正式版仍为 [`v0.0.11`](https://github.com/tokayye/InterviewAssistantAndroid/releases/tag/v0.0.11)（`versionCode` 39）。请勿把本节能力视为已发布 APK 的现有功能。

**入口与步骤**

1. 在「准备」页点击「截图问答」卡片进入独立全屏页面；页面顶部显示当前文字模型、视觉模型与隐私/外发范围说明，并可跳转到模型配置。
2. 点击「从相册选择截图」，最多选择 8 张图片。多图按选择顺序显示为「图片 1…N」，可用上移/下移/移除调整顺序；顺序、图片或题型变化后会清空旧识题结果并使待确认授权失效。
3. 选择识题方式：
   - **本机 OCR**（默认）：复用现有本地 OCR 在本机识别（长截图自动分段），不上传截图。识别完成后可在文本框中校对编辑，再点击「开始分析（仅发送文字）」，仅将这段文字发送给当前文字模型。
   - **视觉模型**：先检查当前视觉服务商/模型是否可用。点击「视觉模型识题（需确认上传）」只会弹出确认框，明确列出服务商与模型（名称 · 模型）、图片张数、顺序和题型；只有点击「确认上传并分析」后才会压缩并发送所选截图。点击「取消（不上传）」、关闭弹窗或切换图片/题型/识题方式都不会编码或发送图片；每次视觉上传都需要重新确认。
4. 选择题型侧重：自动识别 / 算法题 / SQL 分析 / 代码审查 / 架构图。算法题要求思路、可运行代码、时间与空间复杂度；SQL 分析要求正确性/性能问题、优化后的 SQL、索引建议与执行计划分析；代码审查按严重程度列出问题与修复代码；架构图分析组件、数据流、依赖与风险。多图会按当前顺序联合分析，提示模型处理续图、重叠与冲突且不臆造缺失内容。
5. 生成过程中可取消当前请求，保留已选图片和已生成内容；失败时保留部分输出并显示脱敏后的原因，可重试。代码块显示语言标记、行号、轻量语法高亮、每块「复制代码」按钮（复制完整未截断代码）并支持横向滚动查看长行。

**限制与失败处理**

- 一次最多 8 张截图；超过上限时提示重新选择且不覆盖当前选择；空选择会保留当前内容。图片仅用于本次页面会话，进程被系统回收后需重新选图。
- 视觉识题要求当前模型已配置凭证并明确开启图片输入；未配置 Key、未开启视觉能力或协议不支持时会直接提示并引导改用本机 OCR，不会编码或发送图片。
- 视觉请求受压缩后总大小与分片上限约束；超出时提示改用本机 OCR。视觉与文字分析失败、本机 OCR 无文字或图片解码失败时会显示原因并保留图片/已生成内容；取消后迟到的 OCR 或模型回调会被忽略。
- 代码高亮为轻量规则高亮，不保证覆盖所有语言的全部语法，但不会影响完整复制。截图问答未在本版本修改 `versionCode`/`versionName`。

**隐私与外发范围**

- 本机 OCR 完全在设备端运行，不上传截图。
- 文字分析仅向当前文字模型发送用户可见且可编辑的识别文字、题型提示与系统提示，不发送截图。
- 视觉分析只有在用户于确认弹窗中明确确认后，才会把确认时的截图（按确认顺序与张数）与题型提示发送给确认框显示的服务商/模型；确认框只显示「服务商名 · 模型名」，不显示 API Key。图片、顺序、题型、识题方式变化，取消或离开页面都会使待确认授权失效；离开页面会取消当前请求。
- 截图可能包含个人信息，请只处理你有权使用的图片；在线请求可能产生服务商费用。应用不会记录或打印图片内容、识别文字、API Key 或模型响应日志。详见 [隐私说明](PRIVACY.md)。

## 📥 下载 APK

前往 [GitHub Releases](https://github.com/tokayye/InterviewAssistantAndroid/releases) 下载 APK 与 `SHA256SUMS.txt`。正式版本与预发布均提供 Debug 签名的 APK（同一稳定签名），覆盖安装需与已有安装使用相同签名。若系统提示签名不一致，请先备份资料，再决定如何处理旧安装。正式发行需要维护者管理自己的发布签名。

> **发布状态说明**：GitHub Releases 是唯一已发布版本的来源。当前正式发布为 [`v0.0.11`](https://github.com/tokayye/InterviewAssistantAndroid/releases/tag/v0.0.11)（`versionCode` 39），发布附件为 `InterviewAssistantAndroid-0.0.11.apk`、`InterviewAssistantAndroid-0.0.11-offline.apk`、`build-info.txt`、`SHA256SUMS.txt`、`third-party-licenses.zip` 与 `THIRD_PARTY_NOTICES.md`；下载后请用 `SHA256SUMS.txt` 或 Release 页面显示的摘要核对 APK。`v0.0.10` 为独立题库仓交付，Android 端跳过该版本，直接从 `v0.0.9`（`versionCode` 38）升级到 `v0.0.11`（`versionCode` 39）。

覆盖安装还要求新 APK 的 `versionCode` 高于已安装版本；正式版显示名称重新编号不允许重置此计数。无法升级时先核对版本码与签名，不要卸载或清数据来解决版本问题。

`v0.0.11` 是当前正式发布的显示版本，`versionCode` 为 39，可在沿用稳定 Debug 签名（证书 SHA-256 指纹 `FD:4A:E7:F9:76:1B:0E:8D:09:CC:95:E0:9E:21:C4:7C:E3:2F:00:55:CC:D3:19:E9:07:8D:37:ED:F5:63:63:11`，即 `fd4ae7f9...6311`）、保留本地数据的前提下，从 `v0.0.9`（`versionCode` 38）同签覆盖升级，也可直接覆盖 `v0.0.8`（code 37）及更早的同签版本。Android 覆盖升级按递增的 `versionCode` 与签名一致判断；实际发布附件、摘要和构建信息以 GitHub Release 为准。

## ⚙️ 真实面试配置

1. 在 Android 手机上安装并打开应用。Android 11+ 首次使用内置采集时，先在开发者选项开启「无线调试」，并允许应用通知。按 [手机端使用教程](docs/USAGE.zh-CN.md#一首次设置手机音频采集)完成系统配对。
2. 在「准备」页打开「本场资料（简历 · JD · 项目）」，导入简历、填写本场岗位 JD，并按需导入项目资料。仅预览文件、填写资料、运行本地项目检索或离线预览不需要 API 凭证。
3. 打开「模型配置」，使用模型选择器搜索豆包方舟、DeepSeek、通义千问、OpenAI、Claude、Gemini 或自定义 OpenAI 兼容服务商。面试回答、简历摘要和项目摘要使用选中的文本服务商；语音转写有独立的服务选择和凭证。所有凭证由 Android Keystore 保护后保存在本机。
4. 在「回答语言与 HTTPS 会议链接」选择「普通话」或「English」。进入「会议收音与连接诊断」，点击「仅采集会议音频」可先检查手机采集状态；需要实时识别和回答时，返回「准备」页点击「开始辅助」。在线请求可能产生服务费用。
5. 在「实时」页查看问题和回答。可展开手动输入区修改或提交问题；如需在其他应用上方查看，先授予悬浮窗权限再开启悬浮窗。结束后点「结束收音与辅助」。
6. 切换应用或旋转屏幕时，已开启的辅助由前台采集服务继续运行。如果回答中断，「实时」页会保留已收到的正文并显示原因。转写继续，新问题进入队列，可点「重试本题」或手动提交另一题。

> ⚠️ DeepSeek 转写使用代码中的 `/v1/tools/asr` 接口，并使用单独保存的 DeepSeek Key；拥有聊天模型访问权限不代表一定拥有该语音接口的权限。请确认账户支持相应服务，或配置豆包转写。模型目录需要在模型配置中手动刷新；兼容服务若不支持模型列表接口，可手动添加模型 ID。服务商会接收相应功能所需的简历、JD、问题、项目资料和对话上下文；使用前请检查服务商的数据处理政策。

完整的首配步骤、手动端口备用方式、Shizuku 备用流程和常见问题见 [中文使用教程](docs/USAGE.zh-CN.md)。

## 🛠️ 技术栈

| 组成 | 说明 |
| --- | --- |
| 语言 / UI | Kotlin 2.1.10 · Jetpack Compose (Material 3) |
| 网络 | OkHttp |
| 手机端采集 | 内置无线 ADB 配对与自动重连（SPAKE2），Shizuku 备用 |
| 系统要求 | Android 10（API 29）+；应用内无线 ADB 需 Android 11（API 30）+ |
| 构建 | JDK 21 · Android SDK Platform 35 · Build Tools 35.0.0 |

## 🔨 从源码构建

先获取源码：

```sh
git clone https://github.com/tokayye/InterviewAssistantAndroid.git
cd InterviewAssistantAndroid
```

Windows PowerShell：

```powershell
& "$PWD\gradlew.bat" :app:assembleDebug
```

macOS / Linux：

```sh
bash ./gradlew :app:assembleDebug
```

Gradle 首次构建需要下载依赖；离线构建仅适用于依赖已缓存的环境。APK 输出路径：`app/build/outputs/apk/debug/app-debug.apk`。开发者可用 Android Studio 安装，或在已配置 Android Platform Tools 且手机已授权调试的电脑上执行 `adb install -r app/build/outputs/apk/debug/app-debug.apk`。日常手机配对、采集和使用不需要电脑连接。项目的构建与贡献说明见 [CONTRIBUTING.md](CONTRIBUTING.md)。

## 🤖 持续集成与发布

### PR 测试包

每个 Pull Request 都会自动运行单元测试、lint 并构建 Debug APK：

- 打开 PR 页面 → **Checks** → **Android CI** → 找到 **Artifacts**，下载 `InterviewAssistantAndroid-<版本名>-<提交短哈希>`（内含重命名后的 APK、`build-info.txt`、`SHA256SUMS.txt`）。
- 附件保留 **14 天**，过期后需重新触发构建。
- `build-info.txt` 记录了源码提交、版本、签名方式、APK 的 SHA-256 和签名证书指纹，可用来确认这个包与手机上已安装的包是否同一签名。
- 如果仓库还没有配置签名 Secrets，PR 包使用 Runner 临时生成的 debug 签名，**不能覆盖安装**到已有应用上（签名不一致）；只有配置了稳定签名密钥的包才能覆盖安装。

### 用标签发布版本

1. 在 `app/build.gradle.kts` 里提高 `versionName`（如 `0.2.0-beta.3`）和 `versionCode`（每次发布 +1），提交到 main。
2. 打标签并推送：`git tag v<versionName>`，例如 `git tag v0.2.0-beta.3`，再 `git push origin v0.2.0-beta.3`。
3. GitHub Actions 自动校验标签与 Gradle 版本一致，构建同一提交的 APK，创建发布（版本号带 `-beta` 等后缀时为预发布，正式版本号为正式发布），附件为版本化 APK、`SHA256SUMS.txt`、`third-party-licenses.zip`、`THIRD_PARTY_NOTICES.md`、`build-info.txt`。
4. 发布和手机安装用的是**同一个 APK**：发布流程只构建一次，构建产物直接用于发布附件。

版本规则：

- 标签必须等于 `v` + `versionName`（如 `v0.2.0-beta.3`），不一致时发布流程直接失败，不创建发布。
- 版本号带 `-beta`、`-rc` 等后缀时发布为预发布；无后缀的版本号（如 `0.0.1`）发布为正式版本。
- 同一标签已有发布时，流程拒绝覆盖；不要删除已有发布再重发同一标签。
- `versionCode` 每次发布必须递增，否则手机系统可能拒绝覆盖安装。

### 签名配置（维护者）

手机上已安装的测试包使用一个长期有效的 Android Debug 证书签名，证书 SHA-256 指纹为 `FD:4A:E7:F9:76:1B:0E:8D:09:CC:95:E0:9E:21:C4:7C:E3:2F:00:55:CC:D3:19:E9:07:8D:37:ED:F5:63:63:11`（有效期 2026-07-16 至 2056-07-08）。CI 想要产出能覆盖安装的包，必须用**同一个 keystore**签名；在仓库的 **Settings → Secrets and variables → Actions** 配置以下 Secrets：

| Secret | 内容 |
| --- | --- |
| `ANDROID_KEYSTORE_BASE64` | 该 keystore 文件的 Base64 编码 |
| `ANDROID_KEYSTORE_PASSWORD` | keystore 密码 |
| `ANDROID_KEY_ALIAS` | key 别名 |
| `ANDROID_KEY_PASSWORD` | key 密码 |

本地 debug keystore 的默认密码与别名是 `android` / `androiddebugkey` / `android`，请先核对自己的 keystore 是否使用这些默认值。核对指纹的方法（Windows PowerShell，先确认 `keytool` 可用）：

```powershell
keytool -list -v -keystore "$env:USERPROFILE\.android\debug.keystore" -alias androiddebugkey -storepass android
```

输出的 SHA-256 指纹必须与上面的一致；不一致说明不是给手机上那个包签名的 keystore，不要拿它配置 Secrets。Base64 编码可用：

```powershell
[Convert]::ToBase64String([IO.File]::ReadAllBytes("$env:USERPROFILE\.android\debug.keystore"))
```

### 已知限制

- 目前所有发布都使用 **Debug 签名**（长期有效的稳定测试签名），不是 Google Play 的发布签名；换用新的发布签名后，旧安装必须卸载重装（数据会丢失），所以不要轻易更换签名。
- 未配置签名 Secrets 时，发布流程会直接失败，**不会**发布一个临时签名的包。
- 外部分叉（fork）提交的 PR 不会获得任何签名或发布 Secrets，构建产物为临时 debug 签名。
- 发布流程只有用真实标签才能完整验证；请勿为测试创建版本标签或重复发布。
- **模拟面试（v0.0.11 正式版）** 已完成离线全量 JVM 单元测试（859/859，含启动工厂契约回归 2 项验证生产 AndroidX 默认工厂创建 `MockInterviewViewModel`，以及 MockInterview 专项 128 项，其中 `MockInterviewVoiceRepairTest` 27 项覆盖 TTS 服务可见性/语言回退/分类失败与设置重试、录音尾帧排空与超时、原声回听与清理、异常重启残留启动清理、活跃录音并发保护与无关文件保护、全语音停止后显式确认、安全结束与评分隔离；`MockInterviewMicrophoneStartCleanupTest` 6 项覆盖生产录音启动各失败点的麦克风/ASR 释放与单项清理隔离、临时文件与保护状态回收、无关文件保护、同实例重试及停止释放次数、ViewModel 错误回滚/草稿保留/迟到回调丢弃/重试手填与安全结束；另覆盖生产 ViewModel 编辑/清空/转写失效与乱序追问回调、`AndroidMockInterviewSpeaker` 活动 `onStop`/迟到/焦点丢失 TTS 回调路径自动化）、`:app:lintDebug`（0 errors）、离线 `:app:assembleDebug` 构建及指定验收真机实测通过；但未覆盖所有厂商机型与付费在线模型实测，远程题库等可选能力仍需按实际配置验证，详见上文「模拟面试」说明。

## ✅ 当前验证范围

最新内置无线 ADB beta 在 Redmi K50 Ultra、Android 13、MIUI 14 上完成了无缓存自动发现、缓存重连、系统端口变化后的发现回退，以及仅采集启动与停止清理流程。此前用户确认 USB 拔除后可停止并重新启动采集；该拔线场景未在最新 247 项版本上单独重复。测试未启动收费语音识别或回答服务。

其它手机、Android 版本、会议应用、系统重启、Wi-Fi 地址切换、长时间英语转写和端到端收费 AI 流程尚无普遍验收结论。无线调试需要用户在系统界面开启并确认；厂商后台管理也可能中断服务。请先用「仅采集」验证自己的设备。

`v0.0.8` 收尾改动（回答有限重试与部分答案保留、浮窗实时转写行/麦克风状态、JUC 与自我介绍识别、本地麦克风前台限制与输入路由切换停止）仅完成离线编译、全量 JVM 单测和本地构建验证；未在真机验证真实耳机/蓝牙/USB 输入路由切换、不同厂商前台/后台限制、真实付费服务商重试/Retry-After 行为，也未执行真机录音或隐私数据上传测试。`v0.0.9`（`versionCode` 38）已通过 GitHub Releases 正式发布；`v0.0.11`（`versionCode` 39）在 `v0.0.9` 基础上交付模拟面试全流程（MOCK-01～11），已完成离线全量 JVM 单元测试（859/859）、`:app:lintDebug`（0 errors）、离线 `:app:assembleDebug` 构建、`gitleaks` 密钥扫描（0 leaks）及指定验收真机实测通过，并同步发布前升版与中英文 README；但未覆盖所有厂商机型与付费在线模型实测，远程题库等未验证项仍以实际配置与测试为准。其发布附件、摘要与构建信息以 Release 页面为准。本次同步检查中英文 README 的 `v0.0.11` 版本与附件链接、从 `v0.0.9`（code 38）同签覆盖升级路径（沿用稳定 Debug 签名 `fd4ae7f9...6311`，保留本地数据；`v0.0.10` 为独立题库仓发布）、隐私流向与验证范围表述，并同步追问编辑失效/重提、TTS 停止/焦点丢失回调安全说明、语音作答停止/尾帧/回听/临时原声清理、异常退出后下一次启动的残留清理时机与无关文件/活跃录音保护、开始录音失败时已取得的麦克风/ASR 释放与临时文件/保护状态回收及错误回滚后可重试/手填/安全结束，以及安全结束不伪造报告说明。

## 🔒 隐私与费用

简历、岗位 JD、项目资料和服务配置保存在 Android 应用私有存储中；应用不额外加密简历、JD 或项目正文。API 凭证使用 Android Keystore 保护。本地技术词库提取、上下文纠错、可选声纹特征提取与本地 SenseVoice（INT8/FP32）模型推理均在设备本机完成，不上传音频或声纹，也不持久保存原始录音。英文问题中文释义复用同一次回答请求，不调用第三方翻译接口。文本回答请求可能包含所选简历内容、JD、当前问题、本机检索出的项目片段和近期问答；显式生成简历或项目摘要也会发送对应正文。在线转写音频仅按所选服务发送。远程题库仅接收当前问题。采集本身、资料导入、本地项目检索和离线预览不会调用云服务。

服务商的数据保留、隐私条款和收费由服务商决定。只处理你有权使用的会议音频和个人资料；开始在线辅助前，请确保参与者知情并遵守适用规则。模拟面试另有独立的隐私与数据流说明，见上文「模拟面试 → 隐私说明」；其草稿与报告保存在应用私有的模拟面试存储，不写入正式会议历史，录音不持久保存。截图问答（v0.0.12 拟议范围，开发中）的本机 OCR 不上传截图；文字分析仅发送可编辑的识别文字；视觉分析只有在用户确认服务商/模型、图片张数与顺序后才会按确认内容上传所选截图，图片或题型变化、取消或离开页面会使待确认授权失效，详见上文「截图问答 → 隐私与外发范围」。详见 [隐私说明](PRIVACY.md)。

提交资料或报告问题前，请阅读 [安全说明](SECURITY.md)，避免公开真实凭证、简历或会议录音。

## 🙏 项目来源与致谢

本项目基于 [pennyzhaozhao/AI-interview-Assistant](https://github.com/pennyzhaozhao/AI-interview-Assistant) 的源码与面试辅助能力，整理为独立维护的 Android 项目。本仓库增加并维护 Kotlin/Compose 手机界面、手机端无线 ADB 配对与自动重连、播放音频采集、资料导入及悬浮窗等 Android 实现；不是上游的官方 Android 发行版。原项目的版权和 MIT 许可原文保存在 [LICENSE](LICENSE)，第三方依赖列于 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。

## ⭐ Star History

<div align="center">

[![Star History Chart](https://api.star-history.com/svg?repos=tokayye/InterviewAssistantAndroid&type=Date)](https://star-history.com/#tokayye/InterviewAssistantAndroid&Date)

**觉得有用的话，点个 Star 吧 ⭐ —— 每一个 Star 都会让这个项目被更多正在准备面试的人看到。**

</div>

## 📄 许可

项目延续上游 [AI-interview-Assistant](https://github.com/pennyzhaozhao/AI-interview-Assistant) 的 MIT 许可与版权信息，见 [LICENSE](LICENSE)。依赖及随包组件有各自许可；特别是 SPAKE2 组件的 LGPL 分发要求，请阅读 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)、`licenses/` 中的许可文本，并在分发前履行适用义务。仓库不提供托管 AI 服务或云端凭证。
