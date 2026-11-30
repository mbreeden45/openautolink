// SPDX-License-Identifier: GPL-3.0-or-later
//
// Process-lifetime owner of the CPC200 backend: USB discovery + permission, the protocol driver,
// the video feed into OAL's MediaCodecDecoder, touch, and the status the screen shows.
//
// Threads:
//  - [scope]           : supervisor, permission waits, heartbeat/init (Dispatchers.IO). Never UI.
//  - "Cpc200-UsbRead"  : blocking bulk IN loop (Cpc200AdapterDriver.runReadLoop)
//  - "Cpc200-VideoFeed": MediaCodecDecoder.onFrame, so a slow decoder never stalls USB reads
package com.openautolink.app.session.cpc200

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.ComponentCallbacks
import android.content.res.Configuration
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import androidx.core.content.ContextCompat
import com.openautolink.app.audio.cpc200.Cpc200AudioCommand
import com.openautolink.app.audio.cpc200.Cpc200AudioEngine
import com.openautolink.app.audio.cpc200.Cpc200AudioStream
import com.openautolink.app.audio.cpc200.Cpc200MediaSession
import com.openautolink.app.diagnostics.DiagnosticLog
import com.openautolink.app.diagnostics.cpc200.Cpc200Log
import com.openautolink.app.diagnostics.cpc200.Cpc200LogFile
import com.openautolink.app.transport.cpc200.Cpc200AdapterDriver
import com.openautolink.app.transport.cpc200.Cpc200Command
import com.openautolink.app.transport.cpc200.Cpc200Config
import com.openautolink.app.transport.cpc200.Cpc200Message
import com.openautolink.app.transport.cpc200.Cpc200PhoneType
import com.openautolink.app.transport.cpc200.Cpc200Serializer
import com.openautolink.app.transport.cpc200.Cpc200UsbIds
import com.openautolink.app.transport.cpc200.usb.Cpc200UsbLink
import com.openautolink.app.transport.cpc200.usb.Cpc200UsbPermission
import com.openautolink.app.transport.cpc200.usb.Cpc200UsbSelection
import com.openautolink.app.transport.cpc200.usb.PermissionDecision
import com.openautolink.app.transport.cpc200.usb.toInfo
import com.openautolink.app.video.MediaCodecDecoder
import com.openautolink.app.voice.ProjectionVoiceAssistantRouter
import com.openautolink.app.video.SeedIdrThresholds
import com.openautolink.app.video.VideoFrame
import com.openautolink.app.video.cpc200.Cpc200VideoAdapter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

enum class Cpc200Phase { IDLE, SEARCHING, WAITING_PERMISSION, STARTING, WAITING_PHONE, WAITING_VIDEO, STREAMING, BLOCKED }

data class Cpc200Status(
    val phase: Cpc200Phase = Cpc200Phase.IDLE,
    /** One plain sentence for the driver. Must describe what the code is actually doing. */
    val detail: String = "Starting",
    val devicePath: String? = null,
    val phone: String? = null,
    val permissionHint: String? = null,
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val micActive: Boolean = false,
)

@SuppressLint("StaticFieldLeak") // holds the Application context only
object Cpc200Session {
    private const val TAG = "OAL-CPC200"
    private const val FEED_QUEUE = 90
    private const val CARPLAY_KEYFRAME_INTERVAL_MS = 5_000L
    private const val ATTACH_DEBOUNCE_MS = 300L

    private lateinit var appContext: Context
    private var logFile: Cpc200LogFile? = null
    private lateinit var usbManager: UsbManager
    private lateinit var permission: Cpc200UsbPermission
    private val initialized = AtomicBoolean(false)

    /** Own scope; never a UI scope. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val config = Cpc200Config()

    private val _status = MutableStateFlow(Cpc200Status())
    val status: StateFlow<Cpc200Status> = _status.asStateFlow()

    /** OAL's decoder, reused. Seed-IDR suppression is an Android Auto workaround: disabled. */
    val decoder: MediaCodecDecoder by lazy {
        MediaCodecDecoder(
            codecPreference = "h264",
            scalingMode = "letterbox",
            seedIdrThresholds = SeedIdrThresholds(h264Bytes = 0, h265Bytes = 0, vp9Bytes = 0),
            onSessionRestartNeeded = { reason ->
                log("[VIDEO] decoder cannot recover the surface in place ($reason) - restarting session")
                supervisor.restart("decoder-surface-recovery")
            },
        )
    }

    private val videoAdapter = Cpc200VideoAdapter(log = ::log, nowMs = { SystemClock.uptimeMillis() })
    private val feedQueue = ArrayBlockingQueue<VideoFrame>(FEED_QUEUE)
    @Volatile private var decoderResetPending = false

    /** Media audio, per-stream focus and the mic uplink (Milestone 2). */
    private lateinit var audio: Cpc200AudioEngine

    @Volatile private var link: Cpc200UsbLink? = null
    @Volatile private var driver: Cpc200AdapterDriver? = null
    @Volatile private var lastVideoMs = 0L
    @Volatile private var phoneType: Cpc200PhoneType? = null
    /** Car day/night from AAOS uiMode (driven by the car's light sensor / headlights). */
    @Volatile private var night: Boolean = false
    private var keyframeIntervalJob: Job? = null
    private var attachJob: Job? = null
    private var lastBusSnapshot: String? = null
    private val loggedOnce = HashSet<String>()

    val supervisor: Cpc200Supervisor by lazy {
        Cpc200Supervisor(scope, hooks, clock = { SystemClock.uptimeMillis() })
    }

    fun log(message: String) = Cpc200Log.log(message)

    // ------------------------------------------------------------------ lifecycle

    fun init(context: Context) {
        if (!initialized.compareAndSet(false, true)) return
        appContext = context.applicationContext
        usbManager = appContext.getSystemService(Context.USB_SERVICE) as UsbManager
        // On-device log file first, so every line of this run is kept (previous run is preserved).
        logFile = runCatching { Cpc200LogFile(appContext.filesDir).also { it.startRun() } }.getOrNull()
        Cpc200Log.lineSink = logFile?.let { f -> { line: String -> f.append(line) } }
        installCrashRecorder()
        Cpc200Log.sink = { msg ->
            Log.i(TAG, msg)
            DiagnosticLog.i("cpc200", msg)
        }
        permission = Cpc200UsbPermission(appContext, usbManager, ::log).also { it.register() }
        ContextCompat.registerReceiver(
            appContext, usbEvents,
            IntentFilter().apply {
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        audio = Cpc200AudioEngine(
            context = appContext,
            log = ::log,
            sendCommand = { cmd ->
                val ok = driver?.sendCommand(cmd) ?: false
                log("[CMD] to dongle ${cmd.name} -> ${if (ok) "sent" else "no link"}")
            },
            sendMic = { pcm, decodeType -> driver?.send(Cpc200Serializer.micAudio(pcm, decodeType)) },
            onMicActive = { active -> _status.update { it.copy(micActive = active) } },
        )
        Cpc200MediaSession.init(
            appContext, ::log,
            sendCommand = { cmd -> driver?.sendCommand(cmd) },
            onUserPlay = { audio.onUserPlay() },
        )
        startFeedThread()
        // Night mode: follow the car's uiMode and tell the dongle on every change.
        night = isNight(appContext.resources.configuration)
        appContext.registerComponentCallbacks(object : ComponentCallbacks {
            override fun onConfigurationChanged(newConfig: Configuration) {
                val n = isNight(newConfig)
                if (n != night) {
                    night = n
                    sendNightMode("car switched to ${if (n) "night" else "day"}")
                }
            }
            @Deprecated("Deprecated in Java")
            override fun onLowMemory() {}
        })
        // Steering-wheel voice button -> Siri, once OAL CarPlay is the car's digital assistant.
        ProjectionVoiceAssistantRouter.install(this) { requestSiri("car assistant gesture") }
        scope.launch { decoder.needsKeyframe.collect { if (it) requestKeyframe("decoder needs keyframe") } }
        // Flicker instrumentation: every phase change (status card shown/hidden) and codec reset.
        scope.launch { status.map { it.phase }.distinctUntilChanged().collect { log("[UI] phase -> $it") } }
        scope.launch {
            var lastResets = 0
            decoder.stats.collect { st ->
                if (st.codecResets > lastResets) {
                    log("[VIDEO] codec reset #${st.codecResets} (state=${decoder.decoderState.value}, decoded=${st.framesDecoded}, dropped=${st.framesDropped})")
                }
                lastResets = st.codecResets
            }
        }
        scope.launch {
            var last: Any? = null
            decoder.decoderState.collect { s -> if (s != last) { log("[VIDEO] decoder state -> $s"); last = s } }
        }
        scope.launch {
            decoder.stats.collect { st ->
                if (st.width > 0 && st.height > 0 &&
                    (st.width != _status.value.videoWidth || st.height != _status.value.videoHeight)) {
                    log("[VIDEO] decoded (crop-corrected) ${st.width}x${st.height} via ${st.decoderName}")
                    _status.update { it.copy(videoWidth = st.width, videoHeight = st.height) }
                }
            }
        }
        // Keep the permission countdown on screen current.
        scope.launch {
            while (isActive) {
                delay(1_000)
                val hint = permission.arbiter.uiHint(SystemClock.uptimeMillis())
                if (hint != _status.value.permissionHint) _status.update { it.copy(permissionHint = hint) }
            }
        }
        log("[APP] CPC200 backend init: request ${config.width}x${config.height}@${config.fps} dpi=${config.dpi}; network: none")
        supervisor.start()
    }

    /** Called by the activity (onCreate / onNewIntent / onStart). Idempotent. */
    fun ensureRunning(reason: String) {
        supervisor.start()
        supervisor.connect(reason)
    }

    /** USB_DEVICE_ATTACHED delivered to the activity (launch or new intent). */
    fun onAttachIntent(device: UsbDevice?) {
        if (device == null) return
        log("[USB_EVENT] ATTACHED (activity intent) ${device.deviceName} ${Cpc200UsbIds.describe(device.vendorId, device.productId)}")
        handleAttach(device)
    }

    private val usbEvents = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            @Suppress("DEPRECATION")
            val dev: UsbDevice = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE) ?: return
            val id = Cpc200UsbIds.describe(dev.vendorId, dev.productId)
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    log("[USB_EVENT] ATTACHED ${dev.deviceName} $id")
                    if (Cpc200UsbIds.matches(dev.vendorId, dev.productId)) handleAttach(dev)
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    log("[USB_EVENT] DETACHED ${dev.deviceName} $id")
                    permission.onDetached(dev.deviceName)
                    if (link?.path == dev.deviceName) supervisor.onConnectionLost("dongle detached ${dev.deviceName}")
                }
            }
        }
    }

    private fun handleAttach(device: UsbDevice) {
        if (!Cpc200UsbIds.matches(device.vendorId, device.productId)) return
        attachJob?.cancel()
        attachJob = scope.launch {
            delay(ATTACH_DEBOUNCE_MS)
            val current = link
            if (current != null && current.path == device.deviceName && driver?.isRunning == true) {
                log("[USB] ${device.deviceName} attach for the link we already hold - ignoring")
                return@launch
            }
            val waiting = permission.arbiter.waitingFor
            if (waiting != null && waiting != device.deviceName) {
                // The running attempt is bound to a stale instance; restart for the live one now.
                log("[USB] ${device.deviceName} attached while waiting on stale $waiting - restarting attempt")
                supervisor.restart("usb-attach-stale", settle = false)
                return@launch
            }
            supervisor.connect("usb-attach ${device.deviceName}", skipIfHealthy = false)
        }
    }

    // ------------------------------------------------------------------ supervisor hooks

    private val hooks = object : SupervisorHooks {
        override suspend fun connect(): ConnectResult = connectOnce()
        override fun teardown() = teardownSession()
        override fun markDisconnected() {
            _status.update {
                if (it.phase == Cpc200Phase.BLOCKED) it
                else it.copy(phase = Cpc200Phase.IDLE, phone = null)
            }
        }
        override fun snapshot(nowMs: Long): WatchdogSnapshot {
            val d = driver
            return WatchdogSnapshot(
                wanted = supervisor.isWanted,
                attemptActive = supervisor.isAttemptActive,
                reconnectPending = supervisor.isReconnectPending,
                disconnected = d == null || !d.isRunning,
                streaming = lastVideoMs > 0 && nowMs - lastVideoMs < 60_000,
                adapterStartedAtMs = d?.startedAtMs?.get() ?: 0L,
                lastRxMs = d?.lastRxMs?.get() ?: 0L,
                nowMs = nowMs,
            )
        }
        override fun log(message: String) = Cpc200Session.log(message)
        override fun onRetryScheduled(result: ConnectResult, delayMs: Long) {
            val secs = (delayMs + 999) / 1000
            val text = when (result) {
                ConnectResult.NO_DEVICE -> "Waiting for the CarPlay dongle on USB. Checking again in ${secs}s (immediately if it is plugged in)."
                ConnectResult.NO_PROTOCOL_INTERFACE -> "The dongle is in U-Disk (storage) mode and has no CarPlay interface. " +
                    "This app cannot switch it over USB. Unplug and replug it, or change its U-Disk setting once from its own web page on a phone. Checking again in ${secs}s."
                ConnectResult.PERMISSION_DENIED -> "USB access was declined. Asking again in ${secs}s."
                ConnectResult.PERMISSION_RETRY -> "Asking for USB access again."
                ConnectResult.FAILED -> "Could not start the dongle. Retrying in ${secs}s."
                ConnectResult.CONNECTED -> "Connected"
            }
            _status.update {
                it.copy(
                    phase = if (result == ConnectResult.NO_PROTOCOL_INTERFACE) Cpc200Phase.BLOCKED else Cpc200Phase.SEARCHING,
                    detail = text,
                )
            }
        }
    }

    private fun setStatus(phase: Cpc200Phase, detail: String, path: String? = _status.value.devicePath) {
        _status.update { it.copy(phase = phase, detail = detail, devicePath = path) }
    }

    private suspend fun connectOnce(): ConnectResult {
        setStatus(Cpc200Phase.SEARCHING, "Looking for the CarPlay dongle on USB", path = null)
        val devices = runCatching { usbManager.deviceList.values.toList() }.getOrDefault(emptyList())
        val infos = devices.map { it.toInfo() }
        val bus = if (infos.isEmpty()) "(empty)" else infos.joinToString(" | ")
        if (bus != lastBusSnapshot) {
            lastBusSnapshot = bus
            log("[USB_BUS] $bus")
        }
        val pick = Cpc200UsbSelection.pick(infos) ?: return ConnectResult.NO_DEVICE
        val device = devices.first { it.deviceName == pick.path }
        val path = device.deviceName
        when (val kind = Cpc200UsbSelection.classify(pick)) {
            Cpc200UsbSelection.Kind.PROTOCOL -> {}
            Cpc200UsbSelection.Kind.STORAGE_ONLY -> {
                log("[USB] $path ${pick.id} exposes only mass storage (U-Disk mode): $pick")
                return ConnectResult.NO_PROTOCOL_INTERFACE
            }
            else -> {
                log("[USB] $path ${pick.id} has no usable interface ($kind): $pick")
                return ConnectResult.FAILED
            }
        }

        setStatus(Cpc200Phase.WAITING_PERMISSION, "Asking for USB access to the dongle", path)
        _status.update { it.copy(permissionHint = permission.arbiter.uiHint(SystemClock.uptimeMillis())) }
        val decision = permission.obtain(device)
        _status.update { it.copy(permissionHint = permission.arbiter.uiHint(SystemClock.uptimeMillis())) }
        when (decision) {
            PermissionDecision.GRANTED -> {}
            PermissionDecision.DENIED -> return ConnectResult.PERMISSION_DENIED
            PermissionDecision.NONE -> return ConnectResult.FAILED
            else -> return ConnectResult.PERMISSION_RETRY
        }

        setStatus(Cpc200Phase.STARTING, "Opening the dongle", path)
        val l = Cpc200UsbLink.open(usbManager, device, ::log) ?: return ConnectResult.FAILED
        link = l
        videoAdapter.reset("new session on $path")
        feedQueue.clear()
        var self: Cpc200AdapterDriver? = null
        val d = Cpc200AdapterDriver(
            link = l,
            config = config,
            log = ::log,
            onMessage = { m -> if (driver === self) onMessage(m) },
            // Only the CURRENT driver may tear the session down; a late report from a previous
            // session's thread must not kill the new one.
            onLinkDead = { reason -> if (driver === self) supervisor.onConnectionLost("$path: $reason") },
            nowMs = { SystemClock.uptimeMillis() },
        )
        self = d
        driver = d
        d.start(scope) // heartbeat first, then init
        Thread({ d.runReadLoop() }, "Cpc200-UsbRead").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY
            start()
        }
        setStatus(Cpc200Phase.WAITING_PHONE, "Dongle ready. Waiting for the iPhone to connect to it.", path)
        return ConnectResult.CONNECTED
    }

    private fun teardownSession() {
        if (::audio.isInitialized) audio.reset()
        Cpc200MediaSession.setPlaying(false)
        keyframeIntervalJob?.cancel()
        keyframeIntervalJob = null
        driver?.stop()
        driver = null
        link?.close()
        link = null
        feedQueue.clear()
        lastVideoMs = 0L
        phoneType = null
    }

    // ------------------------------------------------------------------ messages (USB read thread)

    private fun onMessage(m: Cpc200Message) {
        when (m) {
            is Cpc200Message.Video -> onVideo(m)
            is Cpc200Message.Plugged -> {
                log("[PLUGGED] phoneType=${m.phoneType}(${m.phoneTypeRaw}) wifi=${m.wifi} transport=${m.transport} " +
                    "rawLen=${m.payloadSize} raw=${m.payloadHex} path=${link?.path}")
                phoneType = m.phoneType
                _status.update {
                    it.copy(phase = Cpc200Phase.WAITING_VIDEO, detail = "iPhone connected (${m.transport}). Waiting for video.",
                        phone = "${m.phoneType.name.lowercase()} ${m.transport}")
                }
                if (m.phoneType == Cpc200PhoneType.CARPLAY) startKeyframeInterval()
                sendNightMode("phone connected")
                requestKeyframe("phone plugged")
                supervisor.onHealthy()
            }
            Cpc200Message.Unplugged -> {
                log("[PLUGGED] UNPLUGGED (phone left the dongle) path=${link?.path}")
                keyframeIntervalJob?.cancel()
                phoneType = null
                videoAdapter.markDiscontinuity("phone unplugged")
                _status.update { it.copy(phase = Cpc200Phase.WAITING_PHONE, detail = "iPhone disconnected from the dongle. Waiting for it to reconnect.", phone = null) }
            }
            is Cpc200Message.Opened -> {
                sendNightMode("session start")
                log("[PROTO] OPEN ack ${m.width}x${m.height}@${m.fps} format=${m.format} packetMax=${m.packetMax} iBox=${m.iBox} phoneMode=${m.phoneMode}")
            }
            is Cpc200Message.Command -> {
                log("[CMD] from dongle ${m.command}(${m.id})")
                audio.onCommand(m.command)
            }
            is Cpc200Message.Phase -> log("[PROTO] phase=${m.phase}")
            is Cpc200Message.Text -> log("[BOX] ${m.type}: ${m.text}")
            is Cpc200Message.Audio -> {
                audio.onAudio(m)
                when {
                    m.audioCommand == Cpc200AudioCommand.MEDIA_START -> Cpc200MediaSession.setPlaying(true)
                    m.audioCommand == Cpc200AudioCommand.MEDIA_STOP -> Cpc200MediaSession.setPlaying(false)
                    m.pcm != null && m.audioType == Cpc200AudioStream.MEDIA -> Cpc200MediaSession.setPlaying(true)
                }
            }
            is Cpc200Message.MediaData -> when {
                m.albumCover != null -> Cpc200MediaSession.onAlbumCover(m.albumCover)
                m.fields.isNotEmpty() -> Cpc200MediaSession.onNowPlaying(m.fields)
                else -> {}
            }
            is Cpc200Message.Other -> if (loggedOnce.add("other:${m.typeId}")) {
                log("[PROTO] unhandled type=0x${m.typeId.toString(16)} (${m.type}) len=${m.payloadSize}")
            }
        }
    }

    private fun onVideo(v: Cpc200Message.Video) {
        val r = videoAdapter.onVideo(v)
        if (r.resolutionChanged) decoderResetPending = true
        if (r.requestKeyframe) sendFrameCommand("video adapter")
        val f = r.frame ?: return
        val now = SystemClock.uptimeMillis()
        if (lastVideoMs == 0L) {
            log("[VIDEO] first frame into decoder ${f.width}x${f.height} ${f.data.size}B flags=0x${f.flags.toString(16)}")
            startStartupTimeline()
            setStatus(Cpc200Phase.STREAMING, "CarPlay")
            supervisor.onHealthy()
        }
        lastVideoMs = now
        if (!feedQueue.offer(f)) {
            feedQueue.clear()
            log("[VIDEO] decoder feed queue full ($FEED_QUEUE) - dropped backlog")
            if (videoAdapter.markDiscontinuity("feed queue overflow")) sendFrameCommand("feed overflow")
        }
    }

    private fun startFeedThread() {
        Thread({
            while (true) {
                val f = try { feedQueue.poll(1, TimeUnit.SECONDS) } catch (_: InterruptedException) { null } ?: continue
                try {
                    if (decoderResetPending) {
                        decoderResetPending = false
                        log("[VIDEO] decoder reset for resolution change -> ${f.width}x${f.height}")
                        decoder.release()
                        videoAdapter.forceConfigOnNextIdr()
                    }
                    decoder.onFrame(f)
                } catch (t: Throwable) {
                    log("[VIDEO] decoder.onFrame threw ${t.javaClass.simpleName}: ${t.message}")
                }
            }
        }, "Cpc200-VideoFeed").apply { isDaemon = true; start() }
    }

    private fun startKeyframeInterval() {
        if (keyframeIntervalJob?.isActive == true) return
        keyframeIntervalJob = scope.launch {
            while (isActive) {
                delay(CARPLAY_KEYFRAME_INTERVAL_MS)
                driver?.sendCommand(Cpc200Command.FRAME)
            }
        }
    }

    @Volatile private var lastFrameCmdMs = 0L

    private fun requestKeyframe(reason: String) {
        val now = SystemClock.uptimeMillis()
        if (now - lastFrameCmdMs < 1_000) return
        sendFrameCommand(reason)
    }

    private fun sendFrameCommand(reason: String) {
        val d = driver ?: return
        lastFrameCmdMs = SystemClock.uptimeMillis()
        val ok = d.sendCommand(Cpc200Command.FRAME)
        log("[VIDEO] keyframe request ($reason) -> ${if (ok) "sent" else "FAILED"}")
    }

    // ------------------------------------------------------------------ night mode + Siri

    private fun isNight(c: Configuration): Boolean =
        (c.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    private fun sendNightMode(reason: String) {
        val d = driver ?: return
        val n = night
        val ok = Cpc200Serializer.nightMode(n).all { d.send(it) }
        log("[NIGHT] ${if (n) "night" else "day"} ($reason) -> ${if (ok) "sent" else "FAILED"}")
    }

    /** Ask the iPhone for Siri (COMMAND SIRI). Returns false when no phone is connected. */
    fun requestSiri(source: String): Boolean {
        val d = driver
        if (d == null || phoneType == null) {
            log("[VOICE] Siri request from $source ignored: no iPhone connected")
            return false
        }
        val ok = d.sendCommand(Cpc200Command.SIRI)
        log("[VOICE] Siri request from $source -> ${if (ok) "sent" else "FAILED"}")
        return ok
    }

    /** Which app the car uses as its digital assistant (best effort; may be unreadable). */
    fun assistantStatus(): String = runCatching {
        val v = android.provider.Settings.Secure.getString(appContext.contentResolver, "voice_interaction_service")
        when {
            v.isNullOrEmpty() -> "unknown"
            v.startsWith(appContext.packageName + "/") -> "OAL CarPlay"
            else -> v.substringBefore('/')
        }
    }.getOrDefault("unknown")

    // ------------------------------------------------------------------ diagnostics

    private var timelineJob: Job? = null

    /** Snapshot video health at +1, +3, +10 and +30 s after the first frame: where flicker shows. */
    private fun startStartupTimeline() {
        timelineJob?.cancel()
        val t0 = SystemClock.uptimeMillis()
        timelineJob = scope.launch {
            for (at in longArrayOf(1_000, 3_000, 10_000, 30_000)) {
                delay((t0 + at - SystemClock.uptimeMillis()).coerceAtLeast(0))
                val st = decoder.stats.value
                log("[VIDEO] t+${at / 1000}s fps=${"%.1f".format(st.fps)} decoded=${st.framesDecoded} dropped=${st.framesDropped} " +
                    "resets=${st.codecResets} gaps>50ms=${videoAdapter.gapDrops} maxGap=${videoAdapter.maxGapMs}ms " +
                    "kfReq=${videoAdapter.keyframeRequests} cfgSuppressed=${videoAdapter.configFlagsSuppressed} pts=${videoAdapter.ptsSource} " +
                    "state=${decoder.decoderState.value}")
            }
        }
    }

    private fun installCrashRecorder() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching {
                val trace = e.stackTrace.take(12).joinToString(" | ")
                logFile?.appendNow("${java.time.LocalTime.now()} [CRASH] thread=${t.name} ${e.javaClass.name}: ${e.message} at $trace")
            }
            previous?.uncaughtException(t, e)
        }
    }

    /** The previous run's log (survives restarts/crashes/power cuts). */
    fun previousRunLog(): List<String> = logFile?.readPrevious() ?: emptyList()

    /** Live numbers for the diagnostics screen. */
    fun statsSnapshot(): List<Pair<String, String>> {
        val d = driver
        val st = decoder.stats.value
        val s = _status.value
        val now = SystemClock.uptimeMillis()
        return buildList {
            add("Phase" to s.phase.name)
            add("USB" to (link?.path ?: "-"))
            add("Phone" to (s.phone ?: "-"))
            add("Heartbeats" to (d?.heartbeatsSent?.get()?.toString() ?: "-"))
            add("Last RX" to (d?.lastRxMs?.get()?.takeIf { it > 0 }?.let { "${now - it} ms ago" } ?: "-"))
            add("RX" to (d?.let { "${it.framesReceived.get()} frames / ${it.bytesReceived.get() / 1024} KB" } ?: "-"))
            add("Video" to "${st.width}x${st.height} ${"%.1f".format(st.fps)} fps ${st.decoderName.ifEmpty { "-" }}")
            add("Decoded/dropped" to "${st.framesDecoded} / ${st.framesDropped}  resets=${st.codecResets}")
            add("Gaps" to ">50ms=${videoAdapter.gapDrops} max=${videoAdapter.maxGapMs}ms kfReq=${videoAdapter.keyframeRequests}")
            add("PTS" to videoAdapter.ptsSource)
            if (::audio.isInitialized) {
                add("Audio" to audio.activePurposes.joinToString().ifEmpty { "idle" })
                add("Focus" to audio.focusHeld.joinToString().ifEmpty { "none" })
                add("Mic" to (audio.micDecodeType?.let { "on decodeType=$it" } ?: if (audio.micPermissionGranted) "off" else "NO PERMISSION"))
                audio.underruns.takeIf { it.isNotEmpty() }?.let { add("Underruns" to it.entries.joinToString { (k, v) -> "$k=$v" }) }
            }
            add("Media" to if (Cpc200MediaSession.playing) "playing" else "paused")
            add("Night mode" to if (night) "night" else "day")
            add("Car assistant" to assistantStatus())
            add("Retries" to supervisor.attemptCount.toString())
        }
    }

    // ------------------------------------------------------------------ surface + touch (main thread)

    fun onSurfaceCreated(surface: Surface, width: Int, height: Int) {
        log("[SURFACE] created ${width}x$height")
        decoder.attach(surface, width, height)
        requestKeyframe("surface created")
    }

    fun onSurfaceChanged(width: Int, height: Int) {
        log("[SURFACE] changed ${width}x$height")
    }

    fun onSurfaceDestroyed() {
        log("[SURFACE] destroyed (decoder keeps codec, input paused)")
        decoder.detach()
    }

    fun sendTouch(points: List<Cpc200Serializer.TouchPoint>) {
        driver?.send(Cpc200Serializer.multiTouch(points))
    }
}
