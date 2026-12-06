# 本地 OCR 导入岗位 JD：范围、计划与验收

## 已批准范围

从准备页“岗位 JD”区域提供两条明确分离的导入路径：用户可选本机 ML Kit OCR，或直接把所选招聘截图交给已选视觉模型整理。AI 整理 OCR 文字也是独立的显式操作。本机 OCR 默认不上传；AI 文字整理仅在点击后发送当前编辑文本，AI 识图仅在点击后发送所选图片且不先执行 OCR。每条路径均生成独立可编辑结果，只有用户明确确认追加或替换后才写入现有岗位 JD。

**数据流：**

- 本机 OCR：Photo Picker URI → 有界图片读取 → ML Kit 长图分段识别与边界去重 → 可编辑 OCR 草稿 →（可选，用户点击后）所选文本服务商整理 → 独立可编辑 AI 预览 → 用户明确追加/替换 → `InterviewViewModel.setJd`。
- AI 识图：Photo Picker URI → 用户明确点击并确认所选服务商/模型及费用提示 → 有界解码、EXIF 方向处理、长图 JPEG 分段 → 所选 HTTPS provider 的原生图文协议 → 独立可编辑预览 → 用户明确追加/替换 → `InterviewViewModel.setJd`。

截图和文字不会记录到日志或保存为 OCR 历史，也不读取剪贴板。本机 OCR 路径不上传图像或 OCR 文本；AI 路径会把用户明确选择的图片或 OCR 文本发给当前选定服务商，可能产生费用。上述 AI 请求只连接对应服务商配置的 HTTPS host，不跟随重定向；视觉能力按模型显式配置，默认关闭，不按名称猜测。导入失败、取消或离开页面时，不修改原 JD、简历、项目库或其他设置。JD 仅作为岗位要求，不能转成简历事实。

## 实施计划

1. 在隔离分支记录本范围；确认 ML Kit 官方依赖、离线模型与许可说明。
2. 实现纯 Kotlin 分片、文本归一/重叠去重、选择结果与草稿应用规则，并编写离线单元测试。
3. 接入系统多图选择、EXIF 方向读取、受限图片解码及后台串行 OCR；实现取消、退出、重复点击和任务代际保护。
4. 在准备页加入“从截图识别”与预览编辑、图片顺序、追加/替换确认及可恢复错误提示。
5. 增加中英使用/隐私/许可说明；执行真实本地 OCR 验证、指定 Gradle 检查和密钥扫描，提交准确 commit 并整理 Muse 交接。

## 验收表

| 项目 | 验收条件 | 状态 |
| --- | --- | --- |
| 隔离基线 | `feature/local-ocr-jd` 独立 worktree 从 `origin/main` 的 `5155d057` 创建；不改 main 或其它工作树 | 通过 |
| 依赖与离线 | 官方 bundled 中文和 Latin 模型，无在线模型下载、云 OCR 或收费 API；ML Kit Terms 已列；四 ABI debug APK 对 origin/main 增加 48,702,979 字节（46.45 MiB） | 通过 |
| 图片选择 | Android 系统 Photo Picker/SAF 允许用户选单张或多张；不申请全相册、无障碍或后台读取权限 | 隔离模拟器中已验证多图选择器入口；未连真机 |
| 图片处理 | 可见并保持多图选择顺序；最多 8 张、单图 40 MiB/100 MP、合计 160 MP、OCR 结果 60,000 字符；视觉请求长图分片有重叠、方向正确、总计最多 32 片且压缩图片预算 7 MiB | 本机 OCR 使用 ML Kit 行框坐标与切片序号合并物理重叠行；保留独立汉字短行，仅裁切贴近图片底边且行框明显小于正文行的末尾碎片；视觉尺寸/分片预算通过纯逻辑测试，Android Bitmap 编码尚未在设备上实测 |
| 文字 AI 整理 | 默认不发送 OCR 文本；显式点击后使用所选文字模型；结果独立可编辑并确认后才写 JD | 状态逻辑、保留原草稿及 OpenAI-compatible/Anthropic/Gemini 响应解析由本地测试覆盖；真实模型待用户验证 |
| 直接 AI 识图 | 明确点击后直接发图片、不先 OCR；OpenAI-compatible、Anthropic、Gemini 原生协议；视觉能力默认关闭；provider Key/host 与重定向边界 | 合成招聘图 + mock HTTP 请求载荷、provider Key/host、禁止重定向、取消及 3 种协议请求构造测试通过；未调用收费服务 |
| 稳定性 | 非法/失效 URI、坏图、超限、空识别有可恢复提示；推理不阻塞主线程；取消、退出、重复触发及旧任务结果安全 | 代码路径和单测通过；非法 URI/坏图/设备中断未逐项模拟 |
| 数据安全 | 预览可编辑；只有明确追加/替换才改 JD；取消/失败保留旧 JD；不修改简历、项目或其他设置；不缓存私图/文本或写日志 | 代码审查与纯逻辑单测通过；未读取或修改真实用户资料 |
| 离线测试 | 覆盖既有 OCR 回归、两条 AI 状态、协议载荷、视觉门槛、超限、取消、过期结果、追加/替换及资料保全 | `:app:testDebugUnitTest` 236 项、0 failures/errors；几何合并回归使用仓库外 beta16 真机失败输出和仓库合成等价坐标样例 |
| 真实 OCR | 使用合成图片和 beta16 真机失败所对应的用户长截图走真实 bundled recognizer 推理；真实截图只存仓库外 | API 35 x86_64 断网 AVD 用当前修复代码重新推理真实长图与合成图；真实输出保留“上线”的“线。”和“经验”的“验。”，同位置重复行合并，结构尾噪声未进入草稿；REST API 完整识别。真机 ARM 输出依赖平台模型推理，本轮未操作实体手机 |
| 构建与扫描 | 执行 `:app:testDebugUnitTest`、`:app:assembleDebug`、`:app:lintDebug`；扫描待提交及可达历史 | 离线三项 Gradle 任务通过；236 项测试 0 failures/errors，lint 0 errors/49 warnings；Gitleaks 工作树与完整可达历史均 0 发现 |
| 交接边界 | 延续同一任务分支；不操作用户手机、不推送/PR、不打版本 APK、不发布；真实模型效果以本地离线推理为限 | 源码待独立审查；调用方负责后续同签安装与用户验收 |

## 本轮不覆盖

悬浮窗截图/MediaProjection、招聘 App 内容读取、辅助功能、后台截屏、剪贴板、云端 OCR、自动应用模型输出、简历写入、图片/识别文本持久缓存与历史浏览均不在本轮范围。系统禁止截图的页面不尝试绕过。视觉模型实际准确率、provider 账户可用性与收费规则不由本地 mock 测试证明。

## 官方依赖依据

ML Kit Text Recognition v2 Android 官方指南：<https://developers.google.com/ml-kit/vision/text-recognition/v2/android>。Bundled artifact 为 `com.google.mlkit:text-recognition-chinese:16.0.1` 与 `com.google.mlkit:text-recognition:16.0.1`；官方表格称每个脚本/架构约增加 4 MB，模型静态链接、首次运行可用；中文 recognizer 使用 `ChineseTextRecognizerOptions`，Latin recognizer 使用 `TextRecognizerOptions.DEFAULT_OPTIONS`。中英混排整图优先采用中文 recognizer（其支持拉丁字符）；只有所有分片均未识别到汉字时才采用 Latin recognizer。相邻分片利用 ML Kit 行框的页面坐标和切片序号，只合并不同切片中物理边界重叠的行，不按宽泛文本相似度丢弃邻近正文；清理会移除汉字前 OCR 误出的竖线，并保留合法单字行。招聘截图在识别到「职位详情」后从正文段落或章节开始，跳过之前的职位卡片元数据。

官方 Maven POM 将 ML Kit 许可指向 [ML Kit Terms of Service](https://developers.google.com/ml-kit/terms)，本组件不是 Apache-2.0。条款说明图片与识别结果只在设备上处理且不会发送到 Google；SDK 仍可能联系 Google 获取修复、更新和兼容信息，并发送性能/使用指标。识别模型随 APK 提供，推理可离线运行；用户文档必须准确披露上述网络指标行为及首次安装包体积增加。
