// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Fede2782

package org.droidlinux.app.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import org.droidlinux.app.runtime.ThemeMode

/**
 * DroidLinux Material 3 Design Expressive theme.
 *
 * Uses Android Dynamic Color (`dynamicLightColorScheme` / `dynamicDarkColorScheme`,
 * always available on `minSdk = 35`) paired with `MotionScheme.expressive()`.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun DroidLinuxTheme(
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    content: @Composable () -> Unit,
) {
    val darkTheme = when (themeMode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }

    val context = LocalContext.current
    val colorScheme = if (darkTheme) {
        dynamicDarkColorScheme(context)
    } else {
        dynamicLightColorScheme(context)
    }

    MaterialExpressiveTheme(
        colorScheme = colorScheme,
        motionScheme = MotionScheme.expressive(),
        content = content,
    )
}
