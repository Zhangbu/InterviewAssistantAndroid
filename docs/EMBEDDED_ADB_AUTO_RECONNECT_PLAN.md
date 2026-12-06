# 自动发现与已配对重连：执行计划（2026-12-04）

## 升级重连回归调查（2026-12-06）

### 证据与定位

- beta.13 / Android 14 的受控重放记录在外部调用方的 `adb-upgrade-independent-repro.json`。无线调试开启；缓存 TCP 失败后 NSD 公告两个本机端口，一个拒绝、另一个 TLS 成功。配对身份有效，候选回退成功；这不是“始终只尝试首个候选”的证据，也不能证明所有升级会话均自动恢复。
- `EmbeddedAdbRuntime` 与 TLS manager 都是进程内状态；进程重启必然丢失 manager/socket，配对身份和缓存端口则在 app 私有持久存储中。因而 UI 原先仅显示已配对未连接是进程重启的真实状态，并非系统开关状态的可靠指示。以前用户开始收音时确实触发重连，但连接检查仅在 UI 的前置步骤；TLS 断开若发生在检查成功与 `PlaybackCaptureService` 打开 shell stream 之间，服务直接失败，不再恢复。
- `AdbMdns.onServiceLost` 原来只对“最后解析的服务”发通知，连接候选队列不处理失效公告；已排队的旧地址可以被尝试。发现流程中超过 deadline 才返回的连接也没有二次检查截止时间。
- 现有普通连接/重试在本次证据里成功，故不将其宣称为升级恢复回归已通过。修复验证来自 JVM host-side transport/queue 单测；没有执行手机覆盖安装或 Android 系统切换。

### 代码行为与安全边界

- 用户明确点击连接或开始会议收音才进行有界 TLS 重建；不在应用启动时连接、不自动开始收音。连接/发现共用 8 秒截止时间，候选仅接受当前本机地址，TLS/身份验证不降级。取消会使旧 generation 失效，用户断开仍取消连接并拆除 transport。
- 配对证书和封装私钥不作改动；连接缓存只在当前认证 TLS 成功发布后更新。NSD service-lost 移除对应排队解析/连接端点，旧解析回调不可重新激活已移除服务；地址有多个公告 alias 时，须全部消失才撤销端点。
- Android 未提供的无线调试授权/系统监听不能由应用绕过。若用户关闭系统无线调试或 Wi-Fi 无法发现服务，显示有限失败和系统设置提示；保持现有配对身份。

### 本地回归与真机验收

- Host-side tests cover cache failure followed by two candidates (first fails, second succeeds), duplicate endpoint aliases/removal, active and queued NSD service loss, elapsed total deadline, bounded candidate count, cancellation/late generation, and no stale publication. Existing queue tests cover serialized resolve, duplicate service, retries and stop callbacks. Re-run `gradlew.bat --offline :app:testDebugUnitTest`.
- Muse: build the beta.13-derived fix commit as the next monotonic candidate, retaining the current beta.13 signing identity and application id. Before install, the caller verifies candidate versionCode > installed beta.13 and signing-certificate match; install only with `adb install -r` (never uninstall/clear). Record a non-exporting before/after check of package version and presence of the paired-identity files/preferences; do not read their contents or keys.
- K50U acceptance: with wireless debugging still on and existing pairing retained, force-stop/launch the updated app (do not toggle system settings), leave connect-port blank, and tap start meeting capture. Verify bounded cache/NSD TLS reconnection, then stop capture. Repeat once after process restart. Do not start transcription, OCR, ASR or LLM. Also manually cancel a pending connect and tap Disconnect; ensure no later callback changes UI to connected. Any system authorization prompt is handled by the user. Current handset acceptance remains pending.

范围：修复 K50U 空白连接端口的 DISCOVERY/IOException，减少重复手填。继续复用现有 TLS、配对、采音链路。用户已授权自动开发、测试和覆盖安装；不自动开启收费 ASR，不改原 PC 仓库，不提交/推送 Git。

1. 调查：为 NSD 生命周期添加有限的非敏感事件计数/错误码（启动、发现、解析、本机地址过滤、取消）。不输出服务名/IP/端口/配对码/私钥。先以实际设备证据确定卡点，不将过滤代码的猜测记为已修复。
2. 重连方案：在认证成功且操作仍有效时记住本机成功连接端口；用户未填端口时可有界尝试缓存，再 NSD。缓存失效或端口变动必须退回发现/清楚指引；只连接当前手机自己的地址，禁止扫描局域网或降级明文。忘记身份应清理关联缓存。显式端口保持优先，非法输入不得悄悄变自动。
3. NSD：根据诊断修复生命周期、解析并发/队列、取消后回调等实际问题；不要引入无证据的大改。系统配对确认仍由用户操作。
4. 离线测试：覆盖缓存真实成功/失败/过期/忘记/取消后不能写入，NSD 有效回调/取消，手动输入；仅必要测试。跑 testDebugUnitTest assembleDebug lintDebug，构建到 temp，仓库源码与构建副本一致。
5. 真机：不手填端口从新进程启动连接与 capture-only，停止和强停清理；空白端口自动路径需要真实成功，不能把预填手动端口当成功。无线调试重启/端口变化时复测缓存失效回退；涉及重配由用户确认。保留原用户四类设置，禁止付费 API。
6. 交付：覆盖安装、更新验收文档与进度，准确区分自动发现首次连接和缓存重连；新包不得损失已通过的无 USB 采音功能。

## 新增真机证据 16:01

Root 在已安装 final107 上强停助手后重启，确认连接端口 EditText 为空，点击「连接 / 重试」：本机 TLS 已连接。当前 source 未加入缓存，故属于实际 NSD 自动发现成功。系统 servicediscovery 同一毫秒两次 RESOLVE_SERVICE，随后 App 日志 AdbMdns stage=DISCOVERY event=RESOLVE_FAILED code=3。这说明 NSD 会间歇性可用，且存在并发解析竞争证据；不能再称恒定无法自动发现。应检查解析队列/串行与 bounded retry，保持 exact-own-address 校验和取消后失效。此证据未说明每次 code3 都阻断本机解析。

## 解析队列与后续证据

- final107 在重新连接 USB 后，三次新进程、空白连接端口均通过 NSD。112 测试版无缓存、空白连接端口也真实通过 NSD 并保存缓存；同一次运行中两次解析请求产生了一次 `FAILURE_ALREADY_ACTIVE`（3），另一个请求成功解析本机地址。此竞争不能解释所有早期无发现回调的失败。
- 队列版每次发现最多接收 32 个不同服务，串行解析；遇到 `FAILURE_ALREADY_ACTIVE` 时同一服务最多延迟重试两次，每次 250 ms。停止后丢弃队列并忽略旧回调，保留外层 8 秒时限及本机地址校验。队列版真机复测待 Root 确认。

## 16:10 端口切换真机证据

Root 在112版已验证 source=NSD event=CONNECTED 并写入缓存；强停重开空端口时 source=CACHE event=CONNECTED。随后在系统无线调试页关闭再打开，确认连接端口改变。空端口重连出现 source=CACHE FALLBACK stage=TCP error=ConnectException，随后FOUND四次、RESOLVE_FAILED code3三次、RESOLVED_LOCAL、CANDIDATE_ACCEPTED，但尚未更新为新端口缓存/未见CONNECTED。需确认解析是否返回已失效的本机旧服务：不能只接受第一个local解析结果就停止NSD并假设可连；如首次候选连接失败，应在整体截止时间内尝试其它本机候选（去重、排除失败端口、取消后关闭），不扫描其它主机。此项等待最新队列版复测，未将结果泛化为已修复。
