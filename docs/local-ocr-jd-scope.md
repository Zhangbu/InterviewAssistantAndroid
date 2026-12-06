# 本地 OCR 导入岗位 JD：范围、计划与验收

## 已批准范围

首期从准备页的“岗位 JD”区域启动，用户通过 Android 系统图片选择器主动选择一张或多张招聘截图（包括长截图）。图片只在本机读取；用随 APK 打包的 ML Kit 中文与 Latin 文字识别模型处理；识别内容进入可编辑预览。用户明确确认追加或替换后才写入现有岗位 JD。

**数据流：** 系统 Photo Picker / SAF URI → 有限数量、有限像素的本地图片读取 → 长图按纵向条带识别并在相邻条带间去重 → 按用户选择顺序合并 → 可编辑草稿 → 用户选择追加/替换 → 现有 `InterviewViewModel.setJd` 持久化。

截图和识别文本不上传、不记录到日志、不保存为 OCR 历史，也不读取剪贴板。导入失败、取消或离开页面时，不修改原 JD、简历、项目库或其他设置。JD 仅作为岗位要求，不能转成简历事实。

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
| 图片处理 | 可见并保持多图选择顺序；最多 8 张、单图 40 MiB/100 MP、合计 160 MP、结果 60,000 字符；长图分片有重叠和跨片去重；方向正确；不把整图缩小到不可读 | 通过单测与一张 5,400 px 合成图推理；八种 EXIF 映射有单测 |
| 稳定性 | 非法/失效 URI、坏图、超限、空识别有可恢复提示；推理不阻塞主线程；取消、退出、重复触发及旧任务结果安全 | 代码路径和单测通过；非法 URI/坏图/设备中断未逐项模拟 |
| 数据安全 | 预览可编辑；只有明确追加/替换才改 JD；取消/失败保留旧 JD；不修改简历、项目或其他设置；不缓存私图/文本或写日志 | 代码审查与纯逻辑单测通过；未读取或修改真实用户资料 |
| 离线测试 | 覆盖分片顺序、边界重叠去重、空白过滤、旧任务结果、追加/替换及资料保全 | `:app:testDebugUnitTest` 208 项通过，其中 OCR 单测 9 项 |
| 真实 OCR | 用合成中英招聘图片走实际 bundled recognizer 推理，记录可复核结果；mock 不算通过 | API 35 x86_64 断网模拟器通过；识别到中英岗位内容，重叠重复已去除 |
| 构建与扫描 | 执行 `:app:testDebugUnitTest`、`:app:assembleDebug`、`:app:lintDebug`；扫描待提交及可达历史 | 构建通过；lint 0 错误、49 个 warning（无 OCR 专用源文件告警）；Gitleaks 变更文件和可达历史均 0 发现 |
| 交接边界 | 只交源码 commit 和 Muse 说明；不安装手机、不推送/PR、不打正式 APK/发布；明确待用户实测 | 本地 commit 与 Muse handoff；K50U 用户验收仍待执行 |

## 本轮不覆盖

悬浮窗截图/MediaProjection、招聘 App 内容读取、辅助功能、后台截屏、剪贴板、云端 OCR、自动理解或改写 JD、简历写入、图片/识别文本持久缓存与历史浏览均不在本轮范围。系统禁止截图的页面不尝试绕过。

## 官方依赖依据

ML Kit Text Recognition v2 Android 官方指南：<https://developers.google.com/ml-kit/vision/text-recognition/v2/android>。Bundled artifact 为 `com.google.mlkit:text-recognition-chinese:16.0.1` 与 `com.google.mlkit:text-recognition:16.0.1`；官方表格称每个脚本/架构约增加 4 MB，模型静态链接、首次运行可用；中文 recognizer 使用 `ChineseTextRecognizerOptions`，Latin recognizer 使用 `TextRecognizerOptions.DEFAULT_OPTIONS`。两者顺序执行并合并结果以覆盖中英混排。

官方 Maven POM 将 ML Kit 许可指向 [ML Kit Terms of Service](https://developers.google.com/ml-kit/terms)，本组件不是 Apache-2.0。条款说明图片与识别结果只在设备上处理且不会发送到 Google；SDK 仍可能联系 Google 获取修复、更新和兼容信息，并发送性能/使用指标。识别模型随 APK 提供，推理可离线运行；用户文档必须准确披露上述网络指标行为及首次安装包体积增加。
