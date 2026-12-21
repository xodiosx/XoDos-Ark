package app.xodos2.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.zIndex
import app.xodos2.*
import app.xodos2.shell.ShellFonts
import app.xodos2.ui.dialog.MOUSE_MODE_TABLET
import app.xodos2.ui.dialog.MOUSE_MODE_TOUCHPAD
import app.xodos2.ui.drawer.AppDrawer
import app.xodos2.ui.drawer.pages.*
import app.xodos2.ui.orb.FloatingMenuOrb
import app.xodos2.ui.runtime.*
import app.xodos2.ui.shell.ShellScreen
import app.xodos2.ui.x11.EmbeddedX11Surface
import app.xodos2.wayland.WaylandSurfaceView
import app.xodos2.wayland.input.InputRouteState
import com.termux.x11.EmbeddedX11Controller
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * The main drawer + terminal/desktop surfaces block, extracted from AppScreen.kt.
 * Receives all the state it needs as parameters so it stays decoupled.
 */
@Composable
fun AppDrawerContent(
    prefs: android.content.SharedPreferences,
    drawerState: androidx.compose.material3.DrawerState,
    scope: CoroutineScope,
    terminalFontKey: String,
    terminalSessionState: TerminalSessionController.State,
    launcherDefault: String,
    desktopVulkanMode: String,
    desktopOpenGLMode: String,
    mouseMode: Int,
    resolutionPercent: Int,
    scalePercent: Int,
    showKeyboardTrigger: Int,
    keyboardWanted: Boolean,
    onKeyboardTriggerConsumed: () -> Unit,
    desktopLaunchBlackout: Boolean,
    onDismissDesktopLaunchBlackout: () -> Unit,
    showWayland: Boolean,
    showX11: Boolean,
    waylandRuntimeDir: String,
    x11MouseMode: EmbeddedX11Controller.MouseMode,
    rendererSessionResetEpoch: Int,
    hasContainer1: Boolean,
    hasContainer2: Boolean,
    hasContainer3: Boolean,
    isAnyDialogVisible: Boolean,
    archX11ScriptEditorOpen: Boolean,
    waylandScriptEditorOpen: Boolean,
    wineX11ScriptEditorOpen: Boolean,
    wineWaylandScriptEditorOpen: Boolean,
    debianX11ScriptEditorOpen: Boolean,
    debianWaylandScriptEditorOpen: Boolean,
    onArchX11ScriptEditorOpenChange: (Boolean) -> Unit,
    onWaylandScriptEditorOpenChange: (Boolean) -> Unit,
    onWineX11ScriptEditorOpenChange: (Boolean) -> Unit,
    onWineWaylandScriptEditorOpenChange: (Boolean) -> Unit,
    onDebianX11ScriptEditorOpenChange: (Boolean) -> Unit,
    onDebianWaylandScriptEditorOpenChange: (Boolean) -> Unit,
    onEnterArchX11Desktop: () -> Unit,
    onEnterArchWaylandDesktop: () -> Unit,
    onEnterDebianX11Desktop: () -> Unit,
    onEnterDebianWaylandDesktop: () -> Unit,
    onEnterWineX11Desktop: () -> Unit,
    onEnterWineWaylandDesktop: () -> Unit,
    onEnterChameleonDesktop: () -> Unit,
    onEnterTerminal: () -> Unit,
    onRequestKeyboard: () -> Unit,
    onShowExitDialog: () -> Unit,
    onRunWineDesktop: () -> Unit,
    onRequestAppRestart: () -> Unit,
    onSetLauncherDefaultFromMenuLabel: (String) -> Unit,
    onSetDesktopVulkanMode: (String) -> Unit,
    onSetDesktopOpenGLMode: (String) -> Unit,
    onPersistTerminalFont: (String) -> Unit,
    onPersistMouseMode: (Int) -> Unit,
    onPersistResolutionPercent: (Int) -> Unit,
    onPersistScalePercent: (Int) -> Unit,
    onTerminalSessionStateChange: (TerminalSessionController.State) -> Unit,
    onExecuteCommand: (String) -> Unit,
    onOpenContainerManager: () -> Unit,
) {
    AppDrawer(
        drawerState = drawerState,
        isBackgroundBlurred = isAnyDialogVisible,
        drawerContent = {
            DrawerPagedHost(
                archContent = {
                    ArchDrawerPage(
                        prefs = prefs,
                        drawerState = drawerState,
                        scope = scope,
                        terminalFontKey = terminalFontKey,
                        terminalSessionState = terminalSessionState,
                        launcherDefault = launcherDefault,
                        desktopVulkanMode = desktopVulkanMode,
                        desktopOpenGLMode = desktopOpenGLMode,
                        mouseMode = mouseMode,
                        resolutionPercent = resolutionPercent,
                        scalePercent = scalePercent,
                        waylandScriptEditorOpen = waylandScriptEditorOpen,
                        archX11ScriptEditorOpen = archX11ScriptEditorOpen,
                        onRequestKeyboard = onRequestKeyboard,
                        onArchX11ScriptEditorOpenChange = onArchX11ScriptEditorOpenChange,
                        onEnterArchX11Desktop = onEnterArchX11Desktop,
                        onWaylandScriptEditorOpenChange = onWaylandScriptEditorOpenChange,
                        onEnterWaylandDesktop = onEnterArchWaylandDesktop,
                        onEnterChameleonDesktop = onEnterChameleonDesktop,
                        onEnterTerminal = onEnterTerminal,
                        onLauncherDefaultSelect = onSetLauncherDefaultFromMenuLabel,
                        onDesktopVulkanSelect = onSetDesktopVulkanMode,
                        onDesktopOpenGLSelect = onSetDesktopOpenGLMode,
                        onTerminalFontSelectLabel = { label ->
                            val id = ShellFonts.options.find { it.label == label }?.id ?: ShellFonts.DEFAULT_ID
                            onPersistTerminalFont(id)
                        },
                        onTerminalSessionStateChange = onTerminalSessionStateChange,
                        onExitRequested = onShowExitDialog,
                        onRunWineDesktop = onRunWineDesktop,
                        onRestartRequested = onRequestAppRestart,
                        onExecuteCommand = onExecuteCommand,
                        onMouseModeSelectLabel = { label ->
                            onPersistMouseMode(if (label == "Tablet") MOUSE_MODE_TABLET else MOUSE_MODE_TOUCHPAD)
                        },
                        onResolutionPercentSelectLabel = { label ->
                            val pct = label.removeSuffix("%").trim().toIntOrNull()
                            if (pct != null) onPersistResolutionPercent(pct)
                        },
                        onScalePercentSelectLabel = { label ->
                            val pct = label.removeSuffix("%").trim().toIntOrNull()
                            if (pct != null) onPersistScalePercent(pct)
                        },
                        vulkanOptions = VULKAN_MODES_FOR_DRAWER,
                        openGLOptions = when (desktopVulkanMode) {
                            "TURNIP", "VENUS" -> listOf("NONE", "LLVMPIPE", "ZINK", "VIRGL", "GL4ES")
                            else -> OPENGL_MODES_FOR_DRAWER
                        },
                        hasArchRootfs = hasContainer1,
                        onContainerManagerClick = {
                            scope.launch { drawerState.close() }
                            onOpenContainerManager()
                        }
                    )
                },
                debianContent = {
                    DebianDrawerPage(
                        debianX11ScriptEditorOpen = debianX11ScriptEditorOpen,
                        onDebianX11ScriptEditorOpenChange = onDebianX11ScriptEditorOpenChange,
                        onEnterDebianX11Desktop = onEnterDebianX11Desktop,
                        prefs = prefs,
                        drawerState = drawerState,
                        scope = scope,
                        terminalFontKey = terminalFontKey,
                        terminalSessionState = terminalSessionState,
                        launcherDefault = launcherDefault,
                        desktopVulkanMode = desktopVulkanMode,
                        desktopOpenGLMode = desktopOpenGLMode,
                        mouseMode = mouseMode,
                        resolutionPercent = resolutionPercent,
                        scalePercent = scalePercent,
                        waylandScriptEditorOpen = debianWaylandScriptEditorOpen,
                        onWaylandScriptEditorOpenChange = onDebianWaylandScriptEditorOpenChange,
                        onEnterDebianWaylandDesktop = onEnterDebianWaylandDesktop,
                        onEnterChameleonDesktop = onEnterChameleonDesktop,
                        onEnterTerminal = onEnterTerminal,
                        onLauncherDefaultSelect = onSetLauncherDefaultFromMenuLabel,
                        onDesktopVulkanSelect = onSetDesktopVulkanMode,
                        onDesktopOpenGLSelect = onSetDesktopOpenGLMode,
                        onTerminalFontSelectLabel = { label ->
                            val id = ShellFonts.options.find { it.label == label }?.id ?: ShellFonts.DEFAULT_ID
                            onPersistTerminalFont(id)
                        },
                        onTerminalSessionStateChange = onTerminalSessionStateChange,
                        onMouseModeSelectLabel = { label ->
                            onPersistMouseMode(if (label == "Tablet") MOUSE_MODE_TABLET else MOUSE_MODE_TOUCHPAD)
                        },
                        onResolutionPercentSelectLabel = { label ->
                            val pct = label.removeSuffix("%").trim().toIntOrNull()
                            if (pct != null) onPersistResolutionPercent(pct)
                        },
                        onScalePercentSelectLabel = { label ->
                            val pct = label.removeSuffix("%").trim().toIntOrNull()
                            if (pct != null) onPersistScalePercent(pct)
                        },
                        vulkanOptions = VULKAN_MODES_FOR_DRAWER,
                        openGLOptions = when (desktopVulkanMode) {
                            "TURNIP", "VENUS" -> listOf("NONE", "LLVMPIPE", "ZINK", "VIRGL", "GL4ES")
                            else -> OPENGL_MODES_FOR_DRAWER
                        },
                        hasDebianRootfs = hasContainer2,
onContainerManagerClick = {
scope.launch { drawerState.close() }
onOpenContainerManager()
},
onRequestKeyboard = onRequestKeyboard,
onExitRequested = onShowExitDialog,
onRunWineDesktop = onRunWineDesktop,
onRestartRequested = onRequestAppRestart,
onExecuteCommand = onExecuteCommand
)
},
androidContent = {
WineDrawerPage(
wineX11ScriptEditorOpen = wineX11ScriptEditorOpen,
onWineX11ScriptEditorOpenChange = onWineX11ScriptEditorOpenChange,
onEnterWineX11Desktop = onEnterWineX11Desktop,
prefs = prefs,
drawerState = drawerState,
scope = scope,
terminalFontKey = terminalFontKey,
terminalSessionState = terminalSessionState,
launcherDefault = launcherDefault,
desktopVulkanMode = desktopVulkanMode,
desktopOpenGLMode = desktopOpenGLMode,
mouseMode = mouseMode,
resolutionPercent = resolutionPercent,
scalePercent = scalePercent,
waylandScriptEditorOpen = wineWaylandScriptEditorOpen,
onWaylandScriptEditorOpenChange = onWineWaylandScriptEditorOpenChange,
onEnterWineWaylandDesktop = onEnterWineWaylandDesktop,
onEnterChameleonDesktop = onEnterChameleonDesktop,
onEnterTerminal = onEnterTerminal,
onLauncherDefaultSelect = onSetLauncherDefaultFromMenuLabel,
onDesktopVulkanSelect = onSetDesktopVulkanMode,
onDesktopOpenGLSelect = onSetDesktopOpenGLMode,
onTerminalFontSelectLabel = { label ->
val id = ShellFonts.options.find { it.label == label }?.id ?: ShellFonts.DEFAULT_ID
onPersistTerminalFont(id)
},
onTerminalSessionStateChange = onTerminalSessionStateChange,
onMouseModeSelectLabel = { label ->
onPersistMouseMode(if (label == "Tablet") MOUSE_MODE_TABLET else MOUSE_MODE_TOUCHPAD)
},
onResolutionPercentSelectLabel = { label ->
val pct = label.removeSuffix("%").trim().toIntOrNull()
if (pct != null) onPersistResolutionPercent(pct)
},
onScalePercentSelectLabel = { label ->
val pct = label.removeSuffix("%").trim().toIntOrNull()
if (pct != null) onPersistScalePercent(pct)
},
vulkanOptions = VULKAN_MODES_FOR_DRAWER,
openGLOptions = when (desktopVulkanMode) {
"TURNIP", "VENUS" -> listOf("NONE", "LLVMPIPE", "ZINK", "VIRGL", "GL4ES")
else -> OPENGL_MODES_FOR_DRAWER
},
hasWineRootfs = hasContainer3,
onContainerManagerClick = {
scope.launch { drawerState.close() }
onOpenContainerManager()
},
onRequestKeyboard = onRequestKeyboard,
onExitRequested = onShowExitDialog,
onRunWineDesktop = onRunWineDesktop,
onRestartRequested = onRequestAppRestart,
onExecuteCommand = onExecuteCommand
)
}
)
}
) {
val containerMask = NativeBridge.getInstalledContainersMask()
val activeSessionHasRootfs = when (terminalSessionState.activeSessionId) {
TerminalSessionIds.ARCH_TERMINAL -> (containerMask and 1) != 0
TerminalSessionIds.DEBIAN_TERMINAL -> (containerMask and 2) != 0
TerminalSessionIds.WINE_TERMINAL -> (containerMask and 4) != 0
else -> false
}
val isTerminalFront = !showWayland && !showX11 && !desktopLaunchBlackout
val onShellBackPressed: () -> Unit = {
when {
InputRouteState.lorieX11DisplayVisible -> onEnterTerminal()
InputRouteState.waylandVisible -> onEnterTerminal()
desktopLaunchBlackout -> onDismissDesktopLaunchBlackout()
else -> onShowExitDialog()
}
}
Box(modifier = Modifier.fillMaxSize()) {
ShellScreen(
terminalFontKey = terminalFontKey,
activeSessionId = terminalSessionState.activeSessionId,
terminalSessionIds = terminalSessionState.sessionIds,
rendererSessionResetEpoch = rendererSessionResetEpoch,
showKeyboardTrigger = if (showWayland) 0 else showKeyboardTrigger,
activeSessionHasRootfs = activeSessionHasRootfs,
isTerminalFront = isTerminalFront,
onKeyboardTriggerConsumed = onKeyboardTriggerConsumed,
onCloseCurrentSession = {
NativeBridge.closeSession(terminalSessionState.activeSessionId)
onTerminalSessionStateChange(TerminalSessionController.closeCurrentSession(terminalSessionState))
},
onBackPressed = onShellBackPressed,
onExitRequested = onShowExitDialog,
modifier = Modifier.fillMaxSize().zIndex(0f)
)
if (desktopLaunchBlackout) {
Box(
modifier = Modifier
.fillMaxSize()
.zIndex(1f)
.background(Color.Black.copy(alpha = 0.45f))
)
}
if (showWayland) {
WaylandSurfaceView(
runtimeDir = waylandRuntimeDir,
mouseMode = mouseMode,
resolutionPercent = resolutionPercent,
scalePercent = scalePercent,
skipEglWaylandBind = false,
showKeyboardTrigger = showKeyboardTrigger,
keyboardWanted = keyboardWanted,
onKeyboardTriggerConsumed = onKeyboardTriggerConsumed,
modifier = Modifier.fillMaxSize().zIndex(1.5f),
)
}
if (showX11) {
EmbeddedX11Surface(
visible = true,
mouseMode = x11MouseMode,
modifier = Modifier.fillMaxSize().zIndex(1.6f),
)
}
}
FloatingMenuOrb(
prefs = prefs,
onClick = {
scope.launch {
if (drawerState.isOpen) drawerState.close() else drawerState.open()
}
},
modifier = Modifier.fillMaxSize().graphicsLayer { clip = false }
)
}
}
private val VULKAN_MODES_FOR_DRAWER = listOf("NONE", "LLVMPIPE", "VENUS", "TURNIP", "WRAPPER", "PANVK")
private val OPENGL_MODES_FOR_DRAWER = listOf("NONE", "LLVMPIPE", "VIRGL", "ZINK", "GL4ES")

