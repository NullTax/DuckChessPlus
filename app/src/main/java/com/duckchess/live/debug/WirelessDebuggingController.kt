package com.duckchess.live.debug

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.provider.Settings
import com.duckchess.live.chess.RustChessCore
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.concurrent.thread

enum class DebuggingKind { WIRELESS_ADB }
enum class DebuggingPhase {
    IDLE, DISCOVERING_PAIRING, WAITING_FOR_CODE, PAIRING, PAIRED,
    DISCOVERING_CONNECT, STARTING_HELPER, HELPER_RUNNING, ERROR
}

data class WirelessDebuggingStatus(
    val kind: DebuggingKind = DebuggingKind.WIRELESS_ADB,
    val phase: DebuggingPhase = DebuggingPhase.IDLE,
    val message: String = "Wireless Debugging is optional and disconnected.",
    val paired: Boolean = false,
    val pairingPort: Int? = null,
    val connectPort: Int? = null,
    val helperPid: Int? = null,
    val helperUid: Int? = null,
    val helperOomAdj: Int? = null,
    val appPid: Int = 0,
    val appOomAdj: Int? = null,
    val helperAppAlive: Boolean? = null
)

/**
 * Optional same-device ADB workflow. The app private key is encrypted at rest.
 * Pairing codes stay in memory only. ADB shell is used only to start/inspect/stop
 * this app's named helper; the helper never exposes arbitrary shell execution.
 */
object WirelessDebuggingController {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<(WirelessDebuggingStatus) -> Unit>()
    private val lock = Any()
    private val autoReconnectRunnable = Runnable { attemptAutoReconnect() }
    private val autoVerifyRunnable = Runnable { verifyHelper() }
    private val autoDiscoveryTimeoutRunnable = Runnable {
        if (autoReconnectEnabled && autoReconnectInFlight) {
            autoReconnectInFlight = false
            discovery?.stopConnectDiscovery()
            publish(
                phase = DebuggingPhase.ERROR,
                paired = true,
                connectPort = null,
                message = "Wireless Debugging is off or not discoverable. Enable it in Developer Options; DuckChess+ will retry automatically."
            )
            scheduleAutoReconnect()
        }
    }

    @Volatile private var autoReconnectEnabled = false
    @Volatile private var autoReconnectInFlight = false
    @Volatile private var appContext: Context? = null
    @Volatile private var discovery: WirelessAdbDiscovery? = null
    @Volatile private var current = WirelessDebuggingStatus()
    @Volatile private var pairingPort: Int? = null
    @Volatile private var pendingCode: String? = null
    @Volatile private var pairInFlight = false
    @Volatile private var connectPort: Int? = null
    @Volatile private var pendingHelperStart = false
    @Volatile private var helperPort: Int? = null
    @Volatile private var helperToken: String? = null
    @Volatile private var helperPid: Int? = null
    @Volatile private var helperLaunchInFlight = false

    fun initialize(context: Context) {
        val app = context.applicationContext
        if (appContext == null) {
            synchronized(lock) {
                if (appContext == null) {
                    appContext = app
                    discovery = WirelessAdbDiscovery(app)
                }
            }
        }
        val storedKey = WirelessAdbKeyStore.load(app)
        if (storedKey != null) {
            storedKey.fill(0)
            autoReconnectEnabled = true
            mainHandler.removeCallbacks(autoReconnectRunnable)
            mainHandler.post(autoReconnectRunnable)
        }
    }

    private fun scheduleAutoReconnect(delayMs: Long = 3_000L) {
        if (!autoReconnectEnabled) return
        mainHandler.removeCallbacks(autoReconnectRunnable)
        mainHandler.postDelayed(autoReconnectRunnable, delayMs.coerceIn(1_000L, 30_000L))
    }

    private fun attemptAutoReconnect() {
        val context = appContext ?: return
        if (!autoReconnectEnabled || autoReconnectInFlight ||
            current.phase == DebuggingPhase.DISCOVERING_PAIRING ||
            current.phase == DebuggingPhase.WAITING_FOR_CODE ||
            current.phase == DebuggingPhase.PAIRING
        ) return
        val key = WirelessAdbKeyStore.load(context)
        if (key == null) {
            autoReconnectEnabled = false
            publish(phase = DebuggingPhase.IDLE, paired = false,
                message = "This device has not been paired yet. Pair once to enable automatic reconnection.")
            return
        }
        key.fill(0)
        if (current.phase == DebuggingPhase.HELPER_RUNNING && helperPort != null && helperToken != null) {
            mainHandler.removeCallbacks(autoVerifyRunnable)
            mainHandler.post(autoVerifyRunnable)
            return
        }
        autoReconnectInFlight = true
        mainHandler.removeCallbacks(autoDiscoveryTimeoutRunnable)
        mainHandler.postDelayed(autoDiscoveryTimeoutRunnable, 4_500L)
        publish(
            phase = DebuggingPhase.DISCOVERING_CONNECT,
            paired = true,
            message = "Looking for this device's existing Wireless Debugging connection…"
        )
        discovery?.startConnectDiscovery(
            onPort = { port ->
                if (!autoReconnectEnabled) return@startConnectDiscovery
                autoReconnectInFlight = false
                mainHandler.removeCallbacks(autoDiscoveryTimeoutRunnable)
                discovery?.stopConnectDiscovery()
                connectPort = port
                pendingHelperStart = true
                publish(
                    phase = DebuggingPhase.STARTING_HELPER,
                    paired = true,
                    connectPort = port,
                    message = "Existing pairing found. Reconnecting and starting the helper…"
                )
                launchHelper(context, port)
            },
            onError = { error ->
                autoReconnectInFlight = false
                mainHandler.removeCallbacks(autoDiscoveryTimeoutRunnable)
                if (!autoReconnectEnabled) return@startConnectDiscovery
                publish(
                    phase = DebuggingPhase.ERROR,
                    paired = true,
                    connectPort = null,
                    helperPid = null,
                    helperUid = null,
                    helperOomAdj = null,
                    helperAppAlive = null,
                    message = "Wireless Debugging is unavailable. Enable it in Developer Options; DuckChess+ will reconnect automatically. $error"
                )
                scheduleAutoReconnect()
            }
        )
    }

    fun retryConnection() {
        autoReconnectEnabled = WirelessAdbKeyStore.load(appContext ?: return)?.let { key ->
            key.fill(0)
            true
        } ?: false
        if (!autoReconnectEnabled) {
            publish(phase = DebuggingPhase.IDLE, paired = false,
                message = "Pair this device once before automatic reconnection.")
            return
        }
        autoReconnectInFlight = false
        mainHandler.removeCallbacks(autoReconnectRunnable)
        mainHandler.post(autoReconnectRunnable)
    }

    fun status(): WirelessDebuggingStatus = current

    fun addListener(listener: (WirelessDebuggingStatus) -> Unit) {
        listeners.add(listener)
        val snapshot = current
        mainHandler.post { if (listeners.contains(listener)) listener(snapshot) }
    }

    fun removeListener(listener: (WirelessDebuggingStatus) -> Unit) {
        listeners.remove(listener)
    }

    fun startPairingAssistant(activity: Activity) {
        initialize(activity)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            publish(phase = DebuggingPhase.ERROR, message = "Wireless Debugging pairing requires Android 11 or newer.")
            return
        }
        synchronized(lock) {
            pairingPort = null
            pendingCode = null
            pairInFlight = false
        }
        WirelessDebuggingPairingCoordinator.stop()
        WirelessDebuggingPairingCoordinator.start { code -> submitPairingCode(code) }
        publish(
            phase = DebuggingPhase.DISCOVERING_PAIRING,
            paired = false,
            pairingPort = null,
            message = "Pairing assistant active. Enable Wireless debugging, then open “Pair device with pairing code”."
        )
        discovery?.startPairingDiscovery(
            onPort = { port ->
                pairingPort = port
                publish(
                    phase = DebuggingPhase.WAITING_FOR_CODE,
                    pairingPort = port,
                    message = "Found the local pairing port. Waiting for the six-digit code from Android Settings."
                )
                tryPairWhenReady()
            },
            onError = { error ->
                publish(phase = DebuggingPhase.WAITING_FOR_CODE, message = "$error You can still enter the code manually.")
            }
        )
        openDeveloperOptions(activity)
    }

    fun openDeveloperOptions(activity: Activity) {
        try {
            activity.startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
        } catch (_: Throwable) {
            publish(message = "Open Android Settings → Developer options → Wireless debugging manually.")
        }
    }

    fun openAccessibilitySettings(activity: Activity) {
        try {
            activity.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (_: Throwable) {
            publish(message = "Unable to open Accessibility Settings.")
        }
    }

    fun submitManualCode(code: String) {
        submitPairingCode(code)
    }

    fun submitManualPairingPort(rawPort: String) {
        val port = rawPort.toIntOrNull()
        if (port == null || port !in 1..65535) {
            publish(phase = DebuggingPhase.ERROR, message = "Pairing port must be between 1 and 65535.")
            return
        }
        pairingPort = port
        publish(
            phase = DebuggingPhase.WAITING_FOR_CODE,
            pairingPort = port,
            message = "Using the manually entered local pairing port. Enter or wait for the six-digit code."
        )
        tryPairWhenReady()
    }

    private fun submitPairingCode(rawCode: String) {
        val code = rawCode.filter { it in '0'..'9' }
        if (code.length != 6) {
            publish(phase = DebuggingPhase.ERROR, message = "Pairing code must contain exactly six digits.")
            return
        }
        pendingCode = code
        publish(
            phase = DebuggingPhase.WAITING_FOR_CODE,
            message = "Pairing code received in memory. Waiting for the local ADB pairing port."
        )
        tryPairWhenReady()
    }

    private fun tryPairWhenReady() {
        val port: Int
        val code: String
        synchronized(lock) {
            if (pairInFlight) return
            port = pairingPort ?: return
            code = pendingCode ?: return
            pairInFlight = true
            pendingCode = null
        }
        val context = appContext ?: run {
            synchronized(lock) { pairInFlight = false }
            return
        }
        WirelessDebuggingPairingCoordinator.stop()
        publish(phase = DebuggingPhase.PAIRING, message = "Pairing with the local Android ADB service…")
        thread(name = "DuckChess-AdbPair") {
            var key: ByteArray? = null
            val result = try {
                key = WirelessAdbKeyStore.loadOrCreate(context)
                    ?: throw IllegalStateException("Could not create the encrypted ADB host key.")
                RustChessCore.adbPair("127.0.0.1", port, code, key)
            } catch (error: Throwable) {
                "ERR:${error.message ?: error.javaClass.simpleName}"
            } finally {
                key?.fill(0)
                synchronized(lock) { pairInFlight = false }
            }
            mainHandler.post {
                if (result == "OK") {
                    discovery?.stopPairingDiscovery()
                    pairingPort = null
                    autoReconnectEnabled = true
                    publish(
                        phase = DebuggingPhase.PAIRED,
                        paired = true,
                        pairingPort = null,
                        message = "Pairing completed. Returning to DuckChess+ and connecting with the saved authorization."
                    )
                    val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)
                    launch?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    try { if (launch != null) context.startActivity(launch) } catch (_: Throwable) { }
                    mainHandler.post { retryConnection() }
                } else {
                    publish(
                        phase = DebuggingPhase.ERROR,
                        paired = false,
                        message = "Pairing failed: ${result.removePrefix("ERR:").take(220)}. Generate a fresh code and retry."
                    )
                }
            }
        }
    }

    fun connectAndStartHelper(manualPort: Int? = null) {
        val context = appContext
        if (context == null) {
            publish(phase = DebuggingPhase.ERROR, message = "Debugging controller is not initialized.")
            return
        }
        val savedKey = WirelessAdbKeyStore.load(context)
        if (savedKey == null) {
            publish(phase = DebuggingPhase.ERROR, paired = false, message = "Pair first; no encrypted local ADB key is stored.")
            return
        }
        savedKey.fill(0)
        if (manualPort != null) {
            if (manualPort !in 1..65535) {
                publish(phase = DebuggingPhase.ERROR, message = "Connection port must be between 1 and 65535.")
                return
            }
            connectPort = manualPort
            pendingHelperStart = true
            publish(phase = DebuggingPhase.STARTING_HELPER, paired = true, connectPort = manualPort, message = "Using the manually entered local connection port…")
            launchHelper(context, manualPort)
            return
        }
        pendingHelperStart = true
        connectPort = null
        publish(phase = DebuggingPhase.DISCOVERING_CONNECT, paired = true, message = "Finding the current local ADB connection port…")
        discovery?.startConnectDiscovery(
            onPort = { port ->
                discovery?.stopConnectDiscovery()
                connectPort = port
                publish(phase = DebuggingPhase.STARTING_HELPER, connectPort = port, message = "Connecting to local ADB and starting the detached helper…")
                if (pendingHelperStart) launchHelper(context, port)
            },
            onError = { error ->
                pendingHelperStart = false
                publish(phase = DebuggingPhase.ERROR, message = "$error Re-enable Wireless debugging and try again.")
            }
        )
    }

    private fun launchHelper(context: Context, port: Int) {
        synchronized(lock) {
            if (!pendingHelperStart || helperLaunchInFlight) {
                pendingHelperStart = false
                return
            }
            pendingHelperStart = false
            helperLaunchInFlight = true
        }
        thread(name = "DuckChess-AdbHelperLaunch") {
            try {
                var key: ByteArray? = null
                val token = newToken()
                val packageSlug = context.packageName.replace(Regex("[^A-Za-z0-9_]"), "_")
                val sessionSuffix = token.take(8)
                val statusPath = "/data/local/tmp/duckchessplus_${packageSlug}_${sessionSuffix}.status"
                val logPath = "/data/local/tmp/duckchessplus_${packageSlug}_${sessionSuffix}.log"
                val result = try {
                    key = WirelessAdbKeyStore.load(context)
                        ?: throw IllegalStateException("Encrypted ADB key is unavailable; pair again.")
                    val apkPath = context.applicationInfo.sourceDir
                    val appPid = Process.myPid()
                    RustChessCore.adbStartDetachedHelper(
                        "127.0.0.1", port, key, apkPath, appPid, statusPath, logPath, token
                    )
                } catch (error: Throwable) {
                    "ERR:${error.message ?: error.javaClass.simpleName}"
                } finally {
                    key?.fill(0)
                }
                val stdout = result.substringAfter("STDOUT:\\n", "").substringBefore("\\nSTDERR:").trim()
                val statusLine = stdout.lineSequence().map { it.trim() }
                    .lastOrNull { it.matches(Regex("\\d+\\|\\d+\\|-?\\d+\\|\\d+\\|-?\\d+\\|\\d+")) }
                val fields = statusLine?.split('|')
                if (!result.startsWith("OK\\nEXIT=0\\n") || fields == null || fields.size != 6) {
                    mainHandler.post {
                        publish(
                            phase = DebuggingPhase.ERROR,
                            message = "Helper launch was not verified. ${result.removePrefix("ERR:").take(220)} ${stdout.takeLast(180)}"
                        )
                        scheduleAutoReconnect()
                    }
                    return@thread
                }
                val pid = fields[0].toIntOrNull()
                val uid = fields[1].toIntOrNull()
                val helperOom = fields[2].toIntOrNull()?.takeUnless { it == Int.MIN_VALUE }
                val appPid = fields[3].toIntOrNull()
                val appOom = fields[4].toIntOrNull()?.takeUnless { it == Int.MIN_VALUE }
                val localPort = fields[5].toIntOrNull()
                if (pid == null || uid == null || localPort == null || localPort !in 1..65535) {
                    mainHandler.post { publish(phase = DebuggingPhase.ERROR, message = "Helper returned an invalid status record.") }
                    return@thread
                }
                helperPort = localPort
                helperToken = token
                helperPid = pid
                mainHandler.post {
                    publish(
                        phase = DebuggingPhase.HELPER_RUNNING,
                        paired = true,
                        connectPort = port,
                        helperPid = pid,
                        helperUid = uid,
                        helperOomAdj = helperOom,
                        appPid = appPid ?: Process.myPid(),
                        appOomAdj = appOom,
                        message = "Previous helper cleared; the replacement helper started. Verifying automatically…"
                    )
                    if (autoReconnectEnabled) {
                        mainHandler.removeCallbacks(autoVerifyRunnable)
                        mainHandler.postDelayed(autoVerifyRunnable, 250L)
                    }
                }
            } finally {
                synchronized(lock) { helperLaunchInFlight = false }
            }
        }
    }

    fun verifyHelper() {
        val port = helperPort
        val token = helperToken
        if (port == null || token == null) {
            publish(phase = DebuggingPhase.ERROR, message = "Start the helper first; no live helper session is available.")
            return
        }
        thread(name = "DuckChess-AdbHelperVerify") {
            val response = try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress("127.0.0.1", port), 2000)
                    socket.soTimeout = 2000
                    val writer = PrintWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8), true)
                    val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                    writer.println("PING $token")
                    reader.readLine()
                }
            } catch (_: Throwable) {
                null
            }
            val fields = response?.split('|')
            if (fields == null || fields.size != 7 || fields[0] != "OK") {
                mainHandler.post {
                    helperPort = null
                    helperToken = null
                    helperPid = null
                    publish(
                        phase = DebuggingPhase.ERROR,
                        paired = current.paired,
                        message = "Helper verification failed. Reconnecting with the existing pairing authorization…"
                    )
                    if (autoReconnectEnabled) scheduleAutoReconnect(1_500L)
                }
                return@thread
            }
            val pid = fields[1].toIntOrNull()
            val uid = fields[2].toIntOrNull()
            val helperOom = fields[3].toIntOrNull()?.takeUnless { it == Int.MIN_VALUE }
            val appPid = fields[4].toIntOrNull()
            val appOom = fields[5].toIntOrNull()?.takeUnless { it == Int.MIN_VALUE }
            val appAlive = fields[6].toBooleanStrictOrNull()
            mainHandler.post {
                publish(
                    phase = DebuggingPhase.HELPER_RUNNING,
                    paired = true,
                    helperPid = pid,
                    helperUid = uid,
                    helperOomAdj = helperOom,
                    appPid = appPid ?: Process.myPid(),
                    appOomAdj = appOom,
                    helperAppAlive = appAlive,
                    message = if (helperOom == -1000) {
                        "Connected and verified. Detached helper is responding at oom_score_adj=-1000."
                    } else {
                        "Helper is responding, but its actual oom_score_adj is ${helperOom ?: "unreadable"}; -1000 was not verified."
                    }
                )
                if (autoReconnectEnabled) {
                    mainHandler.removeCallbacks(autoVerifyRunnable)
                    mainHandler.postDelayed(autoVerifyRunnable, 15_000L)
                }
            }
        }
    }

    fun stopHelper() {
        val port = helperPort
        val token = helperToken
        if (port == null || token == null) {
            publish(message = "No authenticated helper session is available. Reconnect to replace or stop a stale helper.")
            return
        }
        thread(name = "DuckChess-AdbHelperStop") {
            val stopped = try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress("127.0.0.1", port), 1500)
                    socket.soTimeout = 1500
                    val writer = PrintWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8), true)
                    val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                    writer.println("STOP $token")
                    reader.readLine() == "STOPPING"
                }
            } catch (_: Throwable) { false }
            helperPort = null
            helperToken = null
            helperPid = null
            mainHandler.post {
                publish(
                    phase = if (current.paired) DebuggingPhase.PAIRED else DebuggingPhase.IDLE,
                    helperPid = null,
                    helperUid = null,
                    helperOomAdj = null,
                    helperAppAlive = null,
                    message = if (stopped) "Detached helper stopped." else "Helper stop could not be confirmed; verify its process status."
                )
            }
        }
    }

    fun disconnect() {
        WirelessDebuggingPairingCoordinator.stop()
        discovery?.stopAll()
        autoReconnectEnabled = false
        autoReconnectInFlight = false
        mainHandler.removeCallbacks(autoReconnectRunnable)
        mainHandler.removeCallbacks(autoVerifyRunnable)
        pendingCode = null
        pairingPort = null
        connectPort = null
        pendingHelperStart = false
        publish(
            phase = if (current.paired) DebuggingPhase.PAIRED else DebuggingPhase.IDLE,
            pairingPort = null,
            connectPort = null,
            message = "ADB discovery stopped. The detached helper, if running, is not stopped by disconnect."
        )
    }

    fun forgetLocalKey() {
        val context = appContext ?: return
        WirelessAdbKeyStore.forget(context)
        disconnect()
        publish(
            phase = DebuggingPhase.IDLE,
            paired = false,
            message = "Local encrypted ADB key forgotten. To revoke the device-side authorization too, use Android Developer options → Wireless debugging → Paired devices."
        )
    }

    private fun newToken(): String {
        val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        return android.util.Base64.encodeToString(
            bytes,
            android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING
        )
    }

    private fun publish(
        phase: DebuggingPhase = current.phase,
        message: String = current.message,
        paired: Boolean = current.paired,
        pairingPort: Int? = current.pairingPort,
        connectPort: Int? = current.connectPort,
        helperPid: Int? = current.helperPid,
        helperUid: Int? = current.helperUid,
        helperOomAdj: Int? = current.helperOomAdj,
        appPid: Int = Process.myPid(),
        appOomAdj: Int? = readOwnOomAdj(),
        helperAppAlive: Boolean? = current.helperAppAlive
    ) {
        val next = WirelessDebuggingStatus(
            kind = DebuggingKind.WIRELESS_ADB,
            phase = phase,
            message = message,
            paired = paired,
            pairingPort = pairingPort,
            connectPort = connectPort,
            helperPid = helperPid,
            helperUid = helperUid,
            helperOomAdj = helperOomAdj,
            appPid = appPid,
            appOomAdj = appOomAdj,
            helperAppAlive = helperAppAlive
        )
        current = next
        mainHandler.post { listeners.forEach { listener -> try { listener(next) } catch (_: Throwable) {} } }
    }

    private fun readOwnOomAdj(): Int? {
        return try {
            File("/proc/self/oom_score_adj").readText().trim().toInt()
        } catch (_: Throwable) {
            null
        }
    }
}
