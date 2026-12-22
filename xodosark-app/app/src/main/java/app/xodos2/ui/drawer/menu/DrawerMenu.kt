package app.xodos2.ui.drawer.menu

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.ui.res.painterResource
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import android.os.Build
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import app.xodos2.R
import java.io.File
import java.nio.file.Files

@Composable
fun DrawerMenu(
    title: String,
    labels: DrawerMenuLabels,
    options: DrawerMenuOptions,
    actions: DrawerMenuActions,
    modifier: Modifier = Modifier,
    showDebianDesktop: Boolean = false,
   waylandScriptContent: (@Composable () -> Unit)? = null,
   x11ScriptContent: (@Composable () -> Unit)? = null,
   adrenotoolsContent: (@Composable () -> Unit)? = null,
   extraContent: (@Composable () -> Unit)? = null,
) {
    val context = LocalContext.current
    val isChameleonAvailable = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                val path = File(context.filesDir, "usr/bin/chameleon").toPath()
                Files.isSymbolicLink(path) &&
                    Files.exists(path) &&
                    Files.isExecutable(path)
            } catch (_: Exception) {
                false
            }
        } else {
            false
        }
    }

    var showWaylandSettingsDialog by remember { mutableStateOf(false) }
    var showX11SettingsDialog by remember { mutableStateOf(false) }
    var showTerminalSettingsDialog by remember { mutableStateOf(false) }

    Box(modifier = modifier.fillMaxWidth(), contentAlignment = Alignment.TopStart) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 12.dp)
        ) {
            // Container/OS Header
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(
                        brush = Brush.verticalGradient(
                            colors = listOf(
                                Color.White.copy(alpha = 0.08f),
                                Color.White.copy(alpha = 0.02f)
                            )
                        )
                    )
                    .border(
                        width = 1.dp,
                        brush = Brush.verticalGradient(
                            colors = listOf(
                                Color.White.copy(alpha = 0.25f),
                                Color.White.copy(alpha = 0.04f)
                            )
                        ),
                        shape = RoundedCornerShape(16.dp)
                    )
                    .padding(horizontal = 16.dp, vertical = 14.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(12.dp)
                            .background(
                                color = MaterialTheme.colorScheme.primary,
                                shape = CircleShape
                            )
                    )
                    Spacer(Modifier.width(12.dp))
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleLarge.copy(
                            fontSize = 25.sp,
                            fontWeight = FontWeight.ExtraBold,
                            color = Color.White,
                            letterSpacing = (-0.5).sp
                        )
                    )
                }
            }

            Spacer(Modifier.height(8.dp))

            DrawerExpandableSection(title = "Display", defaultExpanded = false) {
                DrawerPrimaryItem(
                    title = "Wayland",
                    onTap = actions.onDesktopClick,
                    onLongPress = { showWaylandSettingsDialog = true },
                    iconRes = R.drawable.wayland,
                )

                if (showDebianDesktop) {
                    DrawerPrimaryItem(
                        title = "X11",
                        onTap = actions.onDebianDesktopClick,
                        onLongPress = if (x11ScriptContent != null) {
                            { showX11SettingsDialog = true }
                        } else {
                            null
                        },
                        iconRes = R.drawable.x11,
                    )
                }

                if (isChameleonAvailable) {
                    DrawerPrimaryItem(
                        title = "Chameleon",
                        onTap = actions.onChameleonClick,
                        iconRes = R.drawable.chameleon,
                    )
                }

                DrawerPrimaryItem(
                    title = "Terminal",
                    onTap = actions.onTerminalClick,
                    onLongPress = { showTerminalSettingsDialog = true },
                    iconRes = R.drawable.terminal,
                )

                DrawerDropdownField(
                    label = "Default Display",
                    value = labels.launcherDefaultLabel,
                    options = options.launcherDefaultOptions,
                    onSelect = {
                        actions.onLauncherDefaultSelect(it)
                        actions.onCloseDrawerRequest()
                    },
                )
            }

            Spacer(Modifier.height(4.dp))

            DrawerExpandableSection(title = "Desktop", defaultExpanded = false) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp)
                ) {
                    Image(
                        painter = painterResource(id = R.drawable.vulkan),
                        contentDescription = "Vulkan",
                        modifier = Modifier.size(20.dp)
                    )
                    Box(modifier = Modifier.weight(1f)) {
                        DrawerDropdownField(
                            label = "Vulkan",
                            value = labels.desktopVulkanLabel,
                            options = options.desktopVulkanOptions,
                            onSelect = {
                                actions.onDesktopVulkanSelect(it)
                                actions.onCloseDrawerRequest()
                            },
                        )
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp)
                ) {
                    Image(
                        painter = painterResource(id = R.drawable.opengl),
                        contentDescription = "OpenGL",
                        modifier = Modifier.size(20.dp)
                    )
                    Box(modifier = Modifier.weight(1f)) {
                        DrawerDropdownField(
                            label = "OpenGL",
                            value = labels.desktopOpenGLLabel,
                            options = options.desktopOpenGLOptions,
                            onSelect = {
                                actions.onDesktopOpenGLSelect(it)
                                actions.onCloseDrawerRequest()
                            },
                        )
                    }
                }

        if (adrenotoolsContent != null) {
    adrenotoolsContent()
          }

                DrawerTextItem(
                    title = "Open Keyboard",
                    onClick = actions.onKeyboardClick,
                    iconRes = R.drawable.keyboard,
                )
            }

            if (extraContent != null) {
                Spacer(Modifier.height(8.dp))
                extraContent()
            }
        }
    }

    // Floating Window for Wayland View Settings
    if (showWaylandSettingsDialog) {
        SettingsOverlayDialog(
            title = "View Settings",
            onDismiss = { showWaylandSettingsDialog = false }
        ) {
            DrawerDropdownField(
                label = "Mouse Mode",
                value = labels.mouseModeLabel,
                options = options.mouseModeOptions,
                onSelect = {
                    actions.onMouseModeSelect(it)
                    showWaylandSettingsDialog = false
                    actions.onCloseDrawerRequest()
                },
            )
            DrawerDropdownField(
                label = "Resolution",
                value = labels.resolutionPercentLabel,
                options = options.resolutionPercentOptions,
                onSelect = {
                    actions.onResolutionPercentSelect(it)
                    showWaylandSettingsDialog = false
                    actions.onCloseDrawerRequest()
                },
            )
            DrawerDropdownField(
                label = "Scale",
                value = labels.scalePercentLabel,
                options = options.scalePercentOptions,
                onSelect = {
                    actions.onScalePercentSelect(it)
                    showWaylandSettingsDialog = false
                    actions.onCloseDrawerRequest()
                },
            )
            if (waylandScriptContent != null) {
                Spacer(Modifier.height(12.dp))
                waylandScriptContent()
            }
        }
    }

    // Floating Window for X11 Settings
    if (showX11SettingsDialog && x11ScriptContent != null) {
        SettingsOverlayDialog(
            title = "X11 Settings",
            onDismiss = { showX11SettingsDialog = false }
        ) {
            x11ScriptContent()
        }
    }

    // Floating Window for Terminal Settings
    if (showTerminalSettingsDialog) {
        SettingsOverlayDialog(
            title = "Terminal Settings",
            onDismiss = { showTerminalSettingsDialog = false }
        ) {
            DrawerDropdownField(
                label = "Terminal Font",
                value = labels.terminalFontLabel,
                options = options.terminalFontOptions,
                onSelect = {
                    actions.onTerminalFontSelect(it)
                    showTerminalSettingsDialog = false
                    actions.onCloseDrawerRequest()
                },
            )
            DrawerDropdownField(
                label = "Session",
                value = labels.terminalSessionLabel,
                options = options.terminalSessionOptions,
                onSelect = {
                    actions.onTerminalSessionSelect(it)
                    showTerminalSettingsDialog = false
                    actions.onCloseDrawerRequest()
                },
            )
        }
    }
}

@Composable
private fun SettingsOverlayDialog(
    title: String,
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(20.dp))
                .background(Color(0xFF14161D))
                .border(
                    width = 1.dp,
                    brush = Brush.verticalGradient(
                        colors = listOf(
                            Color.White.copy(alpha = 0.25f),
                            Color.White.copy(alpha = 0.05f)
                        )
                    ),
                    shape = RoundedCornerShape(20.dp)
                )
                .padding(vertical = 16.dp)
                .verticalScroll(rememberScrollState())
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 20.dp, end = 12.dp, bottom = 8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .background(
                            color = MaterialTheme.colorScheme.primary,
                            shape = CircleShape
                        )
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    ),
                    modifier = Modifier.weight(1f)
                )
                IconButton(onClick = onDismiss) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "Close",
                        tint = Color.White.copy(alpha = 0.7f)
                    )
                }
            }

            content()
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun DrawerPrimaryItem(
    title: String,
    onTap: () -> Unit,
    onLongPress: (() -> Unit)? = null,
    @DrawableRes iconRes: Int? = null,
) {
    val haptics = LocalHapticFeedback.current
    val currentOnTap by rememberUpdatedState(onTap)
    val currentOnLongPress by rememberUpdatedState(onLongPress)

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp, horizontal = 16.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(
                brush = Brush.verticalGradient(
                    colors = listOf(
                        Color.White.copy(alpha = 0.06f),
                        Color.White.copy(alpha = 0.01f)
                    )
                )
            )
            .border(
                width = 1.dp,
                brush = Brush.verticalGradient(
                    colors = listOf(
                        Color.White.copy(alpha = 0.20f),
                        Color.White.copy(alpha = 0.02f)
                    )
                ),
                shape = RoundedCornerShape(12.dp)
            )
            .combinedClickable(
                onClick = { currentOnTap() },
                onLongClick = currentOnLongPress?.let { action ->
                    {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        action()
                    }
                }
            )
            .padding(horizontal = 16.dp, vertical = 14.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            if (iconRes != null) {
                Image(
                    painter = painterResource(id = iconRes),
                    contentDescription = title,
                    modifier = Modifier.size(20.dp)
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .background(
                            color = MaterialTheme.colorScheme.secondary,
                            shape = CircleShape
                        )
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium.copy(
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                ),
                modifier = Modifier.weight(1f)
            )
            Icon(
                imageVector = Icons.Rounded.PlayArrow,
                contentDescription = stringResource(R.string.appscreen_launch),
                tint = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}


@Composable
internal fun DrawerTextItem(
    title: String,
    onClick: () -> Unit,
    @DrawableRes iconRes: Int? = null,
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp, horizontal = 16.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(
                brush = Brush.verticalGradient(
                    colors = listOf(
                        Color.White.copy(alpha = 0.06f),
                        Color.White.copy(alpha = 0.01f)
                    )
                )
            )
            .border(
                width = 1.dp,
                brush = Brush.verticalGradient(
                    colors = listOf(
                        Color.White.copy(alpha = 0.20f),
                        Color.White.copy(alpha = 0.02f)
                    )
                ),
                shape = RoundedCornerShape(12.dp)
            )
            .clickable { onClick() }
            .padding(horizontal = 16.dp, vertical = 14.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            if (iconRes != null) {
                Image(
                    painter = painterResource(id = iconRes),
                    contentDescription = title,
                    modifier = Modifier.size(20.dp)
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .background(
                            color = MaterialTheme.colorScheme.primary,
                            shape = CircleShape
                        )
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium.copy(
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                ),
                modifier = Modifier.weight(1f)
            )
            Icon(
                imageVector = Icons.Rounded.Build,
                contentDescription = stringResource(R.string.appscreen_action),
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}