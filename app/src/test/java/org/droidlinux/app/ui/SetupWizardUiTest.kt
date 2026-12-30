/*
 * DroidLinux - Compose UI & Robolectric tests for the 5-step Material 3 Expressive Setup Wizard
 * across portrait, landscape, and tablet/foldable widths.
 *
 * Copyright (C) 2026 DroidLinux Contributors
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.ui.setup

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import org.droidlinux.app.gpu.GpuBackendMode
import org.droidlinux.app.ui.theme.DroidLinuxTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SetupWizardUiTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    @Config(qualifiers = "w412dp-h915dp")
    fun portraitFlowValidatesAccountStepsThroughHardwareAndProvisioning() {
        var state by mutableStateOf(
            SetupWizardUiState(
                hardware = HardwareProbeUiState(
                    probing = false,
                    socSummary = "Samsung Exynos 1380 (s5e8835)",
                    gpuSummary = "Mali-G68 MP5 · Mali Valhall JM",
                    driverSummary = "Vulkan 1.3.264 · Mali DDK r38p1",
                    recommendedBackend = GpuBackendMode.HYBRID_MALIBRIDGE_PANVK,
                    quirks = listOf("MaliBridge r38p1 driver erratum", "Non-MMAP AAudio fallback preferred"),
                )
            )
        )
        var provisioningStarted = false
        var launched = false

        composeRule.setContent {
            DroidLinuxTheme {
                SetupWizardScreen(
                    state = state,
                    onStepChange = { state = state.copy(step = it) },
                    onRequestAllPermissions = {
                        state = state.copy(
                            permissions = PermissionsSnapshot(
                                micGranted = true,
                                cameraGranted = true,
                                notificationsGranted = true,
                                batteryUnrestricted = true,
                            )
                        )
                    },
                    onRequestBatteryExemption = {},
                    onFullNameChange = { state = state.copy(fullName = it) },
                    onUsernameChange = { state = state.copy(username = it) },
                    onPasswordChange = { state = state.copy(password = it) },
                    onConfirmPasswordChange = { state = state.copy(confirmPassword = it) },
                    onRequireSudoChange = { state = state.copy(requireSudoPassword = it) },
                    onRerunHardwareProbe = {},
                    onStartProvisioning = {
                        provisioningStarted = true
                        state = state.copy(
                            provisioning = ProvisioningUiState(
                                running = false,
                                progress = 1f,
                                statusLine = "Ubuntu 26.04 LTS + KDE Plasma 6 is ready!",
                                completed = true,
                            )
                        )
                    },
                    onLaunchDesktop = { launched = true },
                )
            }
        }

        // Step 1: Welcome
        composeRule.onNodeWithText("Welcome to DroidLinux").assertIsDisplayed()
        composeRule.onNodeWithTag("setup_next_btn").performClick()

        // Step 2: Permissions
        composeRule.onNodeWithText("Hardware & System Permissions").assertIsDisplayed()
        composeRule.onNodeWithText("Grant all permissions").performClick()
        composeRule.onNodeWithTag("setup_next_btn").performClick()

        // Step 3: Account validation
        composeRule.onNodeWithText("Create Your Linux Account").assertIsDisplayed()
        composeRule.onNodeWithTag("setup_next_btn").assertIsNotEnabled()
        composeRule.onNodeWithTag("setup_fullname_input").performTextInput("Ada Lovelace")
        composeRule.onNodeWithTag("setup_username_input").performTextInput("ada")
        composeRule.onNodeWithTag("setup_password_input").performTextInput("secret123")
        composeRule.onNodeWithTag("setup_confirm_password_input").performTextInput("secret123")
        composeRule.onNodeWithTag("setup_next_btn").assertIsEnabled().performClick()

        // Step 4: Hardware probe
        composeRule.onNodeWithText("Samsung Exynos 1380 (s5e8835)").assertIsDisplayed()
        composeRule.onNodeWithTag("setup_next_btn").performClick()

        // Step 5: Provisioning complete -> Launch Desktop
        assertTrue(provisioningStarted)
        composeRule.onNodeWithText("Ubuntu 26.04 Ready").assertIsDisplayed()
        composeRule.onNodeWithTag("setup_next_btn").performClick()
        assertTrue(launched)
    }

    @Test
    @Config(qualifiers = "w840dp-h1000dp")
    fun tabletWidthRendersWelcomeAndProgressCleanly() {
        composeRule.setContent {
            DroidLinuxTheme {
                SetupWizardScreen(
                    state = SetupWizardUiState(),
                    onStepChange = {},
                    onRequestAllPermissions = {},
                    onRequestBatteryExemption = {},
                    onFullNameChange = {},
                    onUsernameChange = {},
                    onPasswordChange = {},
                    onConfirmPasswordChange = {},
                    onRequireSudoChange = {},
                    onRerunHardwareProbe = {},
                    onStartProvisioning = {},
                    onLaunchDesktop = {},
                )
            }
        }
        composeRule.onNodeWithText("Welcome to DroidLinux").assertIsDisplayed()
        composeRule.onNodeWithText("Step 1 of 5").assertIsDisplayed()
    }
}
