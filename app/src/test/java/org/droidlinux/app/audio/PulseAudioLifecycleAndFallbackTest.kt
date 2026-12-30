/*
 * DroidLinux - Unit tests for PulseAudio host lifecycle, Samsung/Exynos AAudio
 * sink-guard fallback ladder, default.pa generation, and DirectAudioRelay controls.
 *
 * Copyright (C) 2026 DroidLinux Contributors
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class PulseAudioLifecycleAndFallbackTest {
    @Test
    fun lifecycleCrashBackoffDowngradesToStandardModeAndCapsRestarts() {
        val killed = mutableListOf<Int>()
        val lifecycle = PulseHostLifecycle(terminate = { killed += it })
        val gen = lifecycle.begin(forceStandardMode = false)

        assertFalse(lifecycle.preferStandardPerformanceMode())
        assertTrue(lifecycle.launch(gen) { 1001 })
        assertTrue(lifecycle.onProcessExited(gen))

        // First startup crash -> 250ms backoff & switches to standard non-MMAP mode
        assertEquals(250L, lifecycle.nextRestartDelayMs(gen))
        assertTrue(lifecycle.preferStandardPerformanceMode())
        assertEquals(1000L, lifecycle.nextRestartDelayMs(gen))
        assertEquals(2000L, lifecycle.nextRestartDelayMs(gen))
        assertEquals(4000L, lifecycle.nextRestartDelayMs(gen))
        // Exceeded MAX_STARTUP_CRASH_RESTARTS -> stops restarting
        assertEquals(-1L, lifecycle.nextRestartDelayMs(gen))

        // Healthy sink recovers immediately with 0ms delay
        val gen2 = lifecycle.begin()
        assertTrue(lifecycle.launch(gen2) { 1002 })
        lifecycle.markSinkReady(lifecycle.currentToken())
        assertTrue(lifecycle.onProcessExited(gen2))
        assertEquals(0L, lifecycle.nextRestartDelayMs(gen2))

        assertTrue(lifecycle.launch(gen2) { 1003 })
        lifecycle.stop()
        assertEquals(listOf(1003), killed)
    }

    @Test
    fun sinkGuardFallsBackFromLowLatencyToDirectAudioStandardForSamsungExynos() {
        val lifecycle = PulseHostLifecycle(terminate = {})
        val gen = lifecycle.begin(forceStandardMode = false)
        assertTrue(lifecycle.launch(gen) { 2001 })
        val token = lifecycle.currentToken()

        val calls = mutableListOf<String>()
        val pactl = object : PactlRunner {
            override fun runCapture(vararg args: String): String? {
                val cmd = args.joinToString(" ")
                calls += cmd
                return when {
                    cmd == "list short sinks" -> "" // DirectAudio did not come up at start
                    cmd.contains("module-directaudio-native-sink") && cmd.contains("performance_mode=1") -> null
                    cmd.startsWith("unload-module ") -> ""
                    cmd.contains("module-directaudio-native-sink") && cmd.contains("performance_mode=0") -> "12\n"
                    cmd == "set-default-sink DirectAudio" -> ""
                    else -> null
                }
            }
        }

        val guard = PulseSinkGuard(lifecycle, pactl, "/tmp/controls", retryDelayMs = 0L, maxAttempts = 2)
        val result = guard.ensureSink(token)

        assertEquals(ActiveAudioSinkTier.DIRECT_AUDIO_STANDARD, result.tier)
        assertTrue(lifecycle.preferStandardPerformanceMode())
        assertTrue(calls.any { it.contains("performance_mode=1") })
        assertTrue(calls.any { it.contains("performance_mode=0") })
    }

    @Test
    fun sinkGuardFallsBackToPlainAAudioSinkWhenDirectAudioFailsCompletely() {
        val lifecycle = PulseHostLifecycle(terminate = {})
        val gen = lifecycle.begin(forceStandardMode = false)
        assertTrue(lifecycle.launch(gen) { 2002 })
        val token = lifecycle.currentToken()

        val pactl = object : PactlRunner {
            override fun runCapture(vararg args: String): String? {
                val cmd = args.joinToString(" ")
                return when {
                    cmd == "list short sinks" -> ""
                    cmd.contains("module-directaudio-native-sink") -> null
                    cmd.startsWith("unload-module ") -> ""
                    cmd.contains("module-aaudio-sink") && cmd.contains("performance_mode=0") -> "15\n"
                    cmd == "set-default-sink AAudioSink" -> ""
                    else -> null
                }
            }
        }

        val guard = PulseSinkGuard(lifecycle, pactl, "/tmp/controls", retryDelayMs = 0L, maxAttempts = 2)
        val result = guard.ensureSink(token)

        assertEquals(ActiveAudioSinkTier.PLAIN_AAUDIO_STANDARD, result.tier)
    }

    @Test
    fun defaultPaContainsSocketDirectAudioIdleSuspendAndMicPipeSource() {
        val pa = PulseAudioComponent.buildDefaultPa(
            socketPath = "/data/user/0/org.droidlinux.app/files/pulseaudio/PS0",
            controlDir = "/data/user/0/org.droidlinux.app/files/pulseaudio/controls",
            performanceMode = "0",
            micFifoPath = "/data/user/0/org.droidlinux.app/files/pulseaudio/mic.fifo",
        )
        assertTrue(pa.contains("module-native-protocol-unix auth-anonymous=1 auth-cookie-enabled=0"))
        assertTrue(pa.contains("module-directaudio-native-sink sink_name=DirectAudio performance_mode=0"))
        assertTrue(pa.contains("module-suspend-on-idle timeout=5"))
        assertTrue(pa.contains("module-pipe-source source_name=DroidLinuxMic"))
        assertTrue(pa.contains("format=s16le rate=48000 channels=1"))
    }

    @Test
    fun directAudioRelayControllerWritesAtomicControlsAndTracksMicLifecycle() {
        val tmpDir = Files.createTempDirectory("droidlinux-audio-test").toFile()
        try {
            val micCtrl = File(tmpDir, "mic-enabled")
            val outCtrl = File(tmpDir, "output-enabled")
            val micEvents = mutableListOf<Boolean>()
            val ctrl = DirectAudioRelayController(micCtrl, outCtrl) { micEvents += it }

            assertTrue(ctrl.setMicEnabled(true))
            assertEquals("1", micCtrl.readText())
            assertTrue(ctrl.setMicEnabled(false))
            assertEquals("0", micCtrl.readText())
            assertTrue(ctrl.setOutputEnabled(false))
            assertEquals("0", outCtrl.readText())

            ctrl.onRelayLogLine("DA-Relay: mic enabled=1")
            ctrl.onRelayLogLine("DA-Relay: mic start 48000Hz")
            assertTrue(ctrl.isMicHot())
            assertEquals(listOf(true), micEvents)

            ctrl.onRelayLogLine("DA-Relay: mic stop idle")
            assertFalse(ctrl.isMicHot())
            assertTrue(ctrl.awaitMicReleased(100L))

            ctrl.onRelayLogLine("DA-Relay: output enabled=0")
            assertTrue(ctrl.isOutputStopped())
            assertTrue(ctrl.awaitOutputStopped(100L))
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
