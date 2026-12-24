// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.feature.settings

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.PopupProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.core.graphics.drawable.toBitmap

/** The app bar every inner screen uses: a title and the platform back arrow. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ScreenTopBar(title: String, onBack: () -> Unit) {
    TopAppBar(
        title = { Text(title) },
        navigationIcon = {
            IconButton(onClick = onBack) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = stringResource(R.string.contacts_access_back)
                )
            }
        }
    )
}

/**
 * The sign-in screen's switch for its own screenshot protection: whether captures are allowed
 * now, and what a tap asks for. It sits on that screen because nobody who cannot sign in can
 * reach Settings, and those are the people with an error to capture.
 */
class ScreenshotSwitch(val allowed: Boolean, val onChange: (Boolean) -> Unit)

@Composable
private fun ScreenshotMenu(switch: ScreenshotSwitch) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) {
            Icon(imageVector = Icons.Filled.MoreVert, contentDescription = stringResource(R.string.topbar_more_a11y))
        }
        // Stays open on a tap, so the new state is seen. The menu is a window of its own, which
        // took the screen's protection as it was when the menu opened and kept it after the tap:
        // it is given the switch's state, which it follows at once.
        val capture = if (switch.allowed) SecureFlagPolicy.SecureOff else SecureFlagPolicy.SecureOn
        DropdownMenu(
            expanded = open,
            onDismissRequest = { open = false },
            properties = PopupProperties(focusable = true, securePolicy = capture)
        ) {
            DropdownMenuItem(
                text = {
                    Column {
                        Text(stringResource(R.string.signin_allow_screenshots))
                        Text(
                            text = stringResource(R.string.signin_allow_screenshots_detail),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                },
                trailingIcon = { Checkbox(checked = switch.allowed, onCheckedChange = null) },
                onClick = { switch.onChange(!switch.allowed) },
                modifier = Modifier.semantics {
                    toggleableState = if (switch.allowed) ToggleableState.On else ToggleableState.Off
                }
            )
        }
    }
}

/**
 * The root screens' bar: the launcher icon, the app's name and, in
 * small type under it, the installed version — all read from the
 * package at runtime so the module carries no copy of any of them.
 * With an [audit] indicator a chip sits next to the version (ADR-0024/0025)
 * and opens the Dependencies screen. With [onOpenRepository] the GitHub
 * mark sits at the right end and opens the source repository through the
 * host. Public so the host can give the sign-in flow the same bar; there,
 * [screenshots] adds the overflow menu with that screen's own switch.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppTopBar(
    audit: AuditIndicator? = null,
    onOpenRepository: (() -> Unit)? = null,
    screenshots: ScreenshotSwitch? = null
) {
    val context = LocalContext.current
    val brand = remember { Brand.of(context) }
    TopAppBar(
        actions = {
            onOpenRepository?.let { open ->
                IconButton(onClick = open) {
                    Icon(
                        painter = painterResource(R.drawable.ic_github),
                        contentDescription = stringResource(R.string.topbar_repository_a11y)
                    )
                }
            }
            screenshots?.let { ScreenshotMenu(it) }
        },
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Image(
                    bitmap = brand.icon.asImageBitmap(),
                    contentDescription = null,
                    modifier = Modifier.size(32.dp)
                )
                Spacer(Modifier.width(12.dp))
                Column {
                    Text(brand.name)
                    VersionRow(brand.version, audit)
                }
            }
        }
    )
}

@Composable
private fun VersionRow(version: String?, audit: AuditIndicator?) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        version?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        audit?.let {
            Spacer(Modifier.width(8.dp))
            AuditChip(it)
        }
    }
}

/**
 * "Dependencies OK" and the like: a small outlined pill with the status dot, opening the list.
 * Without a status (runtime check off) it is a plain "Dependencies" link in the muted colour.
 */
@Composable
private fun AuditChip(audit: AuditIndicator) {
    val status = audit.status
    val tint = status?.tint() ?: MaterialTheme.colorScheme.onSurfaceVariant
    val label = stringResource(status?.chipRes() ?: R.string.advisory_check_open_list)
    val description = status?.let { stringResource(R.string.dependencies_indicator_a11y, stringResource(it.labelRes())) }
        ?: label
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .border(1.dp, tint, RoundedCornerShape(50))
            .clickable(onClick = audit.onOpen)
            .semantics { contentDescription = description }
            .padding(horizontal = 8.dp, vertical = 2.dp)
    ) {
        if (status != null) {
            StatusDot(status, size = 8.dp)
            Spacer(Modifier.width(6.dp))
        }
        Text(text = label, style = MaterialTheme.typography.labelSmall, color = tint)
    }
}

private class Brand(val icon: Bitmap, val name: String, val version: String?) {
    companion object {
        fun of(context: Context): Brand {
            val info = context.applicationInfo
            val pm = context.packageManager
            return Brand(
                icon = info.loadIcon(pm).toBitmap(BRAND_ICON_PX, BRAND_ICON_PX),
                name = info.loadLabel(pm).toString(),
                version = versionName(pm, context.packageName)
            )
        }

        private fun versionName(pm: PackageManager, packageName: String): String? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0)).versionName
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(packageName, 0).versionName
            }
    }
}

/** The icon is shown at 32 dp; 128 px stays crisp on any density. */
private const val BRAND_ICON_PX = 128
