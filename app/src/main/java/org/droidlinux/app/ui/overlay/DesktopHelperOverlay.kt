/*
 * DroidLinux - Minimal non-intrusive Material 3 Expressive floating desktop helper overlay
 * and PC extra-keys bar (Esc, Tab, sticky Ctrl/Alt/Super, arrows, toggleable F1-F12).
 *
 * Copyright (C) 2026 DroidLinux Contributors
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.ui.overlay

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.Mouse
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.VideocamOff
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.droidlinux.app.input.ExtraKeySpec
import org.droidlinux.app.input.SessionTextInput
import org.droidlinux.app.input.TouchMode

@Composable
fun DesktopHelperOverlay(
    touchMode: TouchMode,
    keyboardVisible: Boolean,
    micEnabled: Boolean,
    cameraEnabled: Boolean,
    stickyModifiers: Set<Int>,
    onToggleKeyboard: () -> Unit,
    onToggleTouchMode: () -> Unit,
    onToggleMic: () -> Unit,
    onToggleCamera: () -> Unit,
    onOpenSettings: () -> Unit,
    onRestartSession: () -> Unit,
    onShutdownSession: () -> Unit,
    onExtraKeyPress: (ExtraKeySpec) -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    var showFunctionRow by remember { mutableStateOf(false) }

    Box(modifier = modifier.fillMaxSize()) {
        // Non-intrusive floating pill in top-end corner
        Surface(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .statusBarsPadding()
                .padding(12.dp),
            shape = if (expanded) RoundedCornerShape(24.dp) else CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.86f),
            tonalElevation = 6.dp,
            shadowElevation = 4.dp,
        ) {
            if (!expanded) {
                IconButton(
                    onClick = { expanded = true },
                    modifier = Modifier.size(44.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Tune,
                        contentDescription = "Desktop controls",
                        tint = MaterialTheme.colorScheme.onSurface,
                    )
                }
            } else {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    FilledTonalIconButton(onClick = onToggleKeyboard) {
                        Icon(
                            imageVector = Icons.Rounded.Keyboard,
                            contentDescription = "Toggle keyboard",
                        )
                    }
                    FilledTonalIconButton(onClick = onToggleTouchMode) {
                        Icon(
                            imageVector = if (touchMode == TouchMode.TRACKPAD) {
                                Icons.Rounded.Mouse
                            } else {
                                Icons.Rounded.TouchApp
                            },
                            contentDescription = touchMode.displayName,
                        )
                    }
                    FilledTonalIconButton(onClick = onToggleMic) {
                        Icon(
                            imageVector = if (micEnabled) Icons.Rounded.Mic else Icons.Rounded.MicOff,
                            contentDescription = if (micEnabled) "Mute microphone" else "Unmute microphone",
                        )
                    }
                    FilledTonalIconButton(onClick = onToggleCamera) {
                        Icon(
                            imageVector = if (cameraEnabled) Icons.Rounded.Videocam else Icons.Rounded.VideocamOff,
                            contentDescription = if (cameraEnabled) "Disable camera" else "Enable camera",
                        )
                    }
                    FilledTonalIconButton(onClick = {
                        expanded = false
                        onOpenSettings()
                    }) {
                        Icon(
                            imageVector = Icons.Rounded.Settings,
                            contentDescription = "Settings",
                        )
                    }
                    FilledTonalIconButton(onClick = {
                        expanded = false
                        onRestartSession()
                    }) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = "Restart session",
                        )
                    }
                    FilledTonalIconButton(onClick = {
                        expanded = false
                        onShutdownSession()
                    }) {
                        Icon(
                            imageVector = Icons.Rounded.PowerSettingsNew,
                            contentDescription = "Shutdown session",
                        )
                    }
                    IconButton(onClick = { expanded = false }) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Collapse controls",
                        )
                    }
                }
            }
        }

        // PC Extra-Keys Bar docked above the Android IME when keyboard is open
        AnimatedVisibility(
            visible = keyboardVisible,
            enter = fadeIn() + slideInVertically { it },
            exit = fadeOut() + slideOutVertically { it },
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .imePadding()
                .fillMaxWidth(),
        ) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.94f),
                tonalElevation = 8.dp,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (showFunctionRow) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            SessionTextInput.FUNCTION_KEYS.forEach { spec ->
                                ExtraKeyButton(
                                    spec = spec,
                                    selected = false,
                                    onClick = { onExtraKeyPress(spec) },
                                )
                            }
                        }
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        FilterChip(
                            selected = showFunctionRow,
                            onClick = { showFunctionRow = !showFunctionRow },
                            label = { Text("Fn") },
                        )
                        SessionTextInput.PRIMARY_EXTRA_KEYS.forEach { spec ->
                            ExtraKeyButton(
                                spec = spec,
                                selected = spec.isModifier && spec.evdevCode in stickyModifiers,
                                onClick = { onExtraKeyPress(spec) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ExtraKeyButton(
    spec: ExtraKeySpec,
    selected: Boolean,
    onClick: () -> Unit,
) {
    if (spec.isModifier) {
        FilterChip(
            selected = selected,
            onClick = onClick,
            label = { Text(spec.label) },
        )
    } else {
        FilledTonalButton(
            onClick = onClick,
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
            shape = RoundedCornerShape(10.dp),
        ) {
            Text(
                text = spec.label,
                style = MaterialTheme.typography.labelMedium,
            )
        }
    }
}
