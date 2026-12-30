/*
 * DroidLinux - Audio latency mode, microphone preset, and live audio session state.
 * Copyright (C) 2026 DroidLinux Contributors
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.audio

enum class AudioLatencyMode(val key: String, val displayName: String) {
    AUTO("auto", "Auto (Low-latency with fallback)"),
    LOW_LATENCY("low_latency", "Low Latency (AAudio MMAP)"),
    STANDARD("standard", "Standard (Non-MMAP, Samsung safe)");

    companion object {
        fun fromKey(key: String?): AudioLatencyMode =
            entries.firstOrNull { it.key == key } ?: AUTO
    }
}

enum class MicInputPreset(val key: String, val displayName: String) {
    VOICE_COMMUNICATION("voice_communication", "Voice Communication"),
    UNPROCESSED("unprocessed", "Unprocessed (Raw)");

    companion object {
        fun fromKey(key: String?): MicInputPreset =
            entries.firstOrNull { it.key == key } ?: VOICE_COMMUNICATION
    }
}

enum class ActiveAudioSinkTier {
    NONE,
    DIRECT_AUDIO_LOW_LATENCY,
    DIRECT_AUDIO_STANDARD,
    PLAIN_AAUDIO_STANDARD,
}

data class AudioSessionSnapshot(
    val sinkTier: ActiveAudioSinkTier = ActiveAudioSinkTier.NONE,
    val micEnabled: Boolean = false,
    val micActive: Boolean = false,
    val sinkSuspended: Boolean = false,
    val detail: String = "",
)
