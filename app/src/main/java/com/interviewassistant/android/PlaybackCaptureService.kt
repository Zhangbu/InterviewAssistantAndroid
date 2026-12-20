package com.interviewassistant.android

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import java.net.Socket
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ResultReceiver
import android.os.SystemClock
import android.content.ComponentName
import android.os.IBinder
import android.os.Parcel
import rikka.shizuku.Shizuku
import io.github.muntashirakon.adb.AdbStream
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean
import java.util.UUID

data class CaptureState(
    val running: Boolean = false,
    val message: String = "尚未开始采集",
    val level: Int = 0,
    val peak: Int = 0,
    val frames: Long = 0,
    val source: String = "MEDIA",
    val signalDetected: Boolean = false,
) {
    internal fun hasFramesFrom(expectedSource: String): Boolean =
        running && frames > 0 && source == expectedSource

    internal fun hasAudibleSignalFrom(expectedSource: String): Boolean =
        hasFramesFrom(expectedSource) && signalDetected

    internal fun assistAudioBlocker(expectedSource: String): String? = when {
        !hasFramesFrom(expectedSource) && expectedSource == "BRIDGE" -> "手机会议收音尚未连接。请检查 Shizuku 权限并显式重试。"
        !hasFramesFrom(expectedSource) && expectedSource == "EMBEDDED_ADB" -> "手机会议收音尚未连接。请检查无线调试连接后显式重试。"
        !hasFramesFrom(expectedSource) -> "普通媒体收音尚未收到 PCM 帧。请重新授权并开始采集。"
        else -> null
    }

    internal fun assistAudioStatus(expectedSource: String): String = when {
        expectedSource == "BRIDGE" && hasAudibleSignalFrom(expectedSource) -> "Shizuku 收音服务已连接，检测到播放声音"
        expectedSource == "EMBEDDED_ADB" && hasAudibleSignalFrom(expectedSource) -> "无线 ADB 收音服务已连接，检测到播放声音"
        expectedSource == "BRIDGE" && hasFramesFrom(expectedSource) -> "Shizuku 已传来 PCM 帧，尚未检测到播放声音"
        expectedSource == "EMBEDDED_ADB" && hasFramesFrom(expectedSource) -> "无线 ADB 已传来 PCM 帧，尚未检测到播放声音"
        expectedSource == "BRIDGE" && running && source == "MEDIA" -> "正在采集普通媒体音频；手机会议收音服务未连接"
        expectedSource == "EMBEDDED_ADB" && running && source == "MEDIA" -> "正在采集普通媒体音频；手机会议收音服务未连接"
        expectedSource == "BRIDGE" && running -> message
        expectedSource == "BRIDGE" -> "等待 Shizuku 手机收音服务"
        hasFramesFrom(expectedSource) && !signalDetected -> "正在采集普通媒体音频，尚未检测到播放声音"
        hasFramesFrom(expectedSource) -> "普通媒体收音中，已检测到播放声音"
        else -> "等待普通媒体收音"
    }
}

class PlaybackCaptureService : Service() {
    private var projection: MediaProjection? = null
    private var recorder: AudioRecord? = null
    @Volatile private var bridge: Socket? = null
    private var reader: Thread? = null
    private var recording = AtomicBoolean(false)
    private var ownsCapture = false
    private var transcriptionStarts = 0
    private var transcription: RealtimeAsrSession? = null
    @Volatile private var deepSeekTranscription: DeepSeekTranscription? = null
    @Volatile private var offlineAsrTranscription: OfflineAsrTranscription? = null
    @Volatile private var activeSpeechProviderId: String = DEEPSEEK_ASR_ID
    @Volatile private var collaboration: SpeechCollaborationCoordinator? = null
    @Volatile private var reviewSegmenter: SpeechSegmenter? = null
    @Volatile private var reviewCredentials: Credentials? = null
    @Volatile private var assistStopGeneration = 0L
    private val reviewSegmentCounter = java.util.concurrent.atomic.AtomicLong(0)
    private val reviewHandler = Handler(Looper.getMainLooper())
    private val liveDiagnostics: LiveDiagnosticsRecorder?
        get() = (applicationContext as? InterviewApplication)?.liveDiagnostics
    private val asrMetrics: AsrProviderMetricsTracker?
        get() = (applicationContext as? InterviewApplication)?.asrMetricsTracker
    private var userServiceBinder: IBinder? = null
    private var userServiceArgs: Shizuku.UserServiceArgs? = null
    private var userServiceBound = false
    private var phoneCaptureSession: String? = null
    @Volatile private var embeddedAdbStream: AdbStream? = null
    private val phoneStartupHandler = Handler(Looper.getMainLooper())
    private var phoneStartupTimeout: Runnable? = null
    private var assistStartup: PendingAssistStartup? = null
    private var lastAssistActivationAtEpochMs: Long = 0L

    private class PendingAssistStartup(val reply: ResultReceiver, val source: String?) {
        lateinit var timeout: Runnable
    }

    private fun markAssistActivation() {
        lastAssistActivationAtEpochMs = System.currentTimeMillis()
    }

    private val userServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            userServiceBinder = service
            val session = phoneCaptureSession
            if (session == null || !ownsCapture) {
                runCatching { service.destroyCaptureUserService() }
                return
            }
            runCatching { startPhoneBridgeReader(service, session) }
                .onFailure { stopCapture("手机会议音频启动失败，请检查 Shizuku 授权后重试", "shizuku_start_failed") }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            userServiceBinder = null
            if (ownsCapture && captureState.value.source == "BRIDGE") stopCapture("Shizuku shell 服务已断开，请重新启动 Shizuku 后重试", "shizuku_disconnected")
        }
    }

    private val shizukuBinderDeadListener = Shizuku.OnBinderDeadListener {
        mainExecutor.execute {
            if (ownsCapture && userServiceArgs != null) stopCapture("Shizuku 已停止，请在手机上重新启动后重试", "shizuku_died")
        }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            if (ownsCapture) stopCapture("系统已停止采集", "projection_revoked")
        }
    }

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        Shizuku.addBinderDeadListener(shizukuBinderDeadListener)
    }

    override fun dump(fd: java.io.FileDescriptor, writer: java.io.PrintWriter, args: Array<out String>) {
        val diagnostic = assistDiagnostic
        val transcript = TranscriptStore.state.value
        writer.println("assist attempted=${diagnostic.attempted} source=${diagnostic.source} blocked=${diagnostic.blocked} " +
            "startCallback=${diagnostic.callback} transcriptActive=${transcript.active} " +
            "pipelineStage=${transcript.stage.name} finalizedCount=${transcript.finalizedCount} " +
            "partialPresent=${transcript.partial.isNotBlank()} transcriptionStarts=$transcriptionStarts")
        val capture = captureState.value
        val stage = if (!capture.running) "STOPPED" else if (capture.frames == 0L) "STARTING" else "PCM"
        writer.println("capture running=${capture.running} source=${capture.source} backend=${capture.source} stage=$stage frames=${capture.frames} peak=${capture.peak}")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopCapture("已停止采集", "user_stop")
            ACTION_STOP_ASSIST -> stopAssistSession(intent)
            ACTION_BRIDGE -> if (!ownsCapture) startBridge()
            ACTION_PHONE_BRIDGE -> if (!ownsCapture) startPhoneBridge()
            ACTION_EMBEDDED_ADB_BRIDGE -> if (!ownsCapture) startEmbeddedAdbBridge()
            ACTION_CAPTURE -> if (!ownsCapture) startCapture(intent)
            ACTION_TRANSCRIBE -> {
                @Suppress("DEPRECATION")
                val reply = intent.getParcelableExtra<ResultReceiver>(EXTRA_START_REPLY)
                requestTranscription(intent.getStringExtra(EXTRA_LANGUAGE) ?: "zh-CN",
                    intent.getStringExtra(EXTRA_SOURCE), reply)
                if (!ownsCapture) stopSelf(startId)
            }
            ACTION_PAUSE_TRANSCRIPTION -> {
                val reason = when (intent.getStringExtra(EXTRA_PAUSE_REASON)) {
                    "overlay_pause" -> "overlay_pause"
                    "answer_cancelled" -> "answer_cancelled"
                    else -> "user_pause"
                }
                android.util.Log.i("InterviewLifecycle", "transcription_pause reason=$reason")
                cancelAssistStartup("转写已暂停")
                interviewSession.setAutoAssist(false)
                stopTranscription("转写已暂停")
                if (!ownsCapture) stopSelf(startId)
            }
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startBridge() {
        markAssistActivation()
        ownsCapture = true
        val alive = AtomicBoolean(true)
        recording = alive
        startForeground(NOTIFICATION_ID, notification(R.string.runtime_capture_notif_shizuku), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        captureState.value = CaptureState(true, "正在连接手机收音服务", source = "BRIDGE")
        reader = Thread({
            try {
                val socket = Socket()
                bridge = socket
                socket.connect(java.net.InetSocketAddress("127.0.0.1", 18764), 5000)
                val input = java.io.DataInputStream(socket.inputStream.buffered(32768))
                val samples = ShortArray(CHUNK_SAMPLES)
                var frames = 0L
                var peak = 0
                while (alive.get()) {
                    for (i in samples.indices) {
                        var sum = 0
                        // scrcpy raw PCM is 48 kHz stereo, little endian.
                        // Average six samples into each 16 kHz mono sample.
                        repeat(6) {
                            val low = input.readUnsignedByte()
                            val high = input.readByte().toInt()
                            sum += (high shl 8) or low
                        }
                        samples[i] = (sum / 6).toShort()
                    }
                    frames += samples.size
                    val level = peakPercent(samples, samples.size)
                    peak = maxOf(peak, level)
                    sendToSelectedAsr(samples, samples.size)
                    val snapshot = CaptureState(true, "手机收音服务已连接", level, peak, frames,
                        source = "BRIDGE", signalDetected = level >= MIN_SIGNAL_PERCENT)
                    mainExecutor.execute {
                        if (recording === alive && alive.get()) captureState.value = snapshot
                    }
                }
            } catch (_: Exception) {
                mainExecutor.execute {
                    if (recording === alive && alive.get()) stopCapture("桥接已断开，请重新启动会议桥接")
                }
            }
        }, "InterviewAudioBridge").apply { start() }
    }

    private fun startPhoneBridge() {
        if (!Shizuku.pingBinder()) {
            stopCapture("Shizuku 未运行。请在手机打开 Shizuku，完成启动后重试。")
            return
        }
        if (runCatching { Shizuku.checkSelfPermission() }.getOrDefault(PackageManager.PERMISSION_DENIED)
            != PackageManager.PERMISSION_GRANTED
        ) {
            stopCapture("尚未授予 Shizuku shell 权限。请返回助手点「授予 Shizuku 权限」后重试。")
            return
        }

        markAssistActivation()
        ownsCapture = true
        recording = AtomicBoolean(true)
        phoneCaptureSession = UUID.randomUUID().toString().replace("-", "")
        val startupSession = checkNotNull(phoneCaptureSession)
        phoneStartupTimeout = Runnable {
            if (ownsCapture && phoneCaptureSession == startupSession && captureState.value.frames == 0L) {
                stopCapture("手机会议音频启动超时。请检查 Shizuku 是否仍在运行，然后重试。")
            }
        }.also { phoneStartupHandler.postDelayed(it, PHONE_CAPTURE_STARTUP_TIMEOUT_MS) }
        startForeground(NOTIFICATION_ID, notification(R.string.runtime_capture_notif_shizuku), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        captureState.value = CaptureState(true, "正在启动手机收音服务", source = "BRIDGE")
        val args = Shizuku.UserServiceArgs(ComponentName(packageName, MeetingCaptureUserService::class.java.name))
            .tag("InterviewAssistantMeetingCapture")
            .version(1)
            .daemon(false)
            .processNameSuffix("capture")
        userServiceArgs = args
        try {
            userServiceBound = true
            Shizuku.bindUserService(args, userServiceConnection)
        } catch (_: Exception) {
            userServiceBound = false
            stopCapture("无法连接 Shizuku shell 服务。请确认 Shizuku 已启动并授予权限，然后重试。")
        }
    }

    private fun startEmbeddedAdbBridge() {
        val adb = EmbeddedAdbRuntime.session(this)
        startForeground(
            NOTIFICATION_ID,
            notification(R.string.runtime_capture_notif_adb),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
        captureState.value = CaptureState(true, "正在通过内置无线 ADB 启动手机收音", source = "EMBEDDED_ADB")
        if (!adb.isConnected()) {
            stopCapture("内置无线 ADB 尚未连接。请在应用中完成本机 TLS 连接后重试。")
            return
        }

        markAssistActivation()
        ownsCapture = true
        val alive = AtomicBoolean(true)
        recording = alive
        val session = UUID.randomUUID().toString().replace("-", "")
        phoneCaptureSession = session
        phoneStartupTimeout = Runnable {
            if (ownsCapture && phoneCaptureSession == session && captureState.value.frames == 0L) {
                stopCapture("内置无线 ADB 采集启动超时。请检查无线调试状态后重试。")
            }
        }.also { phoneStartupHandler.postDelayed(it, PHONE_CAPTURE_STARTUP_TIMEOUT_MS) }

        reader = Thread({
            try {
                val secret = UUID.randomUUID().toString().replace("-", "")
                val stream = adb.openCaptureStream(applicationInfo.sourceDir, session)
                if (!alive.get()) {
                    stream.close()
                    return@Thread
                }
                embeddedAdbStream = stream
                stream.openOutputStream().apply {
                    write("$secret\n".toByteArray(Charsets.US_ASCII))
                    flush()
                }
                val port = EmbeddedCaptureProtocol.readyPort(EmbeddedCaptureProtocol.readLine(stream.openInputStream(), 48))
                Socket().use { socket ->
                    bridge = socket
                    check(alive.get())
                    socket.soTimeout = 8_000
                    socket.connect(java.net.InetSocketAddress("127.0.0.1", port), 3_000)
                    socket.getOutputStream().write("$secret\n".toByteArray(Charsets.US_ASCII))
                    val controlThread = Thread({
                        try { stream.openInputStream().read() } catch (_: Exception) { } finally {
                            runCatching { socket.close() }
                        }
                    }, "InterviewEmbeddedAdbControl").apply { isDaemon = true; start() }
                    try {
                        readBridge(socket.getInputStream().buffered(32768), alive, "EMBEDDED_ADB")
                    } finally {
                        controlThread.interrupt()
                    }
                }
            } catch (_: Exception) {
                mainExecutor.execute {
                    if (recording === alive && alive.get()) {
                        stopCapture("内置无线 ADB 采集启动失败或连接已断开。请重连后重试。", "embedded_adb_disconnected")
                    }
                }
            }
        }, "InterviewEmbeddedAdbCapture").apply { start() }
    }

    private fun startPhoneBridgeReader(service: IBinder, session: String) {
        val port = service.transactInt(MeetingCaptureUserService.TRANSACTION_START) {
            writeString(applicationInfo.sourceDir)
            writeString(session)
        }
        check(port in 1..65535) { "Shizuku returned an invalid audio port" }
        val alive = recording
        reader = Thread({
            try {
                val socket = Socket()
                bridge = socket
                socket.connect(java.net.InetSocketAddress("127.0.0.1", port), 5000)
                socket.getOutputStream().write("$session\n".toByteArray(Charsets.US_ASCII))
                socket.getOutputStream().flush()
                readBridge(socket.getInputStream().buffered(32768), alive, "BRIDGE")
            } catch (error: Exception) {
                mainExecutor.execute {
                    if (recording === alive && alive.get()) {
                        stopCapture("手机会议音频连接失败。请检查 Shizuku 状态并重试。")
                    }
                }
            }
        }, "InterviewPhoneAudioBridge").apply { start() }
    }

    private fun IBinder.transactInt(code: Int, writeRequest: Parcel.() -> Unit): Int {
        val request = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            request.writeInterfaceToken("com.interviewassistant.android.MeetingCaptureUserService")
            request.writeRequest()
            check(transact(code, request, reply, 0)) { "Shizuku service rejected capture request" }
            reply.readException()
            return reply.readInt()
        } finally {
            request.recycle()
            reply.recycle()
        }
    }

    private fun IBinder.destroyCaptureUserService() {
        val request = Parcel.obtain()
        try {
            request.writeInterfaceToken("com.interviewassistant.android.MeetingCaptureUserService")
            check(transact(MeetingCaptureUserService.DESTROY_TRANSACTION, request, null, IBinder.FLAG_ONEWAY)) {
                "Shizuku service rejected destroy request"
            }
        } finally {
            request.recycle()
        }
    }

    private fun readBridge(input: java.io.InputStream, alive: AtomicBoolean, source: String) {
        val data = java.io.DataInputStream(input)
        val samples = ShortArray(CHUNK_SAMPLES)
        var frames = 0L
        var peak = 0
        while (alive.get()) {
            for (i in samples.indices) {
                var sum = 0
                repeat(6) {
                            val low = data.readUnsignedByte()
                            val high = data.readByte().toInt()
                    sum += (high shl 8) or low
                }
                samples[i] = (sum / 6).toShort()
            }
            frames += samples.size
            if (!alive.get()) return
            val level = peakPercent(samples, samples.size)
            peak = maxOf(peak, level)
            sendToSelectedAsr(samples, samples.size)
            val message = if (source == "EMBEDDED_ADB") "内置无线 ADB 收音服务已连接" else "Shizuku 收音服务已连接"
            val snapshot = CaptureState(true, message, level, peak, frames, source = source,
                signalDetected = level >= MIN_SIGNAL_PERCENT)
            mainExecutor.execute {
                if (recording === alive && alive.get()) {
                    phoneStartupTimeout?.let(phoneStartupHandler::removeCallbacks)
                    phoneStartupTimeout = null
                    captureState.value = snapshot
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startCapture(intent: Intent) {
        @Suppress("DEPRECATION")
        val result = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(EXTRA_RESULT, Intent::class.java)
        } else {
            intent.getParcelableExtra(EXTRA_RESULT)
        }
        if (result == null || checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            stopCapture("缺少音频采集授权")
            return
        }
        markAssistActivation()
        ownsCapture = true
        try {
            startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            val manager = getSystemService(MediaProjectionManager::class.java)
            val activeProjection = checkNotNull(manager.getMediaProjection(intent.getIntExtra(EXTRA_RESULT_CODE, 0), result))
            projection = activeProjection
            activeProjection.registerCallback(projectionCallback, Handler(Looper.getMainLooper()))

            val playback = AudioPlaybackCaptureConfiguration.Builder(activeProjection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .build()
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build()
            val minimumBytes = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            check(minimumBytes > 0)
            val audio = AudioRecord.Builder()
                .setAudioPlaybackCaptureConfig(playback)
                .setAudioFormat(format)
                .setBufferSizeInBytes(maxOf(minimumBytes * 2, CHUNK_SAMPLES * Short.SIZE_BYTES * 2))
                .build()
            recorder = audio
            check(audio.state == AudioRecord.STATE_INITIALIZED)
            audio.startRecording()
            check(audio.recordingState == AudioRecord.RECORDSTATE_RECORDING)

            val alive = AtomicBoolean(true)
            recording = alive
            captureState.value = CaptureState(running = true, message = "正在采集系统播放音频", source = "MEDIA")
            reader = Thread({ readAudio(audio, alive) }, "InterviewPlaybackCapture").apply { start() }
        } catch (_: Exception) {
            stopCapture("无法启动播放采集。请重新授权并重试。")
        }
    }

    private fun readAudio(audio: AudioRecord, alive: AtomicBoolean) {
        val samples = ShortArray(CHUNK_SAMPLES)
        var frames = 0L
        var peak = 0
        var recentPeak = 0
        var lastUpdate = 0L
        while (alive.get()) {
            val read = audio.read(samples, 0, samples.size, AudioRecord.READ_BLOCKING)
            if (!alive.get()) return
            if (read <= 0) {
                if (read < 0) mainExecutor.execute {
                    if (recording === alive && alive.get()) stopCapture("音频读取中断。请重新开始采集。")
                }
                if (read < 0) return
                continue
            }
            frames += read
            recentPeak = maxOf(recentPeak, peakPercent(samples, read))
            peak = maxOf(peak, recentPeak)
            sendToSelectedAsr(samples, read)
            val now = SystemClock.elapsedRealtime()
            if (now - lastUpdate >= 150) {
                val snapshot = CaptureState(true, "正在采集系统播放音频", recentPeak, peak, frames,
                    source = "MEDIA", signalDetected = recentPeak >= MIN_SIGNAL_PERCENT)
                mainExecutor.execute {
                    if (recording === alive && alive.get()) captureState.value = snapshot
                }
                recentPeak = 0
                lastUpdate = now
            }
        }
    }

    @Volatile private var activeTranscription: RealtimeAsrSession? = null

    private fun sendToSelectedAsr(samples: ShortArray, count: Int) {
        // LIVE-11: same PCM stream, non-blocking bounded queue; never opens another microphone.
        runCatching { liveDiagnostics?.offerPcm(samples, count, captureState.value.source.ifBlank { "MEDIA" }) }
        when (activeSpeechProviderId) {
            LOCAL_ASR_ID -> offlineAsrTranscription?.sendAudio(samples, count)
            DOUBAO_ASR_ID, QWEN_ASR_ID, FUN_ASR_ID, TENCENT_ASR_ID -> activeTranscription?.sendAudio(samples, count)
            DEEPSEEK_ASR_ID -> deepSeekTranscription?.sendAudio(samples, count)
        }
        // LIVE-13 hybrid/dual: same segment PCM feeds the bounded online reviewer.
        runCatching { reviewSegmenter?.accept(samples, count) }
    }

    private fun requestTranscription(language: String, source: String?, reply: ResultReceiver?) {
        markAssistActivation()
        cancelAssistStartup("转写启动已被替换")
        if (reply == null) {
            startTranscription(language, source) {}
            return
        }
        val pending = PendingAssistStartup(reply, source)
        pending.timeout = Runnable {
            if (assistStartup === pending) {
                android.util.Log.i("InterviewLifecycle", "transcription_start reason=timeout")
                stopTranscription("转写启动超时")
                finishAssistStartup(pending, "启动转写超时，请检查网络和服务配置后重试")
            }
        }
        assistStartup = pending
        phoneStartupHandler.postDelayed(pending.timeout, 15_000)
        startTranscription(language, source) { error ->
            mainExecutor.execute {
                if (assistStartup === pending) finishAssistStartup(pending, error)
            }
        }
    }

    private fun finishAssistStartup(pending: PendingAssistStartup, error: String?) {
        val startupError = error ?: when {
            !ownsCapture || pending.source == null || !captureState.value.hasFramesFrom(pending.source) ||
                !TranscriptStore.state.value.active ->
                "收音或转写已经结束，请重新开始辅助"
            else -> {
                interviewSession.setAutoAssist(true)
                if (interviewSession.state.value.autoAssist) null else "自动辅助未能开启，请检查模型与凭证配置"
            }
        }
        if (error == null && startupError != null) stopTranscription(startupError)
        cancelAssistStartup(startupError)
    }

    private fun cancelAssistStartup(error: String?) {
        val pending = assistStartup ?: return
        assistStartup = null
        phoneStartupHandler.removeCallbacks(pending.timeout)
        recordAssistStart(pending.source ?: "none", "none", if (error == null) "ack:0" else "ack:1")
        pending.reply.send(if (error == null) 0 else 1, Bundle().apply { putString(EXTRA_ERROR, error) })
    }

    private fun startTranscription(language: String, source: String?, complete: (String?) -> Unit) {
        fun reject(message: String) {
            stopTranscription(message)
            complete(message)
        }
        if (source == null || !ownsCapture || !recording.get() || !captureState.value.hasFramesFrom(source)) {
            return reject("所选音频来源未就绪，请重新连接后再开始辅助")
        }
        val secrets = runCatching { CredentialStore(this).load() }.getOrElse {
            return reject("无法读取凭证，请在服务设置中重新配置")
        }
        asrConfigurationError(secrets)?.let { return reject(it) }
        TranscriptStore.invalidate()
        releaseAsr()
        transcriptionStarts++
        val routeMode = selectedSpeechRouteMode(secrets)
        var primaryProvider = selectedSpeechProvider(secrets)
        if ((routeMode == SpeechRouteMode.SMART_HYBRID || routeMode == SpeechRouteMode.DUAL_COMPARE) &&
            primaryProvider == LOCAL_ASR_ID) {
            val modelStore = OfflineAsrModelStore.get(this)
            val localModel = runCatching { modelStore.resolveActiveModel() }.getOrNull()
            if (localModel == null) {
                if (onlineAsrConfigurationError(secrets) != null) {
                    return reject("本地离线模型不可用，且在线语音转写未配置；请配置模型或在线转写后重试")
                }
                primaryProvider = onlineSpeechProviderId(secrets)
                SpeechRouteRuntime.reset(routeMode, "本地离线模型不可用，已回退在线")
            }
        }
        if (routeMode == SpeechRouteMode.LOCAL_ONLY || routeMode == SpeechRouteMode.ONLINE_ONLY) {
            SpeechRouteRuntime.reset(routeMode)
        }
        activeSpeechProviderId = primaryProvider
        asrMetrics?.switchProvider(activeSpeechProviderId)
        liveDiagnostics?.record(LiveDiagnosticEventKind.PROVIDER_CHANGED, source = activeSpeechProviderId, outcome = routeMode.wire)
        val voiceprint = (applicationContext as InterviewApplication).voiceprintController
        when (activeSpeechProviderId) {
            DOUBAO_ASR_ID -> {
                if ((routeMode == SpeechRouteMode.SMART_HYBRID || routeMode == SpeechRouteMode.DUAL_COMPARE)) {
                    setupCollaboration(secrets, routeMode, language, localPrimary = false)
                }
                val session = DoubaoSession(secrets, language, complete, metricsTracker = asrMetrics) {
                    samples -> voiceprint.classifySamples(samples).identity
                }
                transcription = session
                activeTranscription = session
                session.connect()
            }
            QWEN_ASR_ID -> {
                if ((routeMode == SpeechRouteMode.SMART_HYBRID || routeMode == SpeechRouteMode.DUAL_COMPARE)) {
                    setupCollaboration(secrets, routeMode, language, localPrimary = false)
                }
                val session = QwenRealtimeAsrSession(secrets, language, complete, metricsTracker = asrMetrics)
                transcription = session
                activeTranscription = session
                session.connect()
            }
            FUN_ASR_ID -> {
                if ((routeMode == SpeechRouteMode.SMART_HYBRID || routeMode == SpeechRouteMode.DUAL_COMPARE)) {
                    setupCollaboration(secrets, routeMode, language, localPrimary = false)
                }
                val session = FunAsrRealtimeSession(secrets, language, complete, metricsTracker = asrMetrics)
                transcription = session
                activeTranscription = session
                session.connect()
            }
            TENCENT_ASR_ID -> {
                if ((routeMode == SpeechRouteMode.SMART_HYBRID || routeMode == SpeechRouteMode.DUAL_COMPARE)) {
                    setupCollaboration(secrets, routeMode, language, localPrimary = false)
                }
                val session = TencentRealtimeAsrSession(secrets, language, complete, metricsTracker = asrMetrics)
                transcription = session
                activeTranscription = session
                session.connect()
            }
            DEEPSEEK_ASR_ID -> {
                if ((routeMode == SpeechRouteMode.SMART_HYBRID || routeMode == SpeechRouteMode.DUAL_COMPARE)) {
                    setupCollaboration(secrets, routeMode, language, localPrimary = false)
                }
                deepSeekTranscription = DeepSeekTranscription(secrets) { pcm ->
                    voiceprint.classifySegment(pcm).identity
                }
                complete(null)
            }
            LOCAL_ASR_ID -> {
                if (routeMode == SpeechRouteMode.SMART_HYBRID || routeMode == SpeechRouteMode.DUAL_COMPARE) {
                    setupCollaboration(secrets, routeMode, language, localPrimary = true)
                }
                val modelStore = OfflineAsrModelStore.get(this)
                val resolvedModel = runCatching { modelStore.resolveActiveModel() }
                    .getOrElse { return reject("请先在服务设置中导入并验证 SenseVoice 离线模型") }
                offlineAsrTranscription = OfflineAsrTranscription(
                    resolvedModel = resolvedModel,
                    language = secrets.offlineAsrLanguage,
                    fallbackToInt8 = modelStore::fallbackToInt8AfterFailure,
                    classifySpeaker = { pcm -> voiceprint.classifySegment(pcm).identity },
                )
                complete(null)
            }
            else -> return reject("不支持的语音转写服务")
        }
    }

    private fun setupCollaboration(secrets: Credentials, mode: SpeechRouteMode, language: String, localPrimary: Boolean) {
        reviewCredentials = secrets
        val diagnostics = liveDiagnostics
        val coordinator = SpeechCollaborationCoordinator(
            mode = mode,
            language = language,
            engine = OnlineAsrReviewEngine(),
            diagnostics = { kind, binding, elapsed, outcome, errorClass, localText, onlineText ->
                diagnostics?.record(kind, source = mode.wire, questionId = binding?.questionId,
                    segmentId = binding?.segmentId, revision = binding?.revision,
                    elapsedMs = elapsed, outcome = outcome, errorClass = errorClass,
                    rawText = localText, correctedText = onlineText)
            },
        )
        collaboration = coordinator
        if (!localPrimary) {
            coordinator.setMode(mode, if (mode == SpeechRouteMode.SMART_HYBRID) "在线回退（本地模型不可用）" else "在线回退（本地模型不可用）")
            return
        }
        coordinator.setMode(mode, if (mode == SpeechRouteMode.SMART_HYBRID) "智能协同" else "双路对照")
        reviewSegmenter = SpeechSegmenter { segment ->
            if (segment.continuation) return@SpeechSegmenter
            val pcm = segment.pcm
            if (pcm.isEmpty()) return@SpeechSegmenter
            val segmentId = reviewSegmentCounter.incrementAndGet()
            val baseline = TranscriptStore.state.value.finalizedCount
            val questionId = baseline + 1
            val binding = SpeechBinding(questionId, segmentId, 1)
            // Register the new segment immediately so it supersedes any older same-question segment
            // before its delayed local/online review can return.
            coordinator.beginQuestion(questionId, 1, "", segmentId = segmentId)
            // Wait briefly for the local realtime decoder; only suspicious/blank fragments are reviewed.
            val stopGeneration = assistStopGeneration
            reviewHandler.postDelayed({
                if (stopGeneration != assistStopGeneration || collaboration !== coordinator || !ownsCapture) return@postDelayed
                val current = TranscriptStore.state.value
                val localText = if (current.finalizedCount > baseline) {
                    current.finalized.takeLast((current.finalizedCount - baseline).toInt().coerceAtLeast(1)).joinToString(" ")
                } else current.partial.trim()
                val creds = reviewCredentials ?: return@postDelayed
                coordinator.submitReview(binding, pcm, localText, creds) { decision ->
                    if (stopGeneration != assistStopGeneration || !ownsCapture) return@submitReview
                    val source = TranscriptEntrySource.fromSpeechProviderId(onlineSpeechProviderId(creds))
                    if (decision.selection == SpeechReviewSelection.ONLINE && decision.selectedText.isNotBlank()) {
                        if (localText.isBlank()) {
                            TranscriptStore.appendRescuedFinalized(decision.selectedText, source)
                        } else {
                            val applied = TranscriptStore.applyOnlineCorrection(binding.questionId, decision.selectedText)
                            if (applied) {
                                liveDiagnostics?.record(LiveDiagnosticEventKind.CORRECTION_APPLIED, source = "ONLINE_REVIEW",
                                    questionId = binding.questionId, segmentId = binding.segmentId,
                                    elapsedMs = decision.elapsedMs, outcome = decision.selection.name,
                                    chars = decision.selectedText.length)
                            } else {
                                // The local decoder may only have produced a partial: promote the corrected text once.
                                val appended = TranscriptStore.appendRescuedFinalizedWithRaw(
                                    correctedText = decision.selectedText,
                                    rawText = localText,
                                    source = source,
                                )
                                if (appended) {
                                    liveDiagnostics?.record(LiveDiagnosticEventKind.CORRECTION_APPLIED, source = "ONLINE_REVIEW",
                                        questionId = binding.questionId, segmentId = binding.segmentId,
                                        elapsedMs = decision.elapsedMs, outcome = decision.selection.name,
                                        chars = decision.selectedText.length)
                                }
                            }
                        }
                    }
                }
            }, 700L)
        }
    }

    private fun stopAssistSession(intent: Intent?) {
        val requestId = intent?.getLongExtra(EXTRA_STOP_REQUEST_ID, -1L) ?: -1L
        val sessionId = intent?.getStringExtra(EXTRA_STOP_SESSION_ID)
        val sessionEpoch = intent?.getLongExtra(EXTRA_STOP_SESSION_EPOCH, -1L) ?: -1L
        val requestedAt = intent?.getLongExtra(EXTRA_STOP_REQUESTED_AT_EPOCH_MS, -1L) ?: -1L
        @Suppress("DEPRECATION")
        val reply = intent?.getParcelableExtra<ResultReceiver>(EXTRA_STOP_REPLY)
        var failureMessage: String? = null
        try {
            if (requestedAt > 0L && lastAssistActivationAtEpochMs > requestedAt) {
                // A newer assist activation already started after this stop was requested. Never let
                // a delayed stop intent tear down the next session; reject it as stale.
                failureMessage = "停止请求已过期，已忽略，不会停止当前新场次"
            } else {
                assistStopGeneration++
                cancelAssistStartup("已停止辅助")
                interviewSession.setAutoAssist(false, keepNotice = true)
                stopTranscription("已停止辅助")
                if (ownsCapture) {
                    stopCapture("已停止辅助", "user_stop_assist")
                } else {
                    captureState.value = captureState.value.copy(running = false, level = 0)
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        } catch (error: Exception) {
            failureMessage = error.message?.takeIf(String::isNotBlank) ?: "停止辅助服务失败"
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            runCatching { stopSelf() }
        }
        if (reply != null) {
            val data = Bundle().apply {
                putLong(EXTRA_STOP_REQUEST_ID, requestId)
                putString(EXTRA_STOP_SESSION_ID, sessionId)
                putLong(EXTRA_STOP_SESSION_EPOCH, sessionEpoch)
                putLong(EXTRA_STOP_FINAL_SEQUENCE, TranscriptStore.latestTimelineSequence())
                failureMessage?.let { putString(EXTRA_ERROR, it) }
            }
            val resultCode = if (failureMessage == null) STOP_ASSIST_RESULT_CONFIRMED else STOP_ASSIST_RESULT_FAILED
            runCatching { reply.send(resultCode, data) }
        }
    }

    private fun stopTranscription(message: String) {
        TranscriptStore.status(message)
        releaseAsr()
    }

    private fun releaseAsr() {
        // Switching providers (Doubao / Qwen / Fun-ASR / Local) or stopping immediately closes the
        // previous realtime session; its stale callbacks are blocked by stop state and generation.
        reviewSegmenter = null
        collaboration?.cancelAll("asr_released")
        collaboration = null
        reviewCredentials = null
        val realtime = transcription
        val active = activeTranscription
        transcription = null
        activeTranscription = null
        deepSeekTranscription?.stop()
        deepSeekTranscription = null
        offlineAsrTranscription?.stop()
        offlineAsrTranscription = null
        if (realtime != null) realtime.stop()
        if (active != null && active !== realtime) active.stop()
        asrMetrics?.stop()
    }

    private fun stopCapture(message: String, reason: String = "capture_failed") {
        val last = captureState.value
        android.util.Log.i("InterviewLifecycle", "capture_stop reason=$reason source=${last.source} frames=${last.frames}")
        releaseCapture(message)
        captureState.value = last.copy(running = false, message = message, level = 0)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun releaseCapture(transcriptStatus: String) {
        if (!ownsCapture) return
        ownsCapture = false
        cancelAssistStartup(transcriptStatus)
        if (TranscriptStore.state.value.active) interviewSession.notice(transcriptStatus)
        interviewSession.setAutoAssist(false, keepNotice = true)
        stopTranscription(transcriptStatus)
        runCatching { liveDiagnostics?.requestStop("capture_released") }
        recording.set(false)
        phoneStartupTimeout?.let(phoneStartupHandler::removeCallbacks)
        phoneStartupTimeout = null
        runCatching { bridge?.close() }
        bridge = null
        val embedded = captureState.value.source == "EMBEDDED_ADB"
        val stream = embeddedAdbStream
        embeddedAdbStream = null
        if (embedded) {
            val connection = EmbeddedAdbRuntime.session(this).detachConnection()
            Thread({
                runCatching { connection?.close() }
                runCatching { stream?.close() }
            }, "InterviewEmbeddedAdbStop").start()
        }
        stopPhoneUserService()
        val active = recorder
        recorder = null
        runCatching { active?.stop() }
        val thread = reader
        reader = null
        thread?.join(500)
        active?.release()
        projection?.unregisterCallback(projectionCallback)
        projection?.stop()
        projection = null
    }

    private fun stopPhoneUserService() {
        val session = phoneCaptureSession
        val binder = userServiceBinder
        if (session != null && binder?.isBinderAlive == true) {
            runCatching { binder.destroyCaptureUserService() }
                .onFailure {
                    runCatching {
                        binder.transactInt(MeetingCaptureUserService.TRANSACTION_STOP) { writeString(session) }
                    }
                }
        }
        userServiceBinder = null
        phoneCaptureSession = null
        val args = userServiceArgs
        userServiceArgs = null
        if (userServiceBound && args != null) {
            userServiceBound = false
            runCatching { Shizuku.unbindUserService(args, userServiceConnection, true) }
        }
    }

    private fun notification(content: Int = R.string.runtime_capture_notif_media): Notification {
        val localized = AppLocale.wrap(applicationContext)
        val channel = NotificationChannel(CHANNEL, localized.getString(R.string.runtime_capture_notif_channel), NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        val pendingFlags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), pendingFlags)
        val stop = PendingIntent.getService(this, 1, Intent(this, PlaybackCaptureService::class.java).setAction(ACTION_STOP), pendingFlags)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(localized.getString(R.string.runtime_capture_notif_title))
            .setContentText(localized.getString(content))
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, localized.getString(R.string.runtime_capture_notif_stop), stop).build())
            .build()
    }

    override fun onDestroy() {
        cancelAssistStartup("采集服务已结束")
        if (ownsCapture) {
            android.util.Log.i("InterviewLifecycle", "capture_stop reason=service_destroyed source=${captureState.value.source}")
            releaseCapture("采集服务已结束")
            captureState.value = captureState.value.copy(running = false, message = "采集服务已结束", level = 0)
        }
        runCatching { liveDiagnostics?.requestStop("service_destroyed") }
        Shizuku.removeBinderDeadListener(shizukuBinderDeadListener)
        super.onDestroy()
    }

    companion object {
        private data class AssistDiagnostic(
            val attempted: Boolean = false, val source: String = "none", val blocked: String = "none",
            val callback: String = "none",
        )
        @Volatile private var assistDiagnostic = AssistDiagnostic()
        fun recordAssistStart(source: String, blocked: String, callback: String) {
            assistDiagnostic = AssistDiagnostic(true, source, blocked, callback)
        }
        const val ACTION_CAPTURE = "capture"
        const val ACTION_BRIDGE = "bridge"
        const val ACTION_PHONE_BRIDGE = "phone_bridge"
        const val ACTION_EMBEDDED_ADB_BRIDGE = "embedded_adb_phone_bridge"
        const val ACTION_STOP = "stop"
        const val ACTION_STOP_ASSIST = "stop_assist"
        const val ACTION_TRANSCRIBE = "transcribe"
        const val ACTION_PAUSE_TRANSCRIPTION = "pause_transcription"
        const val EXTRA_LANGUAGE = "language"
        const val EXTRA_SOURCE = "source"
        const val EXTRA_START_REPLY = "start_reply"
        const val EXTRA_STOP_REQUEST_ID = "stop_request_id"
        const val EXTRA_STOP_SESSION_ID = "stop_session_id"
        const val EXTRA_STOP_SESSION_EPOCH = "stop_session_epoch"
        const val EXTRA_STOP_REPLY = "stop_reply"
        const val EXTRA_STOP_REQUESTED_AT_EPOCH_MS = "stop_requested_at_epoch_ms"
        const val EXTRA_STOP_FINAL_SEQUENCE = "stop_final_sequence"
        const val STOP_ASSIST_RESULT_CONFIRMED = 0
        const val STOP_ASSIST_RESULT_FAILED = 1
        const val EXTRA_PAUSE_REASON = "pause_reason"
        const val EXTRA_ERROR = "error"
        const val EXTRA_RESULT = "projection_result"
        const val EXTRA_RESULT_CODE = "projection_result_code"
        private const val SAMPLE_RATE = 16_000
        private const val CHUNK_SAMPLES = SAMPLE_RATE / 10
        private const val PHONE_CAPTURE_STARTUP_TIMEOUT_MS = 25_000L
        private const val MIN_SIGNAL_PERCENT = 1
        private const val CHANNEL = "interview_capture"
        private const val NOTIFICATION_ID = 101
        private val captureState = MutableStateFlow(CaptureState())
        val state = captureState.asStateFlow()
    }
}
