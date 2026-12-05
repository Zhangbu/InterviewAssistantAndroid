# 内置无线 ADB：K50U beta 验收

目标为 Redmi K50 Ultra / Android 13 / MIUI 14。Android 11+ 才显示可用的内置配对控制；Shizuku 是显式备用。当前记录不代表其它系统、会议软件或网络已通过。

## 手机操作

1. 在「准备」页选择「内置无线 ADB」。打开系统开发者选项，连接 Wi-Fi，手动开启「无线调试」。首次使用需允许配对通知。
2. 点「开始配对」，在系统无线调试选择「使用配对码配对」。保持弹窗打开，从通知栏的「输入配对码」回复六位数字。若自动发现不可用，可在同一通知回复「端口 六位码」（以空格分开），使用弹窗中显示的配对端口；该端口会过期。
3. 返回助手点「连接 / 重试」。连接端口留空时，先尝试最近成功的连接端口（如有），再用 NSD 自动发现。若仍未连接，填无线调试**主页面**显示的连接端口。端口可能在网络切换或关闭无线调试后变化。
4. 点「仅采集腾讯会议音频」进行不调用在线识别或回答的测试。点「开始辅助」才进入既有的收费转写/回答流程；它等选定后端的 PCM 就绪再启动转写。
5. 「断开」停止本次连接；「忘记本地身份」后需要重新配对。系统旧配对项要在 Android 无线调试设置里单独删除。重启、Wi-Fi 切换或系统撤销授权后，可能要重新打开无线调试并连接。

## 构建和验收边界

- 依赖：LibADB Android 3.1.1 源码选 Apache-2.0，SPAKE2 Android/JNI 2.2.1，Conscrypt Android 2.5.3。SPAKE2 AAR 已检查包含 `arm64-v8a`。许可证、源版本、native 归属和公开分发要求见 [第三方声明](../THIRD_PARTY_NOTICES.md)。
- 离线验证覆盖配对码和端口输入、固定启动命令、ready 消息边界、过时代次和后端 PCM 门控。本机模拟对端覆盖错误端口、拒绝明文 ADB、授权拒绝、超时、取消和连接期间对端关闭。真实 TLS 配对和撤销须在手机上验收。
- 真机待验：无电脑启动、无 Shizuku 授权启动，从新身份完成通知配对及 TLS 重连；实际腾讯会议对端声音使 `backend=EMBEDDED_ADB stage=PCM` 的帧和峰值持续变化；停止、强停、禁用调试、撤销、Wi-Fi 切换、重启及错误端口后的清理与重试。仅有静音帧不算真实会议验收。
- 本版在采集期间保留 TLS 控制连接；无线调试失效或系统限制后台时采集可能中断。系统需人工确认配对，重启不会自动恢复授权或收音。

## 数据流

配对码只走系统通知回复和本机配对会话。RSA 主机私钥持久化时使用 Android Keystore AES-GCM 加密，公开证书单独保存。ADB TLS 使用自己的 Conscrypt 上下文；网络服务配置不受影响。只有固定的 shell 启动命令能经内置后端发送。scrcpy 使用 APK 内的资产和 shell 拥有的临时目录，PCM 经过本机带会话鉴权的 relay，状态仅显示后端、阶段和计数。详见 [隐私说明](../PRIVACY.md)。

## Root cancellation implementation check

The initial EmbeddedAdbControls.cancel() only cancels a Future; EmbeddedAdbSession.pair() creates a temporary manager without publishing its active PairingConnectionCtx. Thread interruption alone will not close blocking TLS/socket reads. Ensure cancel/disconnect/forget reaches pending pairing and connection transports (including before manager assignment), and stale completion cannot republish an active manager or authorize/start capture after cancellation. Avoid closing a manager under a lock held by blocking network I/O on the main thread.

Check that cancel, timeout, disconnect and forget release a stalled pending pairing or connection. Retrying should work without waiting for the old peer. A cancelled operation must not mark the local identity paired, publish a connected session or start capture. The system can retain a pairing record if it accepted the pairing just before cancellation; it can be removed in Wireless debugging settings.

## Root notification compatibility check

On the unlocked K50U, look for notification 342 while the system pairing dialog is open. Expand 「不重要通知」 if MIUI has folded it there. With sensitive content hidden on the lock screen, only generic app text should appear and there should be no reply action. On Android 12 and later, Android requires authentication for the reply action. If the notification is still missing, check MIUI's app notification permission and the 「无线调试配对」 category. Shizuku remains the fallback.

## 2026-12-04 root device progress

- MIUI14 folded the active pairing notification into “不重要通知”; this was not DND suppression. Opening that group reveals notification and RemoteInput action.
- Root completed app-owned SPAKE2 pairing on K50U via system pairing dialog + actual notification RemoteInput. App private paired flag is true. No PC adb pair or Shizuku used.
- Manual TLS connect succeeded using the Wireless debugging main-page port in 「连接端口」. Capture-only reached `source=EMBEDDED_ADB backend=EMBEDDED_ADB stage=PCM frames=184000 peak=0` without Shizuku, a PC bridge, or PC pairing. Audible Tencent meeting content is still pending a remote speech test.

### Remaining connection diagnostic

The earlier apparent manual TLS failure was a test automation error: it entered the port in 「配对端口」. Automatic discovery reproduced `stage=DISCOVERY error=IOException`. The updated discovery path accepts an advertised address only if it belongs to the phone and no longer requires a Wi-Fi service to occupy the same port on loopback. Retest automatic discovery on K50U; a discovery failure still offers the verified main-page manual-port fallback. Connection failures show only transport stage and exception class; the original cause remains internal.

### Root device verification update (supersedes connection-failure hypothesis)

- The actual auto-discovery attempt failed at DISCOVERY/IOException. Root's earlier manual-port automation selected the sibling pairing EditText; its “manual port verified” inference was incorrect. Correcting selection to the EditText containing the connection label yielded a successful app-owned TLS connection. No TLS-handshake defect has been established.
- Capture-only reached EMBEDDED_ADB/PCM. At the user's confirmed Tencent remote speech, frames reached 1001600 and peak reached 53; ASR/answer API was not started.
- A second capture-only start reached PCM. Root identified both bootstrap and scrcpy processes by full command line (without logging arguments). Both PIDs exited after Stop. Both also exited after force-stopping only the assistant in a separate run.
- Pairing identity survived force-stop/relaunch. Root checked unchanged hashes for resume context, project library, provider credentials and overlay customization after installs.
- Still pending: final build auto-discovery retest, actual unplugged start/continued capture, revoked identity, Wi-Fi switch and reboot. These are not implied by passing app-owned pairing and capture while USB is attached.

## 最新 beta 状态（2026-12-04）

最终安装 APK SHA-256：`617d5fa1c4cb3f9c934b9f977515adba644a1b219e3826719bcd7eb0a1ae17f1`。107 项离线测试通过，Lint 0 错误 / 43 警告；Root 校验构建副本与仓库 app/src 一致。

| 验收项 | 结果 |
| --- | --- |
| App 自有身份经通知完成系统配对 | 通过（前一 beta，身份沿用） |
| App 内填连接端口完成 TLS | 通过（最终 beta） |
| 会议另一端发声产生非零 PCM | 通过（前一诊断 beta，用户确认发声，peak=53） |
| 最终 beta 从手机启动采音 | 通过，EMBEDDED_ADB / PCM |
| 停止、强停后的两个采音进程清理 | 通过（前一诊断 beta） |
| 简历、项目、密钥、浮窗设置保留 | 通过，最终安装后四项哈希未变 |
| 自动发现连接端口 | final107 早期有失败；重新连接 USB 后三次新进程空白端口通过 |
| 拔 USB 后重新启动采音 | 用户确认通过 |
| 撤销、重启、Wi-Fi 切换 | 未验收 |

此版仅作用户私下真机测试包，尚未公开发布商店或开源二进制。测试期间未启动收费 ASR/问答；系统配对和开发者选项仍须用户授权。临时 USB 常亮设置已恢复为测试前的 0；勿扰模式已恢复为测试前的 priority。

### 用户拔线验收通过

2026-12-04，用户按提示拔掉 USB，在助手内停止并重新启动「仅采集腾讯会议音频」，反馈「可以，有效」。记为用户确认的无 USB 重新启动采音通过；未由电脑直接读取拔线期间帧计数。结合前述 App 自有配对、TLS、会议非零 PCM 和进程清理证据，本机内置无线 ADB 的核心私测链路通过。自动发现的后续结果见下文；重启、撤销授权、Wi-Fi 切换及其它机型仍未验收。此结果不扩大为收费 AI 链路或公开发行验收。

### 自动重连测试包

- final107 早期一次失败只有发现启动和约 8 秒后停止，未见发现服务或解析记录；重新连接 USB 后三次新进程、空白端口的 NSD 均通过。112 测试版也通过无缓存、空白端口的 `source=NSD event=CONNECTED` 并保存缓存。同一次运行中有两项并发解析请求，一项返回 `FAILURE_ALREADY_ACTIVE`（3），另一项解析到本机地址。该竞争不能解释所有早期失败。
- 缓存只保存当前操作确认通过 TLS 和 ADB 握手后的端口和时间。留空时，仅在本机当前地址尝试一次 24 小时内的缓存端口；传输失败会进入 NSD。手填端口优先，忘记身份或重新配对会清除缓存。不会扫描端口，也不会回退到明文。
- 解析队列版串行、去重并限制解析请求，遇到错误码 3 时最多延迟重试两次。外层发现时限仍为 8 秒。`AdbMdns` 和 `EmbeddedAdbConnect` 日志仅含固定事件、错误码和异常类；无缓存发现用 `source=NSD`，缓存重连用 `source=CACHE`。队列版、缓存跨进程重连和端口变化后的回退仍待 Root 确认。

## 当前自动重连版验收（2026-12-04，120 tests）

已覆盖安装的 APK SHA-256：`fc7db029fe41010934402edd4b9449990c5ee0d84449b68d998d90391a2f5149`。离线 120/120 测试通过，Lint 0 错误 / 45 警告；Root 校验 app/src 与实际构建副本完全一致。

| 当前验收项 | Root 结果 |
| --- | --- |
| 无缓存、空白连接端口的 NSD 发现 | 通过；日志真实 source=NSD CONNECTED |
| 停止助手进程、重开后缓存连接 | 通过；日志真实 source=CACHE CONNECTED |
| 关闭并重新打开系统无线调试，连接端口改变 | 已在真机制造并确认 |
| 旧缓存 TCP 失败后回退 NSD | 通过 |
| 第一个本机候选 TCP 失败后继续其它候选 | 通过；CANDIDATE_FAILED 后 NSD CONNECTED |
| 成功后缓存更新为系统实际新端口 | 通过，未手填端口 |
| 新进程直接点「仅采集腾讯会议音频」 | 通过；自动 CACHE CONNECTED，EMBEDDED_ADB / PCM frames=36800 |
| 停止后 bootstrap / scrcpy 两进程 | 2 → 0，正常清理 |
| 简历、项目、凭证、浮窗四类设置 | 与升级前哈希一致 |
| 收费 ASR / 回答 | 未启动：assist attempted=false，transcriptActive=false |

同一 APK 已复制到父目录 outputs/InterviewAssistantAndroid-auto-reconnect-beta-2026-12-04.apk。系统首次配对、无线调试开启仍需用户授权；缓存只用于本机、成功 TLS 后写入，失败后有界回退发现。重启、Wi-Fi 地址切换、其它机型尚未做真机验收。此前用户已确认拔 USB 后停止/重新启动采音有效；本次 120 版未再要求用户单独重复拔线验收，不把 USB 连接期间的测试描述为拔线直接测量。

临时 USB 常亮已恢复为 0；测试后停止采音。未提交或推送 Git，保留原已暂存文件和用户工作。

## 2026-12-05 收音故障复测与修复分支验收

本节记录当前 `fix/meeting-audio-reconnect` 分支的代码证据和独立真机验收。独立验收文件为调用方保存的 `meeting-audio-independent-audit.json`；设备原始 XML 保存在调用方本机，不包含会议音频样本。此前的 beta.7 故障期间，系统无线调试页面显示开关开启，但没有发布 TLS connect 服务，应用配对身份存在并不代表服务正在监听。

| 验收项 | 结果 | 证据与范围 |
| --- | --- | --- |
| 系统无线调试服务恢复 | 通过；用户在系统设置中关闭再开启无线调试后出现 mDNS `adb-tls-connect` 服务（端口 37411） | 系统无线调试页与只读 mDNS 诊断；此恢复由用户的系统设置操作触发，不归因于应用代码 |
| 应用空白端口自动连接 | 通过；应用 NSD `CONNECTED`，未手动输入连接端口 | `wireless-ready.xml` 与独立验收记录 |
| 实时会议 capture-only | 通过；`EMBEDDED_ADB` 收到 729600 PCM 帧，峰值 65% | `capture-test.xml`；不读取或保存 PCM 样本，不启动付费 ASR/LLM |
| USB 断开期间继续采集 | 通过该轮检查；调用方确认 USB 已拔除且对端发声，ADB inventory 仅剩无线 transport；采集为 179200 帧、峰值 67%，转写最终计数为 1 | 独立验收记录；不读取私人转写文本，且此后 USB 已重新连接 |
| 旧缓存端口失效后回退 | 通过该轮检查；缓存 TCP `ConnectException` 后 NSD 接受本机候选并 `CONNECTED` | 20:53:35 连接诊断；随后无线端口再次变化 |
| 当前仍在采集 | 未通过/未观测 | 最新状态未发现活跃 `PlaybackCaptureService`；不声称现在仍在采集 |
| 应用重启后重复重连、长期稳定、跨系统重启 | 未验收 | 不从单轮缓存回退证据外推 |
| 其它设备、Wi-Fi 网络或会议软件兼容性 | 未验收 | 当前证据仅适用于此次 Redmi K50 Ultra / Android 13 / MIUI 14 环境和本次会议 |

### 修复范围与系统前提

- 代码让未发现 TLS connect 服务时的提示指向系统无线调试、Wi-Fi 和系统页面显示的连接端口；配对身份与可连接服务状态应分别判断。
- 普通媒体采集运行时，若选中的会议 backend 是内置无线 ADB，界面会明确显示会议音频 backend 未连接；普通媒体帧不会被当作腾讯会议输入就绪。
- `AdbMdns` 诊断现在区分 pairing 与 connect 服务类别，便于复核 NSD 生命周期。缓存失败仍回退到受限的本机 NSD 候选，不扫描 LAN、不使用明文 ADB，也不绕过系统配对授权。
- 此次真正让系统 connect 服务重新出现的已观测动作，是用户在 Android 无线调试设置中关闭再开启无线调试。代码提示和诊断便于发现及解释失败，不负责启动 Android 的无线调试服务，也不绕过系统授权。
- 使用内置无线 ADB 仍要求用户开启 Android 无线调试、手机连接同一可达 Wi-Fi、系统发布 TLS connect 服务并保留系统配对授权。服务未发布时，用户需在系统设置页面恢复无线调试；只有系统页面给出的连接端口可用于手动回退。
- 该修复分支的桌面验证：146 项 unit tests 通过、`assembleDebug` 通过、`lintDebug` 通过（47 warnings）、Gitleaks 工作树及可达历史扫描通过。真机会议音频证据来自上述独立验收，而不是普通媒体空帧。未测试跨重启自动恢复、重复稳定性或所有会议兼容性。
