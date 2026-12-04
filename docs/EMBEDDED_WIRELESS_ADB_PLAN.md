# App 内置无线 ADB 配对：评估与排期

状态：K50U 内置无线 ADB beta 已进入构建和真机验收阶段。实现使用固定版本的 LibADB 源码，保留 Shizuku 作为显式备用。当前验收结果与未验证项目见 [beta 验收](EMBEDDED_ADB_BETA_ACCEPTANCE.md)。下列工期为原始评估，不是本轮一日 sprint 的交付时间。

## 推荐范围和结论

先验证成熟 Android ADB 库，再决定是否正式集成。不要把从头移植协议的工期当作复用库的工期，也不要在原型通过前承诺稳定版日期。

估算假设：1 名熟悉 Android 的开发者使用 OpenCode/GPT 协助编码，架构审查和真机验收串行进行；1 人日约 8 小时。设备与测试网络及时可用，不含等待设备、外部审核的时间。

- 首轮可行性验证：1–2 个工作日。
- 验证成功后的 K50U 可测试版：从开工起累计约 5–7 个工作日。
- 含恢复逻辑、多机兼容和发布整理的候选版：累计预留 10–15 个工作日，约 2–3 个工作周。
- 这是中低置信度的工程估算。若成熟库不可用，暂停并重新估算，不在原计划内悄悄改为自研 TLS/SPAKE2。

## 候选技术与许可证

| 路径 | 已核实资料 | 选择 |
| --- | --- | --- |
| LibADB Android 3.1.1 | [README](https://github.com/MuntashirAkon/libadb-android/blob/3.1.1/README.md) 提供 Android 客户端、配对及 TLS 相关 API；[该版本 COPYING](https://github.com/MuntashirAkon/libadb-android/blob/3.1.1/COPYING) 为 GPL-3.0-or-later 或 Apache-2.0 双许可，并要求核对其它组件许可 | 优先 POC。拟选择 Apache-2.0 路径，固定版本/提交，核对原生库、ABI 和传递依赖。未完成验证前不引入正式应用。 |
| LADB | [LICENSE](https://github.com/tytydraco/LADB/blob/main/LICENSE) 限制非原作者向 Google Play 发布；[README](https://github.com/tytydraco/LADB) 还记录了与 Shizuku 的兼容问题 | 参考交互和问题清单，不复制其实现作为本项目基础。 |
| cgutman/AdbLib | [仓库](https://github.com/cgutman/AdbLib) 是 Java ADB 实现；未证明支持所需的 Android 11+ TLS 配对链路 | 不作为默认方案，不能把传统 ADB 连接等同于现代配对。 |
| 自行移植 AOSP ADB | [AOSP 源码](https://android.googlesource.com/platform/packages/modules/adb/) 可作为协议依据；需逐文件核对许可并维护原生编译和安全边界 | 高成本备用方案。初估另需 23–42 人日级别完整工程，不能套用上面的复用库排期。 |

## 阶段与验收门槛

| 阶段 | 工作和完成条件 | 估算 |
| --- | --- | ---: |
| 0. K50U 可行性验证 | 独立原型在同一手机发现配对和连接服务，完成系统配对码授权、TLS 连接和只读 `getprop`；重开原型后复用身份，撤销配对后正确失败；核实 arm64 原生库与 Keystore/TLS 私钥兼容性 | 1–2 人日 |
| 1. 受限采集后端 | 抽出可复用的采集会话核心，新增 ADB 启动器和手机端 bootstrap。现有 Shizuku Binder 入口不能直接当作无 Shizuku 的启动入口。复用已验证的 scrcpy 命令、鉴权 relay、超时及清理机制 | 2–3 人日 |
| 2. 用户配对流程 | 开发者选项引导、通知输入或分屏配对、过期码/拒绝/取消反馈；只保存主机身份，不保存配对码；提供断开及清除本地身份入口 | 1–2 人日 |
| 3. 恢复和实机验证 | 端口变化、Wi-Fi 切换、进程强停、手机重启、系统撤销授权；离线状态机测试和 K50U 冷启动/持续会议取音，再扩展至少两家 OEM/API 组合 | 3–5 人日 |
| 4. 发布整理和余量 | 依赖许可、构建复现、数据流说明、首次使用教程及缺陷修复余量 | 1–3 人日 |

总工程量约 8–15 人日；稳定候选版排期预留 10–15 个工作日。K50U 测试版只覆盖首台设备的首次配对、重连和采集闭环，不等于全机型兼容。

## 技术边界

1. Android 11+ 系统无线调试提供配对入口；仍需用户手动启用并确认授权。内置客户端不代表零配置，也不能保证所有 ROM 均允许运行。重启或网络变化后可能需要用户重新开启无线调试。
2. 区分 `_adb-tls-pairing._tcp` 配对服务与 `_adb-tls-connect._tcp` 连接服务。端口动态变化；mDNS 不可用时提供受限的本机地址/端口输入，不能扫描或控制局域网其它设备。
3. 优先由 Android Keystore 保护主机身份。若 TLS 库不能使用非导出私钥，POC 阶段就必须报告并评估替代设计；不得静默把私钥写入明文配置。配对码、会话密钥和私钥不记录到日志。
4. ADB 只负责授权后的固定采集启动/清理命令，不开放通用 shell 功能，不执行 `adb tcpip 5555`。优先采用短生命周期 ADB 连接，采集通过独立手机会话运行并用私有鉴权通道控制。
5. App 的采集后端可选择 Shizuku 或内置 ADB；失败时明确提示，不私自改变授权方式。采集就绪后才允许用户开启现有收费转写/回答，RAG 的两秒上限不变。
6. 所有连接、发现、配对、命令与资源回收必须有超时、取消和会话代次保护。断开、退出和异常后无残留收音进程，也不把无限重试表现为“正在连接”。

## 排期决策

- T+2 工作日前完成 POC 评审。任何核心项不通过，保留现有 Shizuku 路径，先报告失败证据和新估算。
- 本轮已获准直接实现 K50U 测试版；多机验证与正式发布需独立验收。
- 最终验收必须实际拔掉电脑，从未运行的状态在手机上启动，接收真实会议对端音频，并完成停止、重启和授权撤销测试；编译通过或静音帧增长不能替代这项验收。

参考：[Android 官方无线调试](https://developer.android.com/tools/adb#wireless-android11-command-line)、[Android Keystore](https://developer.android.com/privacy-and-security/keystore)、[LibADB Android](https://github.com/MuntashirAkon/libadb-android)、[Shizuku 启动说明](https://shizuku.rikka.app/guide/setup/)。
