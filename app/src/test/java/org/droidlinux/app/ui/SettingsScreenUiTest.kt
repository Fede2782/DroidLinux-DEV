/*
 * DroidLinux - Compose UI & Robolectric adaptive layout tests for Material 3 Expressive
 * SettingsScreen in portrait (single-pane), landscape, and tablet/foldable (two-pane) widths,
 * plus manifest/shortcuts verification.
 *
 * Copyright (C) 2026 DroidLinux Contributors
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.ui.settings

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.droidlinux.app.ui.theme.DroidLinuxTheme
import org.droidlinux.app.update.PackageUpdateMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SettingsScreenUiTest {
    @get:Rule
    val composeRule = createComposeRule()

    private fun sampleState() = SettingsUiState(
        appVersionName = "0.1.0",
        mesaVersion = "26.0.0-0ubuntu1+droidlinux1",
        gpuTitle = "Mali-G68 MC4 · MediaTek Dimensity 1080",
        gpuSubtitle = "SoC: mt6877 · Vulkan 1.3.264 · Mali DDK r49p1",
        fullName = "Ada Lovelace",
        username = "ada",
        noticeText = "DroidLinux GPL-3.0 · MaliBridge by ASEbrahim (https://github.com/ASEbrahim/MaliBridge)",
        licensesMap = mapOf("GPL-3.0.txt" to "GNU GENERAL PUBLIC LICENSE Version 3"),
    )

    @Test
    @Config(qualifiers = "w412dp-h915dp")
    fun compactPortraitUsesSinglePaneAndTriggersUpdateAction() {
        var triggeredMode: PackageUpdateMode? = null
        composeRule.setContent {
            DroidLinuxTheme {
                SettingsScreen(
                    state = sampleState(),
                    callbacks = SettingsCallbacks(
                        onRunPackageUpdate = { triggeredMode = it },
                    ),
                )
            }
        }

        composeRule.onNodeWithTag("settings_single_pane").assertIsDisplayed()
        composeRule.onNodeWithText("Update all packages").assertIsDisplayed().performClick()
        assertEquals(PackageUpdateMode.FULL_SYSTEM_UPGRADE, triggeredMode)
    }

    @Test
    @Config(qualifiers = "w840dp-h1000dp")
    fun tabletWidthUsesAdaptiveTwoPaneAndSwitchesCategories() {
        composeRule.setContent {
            DroidLinuxTheme {
                SettingsScreen(
                    state = sampleState(),
                    callbacks = SettingsCallbacks(),
                )
            }
        }

        composeRule.onNodeWithTag("settings_two_pane").assertIsDisplayed()
        composeRule.onNodeWithText("Graphics & Acceleration").performClick()
        composeRule.onNodeWithText("NPU Hardware Acceleration").assertIsDisplayed()

        composeRule.onNodeWithText("Camera").performClick()
        composeRule.onNodeWithText("Internal camera bridge").assertIsDisplayed()

        composeRule.onNodeWithText("Diagnostics & About").performClick()
        composeRule.onNodeWithTag("settings_credits_item").performClick()
        composeRule.onNodeWithText("Close").assertIsDisplayed()
        composeRule.onNodeWithText("NOTICE").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w820dp-h412dp")
    fun landscapeWidePhoneUsesAdaptiveTwoPane() {
        composeRule.setContent {
            DroidLinuxTheme {
                SettingsScreen(
                    state = sampleState(),
                    callbacks = SettingsCallbacks(),
                )
            }
        }
        composeRule.onNodeWithTag("settings_two_pane").assertIsDisplayed()
    }

    @Test
    fun manifestAndShortcutsDeclareAllSettingsEntryPoints() {
        val manifestCandidates = listOf(
            File("app/src/main/AndroidManifest.xml"),
            File("src/main/AndroidManifest.xml"),
        )
        val manifest = manifestCandidates.first { it.isFile }.readText()
        assertTrue(manifest.contains("android.intent.action.APPLICATION_PREFERENCES"))
        assertTrue(manifest.contains("android.app.shortcuts"))
        assertTrue(manifest.contains("android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS"))

        val shortcutsCandidates = listOf(
            File("app/src/main/res/xml/shortcuts.xml"),
            File("src/main/res/xml/shortcuts.xml"),
        )
        val shortcuts = shortcutsCandidates.first { it.isFile }.readText()
        assertTrue(shortcuts.contains("org.droidlinux.app.SettingsActivity"))
    }
}
