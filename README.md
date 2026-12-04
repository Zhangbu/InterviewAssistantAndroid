# InterviewAssistant Android

**一款 Android 面试辅助工具：整理个人经历、采集手机上的会议播放音频、转写问题，并生成可编辑的建议回答。**应用在手机本机管理资料与悬浮窗；语音识别和 AI 回答需要你自行配置的服务凭证。

[English](README.en.md) · [中文使用教程](docs/USAGE.zh-CN.md) · [English tutorial](docs/USAGE.en.md)

## 项目来源

本项目基于 [pennyzhaozhao/AI-interview-Assistant](https://github.com/pennyzhaozhao/AI-interview-Assistant) 的源码与面试辅助能力，整理为独立维护的 Android 项目。本仓库增加并维护 Kotlin/Compose 手机界面、手机端无线 ADB 配对与自动重连、播放音频采集、资料导入及悬浮窗等 Android 实现；不是上游的官方 Android 发行版。原项目的版权和 MIT 许可原文保存在 [LICENSE](LICENSE)，第三方依赖列于 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。

## 下载测试 APK

前往 [GitHub Releases](https://github.com/tokayye/InterviewAssistantAndroid/releases) 下载 APK 与 `SHA256SUMS.txt`。目前提供的是 Debug 测试包；覆盖安装需与已有安装使用相同签名。若系统提示签名不一致，请先备份资料，再决定如何处理旧安装。正式发行需要维护者管理自己的发布签名。

源码仓库：[github.com/tokayye/InterviewAssistantAndroid](https://github.com/tokayye/InterviewAssistantAndroid)

## 功能

- **手机端采集会议音频**：Android 11 及以上可通过内置无线 ADB 配对并在手机上启动采集，无需电脑 ADB 桥接或 Shizuku。Shizuku 可作为显式备用。Android 10 仍可使用应用的基础功能。
- **分离采集与在线处理**：「仅采集腾讯会议音频」可检查采集状态，不启动转写服务；「开始辅助」才会开始持续转写和自动回答。
- **语音转写与问答**：可配置豆包流式转写，或使用 DeepSeek 音频识别；自动排队回答，也可手动修改、提交问题。识别及回答需有效的服务权限，可能收费。
- **便于口述的回答**：普通问题要求一句结论加三条简短要点；明确的编程题保留思路、步骤、代码块和复杂度格式。
- **面试资料**：导入含文本的 PDF、DOCX、TXT 或 Markdown 简历和项目资料，填写岗位 JD，并在中文与英文之间切换回答语言。项目资料可先在本机检索，再为回答提供相关片段。
- **悬浮回答**：可拖动、收起、滚动、调整大小和背景透明度，并可启用自动增高。首次使用需授予 Android 悬浮窗权限。
- **可选远程题库**：默认关闭且默认构建不含服务地址。自行构建并配置 HTTPS 服务后才可启用；每次最多发送当前问题 800 字符，超时 2 秒后继续普通回答流程。
- **离线预览**：用内置示例显示回答，不调用云端 API，适合先熟悉界面。

## 快速开始

1. 在 Android 手机上安装并打开应用。Android 11+ 首次使用内置采集时，先在开发者选项开启「无线调试」，并允许应用通知。按 [手机端使用教程](docs/USAGE.zh-CN.md#一首次设置手机音频采集)完成系统配对。
2. 在「准备」页导入简历、填写本场岗位 JD，并按需导入项目资料。仅预览文件、填写资料、运行本地项目检索或离线预览不需要 API 凭证。
3. 打开「服务设置」，可选择内置 DeepSeek，或添加多个兼容 OpenAI Chat Completions 的 HTTPS 文本服务商，并手动维护模型列表。DeepSeek 默认模型为 `deepseek-flash`。面试回答、简历摘要和项目摘要均发送至当前选择的文本服务商。豆包语音配置独立用于转写；自定义文本服务商密钥不会用于 DeepSeek ASR。所有凭证由 Android Keystore 保护后保存在本机。
4. 选择「普通话」或「English」。选择「仅采集腾讯会议音频」可先检查手机采集状态；需要实时识别和回答时，再点「开始辅助」。在线请求可能产生服务费用。
5. 在「实时」页查看问题和回答。可展开手动输入区修改或提交问题；如需在其他应用上方查看，先授予悬浮窗权限再开启悬浮窗。结束后点「结束收音与辅助」。

DeepSeek 转写使用代码中的 `/v1/tools/asr` 接口，并使用单独保存的 DeepSeek Key；拥有聊天模型访问权限不代表一定拥有该语音接口的权限。请确认账户支持相应服务，或配置豆包转写。自定义服务商仅支持 OpenAI Chat Completions 兼容接口，不会自动发现模型。服务商会接收相应功能所需的简历、JD、问题、项目资料和对话上下文；使用前请检查服务商的数据处理政策。

完整的首配步骤、手动端口备用方式、Shizuku 备用流程和常见问题见[中文使用教程](docs/USAGE.zh-CN.md)。

## 从源码构建

需要 JDK 21、Android SDK Platform 35 和 Android Build Tools 35.0.0。Gradle 首次构建需要下载依赖；离线构建仅适用于依赖已缓存的环境。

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

APK 输出路径：`app/build/outputs/apk/debug/app-debug.apk`。开发者可用 Android Studio 安装，或在已配置 Android Platform Tools 且手机已授权调试的电脑上执行 `adb install -r app/build/outputs/apk/debug/app-debug.apk`。日常手机配对、采集和使用不需要电脑连接。项目的构建与贡献说明见 [CONTRIBUTING.md](CONTRIBUTING.md)。

## 当前验证范围

Android 10（API 29）为基础功能最低版本；应用内无线 ADB 需要 Android 11（API 30）或以上。最新内置无线 ADB beta 在 Redmi K50 Ultra、Android 13、MIUI 14 上完成了无缓存自动发现、缓存重连、系统端口变化后的发现回退，以及仅采集启动与停止清理流程。此前用户确认 USB 拔除后可停止并重新启动采集；该拔线场景未在最新 120 项版本上单独重复。测试未启动收费语音识别或回答服务。

其它手机、Android 版本、会议应用、系统重启、Wi-Fi 地址切换、长时间英语转写和端到端收费 AI 流程尚无普遍验收结论。无线调试需要用户在系统界面开启并确认；厂商后台管理也可能中断服务。请先用「仅采集」验证自己的设备。

## 隐私与费用

简历、岗位 JD、项目资料和服务配置保存在 Android 应用私有存储中；应用不额外加密简历、JD 或项目正文。API 凭证使用 Android Keystore 保护。DeepSeek 回答请求可能包含所选简历内容、JD、当前问题、本机检索出的项目片段和近期问答；显式生成简历或项目摘要也会发送对应正文。转写音频按所选服务发送。远程题库仅接收当前问题。采集本身、资料导入、本地项目检索和离线预览不会调用云服务。

服务商的数据保留、隐私条款和收费由服务商决定。只处理你有权使用的会议音频和个人资料；开始在线辅助前，请确保参与者知情并遵守适用规则。详见[隐私说明](PRIVACY.md)。

提交资料或报告问题前，请阅读[安全说明](SECURITY.md)，避免公开真实凭证、简历或会议录音。

## 许可

项目延续上游 [AI-interview-Assistant](https://github.com/pennyzhaozhao/AI-interview-Assistant) 的 MIT 许可与版权信息，见 [LICENSE](LICENSE)。依赖及随包组件有各自许可；特别是 SPAKE2 组件的 LGPL 分发要求，请阅读 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)、`licenses/` 中的许可文本，并在分发前履行适用义务。仓库不提供托管 AI 服务或云端凭证。
