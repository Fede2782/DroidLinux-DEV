/*
 * DroidLinux - DirectAudio AAudio microphone & output relay component.
 * Adapted from DroidDeck app/src/main/java/com/droiddeck/launcher/audio/DirectAudioRelayComponent.java (GPL-3.0).
 * Copyright (C) 2026 DroidDeck contributors; Modified (C) 2026 DroidLinux Contributors.
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.ContextCompat
import org.droidlinux.app.accel.SessionPart
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * Atomic control-file & relay-log state tracker testable directly on JVM.
 */
class DirectAudioRelayController(
    val micControlFile: File?,
    val outputControlFile: File,
    var onMicEnabledChanged: ((Boolean) -> Unit)? = null,
) {
    private val lock = Object()
    private var micHot = false
    private var outputStopped = false

    fun reset() {
        synchronized(lock) {
            micHot = false
            outputStopped = false
        }
    }

    fun isMicHot(): Boolean = synchronized(lock) { micHot }

    fun isOutputStopped(): Boolean = synchronized(lock) { outputStopped }

    fun setMicEnabled(enabled: Boolean): Boolean {
        val file = micControlFile ?: return false
        return writeAtomicControl(file, enabled)
    }

    fun setOutputEnabled(enabled: Boolean): Boolean {
        synchronized(lock) { outputStopped = false }
        return writeAtomicControl(outputControlFile, enabled)
    }

    fun onRelayLogLine(line: String) {
        if (line == "DA-Relay: output enabled=0") {
            synchronized(lock) {
                outputStopped = true
                lock.notifyAll()
            }
            return
        }
        if (line.startsWith("DA-Relay: mic enabled=")) {
            onMicEnabledChanged?.invoke(line == "DA-Relay: mic enabled=1")
            return
        }
        val started = line.startsWith("DA-Relay: mic start ")
        if (started || line.startsWith("DA-Relay: mic stop ")) {
            synchronized(lock) {
                micHot = started
                lock.notifyAll()
            }
        }
    }

    fun awaitMicReleased(timeoutMs: Long): Boolean = awaitCondition(timeoutMs) { !micHot }

    fun awaitOutputStopped(timeoutMs: Long): Boolean = awaitCondition(timeoutMs) { outputStopped }

    private fun awaitCondition(timeoutMs: Long, done: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        synchronized(lock) {
            while (!done()) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0L) return false
                try {
                    lock.wait(remaining)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
            return true
        }
    }

    companion object {
        fun writeAtomicControl(target: File, enabled: Boolean): Boolean {
            val parent = target.parentFile
            if (parent != null && !parent.isDirectory) parent.mkdirs()
            val tmp = File("${target.path}.new")
            return runCatching {
                tmp.writeText(if (enabled) "1" else "0", StandardCharsets.UTF_8)
                if (!tmp.renameTo(target)) {
                    target.writeText(if (enabled) "1" else "0", StandardCharsets.UTF_8)
                    tmp.delete()
                }
                true
            }.getOrDefault(false)
        }
    }
}

/**
 * Manages the `libdirectaudiorelay.so` host process capturing Android AAudio microphone input
 * (48 kHz mono s16le) into `files/pulseaudio/mic.fifo` with atomic mute/unmute controls.
 */
class DirectAudioRelayComponent(
    private val socketPath: File,
    private val micFifoPath: File?,
) : SessionPart {
    val controller = DirectAudioRelayController(
        micControlFile = micFifoPath?.parentFile?.let { File(it, "mic-enabled") },
        outputControlFile = File(socketPath.parentFile ?: File("."), "output-enabled"),
    )

    @Volatile
    private var relayProcess: java.lang.Process? = null

    override fun start(context: Context) {
        stop()
        controller.reset()
        controller.outputControlFile.delete()

        val binary = File(context.applicationInfo.nativeLibraryDir, BINARY)
        if (!binary.isFile) {
            Log.w(TAG, "libdirectaudiorelay.so not staged yet at ${binary.absolutePath}")
            return
        }

        socketPath.parentFile?.mkdirs()
        socketPath.delete()

        val hasRecordPermission = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED

        val cmd = mutableListOf(
            binary.absolutePath,
            "--socket", socketPath.absolutePath,
            "--log",
            "--output-control", controller.outputControlFile.absolutePath,
        )

        val withMic = hasRecordPermission && micFifoPath != null && controller.setMicEnabled(true)
        if (withMic && micFifoPath != null) {
            cmd += listOf(
                "--mic-fifo", micFifoPath.absolutePath,
                "--mic-control", controller.micControlFile!!.absolutePath,
            )
        } else {
            cmd += listOf("--mic-control", "/dev/null")
        }

        val pb = ProcessBuilder(cmd).apply {
            directory(context.filesDir)
            redirectErrorStream(true)
            environment()["HOME"] = context.filesDir.absolutePath
        }

        val proc = runCatching { pb.start() }.getOrElse {
            Log.w(TAG, "Failed to launch DirectAudio relay", it)
            return
        }
        relayProcess = proc

        Thread({
            runCatching {
                proc.inputStream.bufferedReader(StandardCharsets.UTF_8).forEachLine { line ->
                    Log.i(TAG, line)
                    controller.onRelayLogLine(line)
                }
            }
        }, "directaudio-relay-log").apply {
            isDaemon = true
            start()
        }
    }

    fun setMicEnabled(enabled: Boolean): Boolean = controller.setMicEnabled(enabled)

    fun setOutputEnabled(enabled: Boolean): Boolean = controller.setOutputEnabled(enabled)

    override fun stop() {
        relayProcess?.destroyForcibly()
        relayProcess = null
    }

    override fun isRunning(): Boolean = relayProcess?.isAlive == true

    companion object {
        private const val TAG = "DirectAudioRelay"
        const val BINARY = "libdirectaudiorelay.so"
    }
}
