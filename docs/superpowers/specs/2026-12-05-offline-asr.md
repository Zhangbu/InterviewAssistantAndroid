# 手机本地离线语音转写

## 范围

- 只把 Android 本地 ASR 接入现有 16 kHz 单声道 PCM/VAD 输入；答案生成继续使用用户配置的云文本模型。
- 保留豆包和 DeepSeek ASR 的显式云服务选项。新增本地离线选项；本地模式下音频不得发给网络服务，缺少模型时明确报错并引导用户下载/导入，不自动切换麦克风或云服务。
- 不修改 PC 项目、采集后端、内置无线 ADB/scrcpy 协议和 ASR/文本凭证隔离。
- 保留用户已有开关，离线 ASR 作为手动启用的 capability，不默认替换既有云 ASR 选择。应用内不包含模型权重；用户通过 Android 文件选择器导入官方模型包。
- 模型由用户从 sherpa-onnx 官方页面主动获取后，通过文件选择器导入。先在私有 staging 校验白名单文件 SHA-256、大小和许可来源，再原子切换；失败/取消保留现用模型。展示状态、进度和大小，支持取消与失败恢复。
- 模型运行和文件管理在后台执行，PCM 队列有界；停止、切换模式和服务关闭时取消任务并释放 stream/recognizer/JNI 资源。
- 更新中英指南、模型与 runtime 许可、验收清单和交付报告。

## 当前许可/技术决策

- sherpa-onnx Android 官方 v2.0.3 AAR：Apache-2.0，资产 SHA-256 `4c766e2e74c9d33d595338c21fe3b305c73ba45d47e96a235675c33142a2ec50`；包包含 arm64-v8a、armeabi-v7a、x86、x86_64 的 ONNX Runtime 与 JNI。待做 Android AAR compile/build 验证。
- SenseVoice int8 2024-07-17 官方压缩包 SHA-256 `7d1efa2138a65b0b488df37f8b89e3d91a60676e416f515b952358d83dfd347e`；模型 SHA-256 `c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51`，tokens SHA-256 `f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc`。压缩包 163,002,883 字节，权重 239,233,841 字节。
- SenseVoiceSmall Hugging Face 模型卡标注 `license: other` 并链接 FunASR Model License；协议允许使用、复制、修改、分享，要求注明来源/作者且保留模型名。sherpa 文档明确此 ONNX 是从 ModelScope `iic/SenseVoiceSmall` 转换。分发时保留协议原文、模型名称、来源、作者归属和转换说明。2025 包来源是微调模型 WSYue-ASR，许可尚未核实，不采用。
- 不把本地 Windows JNI 启动失败当作模型/API 失败；正确解压官方 native JAR 后运行独立 JVM PoC，并记录可复现命令和真实中文样例输出。

## 验收

- PCM 只能进入当前选定的一个 ASR provider；本地模式任何路径都没有 HTTP/WebSocket 音频请求。
- 串行识别保持语音顺序、有界背压、片段 continuation 合并一次、无重复 finalized、取消后回调失效且 native 资源只释放一次。
- 模型事务验证失败、空间不足、取消、损坏包和升级中断均保留旧模型；成功后重启仍可识别。
- 语言 auto/zh/en 配置、既有云服务选择与凭证迁移兼容。
- 单元测试、debug/release 构建、lint、脱敏密钥扫描通过；有设备时进行公开/合成音频测试。K50U 未连接时明确标为未实测。
- PR 不合并；安装、版本化 prerelease、APK 与后续项目约定按已授权交付流程完成，设备或 GitHub 通道阻塞时如实报告。
