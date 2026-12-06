# 多会议验收矩阵 / Multi-meeting acceptance matrix

本表初始状态为待测。本地单测和代码路径检查不能替代手机、对端讲话及平台实测。每次设备验收填写实际版本、路由和结果；不具备的场景明确标记有限支持或未验证。

Initial status is **not tested**. Local unit tests and source inspection do not replace device tests with a remote speaker and a real meeting app. Record observed versions, routes, and results. Mark unavailable scenarios as limited support or unverified.

## 通用设备验收 / Common device run

| 字段 / Field | 实测填写 / Observation |
|---|---|
| 手机型号、Android、ROM / Phone, Android, ROM | 待测 / Pending |
| Interview Assistant 版本、构建提交 / App version, build commit | 待测 / Pending |
| 平台 App 或浏览器版本 / Platform app or browser version | 待测 / Pending |
| 收音后端、ADB 路由 / Capture backend and ADB route | 待测 / Pending |
| 对端有声 → 非零 PCM → 正确转写 / Remote speech → non-zero PCM → correct transcript | 待测 / Pending；须注明每个实测环节 / Pending; record each observed step |
| 本机麦克风静音 / Local microphone muted | 待测 / Pending |
| USB 断开仍独立收音 / Capture with USB disconnected | 待测 / Pending |
| 手机扬声器 / Phone speaker | 待测 / Pending |
| 有线耳机 / Wired headset | 待测 / Pending |
| 蓝牙耳机 / Bluetooth headset | 待测 / Pending |
| 持续 10 分钟，其中至少 5 分钟英语技术追问 / 10 minutes, including at least 5 minutes of English technical follow-ups | 待测 / Pending |
| 中断、退出再入会、端口变化、助手 App 重启恢复 / Recovery after interruption, rejoin, port change, assistant restart | 待测 / Pending |
| 悬浮窗不遮挡会议控制 / Overlay does not obstruct meeting controls | 待测 / Pending |

## 平台入口和状态 / Platform entry and status

| 平台 / Platform | 链接识别及显式路由 / Recognition and explicit routing | App/网页版本与收音验证 / App/web version and capture verification | 当前状态 / Status |
|---|---|---|---|
| 腾讯会议原生 App / Tencent native app | 待设备确认 / Device check pending | 待设备与对端讲话 / Device and remote speech pending | 有限支持：仅有历史特定 K50U/Android 13/MIUI 14 无线 ADB 非零 PCM 证据；本分支及完整转写待测 / Limited: prior non-zero Wireless ADB PCM evidence only on the specific K50U/Android 13/MIUI 14 setup; this branch and full transcription pending |
| 腾讯会议 HTTPS 链接 / Tencent HTTPS link | 已实现本地识别与系统 chooser；设备路由待测 / Local recognition and system chooser implemented; device routing pending | 待测 / Pending | 未验证 / Unverified |
| 飞书原生 App / Feishu native app | 已实现 host 提示及显式 App/chooser 入口；设备路由待测 / Host hint and explicit app/chooser entry implemented; device routing pending | 待测 / Pending | 未验证 / Unverified |
| 飞书会议链接 / Feishu meeting link | 同上 / Same | 待测 / Pending | 未验证 / Unverified |
| 钉钉原生 App / DingTalk native app | 已实现 host 提示及显式 App/chooser 入口；设备路由待测 / Host hint and explicit app/chooser entry implemented; device routing pending | 待测 / Pending | 未验证 / Unverified |
| 钉钉会议链接 / DingTalk meeting link | 同上 / Same | 待测 / Pending | 未验证 / Unverified |
| Zoom 原生 App / Zoom native app | 已实现 host 提示及显式 App/chooser 入口；设备路由待测 / Host hint and explicit app/chooser entry implemented; device routing pending | 待测 / Pending | 未验证 / Unverified |
| Zoom 会议链接 / Zoom meeting link | 同上 / Same | 待测 / Pending | 未验证 / Unverified |
| Teams / Google Meet / Chrome 网页会议 / Teams, Google Meet, Chrome web meeting | 后续平台入口识别和设备路由 / Follow-up recognition and device routing | 待测 / Pending | 未验证；未知有效 HTTPS 可经通用 chooser / Unverified; unknown valid HTTPS uses generic chooser |

## 实测记录 / Run record

| 日期/执行者 / Date/tester | 平台及会话形式 / Platform and session type | 设备与版本 / Device and versions | 后端/路由 / Backend/route | 观察与限制 / Observations and limits |
|---|---|---|---|---|
| 尚无本分支实测 / No device run on this branch yet | — | — | — | 不以静音帧、普通媒体样例、链接解析单测或腾讯历史证据推断其它平台 / Silent frames, ordinary media samples, URL parser tests, and historical Tencent evidence do not establish support for other platforms |
