package app.xodos2.ui

import app.xodos2.ui.drawer.pages.*
import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import app.xodos2.*
import app.xodos2.R
import app.xodos2.shell.ShellFonts
import app.xodos2.ui.dialog.MOUSE_MODE_TOUCHPAD
import app.xodos2.ui.prefs.AppPrefs
import app.xodos2.ui.runtime.*
import app.xodos2.ui.runtime.NativeInstallCoordinator.DistroDescriptor
import app.xodos2.ui.setup.InstallScreen
import app.xodos2.wayland.input.InputRouteState
import com.termux.x11.EmbeddedX11Controller
import com.termux.x11.X11ServerService
import app.chameleon.*
import app.chameleon.PresenterActivity
import kotlinx.coroutines.*
import java.io.File

private val VULKAN_MODES = listOf("NONE", "LLVMPIPE", "VENUS", "TURNIP", "WRAPPER", "PANVK")
private val OPENGL_MODES = listOf("NONE", "LLVMPIPE", "VIRGL", "ZINK", "GL4ES")

private val WINE_NATIVE_DEPENDENCIES = listOf(
    "libandroid-support", "libx11", "libxcb", "libxau", "libxdmcp",
    "libxext", "libxfixes", "libxi", "libxrender", "libxrandr",
    "libxcursor", "libxinerama", "libxcomposite", "libxdamage",
    "libxft", "libxmu", "libxt", "libxtst", "libxss", "libxv",
    "libxkbcommon", "libxshmfence", "xorg-xrandr", "mesa", "libdrm",
    "fontconfig", "freetype", "glib", "zlib", "hangover-libwow64fex",
    "hangover-libarm64ecfex", "hangover-wowbox64", "7zip", "zstd", "gnutls",
    "openssl", "openal-soft", "gstreamer", "virglrenderer-venus",
    "angle-android", "pulseaudio", "libsndfile", "alsa-lib", "libevdev",
    "mesa-vulkan-icd-freedreno", "vulkan-loader-generic", "sdl2", "libntsync-android",
    "vulkan-wrapper", "malig57-vulkan-panvcake", "mesa-vulkan-icd-virtio-dri3",
    "gst-plugins-base", "gst-plugins-good", "gst-plugins-bad", "gst-plugins-ugly", "gst-libav"
)

private enum class UiMode {
    TERMINAL,
    ARCH_WAYLAND_DESKTOP,
    DEBIAN_WAYLAND_DESKTOP,
    WINE_WAYLAND_DESKTOP,
    DEBIAN_X11_DESKTOP,
    CHAMELEON_DESKTOP
}

enum class DistroFetchState { LOADING, LOADED, ERROR }

fun updateLauncherMarkers(context: Context, launcherDefault: String) {
    val filesDir = context.filesDir
    val markerName = when (launcherDefault) {
        AppPrefs.LAUNCHER_PREF_X11 -> ".x11"
        AppPrefs.LAUNCHER_PREF_WAYLAND -> ".wayland"
        else -> return
    }
    val otherMarker = if (markerName == ".x11") ".wayland" else ".x11"
    for (id in 1..3) {
        val rootfs = File(filesDir, "containers/$id")
        if (!rootfs.exists()) continue
        File(rootfs, otherMarker).delete()
        File(rootfs, markerName).apply {
            if (!exists()) {
                createNewFile()
                writeText(System.currentTimeMillis().toString())
            }
        }
    }
}

fun cleanVirglPayloadDirs(context: Context) {
    val dirs = context.filesDir.listFiles { file -> file.isDirectory && file.name.startsWith("virgl.payload") }
    dirs?.forEach { dir ->
        if (dir.deleteRecursively()) Log.d("VirglCleanup", "Deleted: ${dir.absolutePath}")
        else Log.w("VirglCleanup", "Failed to delete: ${dir.absolutePath}")
    }
}

object AppLogger {
    private const val TAG = "Xodosark"
    fun log(msg: String) { Log.d(TAG, msg) }
    fun close() {}
}

object TerminalBackgroundX11 {
    @Volatile private var detach: (() -> Unit)? = null
    fun register(fn: (() -> Unit)?) { detach = fn }
    fun releaseBeforePrimaryAttaches() { try { detach?.invoke() } catch (_: Throwable) {} }
}

@Composable
fun AppScreen(
    startInTerminal: Boolean = false,
    onAppReady: () -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember(context) { context.getSharedPreferences("xodos2_prefs", 0) }

    LaunchedEffect(Unit) {
        (context as? Activity)?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    var showExitDialog by remember { mutableStateOf(false) }

    val requestStoragePermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }

    DisposableEffect(Unit) {
        LogcatLogger.start(context)
        onDispose { LogcatLogger.stop() }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    var pendingUnloadJob by remember { mutableStateOf<Job?>(null) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> {
                    pendingUnloadJob?.cancel(); pendingUnloadJob = null
                    if (MicManager.isEnabled(context)) scope.launch { MicManager.hotApply(true) }
                }
                Lifecycle.Event.ON_STOP -> {
                    pendingUnloadJob?.cancel()
                    pendingUnloadJob = scope.launch {
                        delay(5_000)
                        val inPip = (context as? Activity)?.isInPictureInPictureMode == true
                        val backgrounded = !lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                        if (backgrounded && !inPip) withContext(Dispatchers.IO) { MicManager.safeUnloadIfIdle() }
                    }
                }
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer); pendingUnloadJob?.cancel() }
    }

    LaunchedEffect(Unit) {
        val permission = Manifest.permission.WRITE_EXTERNAL_STORAGE
        if (ContextCompat.checkSelfPermission(context, permission) != PackageManager.PERMISSION_GRANTED) {
            requestStoragePermission.launch(permission)
        }
    }

    var initialized by remember { mutableStateOf(false) }
    var installProgress by remember { mutableStateOf(0 to context.getString(R.string.appscreen_preparing)) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var installInProgress by remember { mutableStateOf(false) }
    var installDone by remember { mutableStateOf(false) }
    var hasContainer1 by remember { mutableStateOf(false) }
    var hasContainer2 by remember { mutableStateOf(false) }
    var hasContainer3 by remember { mutableStateOf(false) }
    var anyRootfsInstalled by remember { mutableStateOf(false) }
    var showContainerManager by remember { mutableStateOf(false) }
    var pendingOverwriteSlot by remember { mutableStateOf<Int?>(null) }
    var pendingContainerForInstall by remember { mutableStateOf<Int?>(null) }
    var confirmOverwriteContinuation by remember { mutableStateOf<CancellableContinuation<Boolean>?>(null) }
    var showDeleteConfirmation by remember { mutableStateOf<Int?>(null) }
    var showCleanCacheConfirmation by remember { mutableStateOf(false) }
    var deleteInProgress by remember { mutableStateOf(false) }
    var removingNativeEnvInProgress by remember { mutableStateOf(false) }
    var pendingContainerForBackup by remember { mutableStateOf<Int?>(null) }
    var backupInProgress by remember { mutableStateOf(false) }
    var backupProgress by remember { mutableStateOf(0 to "") }

    var showWineDownloadDialog by remember { mutableStateOf(false) }
    var wineDownloadInProgress by remember { mutableStateOf(false) }
    var wineDownloadProgress by remember { mutableStateOf(0 to "") }
    var wineDownloadJob by remember { mutableStateOf<Job?>(null) }
    var showWineMoreComponentsDialog by remember { mutableStateOf(false) }
    var bootstrapUri by remember { mutableStateOf<Uri?>(null) }
    var bootstrapInProgress by remember { mutableStateOf(false) }
    var bootstrapProgress by remember { mutableStateOf(0 to "") }
   
    var bootstrapError by remember { mutableStateOf<String?>(null) }
    var showNativeContainerPrompt by remember { mutableStateOf<Int?>(null) }
    
    var showRemoveNativeEnvConfirmation by remember { mutableStateOf(false) }

    fun refreshContainerState() {
        val mask = NativeBridge.getInstalledContainersMask()
        hasContainer1 = (mask and 1) != 0
        hasContainer2 = (mask and 2) != 0
        hasContainer3 = (mask and 4) != 0
        anyRootfsInstalled = mask != 0
    }

    fun removeNativeEnvironment() {
        scope.launch {
            removingNativeEnvInProgress = true
            val success = withContext(Dispatchers.IO) {
                val marker = File(context.filesDir, "usr/bin/pkg")
                marker.exists() && marker.delete()
            }
            if (success) {
                delay(400)
                val intent = context.packageManager.getLaunchIntentForPackage(context.packageName)
                    ?.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK) }
                if (intent != null) context.startActivity(intent)
                (context as? Activity)?.finishAffinity()
                System.exit(0)
            } else {
                removingNativeEnvInProgress = false
                Toast.makeText(context, context.getString(R.string.appscreen_native_environment_not_found_or_failed_to_remove), Toast.LENGTH_SHORT).show()
            }
        }
    }

    val backupFilePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/x-xz")
    ) { uri: Uri? ->
        if (uri != null) {
            val id = pendingContainerForBackup ?: return@rememberLauncherForActivityResult
            pendingContainerForBackup = null
            scope.launch {
                backupInProgress = true
                NativeInstallCoordinator.backupContainerToUri(context = context, containerId = id, destUri = uri, onProgress = { pct, msg -> backupProgress = pct to msg })
                backupInProgress = false
                refreshContainerState()
            }
        }
    }

    val pickBootstrapFile = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            val exists = try {
                context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                    cursor.moveToFirst()
                    cursor.getLong(cursor.getColumnIndexOrThrow(OpenableColumns.SIZE)) > -1
                } ?: false
            } catch (e: Exception) { false }
            if (exists) bootstrapUri = uri
            else Toast.makeText(context, context.getString(R.string.appscreen_selected_file_no_longer_exists), Toast.LENGTH_LONG).show()
        }
    }

    val pickWineComponent = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            wineDownloadInProgress = true
            wineDownloadProgress = 0 to context.getString(R.string.appscreen_copying_archive)
            try {
                val fileName = withContext(Dispatchers.IO) {
                    var name = "component.bin"
                    context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                        if (c.moveToFirst()) {
                            val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            if (idx >= 0) name = c.getString(idx) ?: name
                        }
                    }
                    val targetDir = File(context.filesDir, "usr/wincomponents/d3d"); targetDir.mkdirs()
                    val outputFile = File(targetDir, name); val tmpFile = File(targetDir, "$name.tmp"); tmpFile.delete()
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        tmpFile.outputStream().use { output -> input.copyTo(output) }
                    } ?: throw Exception("Cannot open input stream")
                    if (!tmpFile.renameTo(outputFile)) throw Exception("Failed to rename file")
                    name
                }
                withContext(Dispatchers.Main) {
                    wineDownloadProgress = 100 to fileName
                    Toast.makeText(context, fileName, Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { wineDownloadProgress = -1 to context.getString(R.string.appscreen_error_with_message, e.message ?: "") }
            } finally {
                withContext(Dispatchers.Main) { wineDownloadInProgress = false; showWineMoreComponentsDialog = false }
            }
        }
    }

    var availableDistros by remember { mutableStateOf<List<DistroDescriptor>>(emptyList()) }
    var distroFetchState by remember { mutableStateOf(DistroFetchState.LOADING) }
    var showDistroSelection by remember { mutableStateOf(false) }
    var showSlotPicker by remember { mutableStateOf(false) }
    var pendingDistro by remember { mutableStateOf<DistroDescriptor?>(null) }
    var pendingLocalUri by remember { mutableStateOf<Uri?>(null) }

    fun markContainerAsNativeTerminal(containerId: Int) {
        val containerDir = File(context.filesDir, "containers/$containerId"); containerDir.mkdirs()
        File(containerDir, ".xodos2_rootfs_ok").createNewFile()
        File(containerDir, ".rootfs_type").writeText("XoDos-Ark")
        NativeInstallCoordinator.saveContainerDistro(context, containerId, "XoDos-Ark")
        refreshContainerState()
    }

    fun installWineDependenciesInNativeSession() {
        val nativeContainerId = (1..3).firstOrNull { cid -> DesktopDetector.isNativeContainer(context, cid) }
        val sessionId: Int = when (nativeContainerId) {
            1 -> TerminalSessionIds.ARCH_TERMINAL
            2 -> TerminalSessionIds.DEBIAN_TERMINAL
            3 -> TerminalSessionIds.WINE_TERMINAL
            else -> TerminalSessionIds.ARCH_TERMINAL
        }
        if (!NativeBridge.isSessionAlive(sessionId)) {
            NativeBridge.spawnSessionInRootfs(sessionId, 80, 24, TerminalSessionIds.rootfsKindForNativeId(sessionId))
        }
        val pkgList = WINE_NATIVE_DEPENDENCIES.joinToString(" ")
        val cmd = "apt update && apt install -y --no-install-recommends $pkgList\n"
        NativeBridge.writeInput(sessionId, cmd.toByteArray())
        AppLogger.log("Queued wine dependency install on session $sessionId")
    }

    fun proceedToDistroSelection(containerId: Int) {
        pendingContainerForInstall = containerId
        showDistroSelection = true
        if (availableDistros.isEmpty()) {
            NativeInstallCoordinator.invalidateDistroCache()
            distroFetchState = DistroFetchState.LOADING
            scope.launch {
                availableDistros = withContext(Dispatchers.IO) {
                    NativeInstallCoordinator.fetchAvailableDistros(NativeInstallCoordinator.DistroSource.CUSTOM)
                }
                distroFetchState = if (availableDistros.isEmpty()) DistroFetchState.ERROR else DistroFetchState.LOADED
            }
        }
    }

    fun handleContainerInstallClick(containerId: Int) {
        val hasNativeEnv = File(context.filesDir, "usr/bin/bash").exists() || File(context.filesDir, "usr/bin/sh").exists()
        if (hasNativeEnv) { showContainerManager = false; showNativeContainerPrompt = containerId }
        else proceedToDistroSelection(containerId)
    }

    var uiMode by remember(startInTerminal) { mutableStateOf(UiMode.TERMINAL) }
    var waylandVisible by remember { mutableStateOf(false) }
    val showWayland = waylandVisible && uiMode != UiMode.TERMINAL && uiMode != UiMode.DEBIAN_X11_DESKTOP
    val showX11 = uiMode == UiMode.DEBIAN_X11_DESKTOP
    var waylandScriptEditorOpen by remember { mutableStateOf(false) }
    var archX11ScriptEditorOpen by remember { mutableStateOf(false) }
    var debianX11ScriptEditorOpen by remember { mutableStateOf(false) }
    var wineX11ScriptEditorOpen by remember { mutableStateOf(false) }
    var debianWaylandScriptEditorOpen by remember { mutableStateOf(false) }
    var wineWaylandScriptEditorOpen by remember { mutableStateOf(false) }
    var terminalSessionState by remember { mutableStateOf(TerminalSessionController.initialState()) }
    var mouseMode by remember { mutableStateOf(MOUSE_MODE_TOUCHPAD) }
    var resolutionPercent by remember { mutableStateOf(100) }
    var scalePercent by remember { mutableStateOf(100) }
    var showKeyboardTrigger by remember { mutableStateOf(0) }
    var keyboardWanted by remember { mutableStateOf(false) }
    var pendingAutoShowWayland by remember { mutableStateOf(false) }
    var desktopVulkanMode by remember { mutableStateOf("LLVMPIPE") }
    var desktopOpenGLMode by remember { mutableStateOf("LLVMPIPE") }
    var desktopHiddenInjectedKey by remember { mutableStateOf("") }
    var rendererSessionResetEpoch by remember { mutableIntStateOf(0) }
    var desktopLaunchBlackout by remember(startInTerminal) { mutableStateOf(!startInTerminal) }
        var terminalFontKey by remember { mutableStateOf(ShellFonts.DEFAULT_ID) }
    var x11MouseMode by remember {
        mutableStateOf(
            if (prefs.getString("x11_mouse_mode", "touchpad") == "touch")
                EmbeddedX11Controller.MouseMode.TOUCH
            else
                EmbeddedX11Controller.MouseMode.TOUCHPAD
        )
    }
    val headlessX11InjectHandler = remember { Handler(Looper.getMainLooper()) }

    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    val waylandRuntimeDir = remember(context) { File(context.filesDir, "usr/tmp").apply { mkdirs() }.absolutePath }
    val desktopSocketName = "wayland-xodos2-desktop"
    var desktopServerId by remember { mutableStateOf(0L) }
    var launcherDefault by remember { mutableStateOf(AppPrefs.readLauncherDefault(prefs)) }
    var showTurnipDriverDialog by remember { mutableStateOf(false) }
    var turnipMissingContainers by remember { mutableStateOf<List<Int>>(emptyList()) }
    var turnipDownloadProgress by remember { mutableStateOf(0 to "") }
    var turnipDownloadInProgress by remember { mutableStateOf(false) }
    var showPanvkDriverDialog by remember { mutableStateOf(false) }
    var panvkMissingContainers by remember { mutableStateOf<List<Int>>(emptyList()) }
    var panvkDownloadProgress by remember { mutableStateOf(0 to "") }
    var panvkDownloadInProgress by remember { mutableStateOf(false) }

    fun installIntoSlot(distro: DistroDescriptor, containerId: Int) {
        scope.launch {
            try {
                val ok = NativeInstallCoordinator.installDistroToContainer(
                    context = context,
                    distro = distro,
                    containerId = containerId,
                    onProgress = { pct, msg -> installInProgress = true; installProgress = pct to msg },
                    onConfirmOverwrite = {
                        pendingOverwriteSlot = containerId
                        suspendCancellableCoroutine<Boolean> { cont -> confirmOverwriteContinuation = cont }
                    }
                )
                if (ok) {
                    refreshContainerState()
                    showDistroSelection = false; showSlotPicker = false; pendingDistro = null
                    prefs.edit().putBoolean("setup_done", true).apply()
                    installDone = true
                }
            } finally {
                installInProgress = false
            }
        }
    }

    fun extractLocalIntoSlot(uri: Uri, containerId: Int) {
        scope.launch {
            try {
                val ok = NativeInstallCoordinator.extractRootfsFromUriToContainer(
                    context = context,
                    uri = uri,
                    containerId = containerId,
                    onProgress = { pct, msg -> installInProgress = true; installProgress = pct to msg },
                    onConfirmOverwrite = {
                        pendingOverwriteSlot = containerId
                        suspendCancellableCoroutine<Boolean> { cont -> confirmOverwriteContinuation = cont }
                    }
                )
                if (ok) {
                    refreshContainerState()
                    showDistroSelection = false; showSlotPicker = false; pendingDistro = null; pendingLocalUri = null
                    prefs.edit().putBoolean("setup_done", true).apply()
                    installDone = true
                }
            } finally {
                installInProgress = false
            }
        }
    }

    val pickFile = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            val exists = try {
                context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                    cursor.moveToFirst()
                    cursor.getLong(cursor.getColumnIndexOrThrow(OpenableColumns.SIZE)) > -1
                } ?: false
            } catch (e: Exception) { false }
            if (exists) { pendingLocalUri = uri; showSlotPicker = true }
            else Toast.makeText(context, context.getString(R.string.appscreen_selected_file_no_longer_exists_please_pick_a_val), Toast.LENGTH_LONG).show()
        }
    }

    fun enterTerminal() {
        try { WaylandBridge.nativeSetWmMode(WaylandBridge.WM_MODE_NESTED) } catch (_: Throwable) {}
        uiMode = UiMode.TERMINAL; keyboardWanted = false; waylandVisible = false
        PtyOutputRelay.setSessionIoLoggingEnabled(TerminalSessionIds.LEGACY_ARCH_X11_PTY, false)
        PtyOutputRelay.setSessionIoLoggingEnabled(TerminalSessionIds.ARCH_WAYLAND_DISPLAY, false)
        PtyOutputRelay.setSessionIoLoggingEnabled(TerminalSessionIds.DEBIAN_X11_DISPLAY, false)
        desktopLaunchBlackout = false
        AppLogger.log("Switched to terminal mode")
    }

    fun requestKeyboard() { keyboardWanted = true; showKeyboardTrigger++ }

    fun enterArchX11Desktop() {
        X11Runtime.ensureX11ServerProcessStarted(context)
        DisplayOrchestrator.runArchX11DesktopStartupScript(context = context, prefs = prefs, headlessInjectHandler = headlessX11InjectHandler, hasArchRootfs = hasContainer1)
        desktopLaunchBlackout = false; waylandVisible = false; pendingAutoShowWayland = false
        PtyOutputRelay.setSessionIoLoggingEnabled(TerminalSessionIds.ARCH_X11_DISPLAY, false)
        uiMode = UiMode.TERMINAL
        TerminalBackgroundX11.releaseBeforePrimaryAttaches()
        try {
            val intent = Intent(context, com.termux.x11.MainActivity::class.java).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            context.startActivity(intent)
        } catch (e: Exception) { Toast.makeText(context, context.getString(R.string.appscreen_failed_to_open_x11_desktop), Toast.LENGTH_SHORT).show() }
        AppLogger.log("Entered Arch X11 desktop")
    }

    fun prepareWaylandBackend() {
        if (!DisplayOrchestrator.prepareWaylandRuntimeAndStartServer(context, waylandRuntimeDir)) return
        if (desktopServerId == 0L) {
            desktopServerId = try { WaylandBridge.nativeCreateServer(waylandRuntimeDir, desktopSocketName) } catch (_: Throwable) { 0L }
        }
        if (desktopServerId != 0L) { try { WaylandBridge.nativeSetActiveServer(desktopServerId) } catch (_: Throwable) {} }
        desktopHiddenInjectedKey = DisplayOrchestrator.runArchWaylandStartupScriptIfNeeded(
            prefs = prefs, desktopSocketName = desktopSocketName, vulkanMode = desktopVulkanMode,
            openGLMode = desktopOpenGLMode, currentHiddenInjectedKey = desktopHiddenInjectedKey,
        ).hiddenInjectedKey
        AppLogger.log("Wayland backend prepared")
    }

    fun prepareX11Backend() {
        X11Runtime.ensureX11ServerProcessStarted(context)
        if (NativeBridge.isSessionAlive(TerminalSessionIds.ARCH_X11_DISPLAY)) { AppLogger.log("X11 backend already running"); return }
        DisplayOrchestrator.runArchX11DesktopStartupScript(context = context, prefs = prefs, headlessInjectHandler = headlessX11InjectHandler, hasArchRootfs = hasContainer1)
        AppLogger.log("X11 backend prepared")
    }

    fun enterArchWaylandDesktop() {
        if (!DisplayOrchestrator.prepareWaylandRuntimeAndStartServer(context, waylandRuntimeDir)) return
        if (desktopServerId == 0L) { desktopServerId = try { WaylandBridge.nativeCreateServer(waylandRuntimeDir, desktopSocketName) } catch (_: Throwable) { 0L } }
        if (desktopServerId != 0L) { try { WaylandBridge.nativeSetActiveServer(desktopServerId) } catch (_: Throwable) {} }
        try { WaylandBridge.nativeSetWmMode(WaylandBridge.WM_MODE_NESTED) } catch (_: Throwable) {}
        desktopLaunchBlackout = true
        desktopHiddenInjectedKey = DisplayOrchestrator.runArchWaylandStartupScriptIfNeeded(
            prefs = prefs, desktopSocketName = desktopSocketName, vulkanMode = desktopVulkanMode,
            openGLMode = desktopOpenGLMode, currentHiddenInjectedKey = desktopHiddenInjectedKey,
        ).hiddenInjectedKey
        pendingAutoShowWayland = true
        PtyOutputRelay.setSessionIoLoggingEnabled(TerminalSessionIds.LEGACY_ARCH_X11_PTY, false)
        PtyOutputRelay.setSessionIoLoggingEnabled(TerminalSessionIds.ARCH_WAYLAND_DISPLAY, false)
        PtyOutputRelay.setSessionIoLoggingEnabled(TerminalSessionIds.DEBIAN_X11_DISPLAY, false)
        uiMode = UiMode.ARCH_WAYLAND_DESKTOP; waylandVisible = false
        AppLogger.log("Entered Arch Wayland desktop")
    }

    fun enterWineDesktop() {
        X11Runtime.ensureX11ServerProcessStarted(context)
        if (NativeBridge.isSessionAlive(TerminalSessionIds.WINE_X11_DISPLAY)) {
            AppLogger.log("Wine X11 desktop already running – skipping startup script")
            desktopLaunchBlackout = false; waylandVisible = false; pendingAutoShowWayland = false
            uiMode = UiMode.TERMINAL
            TerminalBackgroundX11.releaseBeforePrimaryAttaches()
            try { context.startActivity(Intent(context, com.termux.x11.MainActivity::class.java).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }) }
            catch (e: Exception) { Toast.makeText(context, context.getString(R.string.appscreen_failed_to_open_x11_desktop), Toast.LENGTH_SHORT).show() }
            return
        }
        DisplayOrchestrator.runWineX11DesktopStartupScript(context = context, prefs = prefs, headlessInjectHandler = headlessX11InjectHandler, hasWineRootfs = hasContainer3)
        desktopLaunchBlackout = false; waylandVisible = false; pendingAutoShowWayland = false
        PtyOutputRelay.setSessionIoLoggingEnabled(TerminalSessionIds.WINE_X11_DISPLAY, false)
        uiMode = UiMode.TERMINAL
        TerminalBackgroundX11.releaseBeforePrimaryAttaches()
        try { context.startActivity(Intent(context, com.termux.x11.MainActivity::class.java).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }) }
        catch (e: Exception) { Toast.makeText(context, context.getString(R.string.appscreen_failed_to_open_x11_desktop), Toast.LENGTH_SHORT).show() }
        AppLogger.log("Entered Wine X11 desktop")
    }

    fun enterDebianWaylandDesktop() {
        if (!DisplayOrchestrator.prepareWaylandRuntimeAndStartServer(context, waylandRuntimeDir)) return
        if (desktopServerId == 0L) { desktopServerId = try { WaylandBridge.nativeCreateServer(waylandRuntimeDir, desktopSocketName) } catch (_: Throwable) { 0L } }
        if (desktopServerId != 0L) { try { WaylandBridge.nativeSetActiveServer(desktopServerId) } catch (_: Throwable) {} }
        try { WaylandBridge.nativeSetWmMode(WaylandBridge.WM_MODE_NESTED) } catch (_: Throwable) {}
        val sessionId = TerminalSessionIds.DEBIAN_TERMINAL
        if (!NativeBridge.isSessionAlive(sessionId)) NativeBridge.spawnSessionInRootfs(sessionId, 80, 24, TerminalSessionIds.rootfsKindForNativeId(sessionId))
        val script = prefs.getString("ddesktop_startup_script", "") ?: ""
        if (script.isNotEmpty()) NativeBridge.writeInput(sessionId, "$script\n".toByteArray())
        desktopLaunchBlackout = true; pendingAutoShowWayland = true
        PtyOutputRelay.setSessionIoLoggingEnabled(sessionId, false)
        uiMode = UiMode.DEBIAN_WAYLAND_DESKTOP; waylandVisible = false
        AppLogger.log("Entered Debian Wayland desktop")
    }

    fun enterWineWaylandDesktop() {
        if (!DisplayOrchestrator.prepareWaylandRuntimeAndStartServer(context, waylandRuntimeDir)) return
        if (desktopServerId == 0L) { desktopServerId = try { WaylandBridge.nativeCreateServer(waylandRuntimeDir, desktopSocketName) } catch (_: Throwable) { 0L } }
        if (desktopServerId != 0L) { try { WaylandBridge.nativeSetActiveServer(desktopServerId) } catch (_: Throwable) {} }
        try { WaylandBridge.nativeSetWmMode(WaylandBridge.WM_MODE_NESTED) } catch (_: Throwable) {}
        val sessionId = TerminalSessionIds.WINE_TERMINAL
        if (!NativeBridge.isSessionAlive(sessionId)) NativeBridge.spawnSessionInRootfs(sessionId, 80, 24, TerminalSessionIds.rootfsKindForNativeId(sessionId))
        val script = prefs.getString("wdesktop_startup_script", "") ?: ""
        if (script.isNotEmpty()) NativeBridge.writeInput(sessionId, "$script\n".toByteArray())
        desktopLaunchBlackout = true; pendingAutoShowWayland = true
        PtyOutputRelay.setSessionIoLoggingEnabled(sessionId, false)
        uiMode = UiMode.WINE_WAYLAND_DESKTOP; waylandVisible = false
        AppLogger.log("Entered Wine Wayland desktop")
    }

    fun enterDebianDesktop() {
        X11Runtime.ensureX11ServerProcessStarted(context)
        if (NativeBridge.isSessionAlive(TerminalSessionIds.DEBIAN_X11_DISPLAY)) {
            AppLogger.log("Debian X11 desktop already running – skipping startup script")
            desktopLaunchBlackout = false; waylandVisible = false; pendingAutoShowWayland = false
            uiMode = UiMode.TERMINAL
            TerminalBackgroundX11.releaseBeforePrimaryAttaches()
            try { context.startActivity(Intent(context, com.termux.x11.MainActivity::class.java).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }) }
            catch (e: Exception) { Toast.makeText(context, context.getString(R.string.appscreen_failed_to_open_x11_desktop), Toast.LENGTH_SHORT).show() }
            return
        }
        DisplayOrchestrator.runDebianX11DesktopStartupScript(context = context, prefs = prefs, headlessInjectHandler = headlessX11InjectHandler, hasDebianRootfs = hasContainer2)
        desktopLaunchBlackout = false
        PtyOutputRelay.setSessionIoLoggingEnabled(TerminalSessionIds.DEBIAN_X11_DISPLAY, false)
        waylandVisible = false; pendingAutoShowWayland = false
        uiMode = UiMode.TERMINAL
        TerminalBackgroundX11.releaseBeforePrimaryAttaches()
        try { context.startActivity(Intent(context, com.termux.x11.MainActivity::class.java).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }) }
        catch (e: Exception) { Toast.makeText(context, context.getString(R.string.appscreen_failed_to_open_x11_desktop), Toast.LENGTH_SHORT).show() }
        AppLogger.log("Entered Debian X11 desktop")
    }

    fun setLauncherDefaultFromMenuLabel(menuLabel: String) {
        launcherDefault = AppPrefs.menuLabelToLauncherPref(menuLabel)
        AppPrefs.writeLauncherDefault(prefs, launcherDefault)
        updateLauncherMarkers(context, launcherDefault)
    }
    
    
    
    fun enterChameleonDesktop() {
    // Start the Termux-side Broker + KWin + shim.
    // The `chameleon` script is a shell command that lives in the container's $PATH.
    // You must have bundled it into assets/usr/bin/chameleon (or generated it
    // in NativeInstallCoordinator). It handles launching Broker, KWin, and the shim.
    val sessionId = TerminalSessionIds.ARCH_TERMINAL
    if (!NativeBridge.isSessionAlive(sessionId)) {
        NativeBridge.spawnSessionInRootfs(
            sessionId, 80, 24,
            TerminalSessionIds.rootfsKindForNativeId(sessionId)
        )
    }
    NativeBridge.writeInput(sessionId, "chameleon\n".toByteArray())

    
    desktopLaunchBlackout = false
    waylandVisible = false
    pendingAutoShowWayland = false
    uiMode = UiMode.CHAMELEON_DESKTOP
    // No need to keep a "visible" flag — PresenterActivity is a separate
    // Activity that owns the screen. When it finishes, AppScreen resumes.

    // Launch the Chameleon PresenterActivity — it provides the SurfaceView
    // and connects to the Broker (via BrokerLink) to receive frames.
    try {
        val intent = Intent(context, app.chameleon.PresenterActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    } catch (e: Exception) {
        Toast.makeText(context, "Failed to open Chameleon desktop", Toast.LENGTH_SHORT).show()
        uiMode = UiMode.TERMINAL
    }
    AppLogger.log("Entered Chameleon desktop")
}
    
    

    fun runWineDesktopFromEnv() {
        scope.launch {
            drawerState.close()
            val targetSession = terminalSessionState.activeSessionId
            if (!NativeBridge.isSessionAlive(targetSession)) {
                NativeBridge.spawnSessionInRootfs(targetSession, 80, 24, TerminalSessionIds.rootfsKindForNativeId(targetSession))
                delay(300)
            }
            NativeBridge.writeInput(targetSession, "xfex\n".toByteArray())
            delay(2000)
            enterWineDesktop()
        }
    }

    fun requestAppRestart() {
        val intent = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK) }
        if (intent != null) context.startActivity(intent)
        (context as? Activity)?.finishAffinity()
        System.exit(0)
    }

    // ----- Effects -----
    LaunchedEffect(startInTerminal) {
        if (startInTerminal) { uiMode = UiMode.TERMINAL; pendingAutoShowWayland = false; desktopLaunchBlackout = false }
    }

    LaunchedEffect(launcherDefault) {
        if (!anyRootfsInstalled) return@LaunchedEffect
        when (launcherDefault) {
            AppPrefs.LAUNCHER_PREF_WAYLAND -> prepareWaylandBackend()
            AppPrefs.LAUNCHER_PREF_X11 -> prepareX11Backend()
        }
    }

    LaunchedEffect(installDone) {
        if (installDone) {
            delay(500)
            val intent = context.packageManager.getLaunchIntentForPackage(context.packageName)
                ?.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK) }
            if (intent != null) context.startActivity(intent)
            (context as? Activity)?.finish()
            System.exit(0)
        }
    }

    LaunchedEffect(Unit) {
        AppLogger.log("Starting native init and asset sync")
        MicManager.startupCleanup()
        WfmAssets.sync(context)
        for (id in 1..3) {
            val opts = NativeInstallCoordinator.loadProotOptions(context, id)
            NativeInstallCoordinator.saveProotOptions(context, id, opts)
        }
        val pkgPath = File(context.filesDir, "usr/bin/pkg")
        val hadPkgBefore = pkgPath.exists()
        val r = NativeInstallCoordinator.initNativeAndSyncAssets(
            context = context, prefs = prefs,
            allowedVulkan = VULKAN_MODES, allowedOpenGL = OPENGL_MODES,
            onBootstrapProgress = { pct, msg -> withContext(Dispatchers.Main) { bootstrapInProgress = true; bootstrapProgress = pct to msg } },
        )
        bootstrapInProgress = false
        if (!r.ok) {
            if (!pkgPath.exists()) bootstrapError = bootstrapProgress.second
            else { errorMsg = context.getString(R.string.appscreen_failed_to_init_native_layer); AppLogger.log("Native init FAILED") }
            return@LaunchedEffect
        }
        if (!hadPkgBefore && pkgPath.exists()) { AppLogger.log("Bootstrap just installed – restarting app"); installDone = true; return@LaunchedEffect }
        initialized = true
        refreshContainerState()
        if (!anyRootfsInstalled) {
            val hasNativeEnv = File(context.filesDir, "usr/bin/bash").exists() || File(context.filesDir, "usr/bin/sh").exists()
            if (hasNativeEnv) { markContainerAsNativeTerminal(1); refreshContainerState(); AppLogger.log("Auto-marked container 1 as native terminal (bash -l)") }
        }
        val mask = NativeBridge.getInstalledContainersMask()
        for (id in 1..3) {
            if ((mask and (1 shl (id - 1))) != 0) {
                withContext(Dispatchers.IO) {
                    val distro = DisplayOrchestrator.getContainerDistroType(context, id) ?: NativeInstallCoordinator.detectDistroFromRootfs(context, id)
                    if (distro != null) { NativeInstallCoordinator.saveContainerDistro(context, id, distro); NativeInstallCoordinator.writeContainerEnvironment(context, id, distro) }
                }
            }
        }
        File(context.filesDir, "drivers").listFiles { f -> f.name.startsWith("turnip_") && f.name.endsWith(".tmp") }?.forEach { it.delete() }
        onAppReady()
        desktopVulkanMode = r.desktopModes.vulkan
        desktopOpenGLMode = r.desktopModes.openGL
        GraphicsModeController.applyAndMaybeToggleVirglHost(
            prefs = prefs,
            previous = GraphicsModeController.Modes(desktopVulkanMode, desktopOpenGLMode),
            modes = GraphicsModeController.Modes(desktopVulkanMode, desktopOpenGLMode)
        )
        updateLauncherMarkers(context, launcherDefault)
        if (!anyRootfsInstalled) {
            distroFetchState = DistroFetchState.LOADING
            availableDistros = withContext(Dispatchers.IO) { NativeInstallCoordinator.fetchAvailableDistros(NativeInstallCoordinator.DistroSource.CUSTOM) }
            distroFetchState = if (availableDistros.isEmpty()) DistroFetchState.ERROR else DistroFetchState.LOADED
            showDistroSelection = true
        }
    }

    LaunchedEffect(Unit) {
        if (!MicManager.isEnabled(context)) return@LaunchedEffect
        var waited = 0
        while (waited < 15_000) {
            if (MicManager.getSourceName() != null) { MicManager.pinDefaultSource(); return@LaunchedEffect }
            delay(500); waited += 500
        }
    }

    LaunchedEffect(showWayland) {
        setImmersiveMode(context as? Activity, immersive = showWayland)
        InputRouteState.waylandVisible = showWayland
        if (showWayland) {
            desktopLaunchBlackout = false
            try { WaylandBridge.nativeResetKeyboardState() } catch (_: Throwable) {}
        }
    }

    LaunchedEffect(showX11) {
        InputRouteState.lorieX11DisplayVisible = showX11
        if (showX11) { waylandVisible = false; pendingAutoShowWayland = false }
    }

    LaunchedEffect(waylandScriptEditorOpen, archX11ScriptEditorOpen, debianX11ScriptEditorOpen, wineX11ScriptEditorOpen, debianWaylandScriptEditorOpen, wineWaylandScriptEditorOpen) {
        if (waylandScriptEditorOpen || archX11ScriptEditorOpen || debianX11ScriptEditorOpen || wineX11ScriptEditorOpen || debianWaylandScriptEditorOpen || wineWaylandScriptEditorOpen) {
            keyboardWanted = false
        }
    }

    LaunchedEffect(pendingAutoShowWayland) {
        if (!pendingAutoShowWayland) return@LaunchedEffect
        WaylandVisibilityCoordinator.waitUntilDesktopClientReady(
            isStillPending = {
                pendingAutoShowWayland &&
                    (uiMode == UiMode.ARCH_WAYLAND_DESKTOP || uiMode == UiMode.DEBIAN_WAYLAND_DESKTOP || uiMode == UiMode.WINE_WAYLAND_DESKTOP) &&
                    !waylandVisible
            },
            hasActiveClients = { WaylandBridge.nativeHasActiveClients() },
            onReady = { waylandVisible = true; pendingAutoShowWayland = false },
        )
    }

    LaunchedEffect(anyRootfsInstalled, startInTerminal) {
        if (!anyRootfsInstalled) return@LaunchedEffect
        var waited = 0
        while (!NativeBridge.isSessionAlive(TerminalSessionIds.ARCH_WAYLAND_DISPLAY) && waited < 100) { delay(20); waited++ }
        desktopLaunchBlackout = false
        if (uiMode == UiMode.ARCH_WAYLAND_DESKTOP) return@LaunchedEffect
        uiMode = UiMode.TERMINAL
        when (AppPrefs.migrateLauncherPref(launcherDefault)) {
            AppPrefs.LAUNCHER_PREF_WAYLAND -> prepareWaylandBackend()
            AppPrefs.LAUNCHER_PREF_X11 -> prepareX11Backend()
        }
    }

    LaunchedEffect(terminalSessionState.activeSessionId) {
        prefs.edit().putInt("active_terminal_session_id", terminalSessionState.activeSessionId).apply()
    }

    LaunchedEffect(bootstrapUri) {
        val uri = bootstrapUri ?: return@LaunchedEffect
        if (bootstrapInProgress) return@LaunchedEffect
        bootstrapInProgress = true
        bootstrapProgress = 0 to context.getString(R.string.appscreen_copying_archive)
        val dataDir = context.filesDir; val usrDir = File(dataDir, "usr"); val cacheDir = context.cacheDir
        val tempArchive = File(cacheDir, "bootstrap_${System.currentTimeMillis()}.tar.xz")
        try {
            withContext(Dispatchers.IO) {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    tempArchive.outputStream().use { output -> input.copyTo(output) }
                }
            }
            val totalSize = 209L * 1024 * 1024
            val xzBinary = File(usrDir, "bin/xz").absolutePath
            val pvBinary = File(usrDir, "bin/pv").absolutePath
            val tarBinary = File(usrDir, "bin/tar").absolutePath
            val libDir = File(usrDir, "lib").absolutePath
            for (path in listOf(xzBinary, pvBinary, tarBinary)) {
                if (!File(path).exists()) throw Exception("Missing binary: $path")
                File(path).setExecutable(true)
            }
            val env = mapOf(
                "PATH" to "${File(usrDir, "bin").absolutePath}:/system/bin:/sbin:/bin",
                "LD_LIBRARY_PATH" to "$libDir:/system/lib64:/lib",
                "TMPDIR" to cacheDir.absolutePath
            )
            val shellCmd = "rm -rf ${dataDir.absolutePath}/usr/share/X11/xkb && " +
                    "$xzBinary -dc ${tempArchive.absolutePath} | " +
                    "$pvBinary -n -s $totalSize | " +
                    "$tarBinary -xf - -C ${dataDir.absolutePath}"
            withContext(Dispatchers.IO) {
                val process = ProcessBuilder("/system/bin/sh", "-c", shellCmd).directory(cacheDir)
                    .apply { environment().putAll(env) }.redirectErrorStream(false).start()
                val stderrLines = mutableListOf<String>()
                val progressJob = launch {
                    process.errorStream.bufferedReader().use { reader ->
                        var line = reader.readLine()
                        while (line != null) {
                            stderrLines.add(line)
                            val percent = line.toIntOrNull()
                            if (percent != null && percent in 0..100) withContext(Dispatchers.Main) {
                                bootstrapProgress = percent to context.getString(R.string.appscreen_extracting_percent, percent)
                            }
                            line = reader.readLine()
                        }
                    }
                }
                val exitCode = process.waitFor(); progressJob.join(); tempArchive.delete()
                withContext(Dispatchers.Main) {
                    if (exitCode == 0) {
                        bootstrapProgress = 100 to context.getString(R.string.appscreen_installed)
                        Toast.makeText(context, context.getString(R.string.appscreen_package_installed), Toast.LENGTH_SHORT).show()
                        installWineDependenciesInNativeSession()
                    } else {
                        val errMsg = stderrLines.joinToString("\n").ifEmpty { "unknown error" }
                        bootstrapError = context.getString(R.string.appscreen_extraction_failed_exit, exitCode, errMsg)
                        Toast.makeText(context, context.getString(R.string.appscreen_extraction_failed), Toast.LENGTH_LONG).show()
                    }
                }
            }
        } catch (e: Exception) {
            withContext(Dispatchers.Main) {
                bootstrapError = context.getString(R.string.appscreen_error_with_message, e.message ?: "")
                Toast.makeText(context, context.getString(R.string.appscreen_installation_error), Toast.LENGTH_LONG).show()
            }
        } finally {
            withContext(Dispatchers.Main) { bootstrapInProgress = false; bootstrapUri = null }
        }
    }

    // ----- Persistence helpers -----
    fun persistMouseMode(mode: Int) { mouseMode = mode; AppPrefs.writeInt(prefs, "mouse_mode", mode) }
    fun persistResolutionPercent(pct: Int) { resolutionPercent = pct.coerceIn(10, 100); AppPrefs.writeInt(prefs, "resolution_percent", resolutionPercent) }
    fun persistScalePercent(pct: Int) { scalePercent = pct.coerceIn(100, 1000).let { v -> ((v + 50) / 100) * 100 }; AppPrefs.writeInt(prefs, "scale_percent", scalePercent) }
    fun persistTerminalFont(key: String) { terminalFontKey = key; AppPrefs.writeString(prefs, ShellFonts.PREF_KEY, key) }

    // =================================================================
    // Early Blocking States
    // =================================================================
    errorMsg?.let { msg ->
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text(msg, color = MaterialTheme.colorScheme.onBackground) }
        return
    }
    if (bootstrapInProgress) { InstallScreen(progress = bootstrapProgress.first, message = bootstrapProgress.second); return }
    if (!initialized) { Box(modifier = Modifier.fillMaxSize().background(Color.Black)); return }
    if (deleteInProgress || removingNativeEnvInProgress) {
        Surface(modifier = Modifier.fillMaxSize(), color = Color(0xFF07040E)) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(modifier = Modifier.size(48.dp), color = Color(0xFFC3B6F9))
                    Spacer(modifier = Modifier.height(16.dp))
                    Text(if (removingNativeEnvInProgress) stringResource(R.string.appscreen_removing_native_environment) else stringResource(R.string.appscreen_deleting_container), style = MaterialTheme.typography.bodyLarge, color = Color.White)
                }
            }
        }
        return
    }
    if (backupInProgress) { InstallScreen(progress = backupProgress.first, message = backupProgress.second); return }
    if (installInProgress) { InstallScreen(progress = installProgress.first, message = installProgress.second); return }
    if (installDone) { Surface(modifier = Modifier.fillMaxSize(), color = Color(0xFF07040E)) {}; return }

    // =================================================================
    // Delegated Full-Screen Overlays & Dialogs
    // =================================================================
    val dialogState = AppScreenDialogState(
        hasContainer1 = hasContainer1, hasContainer2 = hasContainer2, hasContainer3 = hasContainer3,
        bootstrapError = bootstrapError, onDismissBootstrapError = { bootstrapError = null },
        showWineDownloadDialog = showWineDownloadDialog, onDismissWineDownloadDialog = { showWineDownloadDialog = false },
        showWineMoreComponentsDialog = showWineMoreComponentsDialog,
        onOpenWineMoreComponents = { showWineDownloadDialog = false; showWineMoreComponentsDialog = true },
        onDismissWineMoreComponentsDialog = { showWineMoreComponentsDialog = false },
        wineDownloadInProgress = wineDownloadInProgress, wineDownloadProgress = wineDownloadProgress,
                onDownloadAndInstallWine = { url, fileName, isWineComponents ->
            wineDownloadJob?.cancel()
            wineDownloadJob = scope.launch {
                downloadAndInstallWine(
                    context = context, url = url, fileName = fileName, isWineComponents = isWineComponents,
                    onProgress = { pct, msg -> wineDownloadProgress = pct to msg },
                    onInProgressChange = { wineDownloadInProgress = it },
                    onWineInstalled = { installWineDependenciesInNativeSession() },
                    onWineDialogDismiss = { showWineDownloadDialog = false; showWineMoreComponentsDialog = false },
                )
            }
        },
        onCancelWineDownload = {
            wineDownloadJob?.cancel(); wineDownloadJob = null; wineDownloadInProgress = false; wineDownloadProgress = 0 to ""
        },
        onPickWineComponent = { pickWineComponent.launch(arrayOf("application/x-xz", "application/x-tar", "application/gzip", "application/x-7z-compressed", "application/zip", "*/*")) },
        showPanvkDriverDialog = showPanvkDriverDialog, onDismissPanvkDriverDialog = { showPanvkDriverDialog = false },
        panvkMissingContainers = panvkMissingContainers, panvkDownloadInProgress = panvkDownloadInProgress, panvkDownloadProgress = panvkDownloadProgress,
        onStartPanvkDownload = {
            panvkDownloadInProgress = true
            scope.launch {
                try {
                    downloadAndExtractPanvkDrivers(
                        context, prefs, panvkMissingContainers,
                        onProgress = { pct, msg -> panvkDownloadProgress = pct to msg },
                        onInProgressChange = { panvkDownloadInProgress = it }
                    )
                } finally {
                    panvkDownloadInProgress = false
                    showPanvkDriverDialog = false
                }
            }
        },
        showTurnipDriverDialog = showTurnipDriverDialog, onDismissTurnipDriverDialog = { showTurnipDriverDialog = false },
        turnipMissingContainers = turnipMissingContainers, turnipDownloadInProgress = turnipDownloadInProgress, turnipDownloadProgress = turnipDownloadProgress,
        onStartTurnipDownload = {
            turnipDownloadInProgress = true
            scope.launch {
                try {
                    downloadAndExtractTurnipDrivers(
                        context, prefs, turnipMissingContainers,
                        onProgress = { pct, msg -> turnipDownloadProgress = pct to msg },
                        onInProgressChange = { turnipDownloadInProgress = it }
                    )
                } finally {
                    turnipDownloadInProgress = false
                    showTurnipDriverDialog = false
                }
            }
        },
        showSlotPicker = showSlotPicker, pendingDistro = pendingDistro, pendingLocalUri = pendingLocalUri,
        onDismissSlotPicker = { showSlotPicker = false; pendingDistro = null; pendingLocalUri = null; confirmOverwriteContinuation?.cancel(); confirmOverwriteContinuation = null },
        onSelectSlot = { id ->
            showSlotPicker = false
            if (pendingDistro != null) installIntoSlot(pendingDistro!!, id)
            else if (pendingLocalUri != null) extractLocalIntoSlot(pendingLocalUri!!, id)
            pendingDistro = null; pendingLocalUri = null
        },
        pendingOverwriteSlot = pendingOverwriteSlot,
        onResolveOverwrite = { confirmed ->
            pendingOverwriteSlot = null
            confirmOverwriteContinuation?.resumeWith(Result.success(confirmed))
            confirmOverwriteContinuation = null
        },
        showContainerManager = showContainerManager, onCloseContainerManager = { showContainerManager = false },
        onContainerInstallClick = { id -> showContainerManager = false; handleContainerInstallClick(id) },
        onRequestDeleteContainer = { id -> showContainerManager = false; showDeleteConfirmation = id },
        onRequestBackupContainer = { id -> pendingContainerForBackup = id; backupFilePicker.launch("container${id}_backup.tar.xz") },
        onPickBootstrapFile = { showContainerManager = false; pickBootstrapFile.launch(arrayOf("application/x-xz", "*/*")) },
        onOpenWineDownloadFromManager = { showContainerManager = false; showWineDownloadDialog = true },
        onRequestCleanCache = { showContainerManager = false; showCleanCacheConfirmation = true },
        onRequestRemoveNativeEnv = { showContainerManager = false; showRemoveNativeEnvConfirmation = true },
        showDeleteConfirmation = showDeleteConfirmation, onDismissDeleteConfirmation = { showDeleteConfirmation = null },
        onConfirmDeleteContainer = { containerId ->
            showDeleteConfirmation = null; deleteInProgress = true
            scope.launch {
                try { if (NativeInstallCoordinator.deleteContainerContents(context, containerId)) refreshContainerState() }
                finally { deleteInProgress = false }
            }
        },
        showNativeContainerPrompt = showNativeContainerPrompt, onDismissNativeContainerPrompt = { showNativeContainerPrompt = null },
        onConfirmNativeContainer = { containerId ->
            markContainerAsNativeTerminal(containerId); showNativeContainerPrompt = null
            Toast.makeText(context, context.getString(R.string.appscreen_native_terminal_set_toast, containerId), Toast.LENGTH_SHORT).show()
        },
        onDeclineNativeContainer = { containerId -> showNativeContainerPrompt = null; proceedToDistroSelection(containerId) },
        showCleanCacheConfirmation = showCleanCacheConfirmation, onDismissCleanCache = { showCleanCacheConfirmation = false },
        onConfirmCleanCache = { scope.launch { NativeInstallCoordinator.cleanCacheTarballs(context) }; showCleanCacheConfirmation = false },
        showRemoveNativeEnvConfirmation = showRemoveNativeEnvConfirmation, onDismissRemoveNativeEnv = { showRemoveNativeEnvConfirmation = false },
        onConfirmRemoveNativeEnv = { showRemoveNativeEnvConfirmation = false; removeNativeEnvironment() },
        showExitDialog = showExitDialog, onDismissExitDialog = { showExitDialog = false },
        onConfirmExit = {
            showExitDialog = false
            context.stopService(Intent(context, X11ServerService::class.java))
            (context as? Activity)?.finishAffinity()
            System.exit(0)
        },
        showDistroSelection = showDistroSelection, availableDistros = availableDistros, distroFetchState = distroFetchState,
        onFetchDistros = { source ->
            scope.launch {
                distroFetchState = DistroFetchState.LOADING
                availableDistros = withContext(Dispatchers.IO) { NativeInstallCoordinator.fetchAvailableDistros(source) }
                distroFetchState = if (availableDistros.isEmpty()) DistroFetchState.ERROR else DistroFetchState.LOADED
            }
        },
        onPickLocalDistroFile = { pickFile.launch(arrayOf("application/x-xz", "*/*")) },
        onSelectDistro = { distro ->
            val targetContainer = pendingContainerForInstall
            if (targetContainer != null) {
                pendingContainerForInstall = null
                pendingDistro = distro
                val occupied = when (targetContainer) {
                    1 -> hasContainer1; 2 -> hasContainer2; 3 -> hasContainer3; else -> false
                }
                if (occupied) pendingOverwriteSlot = targetContainer
                else installIntoSlot(distro, targetContainer)
            } else {
                pendingDistro = distro
                showSlotPicker = true
            }
        },
        onContinueWithoutInstalling = {
            showDistroSelection = false; pendingContainerForInstall = null
            prefs.edit().putBoolean("setup_done", true).apply()
        }
    )

    if (AppScreenOverlaysAndDialogs(state = dialogState)) return

    // =================================================================
    // Main UI via AppDrawerContent.kt
    // =================================================================
    val isAnyDialogVisible = showContainerManager || showDeleteConfirmation != null || showCleanCacheConfirmation ||
            showRemoveNativeEnvConfirmation || showNativeContainerPrompt != null || showSlotPicker ||
            pendingOverwriteSlot != null || bootstrapError != null ||
            showDistroSelection || showTurnipDriverDialog || showPanvkDriverDialog || showExitDialog ||
            showWineDownloadDialog || showWineMoreComponentsDialog || wineDownloadInProgress

    AppDrawerContent(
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
        showKeyboardTrigger = showKeyboardTrigger,
        keyboardWanted = keyboardWanted,
        onKeyboardTriggerConsumed = { showKeyboardTrigger = 0 },
        desktopLaunchBlackout = desktopLaunchBlackout,
        onDismissDesktopLaunchBlackout = {
            desktopLaunchBlackout = false
            waylandVisible = false
            pendingAutoShowWayland = false
            uiMode = UiMode.TERMINAL
        },
        showWayland = showWayland,
        showX11 = showX11,
        waylandRuntimeDir = waylandRuntimeDir,
        x11MouseMode = x11MouseMode,
        rendererSessionResetEpoch = rendererSessionResetEpoch,
        hasContainer1 = hasContainer1,
        hasContainer2 = hasContainer2,
        hasContainer3 = hasContainer3,
        isAnyDialogVisible = isAnyDialogVisible,
        archX11ScriptEditorOpen = archX11ScriptEditorOpen,
        waylandScriptEditorOpen = waylandScriptEditorOpen,
        wineX11ScriptEditorOpen = wineX11ScriptEditorOpen,
        wineWaylandScriptEditorOpen = wineWaylandScriptEditorOpen,
        debianX11ScriptEditorOpen = debianX11ScriptEditorOpen,
        debianWaylandScriptEditorOpen = debianWaylandScriptEditorOpen,
        onArchX11ScriptEditorOpenChange = { archX11ScriptEditorOpen = it },
        onWaylandScriptEditorOpenChange = { waylandScriptEditorOpen = it },
        onWineX11ScriptEditorOpenChange = { wineX11ScriptEditorOpen = it },
        onWineWaylandScriptEditorOpenChange = { wineWaylandScriptEditorOpen = it },
        onDebianX11ScriptEditorOpenChange = { debianX11ScriptEditorOpen = it },
        onDebianWaylandScriptEditorOpenChange = { debianWaylandScriptEditorOpen = it },
        onEnterArchX11Desktop = { enterArchX11Desktop() },
        onEnterArchWaylandDesktop = { enterArchWaylandDesktop() },
        onEnterDebianX11Desktop = { enterDebianDesktop() },
        onEnterDebianWaylandDesktop = { enterDebianWaylandDesktop() },
        onEnterWineX11Desktop = { enterWineDesktop() },
        onEnterWineWaylandDesktop = { enterWineWaylandDesktop() },
        onEnterChameleonDesktop = { enterChameleonDesktop() },
        onEnterTerminal = { enterTerminal() },
        onRequestKeyboard = { requestKeyboard() },
        onShowExitDialog = { showExitDialog = true },
        onRunWineDesktop = { runWineDesktopFromEnv() },
        onRequestAppRestart = { requestAppRestart() },
        onSetLauncherDefaultFromMenuLabel = { setLauncherDefaultFromMenuLabel(it) },
        onSetDesktopVulkanMode = { mode ->
            setDesktopVulkanMode(
                context = context,
                prefs = prefs,
                mode = mode,
                currentVulkan = desktopVulkanMode,
                currentOpenGL = desktopOpenGLMode,
                activeSessionId = terminalSessionState.activeSessionId,
                hasContainer1 = hasContainer1,
                hasContainer2 = hasContainer2,
                hasContainer3 = hasContainer3,
                onReset = { rendererSessionResetEpoch++ },
                onModesChanged = { v, gl -> desktopVulkanMode = v; desktopOpenGLMode = gl },
                onMissingTurnip = { turnipMissingContainers = it; showTurnipDriverDialog = true },
                onMissingPanvk = { panvkMissingContainers = it; showPanvkDriverDialog = true },
            )
        },
        onSetDesktopOpenGLMode = { mode ->
            setDesktopOpenGLMode(
                context = context,
                prefs = prefs,
                mode = mode,
                currentVulkan = desktopVulkanMode,
                currentOpenGL = desktopOpenGLMode,
                activeSessionId = terminalSessionState.activeSessionId,
                onReset = { rendererSessionResetEpoch++ },
                onModesChanged = { v, gl -> desktopVulkanMode = v; desktopOpenGLMode = gl },
            )
        },
        onPersistTerminalFont = { persistTerminalFont(it) },
        onPersistMouseMode = { persistMouseMode(it) },
        onPersistResolutionPercent = { persistResolutionPercent(it) },
        onPersistScalePercent = { persistScalePercent(it) },
        onTerminalSessionStateChange = { terminalSessionState = it },
        onExecuteCommand = { cmd -> NativeBridge.writeInput(terminalSessionState.activeSessionId, "$cmd\n".toByteArray()) },
        onOpenContainerManager = { showContainerManager = true },
    )
}