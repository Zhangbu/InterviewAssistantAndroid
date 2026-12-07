package com.interviewassistant.android

import android.content.Context
import android.os.Build
import android.util.Log
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbStream
import io.github.muntashirakon.adb.AdbConnection.ConnectStage
import io.github.muntashirakon.adb.android.AdbMdns
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.ConnectException
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.util.Date
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import java.security.KeyStore
import java.math.BigInteger

internal object PairingInput {
    fun parseOptionalPort(value: String): Int? {
        val port = value.trim()
        if (port.isEmpty()) return null
        require(isValidPort(port))
        return port.toInt()
    }

    fun isValidPort(value: String): Boolean = value.matches(Regex("[0-9]{1,5}")) &&
        value.toInt() in 1..65535 && value.toInt() != 5555
    fun isValidCode(value: String): Boolean = value.matches(Regex("[0-9]{6}"))
    fun isValidSession(value: String): Boolean = value.matches(Regex("[a-f0-9]{32}"))
}

/** Main-thread generation of the active operation. A timeout and a completion can only win once. */
internal class AdbOperation {
    private var next = 0L
    private var active: Long? = null

    fun begin(): Long = (++next).also { active = it }

    fun finish(token: Long): Boolean {
        if (active != token) return false
        active = null
        return true
    }

    fun cancel() { active = null }
}

internal class CancellableAdbCall(private val abortExecutor: Executor) {
    @Volatile var connectStage = ConnectStage.PREFLIGHT
    private var active = true
    private val resources = mutableSetOf<Closeable>()
    private var publication: (() -> Unit)? = null

    fun register(value: Closeable): Boolean {
        synchronized(this) {
            if (active) {
                check(resources.add(value))
                return true
            }
        }
        runCatching { value.close() } // Registration runs on the worker.
        return false
    }

    fun cancel() {
        val toClose = synchronized(this) {
            active = false
            publication = null
            resources.toList().also { resources.clear() }
        }
        toClose.forEach { resource -> abortExecutor.execute { runCatching { resource.close() } } }
    }

    @Synchronized
    fun release(value: Closeable) {
        resources.remove(value)
    }

    @Synchronized
    fun checkActive() {
        if (!active || Thread.currentThread().isInterrupted) throw InterruptedException()
    }

    @Synchronized
    fun stagePublication(publish: () -> Unit): Boolean {
        if (!active) return false
        publication = publish
        return true
    }

    @Synchronized
    fun complete(): Boolean {
        if (!active) return false
        active = false
        resources.clear()
        publication?.invoke()
        publication = null
        return true
    }
}

internal data class CachedAdbPort(val port: Int, val verifiedAt: Long) {
    fun usablePort(now: Long): Int? = port.takeIf {
        PairingInput.isValidPort(it.toString()) && verifiedAt > 0 && verifiedAt <= now &&
            now - verifiedAt < TimeUnit.HOURS.toMillis(24)
    }
}

/** Failure may fall through to discovery, but cancellation and local setup failures must not. */
internal fun tryAdbEndpoint(
    call: CancellableAdbCall, attempt: () -> Unit, onFailure: (ConnectStage, Exception) -> Unit,
): Boolean {
    return try {
        attempt()
        true
    } catch (error: Exception) {
        call.checkActive()
        val stage = call.connectStage
        if (error is InterruptedException || stage == ConnectStage.IDENTITY || stage == ConnectStage.LOCAL_ADDRESS) throw error
        onFailure(stage, error)
        false
    }
}

internal class LocalAdbDiscovery(
    private val ownAddresses: Set<InetAddress>, private val excludedPort: Int? = null,
) : Closeable {
    private val lock = ReentrantLock()
    private val ready = lock.newCondition()
    private val pending = ArrayDeque<Pair<String, Int>>()
    private val seen = mutableSetOf<Pair<String, Int>>()
    private val services = mutableMapOf<String, Pair<String, Int>>()
    private var closed = false

    fun offer(address: InetAddress?, port: Int): Boolean = offer(address, port, "${address?.hostAddress}:$port")

    fun offer(address: InetAddress?, port: Int, service: String): Boolean = lock.withLock {
        val host = address?.hostAddress ?: return false
        if (closed || seen.size >= MAX_CANDIDATES || address !in ownAddresses || port == excludedPort ||
            !PairingInput.isValidPort(port.toString())) return false
        val endpoint = host to port
        val previous = services[service]
        if (previous == endpoint) return false
        if (previous != null) remove(service)
        if (endpoint !in seen && seen.size >= MAX_CANDIDATES) return false
        services[service] = endpoint
        if (!seen.add(endpoint)) return false
        pending.addLast(endpoint)
        ready.signal()
        return true
    }

    fun remove(service: String) = lock.withLock {
        val endpoint = services.remove(service) ?: return
        if (services.values.none { it == endpoint }) {
            pending.remove(endpoint)
            seen.remove(endpoint)
            ready.signal()
        }
    }

    fun contains(endpoint: Pair<String, Int>): Boolean = lock.withLock {
        services.values.any { it == endpoint }
    }

    fun connect(
        call: CancellableAdbCall, timeoutMillis: Long,
        attempt: (Pair<String, Int>, Long) -> Unit,
        onFailure: (ConnectStage, Exception) -> Unit,
    ) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        var lastFailure: Exception? = null
        while (true) {
            call.checkActive()
            val candidate = takeUntil(deadline) ?: break
            call.checkActive()
            val remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (remainingMillis < 2) break
            val connected = tryAdbEndpoint(call, { attempt(candidate, remainingMillis) }) { stage, error ->
                lastFailure = error
                onFailure(stage, error)
            }
            if (connected) {
                call.checkActive()
                if (!contains(candidate)) {
                    lastFailure = ConnectException("Discovered service was withdrawn")
                    continue
                }
                if (System.nanoTime() >= deadline) throw SocketTimeoutException()
                return
            }
        }
        call.checkActive()
        throw lastFailure ?: SocketTimeoutException("Local TLS connect service was not found")
    }

    private fun takeUntil(deadline: Long): Pair<String, Int>? = lock.withLock {
        while (!closed) {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) return null
            if (pending.isNotEmpty()) return pending.removeFirst()
            if (seen.size >= MAX_CANDIDATES) return null
            ready.awaitNanos(remaining)
        }
        return null
    }

    override fun close() = lock.withLock {
        closed = true
        pending.clear()
        ready.signalAll()
    }

    private companion object {
        const val MAX_CANDIDATES = 8
    }
}

internal fun connectDiagnostic(stage: ConnectStage, error: Throwable): String {
    val errorClass = (error.cause ?: error).javaClass.simpleName.ifEmpty { "UnknownError" }
    return "stage=${stage.name} error=$errorClass"
}

internal fun connectFailureGuidance(stage: ConnectStage, error: Throwable): String {
    if (stage != ConnectStage.DISCOVERY) return ""
    return if (error is SocketTimeoutException) {
        "未发现本机无线 ADB 连接服务。请打开系统设置 → 开发者选项 → 无线调试，确认开关已开启且手机已连接 Wi-Fi，然后回助手点「连接 / 重试」。系统无线调试主页面显示连接端口后，也可填写该端口重试。已保存的本地配对身份会保留。"
    } else {
        "本机无线 ADB 自动发现未完成。请检查系统设置中的无线调试开关和当前 Wi-Fi 连接，再点「连接 / 重试」。仅在系统无线调试主页面显示连接端口后填写该端口。已保存的本地配对身份会保留。"
    }
}

internal object EmbeddedAdbRuntime {
    @Volatile private var active: EmbeddedAdbSession? = null

    fun session(context: Context): EmbeddedAdbSession = active ?: synchronized(this) {
        active ?: EmbeddedAdbSession(context.applicationContext).also { active = it }
    }
}

internal object EmbeddedAdbCommand {
    private val apkPathPattern = Regex("/data/app/[A-Za-z0-9_./~=-]+/base.apk")

    fun bootstrap(apkPath: String, session: String): List<String> {
        require(apkPathPattern.matches(apkPath)) { "Application APK path is invalid" }
        require(PairingInput.isValidSession(session)) { "Capture session is invalid" }
        require(apkPath.split('/').none { it == "." || it == ".." })
        return listOf(
            "trap '' HUP;", // adbd closes its raw PTY on disconnect; allow the bootstrap to handle EOF.
            "exec", "env", "CLASSPATH=$apkPath", "/system/bin/app_process", "/system/bin",
            "com.interviewassistant.android.EmbeddedCaptureBootstrap", apkPath, session,
        )
    }
}

/** Stores the certificate in app-private storage and an AES-GCM wrapped PKCS#8 key beside it. */
internal class EmbeddedAdbIdentity(private val context: Context) {
    private val certificateFile = File(context.filesDir, "embedded-adb-cert.der")
    private val encryptedKeyFile = File(context.filesDir, "embedded-adb-key.bin")

    @Synchronized
    fun privateKey(): PrivateKey {
        if (!certificateFile.isFile || !encryptedKeyFile.isFile) createIdentity()
        val wrapped = encryptedKeyFile.readBytes()
        check(wrapped.size > GCM_IV_BYTES) { "Saved ADB identity is incomplete; forget it and pair again" }
        val iv = wrapped.copyOfRange(0, GCM_IV_BYTES)
        val encrypted = wrapped.copyOfRange(GCM_IV_BYTES, wrapped.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, masterKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
        val encoded = cipher.doFinal(encrypted)
        return try {
            KeyFactory.getInstance("RSA").generatePrivate(java.security.spec.PKCS8EncodedKeySpec(encoded))
        } finally {
            encoded.fill(0)
        }
    }

    @Synchronized
    fun certificate(): Certificate {
        if (!certificateFile.isFile || !encryptedKeyFile.isFile) createIdentity()
        return CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(certificateFile.readBytes()))
    }

    @Synchronized
    fun forget() {
        check(!encryptedKeyFile.exists() || encryptedKeyFile.delete())
        check(!certificateFile.exists() || certificateFile.delete())
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(MASTER_KEY_ALIAS)
    }

    private fun createIdentity() {
        val generator = KeyPairGenerator.getInstance("RSA")
        generator.initialize(2048, SecureRandom())
        val pair = generator.generateKeyPair()
        val now = Date()
        val expires = Date(now.time + 10L * 365 * 24 * 60 * 60 * 1000)
        val name = X500Name("CN=Interview Assistant")
        val signer = JcaContentSignerBuilder("SHA256withRSA").build(pair.private)
        val certificate = JcaX509CertificateConverter().getCertificate(
            JcaX509v3CertificateBuilder(name, BigInteger(159, SecureRandom()), now, expires, name, pair.public).build(signer),
        )
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, masterKey())
        val encoded = pair.private.encoded
        val encrypted = try { cipher.doFinal(encoded) } finally { encoded.fill(0) }
        certificateFile.writeBytes(certificate.encoded)
        encryptedKeyFile.writeBytes(cipher.iv + encrypted)
    }

    private fun masterKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(MASTER_KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(
            MASTER_KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .build())
        return generator.generateKey()
    }

    private companion object {
        const val MASTER_KEY_ALIAS = "embedded-adb-identity-wrap"
        const val GCM_IV_BYTES = 12
        const val GCM_TAG_BITS = 128
    }
}

/** One app-owned ADB identity and at most one authenticated TLS connection. */
internal class EmbeddedAdbSession(context: Context) {
    private val appContext = context.applicationContext
    private val identity = EmbeddedAdbIdentity(appContext)
    private val preferences = appContext.getSharedPreferences("embedded_adb", Context.MODE_PRIVATE)
    @Volatile private var manager: AdbConnectionManager? = null
    private val connectedState = MutableStateFlow(false)
    val connected = connectedState.asStateFlow()
    private var pendingCall: CancellableAdbCall? = null
    val paired: Boolean get() = preferences.getBoolean("paired", false)

    fun discoverPairingPort(timeoutMillis: Long = DISCOVERY_TIMEOUT_MS): Int? = discoverPort(
        AdbMdns.SERVICE_TYPE_TLS_PAIRING, timeoutMillis,
    )

    fun pair(call: CancellableAdbCall, port: Int, code: String): Boolean {
        require(PairingInput.isValidPort(port.toString()))
        require(PairingInput.isValidCode(code)) { "Pairing code must contain exactly six digits" }
        val host = ownAddresses().firstOrNull { it is Inet4Address }?.hostAddress
            ?: throw IllegalStateException("Wireless debugging has no active local Wi-Fi address")
        val socket = Socket()
        if (!call.register(socket)) throw InterruptedException("Pairing was cancelled")
        // The socket may be closed externally; the pairing context is always disposed on the worker.
        val paired = socket.use { managerForCall().pair(host, port, code, it) }
        if (paired) {
            check(call.stagePublication {
                preferences.edit().putBoolean("paired", true).remove(CACHED_PORT).remove(CACHE_VERIFIED_AT).apply()
            })
        }
        return paired
    }

    fun connect(call: CancellableAdbCall, connectPort: Int?, timeoutMillis: Long = DISCOVERY_TIMEOUT_MS) {
        check(paired) { "Pair this phone first" }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        val previous = synchronized(this) {
            check(pendingCall === call)
            connectedState.value = false
            manager.also { manager = null }
        }
        runCatching { previous?.disconnect() }
        if (connectPort != null) {
            call.connectStage = ConnectStage.LOCAL_ADDRESS
            require(PairingInput.isValidPort(connectPort.toString()))
            val host = preferredLocalHost()
                ?: throw IllegalStateException("Wireless debugging has no active local Wi-Fi address")
            connectToLocalPort(call, host to connectPort, "MANUAL")
            return
        }

        val cached = CachedAdbPort(preferences.getInt(CACHED_PORT, 0), preferences.getLong(CACHE_VERIFIED_AT, 0))
        val cachedPort = cached.usablePort(System.currentTimeMillis())
        val cachedHost = if (cachedPort != null) preferredLocalHost() else null
        var failedCachedPort: Int? = null
        if (cachedPort != null && cachedHost != null) {
            val remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (remainingMillis < 2) throw SocketTimeoutException()
            val connected = tryAdbEndpoint(call, {
                connectToLocalPort(call, cachedHost to cachedPort, "CACHE",
                    budgetMillis = minOf(remainingMillis, ENDPOINT_TIMEOUT_MS))
            }) { stage, error ->
                Log.d(CONNECT_TAG, "source=CACHE event=FALLBACK ${connectDiagnostic(stage, error)}")
                synchronized(this) {
                    if (pendingCall === call) preferences.edit().remove(CACHED_PORT).remove(CACHE_VERIFIED_AT).apply()
                }
            }
            if (connected) return
            failedCachedPort = cachedPort
        }
        call.checkActive()
        call.connectStage = ConnectStage.DISCOVERY
        val remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
        if (remainingMillis < 2) throw SocketTimeoutException()
        connectDiscovered(call, failedCachedPort, remainingMillis)
    }

    private fun connectToLocalPort(
        call: CancellableAdbCall, target: Pair<String, Int>, source: String, budgetMillis: Long? = null,
    ) {
        val startedAt = System.nanoTime()
        call.checkActive()
        call.connectStage = ConnectStage.LOCAL_ADDRESS
        check(ownAddresses().any { it.hostAddress == target.first }) { "Local address changed" }
        val newManager = managerForCall()
        if (budgetMillis != null) newManager.limitAttemptTimeouts(budgetMillis)
        newManager.setThrowOnUnauthorised(true)
        val socket = Socket()
        if (!call.register(socket)) throw InterruptedException("Connection was cancelled")
        var staged = false
        try {
            if (!newManager.connect(target.first, target.second, socket) { call.connectStage = it }) {
                throw SocketTimeoutException()
            }
            if (budgetMillis != null && System.nanoTime() - startedAt >= TimeUnit.MILLISECONDS.toNanos(budgetMillis)) {
                throw SocketTimeoutException()
            }
            if (!newManager.isConnected) throw IOException("ADB transport closed during connection")
            val connection = checkNotNull(newManager.adbConnection)
            connection.setOnConnectionClosed {
                synchronized(this) {
                    if (manager === newManager) connectedState.value = false
                }
            }
            staged = call.stagePublication {
                if (newManager.isConnected) {
                    manager = newManager
                    preferences.edit().putInt(CACHED_PORT, target.second)
                        .putLong(CACHE_VERIFIED_AT, System.currentTimeMillis()).apply()
                    connectedState.value = true
                    Log.d(CONNECT_TAG, "source=$source event=CONNECTED")
                } else {
                    runCatching { PENDING_ABORT_EXECUTOR.execute { runCatching { newManager.disconnect() } } }
                }
            }
            check(staged) { "Connection was cancelled" }
        } finally {
            if (!staged) {
                runCatching { socket.close() }
                runCatching { newManager.disconnect() }
                call.release(socket)
            }
        }
    }

    fun openCaptureStream(apkPath: String, session: String): AdbStream {
        val active = checkNotNull(manager?.adbConnection) { "Embedded wireless ADB is disconnected" }
        val destination = EmbeddedAdbCommand.bootstrap(apkPath, session).joinToString(" ")
        return active.open("shell,raw:$destination")
    }

    fun isConnected(): Boolean = manager?.isConnected == true

    fun detachConnection(): Closeable? {
        val (call, active) = synchronized(this) {
            (pendingCall to manager).also {
                pendingCall = null
                manager = null
                connectedState.value = false
            }
        }
        call?.cancel()
        return active?.let { Closeable { it.disconnect() } }
    }

    fun closeConnection() { runCatching { detachConnection()?.close() } }

    fun cancelPendingOperations() {
        val call = synchronized(this) {
            pendingCall.also { pendingCall = null }
        }
        call?.cancel()
    }

    fun forgetIdentity() {
        identity.forget()
        preferences.edit().remove("paired").remove(CACHED_PORT).remove(CACHE_VERIFIED_AT).commit()
    }

    private fun managerForCall() = AdbConnectionManager(appContext, identity)

    @Synchronized
    fun beginCall(): CancellableAdbCall {
        check(pendingCall == null)
        return CancellableAdbCall(PENDING_ABORT_EXECUTOR).also { pendingCall = it }
    }

    @Synchronized
    fun finishCall(call: CancellableAdbCall): Boolean {
        if (pendingCall !== call) return false
        pendingCall = null
        return call.complete()
    }

    private fun discoverPort(serviceType: String, timeoutMillis: Long): Int? {
        val ownAddresses = ownAddresses().toSet()
        val serviceKind = AdbMdns.serviceKindFor(serviceType)
        val discovered = AtomicReference<Pair<InetAddress, Int>?>(null)
        val latch = CountDownLatch(1)
        val discovery = AdbMdns(appContext, serviceType) { address, port ->
            if (address != null && address in ownAddresses && address.isUsableAddress && PairingInput.isValidPort(port.toString())) {
                discovered.compareAndSet(null, address to port)
                latch.countDown()
            }
        }
        try {
            Log.d(CONNECT_TAG, "source=NSD kind=$serviceKind event=WAITING timeoutMs=$timeoutMillis")
            discovery.start()
            latch.await(timeoutMillis, TimeUnit.MILLISECONDS)
        } finally {
            runCatching { discovery.stop() }
        }
        val result = discovered.get()?.second
        Log.d(CONNECT_TAG, "source=NSD kind=$serviceKind event=${if (result == null) "TIMEOUT" else "FOUND"}")
        return result
    }

    private fun connectDiscovered(call: CancellableAdbCall, failedCachedPort: Int?, timeoutMillis: Long) {
        val candidates = LocalAdbDiscovery(ownAddresses().toSet(), failedCachedPort)
        Log.d(CONNECT_TAG, "source=NSD kind=connect event=WAITING timeoutMs=$timeoutMillis")
        val discovery = AdbMdns(appContext, AdbMdns.SERVICE_TYPE_TLS_CONNECT,
            object : AdbMdns.OnAdbDaemonServiceListener {
                override fun onResolved(name: String, address: InetAddress, port: Int) {
                    if (candidates.offer(address, port, name)) Log.d(CONNECT_TAG, "source=NSD event=CANDIDATE_ACCEPTED")
                }

                override fun onLost(name: String) {
                    candidates.remove(name)
                    Log.d(CONNECT_TAG, "source=NSD event=CANDIDATE_REMOVED")
                }
            })
        if (!call.register(candidates)) throw InterruptedException()
        try {
            call.checkActive()
            discovery.start()
            candidates.connect(call, timeoutMillis, { target, remainingMillis ->
                connectToLocalPort(call, target, "NSD", budgetMillis = minOf(remainingMillis, ENDPOINT_TIMEOUT_MS))
            }) { stage, error ->
                Log.d(CONNECT_TAG, "source=NSD event=CANDIDATE_FAILED ${connectDiagnostic(stage, error)}")
            }
            Log.d(CONNECT_TAG, "source=NSD kind=connect event=CONNECTED")
        } catch (error: SocketTimeoutException) {
            Log.d(CONNECT_TAG, "source=NSD kind=connect event=TIMEOUT error=${error.javaClass.simpleName}")
            throw error
        } catch (error: InterruptedException) {
            Log.d(CONNECT_TAG, "source=NSD kind=connect event=INTERRUPTED")
            throw error
        } finally {
            candidates.close()
            call.release(candidates)
            runCatching { discovery.stop() }
        }
    }

    private fun ownAddresses(): List<InetAddress> = NetworkInterface.getNetworkInterfaces()
        ?.toList()
        ?.filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }
        ?.sortedByDescending { it.name.startsWith("wlan") }
        ?.flatMap { it.inetAddresses.toList() }
        ?.filter { !it.isLoopbackAddress && !it.isLinkLocalAddress }
        .orEmpty()

    private fun preferredLocalHost() = ownAddresses().firstOrNull { it is Inet4Address }?.hostAddress

    private val InetAddress.isUsableAddress: Boolean
        get() = !isLoopbackAddress && !isLinkLocalAddress

    private class AdbConnectionManager(
        private val context: Context,
        private val identity: EmbeddedAdbIdentity,
    ) : AbsAdbConnectionManager() {
        init {
            setApi(Build.VERSION.SDK_INT)
            setTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        }

        fun limitAttemptTimeouts(budgetMillis: Long) {
            val tcpMillis = minOf(1_000, budgetMillis / 2)
            setTcpTimeoutMillis(tcpMillis.toInt())
            setTimeout(budgetMillis - tcpMillis, TimeUnit.MILLISECONDS)
        }

        override fun getPrivateKey(): PrivateKey = identity.privateKey()
        override fun getCertificate(): Certificate = identity.certificate()
        override fun getDeviceName(): String = context.packageName
    }

    private companion object {
        const val CONNECT_TAG = "EmbeddedAdbConnect"
        const val CACHED_PORT = "cached_connect_port"
        const val CACHE_VERIFIED_AT = "cached_connect_verified_at"
        const val DISCOVERY_TIMEOUT_MS = 8_000L
        const val ENDPOINT_TIMEOUT_MS = 2_500L
        const val CONNECT_TIMEOUT_MS = 8_000L
        val PENDING_ABORT_EXECUTOR = java.util.concurrent.Executors.newCachedThreadPool { command ->
            Thread(command, "embedded-adb-abort").apply { isDaemon = true }
        }
    }
}
