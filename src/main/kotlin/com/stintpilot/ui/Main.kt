package com.stintpilot.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.stintpilot.assist.CarCategory
import com.stintpilot.auth.WebViewPkceRequest
import com.stintpilot.auth.DeviceCodePollStatus
import com.stintpilot.auth.DeviceCodePrompt
import com.stintpilot.auth.XboxAuth
import com.stintpilot.input.DriftInputLoop
import com.stintpilot.input.GamepadState
import com.stintpilot.input.InputChannel
import com.stintpilot.input.PhysicalPad
import com.stintpilot.input.RumbleOutput
import com.stintpilot.input.VibrationParser
import com.stintpilot.input.VibrationReport
import com.stintpilot.input.WebRtcInputTransportSink
import com.stintpilot.latency.OsHints
import com.stintpilot.settings.DriftSettings
import com.stintpilot.settings.ProfilePrefs
import com.stintpilot.settings.ResolutionTier
import com.stintpilot.strategy.ConditionSchedule
import com.stintpilot.strategy.F1TrackCatalog
import com.stintpilot.strategy.MarkerStore
import com.stintpilot.strategy.RaceCheckpoint
import com.stintpilot.strategy.RawCapturePolicy
import com.stintpilot.strategy.StintHub
import com.stintpilot.strategy.StintSessionLog
import com.stintpilot.strategy.TunableSnapshot
import com.stintpilot.strategy.TunableType
import com.stintpilot.strategy.TunablesRegistry
import com.stintpilot.stream.HomeConsoleSource
import com.stintpilot.stream.PeerManager
import com.stintpilot.stream.StreamSession
import com.stintpilot.telemetry.NetInfo
import com.stintpilot.telemetry.TelemetryReceiver
import com.stintpilot.util.Diag
import com.stintpilot.util.PhoneHealthMonitor
import com.stintpilot.util.CrashLog
import com.stintpilot.util.StintLogSink
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

private data class ActiveDriveSession(
    val consoleId: String,
    val consoleName: String,
    val sessionHost: String,
    val sessionPath: String,
    val activeTier: ResolutionTier,
    val practiceMode: Boolean
)

fun main() {
    CrashLog.install()
    try {
        runApp()
    } catch (t: Throwable) {
        CrashLog.fatal(t)
        kotlin.system.exitProcess(1)
    }
}

private fun runApp() = application {
    DriftSettings.init()
    ProfilePrefs.init()

    val auth = remember { XboxAuth() }
    val streamSession = remember { StreamSession(auth) }

    var activeSession by remember { mutableStateOf<ActiveDriveSession?>(null) }

    var consoles by remember { mutableStateOf<List<ConsoleEntry>>(emptyList()) }
    var authStatus by remember { mutableStateOf("Not signed in") }
    var signedIn by remember { mutableStateOf(false) }
    var deviceCode by remember { mutableStateOf<String?>(null) }
    var devicePrompt by remember { mutableStateOf<DeviceCodePrompt?>(null) }
    var pkceRequest by remember { mutableStateOf<WebViewPkceRequest?>(null) }
    var pkceRedirectInput by remember { mutableStateOf("") }
    var sessionStatus by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val signInGeneration = remember { AtomicLong(0L) }

    fun refreshAuthSummary() {
        signedIn = auth.tokenStore.isXhomeValid() || auth.tokenStore.hasRefreshToken()
        authStatus = when {
            auth.tokenStore.isXhomeValid() -> "Signed in (Xbox Remote Play ready)"
            auth.tokenStore.hasRefreshToken() -> "Signed in (refreshing token on demand)"
            else -> "Not signed in"
        }
    }

    fun refreshConsolesAsync() {
        busy = true
        sessionStatus = "Fetching Xbox consoles..."
        Thread {
            runCatching {
                streamSession.fetchConsoles()
            }.onSuccess { list ->
                consoles = list.map { c ->
                    c
                }
                refreshAuthSummary()
                sessionStatus = if (list.isEmpty()) "No consoles found on account." else "Found ${list.size} console(s)."
                busy = false
            }.onFailure { err ->
                refreshAuthSummary()
                sessionStatus = "Console list failed: ${err.message}"
                busy = false
            }
        }.start()
    }

    fun startDeviceCodeSignInAsync() {
        val gen = signInGeneration.incrementAndGet()
        busy = true
        deviceCode = null
        sessionStatus = "Requesting Xbox device code..."
        Thread {
            runCatching {
                val prompt = auth.beginDeviceCodeSignIn(openBrowser = false)
                if (signInGeneration.get() != gen) return@Thread
                devicePrompt = prompt
                deviceCode = prompt.userCode
                auth.copyCodeToClipboard(prompt.userCode)
                auth.openVerificationUrl(prompt.verificationUriComplete ?: prompt.verificationUri)
                sessionStatus = "Enter code ${prompt.userCode} in browser (copied to clipboard)..."

                val deadlineMs = System.currentTimeMillis() + prompt.expiresInSec * 1000L
                val intervalMs = (prompt.intervalSec.coerceAtLeast(3)) * 1000L
                while (System.currentTimeMillis() < deadlineMs && signInGeneration.get() == gen) {
                    Thread.sleep(intervalMs)
                    if (signInGeneration.get() != gen) return@Thread
                    when (val res = auth.pollDeviceCodeStep(prompt.deviceCode)) {
                        is DeviceCodePollStatus.Authorized -> {
                            deviceCode = null
                            devicePrompt = null
                            refreshAuthSummary()
                            refreshConsolesAsync()
                            return@Thread
                        }
                        is DeviceCodePollStatus.Pending -> Unit
                        is DeviceCodePollStatus.SlowDown -> Thread.sleep(2000L)
                        is DeviceCodePollStatus.Failed -> {
                            deviceCode = null
                            devicePrompt = null
                            sessionStatus = "Sign-in failed: ${res.reason}"
                            busy = false
                            return@Thread
                        }
                    }
                }
                if (signInGeneration.get() == gen) {
                    deviceCode = null
                    devicePrompt = null
                    sessionStatus = "Sign-in timed out."
                    busy = false
                }
            }.onFailure { err ->
                if (signInGeneration.get() == gen) {
                    deviceCode = null
                    devicePrompt = null
                    sessionStatus = "Device code error: ${err.message}"
                    busy = false
                }
            }
        }.start()
    }

    fun startBrowserPkceSignIn() {
        val req = auth.prepareWebViewPkceSignIn()
        pkceRequest = req
        pkceRedirectInput = ""
        auth.openVerificationUrl(req.authorizeUrl)
    }

    fun launchStream(console: ConsoleEntry) {
        busy = true
        sessionStatus = "Starting Remote Play session on ${console.name}..."
        Thread {
            runCatching {
                val source = HomeConsoleSource(console.serverId, console.name, streamSession, wakeBeforePlay = true)
                source.startSession(DriftSettings.resolutionTier) { msg -> sessionStatus = msg }
                activeSession = ActiveDriveSession(
                    consoleId = console.serverId,
                    consoleName = console.name,
                    sessionHost = streamSession.sessionHost,
                    sessionPath = streamSession.sessionPath,
                    activeTier = streamSession.activeTier,
                    practiceMode = false
                )
                sessionStatus = null
                busy = false
            }.onFailure { err ->
                sessionStatus = "Stream start failed: ${err.message}"
                busy = false
            }
        }.start()
    }

    LaunchedEffect(Unit) {
        refreshAuthSummary()
        if (auth.tokenStore.hasRefreshToken() || auth.tokenStore.isXhomeValid()) {
            refreshConsolesAsync()
        }
    }

    Window(
        onCloseRequest = ::exitApplication,
        title = if (activeSession != null) "StintPilot PC — ${activeSession!!.consoleName}" else "StintPilot PC — Xbox Remote Play Bridge",
        state = rememberWindowState(width = 1200.dp, height = 820.dp)
    ) {
        LaunchedEffect(Unit) { CrashLog.note("window opened") }
        val colorScheme = darkColorScheme(
            primary = Color(0xFF35D099),
            background = Color(0xFF0D1015),
            surface = Color(0xFF131820),
            surfaceVariant = Color(0xFF1C232E)
        )
        MaterialTheme(colorScheme = colorScheme) {
            Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                val session = activeSession
                if (session == null) {
                    HomeScreen(
                        consoles = consoles,
                        authStatus = authStatus,
                        signedIn = signedIn,
                        deviceCode = deviceCode,
                        sessionStatus = sessionStatus,
                        busy = busy,
                        onSignIn = { startDeviceCodeSignInAsync() },
                        onBrowserPkceSignIn = { startBrowserPkceSignIn() },
                        onCopyDeviceCode = {
                            deviceCode?.let { code ->
                                auth.copyCodeToClipboard(code)
                                sessionStatus = "Copied code $code to clipboard."
                            }
                        },
                        onReopenDeviceCodeBrowser = {
                            val p = devicePrompt
                            if (p != null) {
                                auth.copyCodeToClipboard(p.userCode)
                                auth.openVerificationUrl(p.verificationUriComplete ?: p.verificationUri)
                            }
                        },
                        onCancelSignIn = {
                            signInGeneration.incrementAndGet()
                            deviceCode = null
                            devicePrompt = null
                            busy = false
                            sessionStatus = "Sign-in cancelled."
                        },
                        onSignOut = {
                            signInGeneration.incrementAndGet()
                            auth.signOut()
                            consoles = emptyList()
                            deviceCode = null
                            devicePrompt = null
                            pkceRequest = null
                            busy = false
                            sessionStatus = null
                            refreshAuthSummary()
                        },
                        onRefreshConsoles = { refreshConsolesAsync() },
                        onLaunchDriftStream = { c -> launchStream(c) },
                        onLaunchPracticeMode = {
                            activeSession = ActiveDriveSession(
                                consoleId = "",
                                consoleName = "Practice Mode",
                                sessionHost = "",
                                sessionPath = "",
                                activeTier = ResolutionTier.P720,
                                practiceMode = true
                            )
                        }
                    )

                    val activePkce = pkceRequest
                    if (activePkce != null) {
                        AlertDialog(
                            onDismissRequest = { pkceRequest = null },
                            title = { Text("Browser PKCE Sign-In") },
                            text = {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text("Sign in in the browser window that just opened, then paste the final redirect URL (https://login.live.com/oauth20_desktop.srf?code=...) below:")
                                    OutlinedTextField(
                                        value = pkceRedirectInput,
                                        onValueChange = { pkceRedirectInput = it },
                                        label = { Text("Redirect URL") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                            },
                            confirmButton = {
                                val req = activePkce
                                Button(onClick = {
                                    val rawUrl = pkceRedirectInput.trim()
                                    pkceRequest = null
                                    busy = true
                                    sessionStatus = "Completing PKCE sign-in..."
                                    Thread {
                                        val (ok, msg) = auth.handleRedirectUriWithMessage(rawUrl)
                                        if (ok) {
                                            refreshAuthSummary()
                                            refreshConsolesAsync()
                                        } else {
                                            sessionStatus = "PKCE sign-in failed: $msg"
                                            busy = false
                                        }
                                    }.start()
                                }) { Text("Complete Sign-In") }
                            },
                            dismissButton = {
                                TextButton(onClick = { pkceRequest = null }) { Text("Cancel") }
                            }
                        )
                    }
                } else {
                    DriftDriveView(
                        sessionSpec = session,
                        auth = auth,
                        onLeave = { activeSession = null }
                    )
                }
            }
        }
    }
}

@Composable
private fun DriftDriveView(
    sessionSpec: ActiveDriveSession,
    auth: XboxAuth,
    onLeave: () -> Unit
) {
    val osHints = remember { OsHints() }
    val rumble = remember { RumbleOutput() }
    val physicalPad = remember { PhysicalPad() }
    val telemetryReceiver = remember { TelemetryReceiver() }
    val stintHub = remember { StintHub() }
    val markerStore = remember { MarkerStore() }
    val conditionSchedule = remember { ConditionSchedule() }
    val telemetryExec = remember {
        Executors.newSingleThreadExecutor { r -> Thread(r, "udp-ctrl").apply { isDaemon = true } }
    }

    var linkStatus by remember { mutableStateOf(if (sessionSpec.practiceMode) "PRACTICE" else "Connecting...") }
    var rttMs by remember { mutableFloatStateOf(0f) }
    var pendingCheckpoint by remember { mutableStateOf<RaceCheckpoint?>(null) }
    var inputChannelRef by remember { mutableStateOf<InputChannel?>(null) }
    var peerManagerRef by remember { mutableStateOf<PeerManager?>(null) }
    var stintLogRef by remember { mutableStateOf<StintSessionLog?>(null) }

    val inputLoop = remember {
        DriftInputLoop(
            physicalPad = physicalPad,
            inputChannelProvider = { inputChannelRef },
            telemetryReceiver = telemetryReceiver,
            stintHub = stintHub,
            stintLog = null,
            profileStore = ProfilePrefs.store,
            onProfileStoreUpdated = { ProfilePrefs.saveAsync() },
            tunablesSnapshotProvider = { ProfilePrefs.tunables.snapshot },
            bindTableProvider = { gameKind -> ProfilePrefs.bindings.get(gameKind) },
            markerStore = markerStore,
            conditionSchedule = conditionSchedule,
            onShortcutToggleAutoShift = {
                val cur = ProfilePrefs.tunables.snapshot.getBool("autoshift.enabled", false)
                ProfilePrefs.tunables.setValue("autoshift.enabled", !cur, "shortcut", System.currentTimeMillis())
                ProfilePrefs.saveAsync(writeTuningFile = true)
                stintHub.profileReloadRequested = true
            },
            onShortcutShiftNudge = { delta ->
                val cur = ProfilePrefs.tunables.snapshot.getInt("autoshift.rpm_offset", 0)
                ProfilePrefs.tunables.setValue("autoshift.rpm_offset", cur + delta, "shortcut", System.currentTimeMillis())
                ProfilePrefs.saveAsync(writeTuningFile = true)
                stintHub.profileReloadRequested = true
            },
            onCheckpointReady = { cp -> ProfilePrefs.saveRaceCheckpointAsync(cp) },
            onGameKindChanged = { g -> ProfilePrefs.onGameKindChanged(g) }
        )
    }

    DisposableEffect(sessionSpec) {
        val alive = AtomicBoolean(true)
        ProfilePrefs.tunables.markSessionStart()
        stintHub.restoreModeLevels(ProfilePrefs.modeLevels)
        val hintsOk = osHints.applyAll()

        val snap = ProfilePrefs.tunables.snapshot
        val rawPolicy = runCatching {
            RawCapturePolicy.valueOf(snap.getString("log.raw_capture_policy", "AUTO"))
        }.getOrDefault(RawCapturePolicy.AUTO)
        val rawCapMb = snap.getInt("log.raw_cap_mib", 150)
        val csvPartMin = snap.getInt("log.csv_part_minutes", 30)
        val csvGzip = snap.getBool("log.csv_gzip", true)
        val rawWindowS = snap.getInt("log.raw_event_window_s", 30)

        val loadedCp = ProfilePrefs.loadRaceCheckpoint()
        if (loadedCp != null && System.currentTimeMillis() - loadedCp.savedAtWallMs < 6 * 3600 * 1000L) {
            pendingCheckpoint = loadedCp
        }

        val openedLog = StintLogSink.open(
            headerExtra = "single_player_guard=" + stintHub.guardText() + "\n",
            rawPolicy = rawPolicy,
            rawCapMb = rawCapMb,
            csvPartMinutes = csvPartMin,
            csvGzip = csvGzip,
            rawWindowS = rawWindowS
        )
        if (openedLog != null) {
            val (log, path) = openedLog
            stintLogRef = log
            inputLoop.stintLog = log
            telemetryReceiver.stintLog = log
            log.start()
            log.event("session start log=$path")
            log.event("pc_os_hints ok=$hintsOk")
            for (mc in ProfilePrefs.drainPendingMigrationChanges()) {
                log.event("tunable_change key=${mc.key} old=${mc.oldValue} new=${mc.newValue} source=${mc.source}")
            }
            ProfilePrefs.tunables.drainChanges()
            ProfilePrefs.drainLimitChanges()
            log.event("settings_v5 ${buildSettingsV5Json(snap, stintHub.activeGameKind)}")
        }

        telemetryReceiver.stintHub = stintHub
        val initPort = DriftSettings.tuning.assist.telemetryPort
        val initIp = DriftSettings.tuning.assist.telemetryBindIp
        telemetryExec.execute { telemetryReceiver.configure(initPort, initIp) }

        val netWatch = Thread({
            var lastSig = NetInfo.signature()
            while (alive.get()) {
                try {
                    Thread.sleep(2000L)
                } catch (_: InterruptedException) {
                    break
                }
                if (!alive.get()) break
                val sig = NetInfo.signature()
                if (sig != lastSig) {
                    lastSig = sig
                    telemetryExec.execute { telemetryReceiver.restart() }
                }
            }
        }, "net-watch").apply { isDaemon = true; start() }

        val healthWatch = Thread({
            var healthTick = 0
            var settingsDirty = false
            var lastChangeMs = 0L
            while (alive.get()) {
                val curSnap = ProfilePrefs.tunables.snapshot
                val log = stintLogRef
                if (log != null) {
                    for (ch in ProfilePrefs.tunables.drainChanges()) {
                        log.event("tunable_change key=${ch.key} old=${ch.oldValue} new=${ch.newValue} source=${ch.source}")
                        settingsDirty = true
                        lastChangeMs = System.currentTimeMillis()
                    }
                    for (lc in ProfilePrefs.drainLimitChanges()) {
                        log.event("limit_change game=${lc.game} cat=${lc.cat.name} field=${lc.field} old=${lc.oldValue} new=${lc.newValue}")
                        settingsDirty = true
                        lastChangeMs = System.currentTimeMillis()
                    }
                    if (settingsDirty && System.currentTimeMillis() - lastChangeMs >= 1000L) {
                        log.event("settings_v5 ${buildSettingsV5Json(curSnap, stintHub.activeGameKind)}")
                        settingsDirty = false
                    }
                }
                if (healthTick % 5 == 0) {
                    val sample = PhoneHealthMonitor.sample(curSnap)
                    stintHub.phoneBatteryPct = sample.batteryPct
                    stintHub.phoneTempC = sample.tempC
                    stintHub.phoneHealthWarning = sample.warning
                    peerManagerRef?.setStreamAudioMuted(curSnap.getBool("link.mute_stream_audio", false))
                }
                healthTick++
                try {
                    Thread.sleep(1000L)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "pc-health").apply { isDaemon = true; start() }

        if (!sessionSpec.practiceMode) {
            val streamSess = StreamSession(auth).apply {
                if (sessionSpec.sessionHost.isNotBlank() && sessionSpec.sessionPath.isNotBlank()) {
                    restoreExistingSession(sessionSpec.sessionHost, sessionSpec.sessionPath, sessionSpec.activeTier)
                }
            }
            val source = HomeConsoleSource(sessionSpec.consoleId, sessionSpec.consoleName, streamSess, wakeBeforePlay = false)
            val pm = PeerManager(
                consoleId = sessionSpec.consoleId,
                onInputChannelReady = { dc -> inputChannelRef = InputChannel(WebRtcInputTransportSink(dc)) },
                onStatusChanged = { msg -> linkStatus = msg },
                onError = { err ->
                    Diag.log("PeerManager error: $err")
                    linkStatus = err
                },
                onHandshakeCompleted = {
                    linkStatus = "Xbox Live"
                    val muted = ProfilePrefs.tunables.snapshot.getBool("link.mute_stream_audio", false)
                    peerManagerRef?.setStreamAudioMuted(muted)
                },
                onRttUpdated = { rtt -> rttMs = rtt },
                onInputMessage = { bytes ->
                    val report = VibrationReport()
                    if (VibrationParser.parse(bytes, bytes.size, report)) rumble.onReport(report)
                },
                onMediaLevelChanged = { level -> stintHub.activeMediaLevel = level },
                onVideoKbpsUpdated = { kbps -> stintHub.videoKbps = kbps },
                onInputOpen = {
                    if (stintHub.activeMediaLevel == 0) {
                        Thread({
                            var firstPressMs = 0L
                            while (alive.get() && stintHub.activeMediaLevel == 0) {
                                val pressed = stintHub.liveRawLt > 0.25f || stintHub.liveRawRt > 0.25f
                                val echoSeen = inputLoop.latencyEstimator.latencyMs >= 0 ||
                                    stintHub.liveGameLt > 0.05f || stintHub.liveGameRt > 0.05f
                                if (echoSeen) return@Thread
                                val now = System.currentTimeMillis()
                                if (pressed && firstPressMs == 0L) firstPressMs = now
                                if (firstPressMs > 0L && now - firstPressMs >= 3000L) {
                                    stintHub.mediaOffNoEchoPrompt = true
                                    return@Thread
                                }
                                try {
                                    Thread.sleep(100L)
                                } catch (_: InterruptedException) {
                                    return@Thread
                                }
                            }
                        }, "pedal-echo-watch").apply { isDaemon = true }.start()
                    }
                },
                isDrivingProvider = {
                    physicalPad.lt > 0.1f || physicalPad.rt > 0.1f || abs(physicalPad.lx) > 0.15f
                }
            )
            peerManagerRef = pm
            Thread {
                runCatching { pm.start(source, streamSess.keepAlivePulseSeconds) }
                    .onFailure { err ->
                        Diag.log("PeerManager start failed: ${err.message}")
                        linkStatus = "Start failed: ${err.message}"
                    }
            }.start()
        }

        inputLoop.start()

        onDispose {
            alive.set(false)
            healthWatch.interrupt()
            netWatch.interrupt()
            inputLoop.stop()
            inputLoop.stintLog = null
            telemetryReceiver.stintLog = null
            stintLogRef?.stop()
            stintLogRef = null
            telemetryExec.shutdownNow()
            telemetryReceiver.stop()
            rumble.stop()
            peerManagerRef?.releaseFactory()
            peerManagerRef = null
            osHints.release()
        }
    }

    CompositionLocalProvider(LocalPhysicalPad provides physicalPad) {
        Box(Modifier.fillMaxSize()) {
            RaceHud(stintHub, onRetryMediaOn = {
                val nextLevel = (stintHub.activeMediaLevel + 1).coerceIn(1, 2)
                Thread {
                    peerManagerRef?.restartWithMediaLevel(nextLevel)
                }.start()
            })
            StintControls(
                hub = stintHub,
                linkStatus = linkStatus,
                rttMs = rttMs,
                telemetryReceiver = telemetryReceiver,
                physicalPad = physicalPad,
                markerStore = markerStore,
                conditionSchedule = conditionSchedule,
                rumbleOutput = rumble,
                onTestOutputPulse = { buttonBit ->
                    val ch = inputChannelRef ?: return@StintControls
                    Thread {
                        val pressed = GamepadState().apply { buttons = buttonBit }
                        val released = GamepadState()
                        val endNs = System.nanoTime() + 100_000_000L
                        while (System.nanoTime() < endNs) {
                            ch.submitAndPump(pressed, System.nanoTime())
                            Thread.sleep(4L)
                        }
                        repeat(5) {
                            ch.submitAndPump(released, System.nanoTime())
                            Thread.sleep(4L)
                        }
                    }.start()
                },
                onTelemetryPortChanged = { port, ip ->
                    telemetryExec.execute { telemetryReceiver.configure(port, ip) }
                },
                onSelfTest = {
                    val ips = NetInfo.candidates().map { it.ip }
                    Thread { telemetryReceiver.selfTest(ips) }.start()
                },
                onLeave = onLeave,
                modifier = Modifier.align(Alignment.TopCenter)
            )

            pendingCheckpoint?.let { cp ->
                AlertDialog(
                    onDismissRequest = { pendingCheckpoint = null },
                    title = { Text("Resume Previous Race?") },
                    text = {
                        val tName = if (cp.trackId >= 0) F1TrackCatalog.nameFor(cp.trackId) else "unknown track"
                        val cName = cp.stints.lastOrNull()?.compound?.ifBlank { "Unknown" } ?: "Unknown"
                        Text("Found checkpoint at Lap ${cp.currentLap} ($tName, $cName). Resume stint state?")
                    },
                    confirmButton = {
                        Button(onClick = {
                            inputLoop.stintTracker.restoreFromCheckpoint(cp)
                            pendingCheckpoint = null
                        }) { Text("Resume") }
                    },
                    dismissButton = {
                        TextButton(onClick = {
                            ProfilePrefs.clearRaceCheckpointAsync()
                            pendingCheckpoint = null
                        }) { Text("Start Fresh") }
                    }
                )
            }
        }
    }
}

private fun buildSettingsV5Json(snap: TunableSnapshot, activeGame: Int): String {
    val obj = JSONObject()
    obj.put("active_game", activeGame)
    val tun = JSONObject()
    for (def in TunablesRegistry.all) {
        if (def.key.startsWith("safety.") || def.key.startsWith("autoshift.") || def.key.startsWith("tire_save.exit_")) {
            when (def.type) {
                TunableType.BOOL -> tun.put(def.key, snap.getBool(def.key, def.defaultValue as Boolean))
                TunableType.INT -> tun.put(def.key, snap.getInt(def.key, (def.defaultValue as Number).toInt()))
                TunableType.FLOAT -> tun.put(def.key, snap.getFloat(def.key, (def.defaultValue as Number).toFloat()).toDouble())
                TunableType.ENUM, TunableType.STRING -> tun.put(def.key, snap.getString(def.key, def.defaultValue.toString()))
            }
        }
    }
    obj.put("tunables", tun)
    val cat = CarCategory.resolve(DriftSettings.tuning.assist.carCategory, activeGame)
    val lim = ProfilePrefs.store.assistLimits.get(activeGame, cat)
    val limObj = JSONObject()
    limObj.put("category", cat.name)
    limObj.put("wheelspin_enabled", lim.wheelspinEnabled)
    limObj.put("wheelspin_slip_threshold", lim.wheelspinSlipThreshold.toDouble())
    limObj.put("wheelspin_confirm_ms", lim.wheelspinConfirmMs)
    limObj.put("slip_sensitivity", lim.slipSensitivity)
    limObj.put("curb_guard_enabled", lim.curbGuardEnabled)
    limObj.put("curb_guard_holdoff_ms", lim.curbGuardHoldoffMs)
    limObj.put("bump_susp_vel", lim.bumpSuspVel.toDouble())
    limObj.put("understeer_enabled", lim.understeerEnabled)
    limObj.put("understeer_strength", lim.understeerStrength)
    limObj.put("understeer_slip_threshold", lim.understeerSlipThreshold.toDouble())
    limObj.put("understeer_margin", lim.understeerMargin.toDouble())
    limObj.put("understeer_min_speed", lim.understeerMinSpeed.toDouble())
    limObj.put("understeer_straight_steer", lim.understeerStraightSteer.toDouble())
    limObj.put("understeer_deadband_pct", lim.understeerDeadbandPct)
    limObj.put("understeer_attack_per_s", lim.understeerAttackPerS.toDouble())
    limObj.put("steer_demand_cap_strength", lim.steerDemandCapStrength)
    limObj.put("lock_enabled", lim.lockEnabled)
    limObj.put("lock_ratio_threshold", lim.lockRatioThreshold.toDouble())
    limObj.put("lock_trail_ratio_threshold", lim.lockTrailRatioThreshold.toDouble())
    limObj.put("lock_confirm_ms", lim.lockConfirmMs)
    limObj.put("lock_cap_floor", lim.lockCapFloor)
    obj.put("limits", limObj)
    return obj.toString()
}
