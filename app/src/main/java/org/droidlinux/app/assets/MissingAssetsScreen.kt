// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Fede2782

package org.droidlinux.app.assets

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.droidlinux.app.ui.ExpressiveSegmentedGroup
import org.droidlinux.app.ui.ExpressiveSettingItem
import org.droidlinux.app.ui.ExpressiveStatusBanner
import org.droidlinux.app.ui.rememberSafeDeviceInsets

/**
 * Material 3 Expressive blocking warning screen displayed whenever required
 * Milestone 1 rootfs or native userland assets are missing or corrupted.
 *
 * Ensures the app never crashes when built/run without running `packages/build-packages.sh`,
 * and gives the user or developer exact diagnostic details and recovery actions.
 */
@Composable
fun MissingAssetsScreen(
    report: AssetCheckReport,
    onRecheck: () -> Unit,
    onOpenSettings: () -> Unit,
    onExit: () -> Unit,
) {
    val safe = rememberSafeDeviceInsets()

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(
                    start = safe.start + 20.dp,
                    top = safe.top + 16.dp,
                    end = safe.end + 20.dp,
                    bottom = safe.bottom + 16.dp,
                ),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.WarningAmber,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(36.dp),
                )
                Column {
                    Text(
                        text = "Required Linux Packages Missing",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = "DroidLinux stopped startup safely so nothing crashes.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            ExpressiveStatusBanner(
                title = "Build & Stage Milestone 1 Packages",
                message = "This APK does not contain the staged Ubuntu 26.04 LTS rootfs or Native Userland binaries. Run the command below on your build host and reinstall the APK:",
                icon = Icons.Rounded.Info,
                containerColor = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer,
            )

            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHighest,
            ) {
                Text(
                    text = "${AssetCheckReport.MILESTONE_1_BUILD_CMD}\n./gradlew :app:assembleRelease -PrequireAllPackages=true",
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    modifier = Modifier.padding(14.dp),
                )
            }

            ExpressiveSegmentedGroup {
                report.items.forEachIndexed { index, item ->
                    val icon = when {
                        item.present -> Icons.Rounded.CheckCircle
                        item.severity == AssetIssueSeverity.REQUIRED -> Icons.Rounded.ErrorOutline
                        else -> Icons.Rounded.Info
                    }
                    ExpressiveSettingItem(
                        title = item.displayName,
                        subtitle = "${item.detail}\nPath: ${item.expectedPath}",
                        leadingIcon = icon,
                        showDivider = index < report.items.lastIndex,
                    )
                }
            }

            Spacer(modifier = Modifier.height(4.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(
                    onClick = onRecheck,
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.size(6.dp))
                    Text("Re-check")
                }

                FilledTonalButton(
                    onClick = onOpenSettings,
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Rounded.Settings, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.size(6.dp))
                    Text("Settings")
                }
            }

            OutlinedButton(
                onClick = onExit,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Exit DroidLinux")
            }
        }
    }
}
