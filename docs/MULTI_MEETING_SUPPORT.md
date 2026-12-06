# 多会议 App 与会议链接 / Multiple meeting apps and links

核对日期 / Reviewed: 2026-12-06

## 中文

### 范围与工作方式

准备页使用统一的「会议收音」入口。它沿用既有 scrcpy 5.0.1 playback 音轨和本机鉴权 PCM relay；音频来源仍可选内置无线 ADB（系统 TLS 配对、NSD 发现、最近成功端口缓存及失败后 NSD 回退）或 Shizuku。USB 仅用于开发安装和诊断，不参与手机收音桥接。普通媒体采集仍是独立的 Android MediaProjection / AudioPlaybackCapture 路径。

收音状态分为无线身份已配对、ADB TLS 已连接、shell 音频服务启动、PCM 帧到达、检测到播放声音、转写和回答。静音帧、已配对或连接状态均不能证明对端声音已收进来；播放声音活动也不能单独证明声音来自会议对端。转写与回答仍由用户显式开始，使用现有本地或已配置云服务。

粘贴 HTTPS 链接后，用户必须点击「在应用中打开」或「选择会议应用或浏览器」。只做本地 scheme/authority/host 校验；识别 host 只用于提供入口提示，不验证会议、密码、路径或邀请有效性。系统决定应用链接路由；检测客户端依赖常见包名，应用分身或厂商改包可能显示未检测到。未知 HTTPS host 仍可走系统 chooser。无效链接和非 HTTPS scheme 不会执行。

会议名称、域名、路径和链接参数都当作不可信数据。会议链接仅保留在当前界面内存，不写日志、不自动读取剪贴板、不持久化，也不会自动发送给转写、问答或知识库。不会自动打开链接、登录、填密码、加入/创建会议、发邀请或申请摄像头/麦克风权限。

### 平台范围与验证状态

| 平台 | 链接入口 | 收音证据（本次分支） |
|---|---|---|
| 腾讯会议 | 识别 `meeting.tencent.com` 及子域；系统应用/浏览器路由 | 代码复用通用收音；历史证据仅为 Redmi K50 Ultra、Android 13 / MIUI 14、用户确认远端讲话时无线 ADB 收到非零 PCM。此分支未重新实测 |
| 飞书 | 识别 `feishu.cn`、`larksuite.com` 下的会议入口域名 | 未验证；平台是否允许播放采集取决于其音频策略和设备路由 |
| 钉钉 | 识别 `dingtalk.com` 会议入口域名 | 未验证 |
| Zoom | 识别 `zoom.us`、`zoom.com` 会议入口域名 | 未验证 |
| Teams / Google Meet / Chrome 网页会议 | 后续入口识别候选；未知 HTTPS 可由系统 chooser 打开 | 未验证；Chrome 是否能打开取决于用户浏览器及链接支持 |

域名分类仅为入口提示，不代表官方认证、安装包完整性、链接有效性或收音能力。URL 形式会由平台更新；如识别错误，仍可使用系统通用 HTTPS chooser。

### 平台、系统与安全限制

Android 官方 AudioPlaybackCapture 要求 `RECORD_AUDIO`、用户批准 MediaProjection，并且播放端的 usage 与 capture policy 允许采集；播放端可禁止第三方采集。会议电话通话上行/麦克风音频不属于此功能。无线 ADB 需要 Android 无线调试服务正在系统侧监听；身份配对不等于连接服务在线。超时后由用户显式重试，不做无限后台轮询。

测试会议时应由对端讲话，确认非零 PCM 与正确转写；不要以媒体样例替代会议证据。若系统中断或服务停止，先停止当前收音并按提示重连/重试；保留配对身份，不杀无关进程、不清应用数据。用户须自行登录、安装 App 并安排测试会议。不得绕过平台录音策略、系统授权、会议密码或登录流程。

### 来源

- Android Developers, [Capture video and audio playback](https://developer.android.com/media/platform/av-capture), 核对日期 2026-12-06：MediaProjection 用户授权、RECORD_AUDIO、播放 usage/capture policy 限制及停止回调。
- Android Developers, [Create deep links](https://developer.android.com/training/app-links/create-deeplinks), 核对日期 2026-12-06：HTTPS App Links 由 Android Intent/filter 与已验证域名路由；本功能不自行探测链接。
- 腾讯会议：[产品与帮助入口](https://meeting.tencent.com/)、飞书：[飞书会议产品入口](https://www.feishu.cn/product/meetings)、钉钉：[产品入口](https://www.dingtalk.com/)、Zoom：[官方支持中心](https://support.zoom.com/)、Microsoft Teams：[官方支持](https://support.microsoft.com/teams)、Google Meet：[官方帮助](https://support.google.com/meet/)。核对日期 2026-12-06。平台公开页面用于核实产品名称和官方入口；没有把它们当作稳定、完整的 URL 模式或播放采集承诺。

## English

### Scope and behavior

The Prepare page has one **Meeting audio** entry. It reuses the existing scrcpy 5.0.1 playback track and authenticated local PCM relay. The source remains either embedded Wireless ADB (system TLS pairing, NSD discovery, last successful port cache, then NSD fallback) or Shizuku. USB is for development installation and diagnostics only. Ordinary media capture remains a separate Android MediaProjection / AudioPlaybackCapture path.

Status distinguishes paired identity, ADB TLS connection, shell audio service startup, PCM frames, detected playback activity, transcription, and answers. Silent frames, pairing, and connection do not prove remote meeting audio arrived. Playback activity alone cannot prove that the sound came from a remote participant. Transcription and answers still require explicit user action and use the existing local or configured cloud provider.

After pasting an HTTPS link, the user must tap **Open in app** or **Choose meeting app or browser**. Validation is local and checks the scheme, authority, and host. Host recognition only suggests an entry point; it does not validate the meeting, password, path, or invitation. Android handles App Link routing. Installed-client detection uses common package names and may miss clones or vendor-renamed packages. Unknown HTTPS hosts remain eligible for the system chooser. Invalid links and non-HTTPS schemes are not executed.

Meeting names, hosts, paths, and URL parameters are untrusted data. A link stays in the current screen's memory: it is not logged, read from the clipboard, persisted, or sent automatically to transcription, answering, or the knowledge base. The app does not automatically open links, sign in, enter passwords, join/create meetings, send invitations, or request camera/microphone permission.

### Platform scope and verification

| Platform | Link entry | Capture evidence in this branch |
|---|---|---|
| Tencent Meeting | Recognizes `meeting.tencent.com` and subdomains; Android app/browser routing | Reuses the generic capture backend. Earlier evidence is limited to Redmi K50 Ultra, Android 13 / MIUI 14, and user-confirmed remote speech producing non-zero Wireless ADB PCM. Not retested on this branch |
| Feishu | Recognizes meeting entry hosts under `feishu.cn` and `larksuite.com` | Unverified; playback capture depends on platform policy and device routing |
| DingTalk | Recognizes meeting entry hosts under `dingtalk.com` | Unverified |
| Zoom | Recognizes meeting entry hosts under `zoom.us` and `zoom.com` | Unverified |
| Teams / Google Meet / Chrome web meetings | Candidate follow-up link recognition; unknown HTTPS can use the system chooser | Unverified; Chrome handling depends on the installed browser and link support |

Domain classification is only an entry hint. It does not establish vendor authenticity, package integrity, link validity, or capture support. Vendors can change URL formats; the generic HTTPS chooser remains available.

### Platform, OS, and safety limits

Android AudioPlaybackCapture requires `RECORD_AUDIO`, user approval for MediaProjection, and a playback usage/capture policy that permits capture. The meeting app may prohibit third-party playback capture. Telephone call uplink/microphone audio is outside scope. Wireless ADB also requires the system wireless debugging connect service to be listening; a saved pairing identity does not mean the service is online. After a bounded timeout, the user can explicitly retry; there is no unlimited background polling.

For a real meeting check, have the remote participant speak and verify non-zero PCM and a correct transcript. Media samples do not count as meeting evidence. If Android interrupts capture or the service exits, stop capture and use the displayed reconnect/retry action. Pairing identity is retained; unrelated processes are not killed and app data is not cleared. The user handles sign-in, app installation, and meeting arrangements. Platform capture policies, OS permissions, passwords, and sign-in are not bypassed.

### Sources

- Android Developers, [Capture video and audio playback](https://developer.android.com/media/platform/av-capture), checked 2026-12-06: MediaProjection consent, RECORD_AUDIO, playback usage/capture policy, and stop callbacks.
- Android Developers, [Create deep links](https://developer.android.com/training/app-links/create-deeplinks), checked 2026-12-06: Android Intent/filter and verified-domain routing; this feature does not probe links.
- Tencent Meeting [product/help entry](https://meeting.tencent.com/), Feishu [Meetings product](https://www.feishu.cn/product/meetings), DingTalk [product entry](https://www.dingtalk.com/), Zoom [official support](https://support.zoom.com/), Microsoft Teams [official support](https://support.microsoft.com/teams), and Google Meet [official help](https://support.google.com/meet/), checked 2026-12-06. These public pages confirm product names and official entry points; they are not treated as a complete, stable URL grammar or a playback-capture guarantee.
