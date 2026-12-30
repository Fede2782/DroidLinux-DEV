/*
 * DroidLinux - Host PulseAudio server & Samsung/Exynos resilient AAudio sink guard.
 * Adapted from DroidDeck app/src/main/java/com/droiddeck/launcher/audio/PulseAudioComponent.java (GPL-3.0).
 * Copyright (C) 2026 DroidDeck contributors; Modified (C) 2026 DroidLinux Contributors.
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.audio

import android.content.Context
import android.os.Process
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.droidlinux.app.accel.SessionPart
import org.droidlinux.app.prefs.SetupPrefs
import org.droidlinux.app.runtime.GuestWorker
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * Abstracts `pactl` execution so the sink-guard fallback state machine can be unit-tested on JVM.
 */
interface PactlRunner {
    fun runCapture(vararg args: String): String?
    fun runOk(vararg args: String): Boolean = runCapture(*args) != null
}

/**
 * Thread-safe generation, crash-backoff, and standard-mode fallback tracker for the PulseAudio host.
 */
class PulseHostLifecycle(
    private val terminate: (Int) -> Unit = { pid -> Process.killProcess(pid) },
) {
    @Volatile
    var pid: Int = -1
        private set

    private var generation: Long = 0L
    private var launches: Long = 0L
    private var preferStandardMode: Boolean = false
    private var sinkReady: Boolean = false
    private var startupCrashRestarts: Int = 0
    private var guardThread: Thread? = null
    private val commandLock = ReentrantReadWriteLock()

    @Synchronized
    fun begin(forceStandardMode: Boolean = false): Long {
        stop()
        preferStandardMode = forceStandardMode
        sinkReady = false
        startupCrashRestarts = 0
        return generation
    }

    @Synchronized
    fun stop() {
        generation++
        if (pid > 1) terminate(pid)
        pid = -1
        sinkReady = false
        interruptGuard()
    }

    @Synchronized
    fun setGuard(token: Long, thread: Thread) {
        if (token != launches || pid <= 1) return
        interruptGuard()
        guardThread = thread
        thread.start()
    }

    private fun interruptGuard() {
        guardThread?.interrupt()
        guardThread = null
    }

    fun launch(expectedGeneration: Long, launcher: () -> Int): Boolean = commandLock.write {
        synchronized(this) {
            if (expectedGeneration != generation) return@write false
            launches++
            sinkReady = false
            interruptGuard()
            pid = launcher()
            pid > 1
        }
    }

    fun <T> command(token: Long, action: () -> T): T? = commandLock.read {
        if (isLive(token)) action() else null
    }

    @Synchronized
    fun isCurrent(expectedGeneration: Long): Boolean = expectedGeneration == generation

    @Synchronized
    fun currentToken(): Long = launches

    @Synchronized
    fun isLive(token: Long): Boolean = token == launches && pid > 1

    @Synchronized
    fun preferStandardPerformanceMode(): Boolean = preferStandardMode

    @Synchronized
    fun markLowLatencyFailed(token: Long) {
        if (token == launches && pid > 1) preferStandardMode = true
    }

    @Synchronized
    fun markSinkReady(token: Long) {
        if (token == launches && pid > 1) {
            sinkReady = true
            startupCrashRestarts = 0
        }
    }

    @Synchronized
    fun onProcessExited(expectedGeneration: Long): Boolean {
        if (expectedGeneration != generation || pid <= 1) return false
        pid = -1
        interruptGuard()
        return true
    }

    /**
     * Returns 0 for immediate restart of a previously healthy host, a positive exponential backoff
     * while downgrading to standard non-MMAP AAudio mode after startup crashes, or -1 to stop retrying.
     */
    @Synchronized
    fun nextRestartDelayMs(expectedGeneration: Long): Long {
        if (expectedGeneration != generation) return -1L
        if (sinkReady) {
            sinkReady = false
            startupCrashRestarts = 0
            return 0L
        }
        preferStandardMode = true
        if (startupCrashRestarts >= MAX_STARTUP_CRASH_RESTARTS) return -1L
        val delay = STARTUP_RESTART_DELAYS_MS[startupCrashRestarts.coerceAtMost(STARTUP_RESTART_DELAYS_MS.lastIndex)]
        startupCrashRestarts++
        return delay
    }

    companion object {
        const val MAX_STARTUP_CRASH_RESTARTS = 4
        private val STARTUP_RESTART_DELAYS_MS = longArrayOf(250L, 1000L, 2000L, 4000L)
    }
}

/**
 * Pure sink-guard fallback state machine:
 *   1. Verify if DirectAudio came up from default.pa.
 *   2. If not (e.g. Samsung One UI / Exynos 1380 rejecting low-latency MMAP AAudio),
 *      retry DirectAudio low-latency once (if allowed), then downgrade to
 *      module-directaudio-native-sink performance_mode=0 (standard non-MMAP),
 *      and finally fall back to plain module-aaudio-sink performance_mode=0.
 */
class PulseSinkGuard(
    private val lifecycle: PulseHostLifecycle,
    private val pactl: PactlRunner,
    private val controlDir: String,
    private val retryDelayMs: Long = 2000L,
    private val maxAttempts: Int = 5,
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) },
) {
    data class GuardResult(
        val tier: ActiveAudioSinkTier,
        val summary: String,
    )

    fun ensureSink(token: Long): GuardResult {
        val sinks = pactl.runCapture("list", "short", "sinks")
            ?: return GuardResult(ActiveAudioSinkTier.NONE, "PulseAudio daemon did not respond to pactl")

        if (Regex("(?m)(^|\\t)DirectAudio(\\t|$)").containsMatchIn(sinks)) {
            lifecycle.markSinkReady(token)
            val tier = if (lifecycle.preferStandardPerformanceMode()) {
                ActiveAudioSinkTier.DIRECT_AUDIO_STANDARD
            } else {
                ActiveAudioSinkTier.DIRECT_AUDIO_LOW_LATENCY
            }
            return GuardResult(tier, "DirectAudio ready ($tier)")
        }

        for (attempt in 1..maxAttempts) {
            if (!lifecycle.isLive(token)) {
                return GuardResult(ActiveAudioSinkTier.NONE, "Audio host exited during sink recovery")
            }
            if (retryDelayMs > 0L) {
                try {
                    sleeper(retryDelayMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return GuardResult(ActiveAudioSinkTier.NONE, "Sink guard interrupted")
                }
            }
            if (!lifecycle.isLive(token)) break

            if (attempt == 1 && !lifecycle.preferStandardPerformanceMode()) {
                if (loadDirectAudioSink("1")) {
                    lifecycle.markSinkReady(token)
                    return GuardResult(
                        ActiveAudioSinkTier.DIRECT_AUDIO_LOW_LATENCY,
                        "DirectAudio low-latency recovered on attempt $attempt",
                    )
                }
                if (!lifecycle.isLive(token)) break
                lifecycle.markLowLatencyFailed(token)
            }

            if (loadDirectAudioSink("0")) {
                lifecycle.markSinkReady(token)
                return GuardResult(
                    ActiveAudioSinkTier.DIRECT_AUDIO_STANDARD,
                    "DirectAudio standard non-MMAP fallback succeeded on attempt $attempt",
                )
            }

            if (lifecycle.isLive(token) && loadPlainAAudioSink("0")) {
                lifecycle.markSinkReady(token)
                return GuardResult(
                    ActiveAudioSinkTier.PLAIN_AAUDIO_STANDARD,
                    "Plain module-aaudio-sink standard fallback succeeded on attempt $attempt",
                )
            }
        }

        return GuardResult(
            ActiveAudioSinkTier.NONE,
            "All audio sink fallbacks failed after $maxAttempts attempts",
        )
    }

    private fun loadDirectAudioSink(performanceMode: String): Boolean {
        if (performanceMode == "0") {
            pactl.runOk("unload-module", "module-directaudio-native-sink")
        }
        val loaded = pactl.runCapture(
            "load-module",
            "module-directaudio-native-sink",
            "sink_name=DirectAudio",
            "performance_mode=$performanceMode",
            "adaptive=1",
            "decay=0",
            "limiter=1",
            "watchdog=1",
            "volume=1.0",
            "control_dir=$controlDir",
        ) ?: return false

        if (pactl.runOk("set-default-sink", "DirectAudio")) return true
        val moduleId = loaded.trim()
        pactl.runOk(
            "unload-module",
            if (moduleId.matches(Regex("\\d+"))) moduleId else "module-directaudio-native-sink",
        )
        return false
    }

    private fun loadPlainAAudioSink(performanceMode: String): Boolean =
        pactl.runOk(
            "load-module",
            "module-aaudio-sink",
            "sink_name=AAudioSink",
            "sink_properties=module-suspend-on-idle.timeout=-1",
            "performance_mode=$performanceMode",
            "adaptive=1",
            "volume=1.0",
            "control_dir=$controlDir",
        ) && pactl.runOk("set-default-sink", "AAudioSink")
}

/**
 * Manages the Android-hosted PulseAudio daemon (`files/pulseaudio/PS0`) with DirectAudio
 * speaker output, Samsung/Exynos non-MMAP fallback, idle suspension, and microphone pipe source.
 */
class PulseAudioComponent(
    private val micFifoPath: File? = null,
) : SessionPart {
    private val lifecycle = PulseHostLifecycle()
    private val _state = MutableStateFlow(AudioSessionSnapshot())
    val state: StateFlow<AudioSessionSnapshot> = _state.asStateFlow()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var hostProcess: java.lang.Process? = null

    fun workingDir(context: Context): File = File(context.filesDir, "pulseaudio")

    fun socketFile(context: Context): File = File(workingDir(context), SOCKET_NAME)

    fun controlDir(context: Context): File = File(workingDir(context), "controls")

    override fun start(context: Context) {
        val app = context.applicationContext
        appContext = app
        val latencyMode = AudioLatencyMode.fromKey(SetupPrefs(app).getAudioLatencyMode())
        val forceStandard = latencyMode == AudioLatencyMode.STANDARD
        val generation = lifecycle.begin(forceStandardMode = forceStandard)
        startInternal(app, generation)
    }

    private fun startInternal(context: Context, generation: Long) {
        if (!lifecycle.isCurrent(generation)) return
        val dir = workingDir(context).apply { mkdirs() }
        val controls = controlDir(context).apply { mkdirs() }
        val socket = socketFile(context)
        socket.delete()
        micFifoPath?.delete()

        val initialPerfMode = if (lifecycle.preferStandardPerformanceMode()) "0" else "1"
        val paConfig = buildDefaultPa(
            socketPath = socket.absolutePath,
            controlDir = controls.absolutePath,
            performanceMode = initialPerfMode,
            micFifoPath = micFifoPath?.absolutePath,
        )
        File(dir, "default.pa").writeText(paConfig, StandardCharsets.UTF_8)

        val binary = File(context.applicationInfo.nativeLibraryDir, PULSEAUDIO_BINARY)
        if (!binary.isFile) {
            Log.w(TAG, "libpulseaudio.so not staged yet at ${binary.absolutePath}; skipping daemon launch")
            _state.value = _state.value.copy(
                sinkTier = ActiveAudioSinkTier.NONE,
                detail = "libpulseaudio.so pending Stage 3 build bundle",
            )
            return
        }

        val modulesDir = File(dir, "modules/arm64")
        val pb = ProcessBuilder(
            binary.absolutePath,
            "--system=false",
            "--disable-shm=true",
            "--fail=false",
            "-n",
            "--file=default.pa",
            "--daemonize=false",
            "--use-pid-file=false",
            "--exit-idle-time=-1",
            "--log-level=info",
        )
        pb.directory(dir)
        pb.redirectErrorStream(true)
        pb.environment().apply {
            put("LD_LIBRARY_PATH", "/system/lib64:${modulesDir.absolutePath}:${dir.absolutePath}:${context.applicationInfo.nativeLibraryDir}")
            put("HOME", dir.absolutePath)
            put("TMPDIR", dir.absolutePath)
            // Keep GuestWorker binder FD open across PulseAudio's startup FD sweep
            put("PULSE_PASSED_FD", GuestWorker.BINDER_FD_TOKEN)
        }

        val launched = lifecycle.launch(generation) {
            runCatching {
                val proc = pb.start()
                hostProcess = proc
                extractPid(proc)
            }.getOrDefault(-1)
        }
        if (!launched) return

        val token = lifecycle.currentToken()
        val guardThread = Thread({
            val runner = object : PactlRunner {
                override fun runCapture(vararg args: String): String? =
                    lifecycle.command(token) { execPactl(context, *args) }
            }
            val result = PulseSinkGuard(lifecycle, runner, controls.absolutePath).ensureSink(token)
            _state.value = _state.value.copy(sinkTier = result.tier, detail = result.summary)
            Log.i(TAG, result.summary)
        }, "pulse-sink-guard").apply { isDaemon = true }
        lifecycle.setGuard(token, guardThread)

        // Monitor process exit for automatic crash fallback to standard mode
        Thread({
            val proc = hostProcess ?: return@Thread
            val exitCode = runCatching { proc.waitFor() }.getOrDefault(-1)
            if (lifecycle.onProcessExited(generation)) {
                val delayMs = lifecycle.nextRestartDelayMs(generation)
                if (delayMs >= 0L) {
                    Log.w(TAG, "PulseAudio exited ($exitCode); restarting in ${delayMs}ms (standard=${lifecycle.preferStandardPerformanceMode()})")
                    if (delayMs > 0L) {
                        runCatching { Thread.sleep(delayMs) }
                    }
                    startInternal(context, generation)
                } else {
                    _state.value = _state.value.copy(
                        sinkTier = ActiveAudioSinkTier.NONE,
                        detail = "PulseAudio crashed too many times ($exitCode)",
                    )
                }
            }
        }, "pulse-exit-watch").apply {
            isDaemon = true
            start()
        }
    }

    fun setSinkSuspended(suspended: Boolean): Boolean {
        val ctx = appContext ?: return false
        val ok = execPactl(ctx, "suspend-sink", "@DEFAULT_SINK@", suspended.toString()) != null
        if (ok) {
            _state.value = _state.value.copy(sinkSuspended = suspended)
        }
        return ok
    }

    fun setMicSuspended(suspended: Boolean): Boolean {
        if (micFifoPath == null) return true
        val ctx = appContext ?: return false
        return execPactl(ctx, "suspend-source", MIC_SOURCE_NAME, suspended.toString()) != null
    }

    private fun execPactl(context: Context, vararg args: String): String? {
        val dir = workingDir(context)
        val pactl = File(dir, "pactl")
        if (!pactl.isFile || lifecycle.pid <= 1) return null
        val modulesDir = File(dir, "modules/arm64")
        val cmd = listOf(pactl.absolutePath) + args.toList()
        var proc: java.lang.Process? = null
        return try {
            val pb = ProcessBuilder(cmd)
            pb.directory(dir)
            pb.redirectErrorStream(true)
            pb.environment().apply {
                put("LD_LIBRARY_PATH", "/system/lib64:${modulesDir.absolutePath}:${dir.absolutePath}:${context.applicationInfo.nativeLibraryDir}")
                put("HOME", dir.absolutePath)
                put("TMPDIR", dir.absolutePath)
                put("PULSE_SERVER", "unix:${socketFile(context).absolutePath}")
            }
            proc = pb.start()
            val out = proc.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
            if (!proc.waitFor(5, TimeUnit.SECONDS)) {
                proc.destroyForcibly()
                null
            } else if (proc.exitValue() == 0) {
                out
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        } finally {
            if (proc != null && proc.isAlive) proc.destroyForcibly()
        }
    }

    override fun stop() {
        lifecycle.stop()
        hostProcess?.destroyForcibly()
        hostProcess = null
        _state.value = AudioSessionSnapshot()
    }

    override fun isRunning(): Boolean = lifecycle.pid > 1 && (hostProcess?.isAlive == true)

    fun guestEnvironment(context: Context): Map<String, String> = mapOf(
        "PULSE_SERVER" to "unix:/run/pulse/native",
    )

    fun guestBinds(context: Context): List<String> = listOf(
        "${socketFile(context).absolutePath}:/run/pulse/native",
    )

    companion object {
        private const val TAG = "PulseAudio"
        const val SOCKET_NAME = "PS0"
        const val MIC_SOURCE_NAME = "DroidLinuxMic"
        const val PULSEAUDIO_BINARY = "libpulseaudio.so"

        fun buildDefaultPa(
            socketPath: String,
            controlDir: String,
            performanceMode: String,
            micFifoPath: String?,
        ): String = buildString {
            appendLine("load-module module-native-protocol-unix auth-anonymous=1 auth-cookie-enabled=0 socket=\"$socketPath\"")
            appendLine(".nofail")
            appendLine("load-module module-directaudio-native-sink sink_name=DirectAudio performance_mode=$performanceMode adaptive=1 decay=0 limiter=1 watchdog=1 volume=1.0 control_dir=$controlDir")
            appendLine("set-default-sink DirectAudio")
            appendLine("load-module module-suspend-on-idle timeout=5")
            appendLine(".fail")
            if (!micFifoPath.isNullOrBlank()) {
                appendLine("load-module module-pipe-source source_name=$MIC_SOURCE_NAME file=\"$micFifoPath\" format=s16le rate=48000 channels=1 source_properties=module-suspend-on-idle.timeout=-1")
                appendLine("set-default-source $MIC_SOURCE_NAME")
            }
        }

        private fun extractPid(proc: java.lang.Process): Int =
            runCatching {
                val field = proc.javaClass.getDeclaredField("pid")
                field.isAccessible = true
                field.getInt(proc)
            }.getOrDefault(2)
    }
}
