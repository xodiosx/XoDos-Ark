package app.xodos2.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.widget.Toast
import app.xodos2.*
import app.xodos2.ui.prefs.AppPrefs
import app.xodos2.ui.runtime.*
import app.xodos2.ui.runtime.NativeInstallCoordinator.DistroDescriptor
import kotlinx.coroutines.*
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.coroutineContext

/**
 * Top-level downloader/graphics helpers extracted from AppScreen.kt.
 * All functions receive the caller's scope/context/prefs and use the
 * callback hooks to update UI state, so they stay decoupled from the
 * composition.
 */

suspend fun downloadAndExtractTurnipDrivers(
    context: Context,
    prefs: android.content.SharedPreferences,
    containerIds: List<Int>,
    onProgress: (Int, String) -> Unit,
    onInProgressChange: (Boolean) -> Unit,
) = withContext(Dispatchers.IO) {
    val baseUrl = "https://github.com/xodiosx/mesa-for-android-container/releases/download/mirror-turnip-26.2.0-devel-20260511"
    val driversDir = File(context.filesDir, "drivers").apply { mkdirs() }
    val gl4esName = "xodos-gl4es-driver.tar.xz"
    val gl4esFile = File(driversDir, gl4esName)
    val gl4esTmpFile = File(driversDir, "$gl4esName.tmp")

    if (!gl4esFile.exists() || gl4esFile.length() == 0L) {
        withContext(Dispatchers.Main) { onProgress(0, context.getString(R.string.appscreen_downloading_gl4es_driver)) }
        gl4esTmpFile.delete()
        try {
            val connection = URL("$baseUrl/$gl4esName").openConnection() as HttpURLConnection
            connection.connect()
            connection.inputStream.use { input ->
                gl4esTmpFile.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var read: Int
                    while (input.read(buffer).also { read = it } != -1) output.write(buffer, 0, read)
                }
            }
            if (gl4esTmpFile.length() == 0L) throw Exception("Gl4es download empty")
            if (!gl4esTmpFile.renameTo(gl4esFile)) throw Exception("Failed to rename gl4es archive")
        } catch (e: Exception) {
            withContext(Dispatchers.Main) { onProgress(-1, context.getString(R.string.appscreen_gl4es_download_failed_with_message, e.message ?: "")) }
            return@withContext
        }
    }

    for (id in containerIds) {
        val distro = DisplayOrchestrator.getContainerDistroType(context, id) ?: continue
        val assetName = "turnip_26.2.0-devel-20260511_${DisplayOrchestrator.turnipAssetPattern(distro)}_arm64.tar.gz"
        val downloadUrl = "$baseUrl/$assetName"
        val destFile = File(driversDir, assetName)
        val tmpFile = File(driversDir, "$assetName.tmp")

        if (destFile.exists() && destFile.length() > 0) {
            withContext(Dispatchers.Main) { onProgress(80, context.getString(R.string.appscreen_turnip_already_downloaded_extracting)) }
            val ok = DisplayOrchestrator.extractTurnipDriver(context, id, distro)
            if (ok) DisplayOrchestrator.extractDriverTarball(context, id, gl4esFile)
            withContext(Dispatchers.Main) { onProgress(if (ok) 100 else -1, context.getString(if (ok) R.string.appscreen_done else R.string.appscreen_extraction_failed_2)) }
            continue
        }

        tmpFile.delete()
        withContext(Dispatchers.Main) { onInProgressChange(true) }
        try {
            val connection = URL(downloadUrl).openConnection() as HttpURLConnection
            connection.connect()
            val totalSize = connection.contentLengthLong
            connection.inputStream.use { input ->
                tmpFile.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var bytesCopied = 0L
                    var read: Int
                    while (input.read(buffer).also { read = it } != -1) {
                        output.write(buffer, 0, read)
                        bytesCopied += read
                        val pct = if (totalSize > 0) (bytesCopied * 100 / totalSize).toInt() else 0
                        withContext(Dispatchers.Main) { onProgress(pct, context.getString(R.string.appscreen_downloading_turnip_for_container, id)) }
                    }
                }
            }
            if (tmpFile.length() == 0L) throw Exception("Turnip download empty")
            if (!tmpFile.renameTo(destFile)) throw Exception("Failed to rename Turnip archive")
            withContext(Dispatchers.Main) { onProgress(80, context.getString(R.string.appscreen_extracting)) }
            val turnipOk = DisplayOrchestrator.extractTurnipDriver(context, id, distro)
            if (turnipOk) DisplayOrchestrator.extractDriverTarball(context, id, gl4esFile)
            withContext(Dispatchers.Main) { onProgress(if (turnipOk) 100 else -1, context.getString(if (turnipOk) R.string.appscreen_done else R.string.appscreen_turnip_extraction_failed)) }
        } catch (e: Exception) {
            withContext(Dispatchers.Main) { onProgress(-1, context.getString(R.string.appscreen_download_failed_with_message, e.message ?: "")) }
            tmpFile.delete()
        } finally {
            withContext(Dispatchers.Main) {
                onInProgressChange(false)
            }
        }
    }
    withContext(Dispatchers.Main) { DisplayOrchestrator.updateContainersSystemEnvironment(context, prefs) }
}

suspend fun downloadAndExtractPanvkDrivers(
    context: Context,
    prefs: android.content.SharedPreferences,
    containerIds: List<Int>,
    onProgress: (Int, String) -> Unit,
    onInProgressChange: (Boolean) -> Unit,
) = withContext(Dispatchers.IO) {
    val baseUrl = "https://github.com/xodiosx/mesa-for-android-container/releases/download/mirror-turnip-26.2.0-devel-20260511"
    val driversDir = File(context.filesDir, "drivers").apply { mkdirs() }
    val gl4esName = "xodos-gl4es-driver.tar.xz"
    val gl4esFile = File(driversDir, gl4esName)
    val gl4esTmpFile = File(driversDir, "$gl4esName.tmp")

    if (!gl4esFile.exists() || gl4esFile.length() == 0L) {
        withContext(Dispatchers.Main) { onProgress(0, context.getString(R.string.appscreen_downloading_gl4es_driver)) }
        gl4esTmpFile.delete()
        try {
            val connection = URL("$baseUrl/$gl4esName").openConnection() as HttpURLConnection
            connection.connect()
            connection.inputStream.use { input ->
                gl4esTmpFile.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var read: Int
                    while (input.read(buffer).also { read = it } != -1) output.write(buffer, 0, read)
                }
            }
            if (gl4esTmpFile.length() == 0L) throw Exception("gl4es download empty")
            if (!gl4esTmpFile.renameTo(gl4esFile)) throw Exception("Failed to rename gl4es archive")
        } catch (e: Exception) {
            withContext(Dispatchers.Main) { onProgress(-1, context.getString(R.string.appscreen_gl4es_download_failed_lower_with_message, e.message ?: "")) }
            return@withContext
        }
    }

    val panvkName = "panvk.tar.xz"
    val panvkFile = File(driversDir, panvkName)
    val panvkTmpFile = File(driversDir, "$panvkName.tmp")

    if (!panvkFile.exists() || panvkFile.length() == 0L) {
        withContext(Dispatchers.Main) { onProgress(0, context.getString(R.string.appscreen_downloading_panvk_driver)) }
        panvkTmpFile.delete()
        try {
            val connection = URL("$baseUrl/$panvkName").openConnection() as HttpURLConnection
            connection.connect()
            val totalSize = connection.contentLengthLong
            connection.inputStream.use { input ->
                panvkTmpFile.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var bytesCopied = 0L
                    var read: Int
                    while (input.read(buffer).also { read = it } != -1) {
                        output.write(buffer, 0, read)
                        bytesCopied += read
                        val pct = if (totalSize > 0) (bytesCopied * 100 / totalSize).toInt() else 0
                        withContext(Dispatchers.Main) { onProgress(pct, context.getString(R.string.appscreen_downloading_panvk_percent, pct)) }
                    }
                }
            }
            if (panvkTmpFile.length() == 0L) throw Exception("PANVK download empty")
            if (!panvkTmpFile.renameTo(panvkFile)) throw Exception("Failed to rename PANVK archive")
        } catch (e: Exception) {
            withContext(Dispatchers.Main) { onProgress(-1, context.getString(R.string.appscreen_panvk_download_failed, e.message ?: "")) }
            return@withContext
        }
    }

    for (id in containerIds) {
        withContext(Dispatchers.Main) { onProgress(80, context.getString(R.string.appscreen_extracting_panvk_into_container, id)) }
        val panvkOk = DisplayOrchestrator.extractPanvkDriver(context, id)
        if (!panvkOk) {
            withContext(Dispatchers.Main) { onProgress(-1, context.getString(R.string.appscreen_panvk_extraction_failed_container, id)) }
            return@withContext
        }
        withContext(Dispatchers.Main) { onProgress(90, context.getString(R.string.appscreen_extracting_gl4es_into_container, id)) }
        DisplayOrchestrator.extractDriverTarball(context, id, gl4esFile)
    }

    withContext(Dispatchers.Main) {
        onProgress(100, context.getString(R.string.appscreen_done))
        DisplayOrchestrator.updateContainersSystemEnvironment(context, prefs)
    }
}

suspend fun downloadAndInstallWine(
    context: Context,
    url: String,
    fileName: String,
    isWineComponents: Boolean,
    onProgress: (Int, String) -> Unit,
    onInProgressChange: (Boolean) -> Unit,
    onWineInstalled: () -> Unit,
    onWineDialogDismiss: () -> Unit,
) = coroutineScope {
        onInProgressChange(true)
        onProgress(0, context.getString(R.string.appscreen_starting_download))
        val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).apply { mkdirs() }
        val outputFile = File(downloadsDir, fileName)
        val tmpFile = File(downloadsDir, "$fileName.tmp")
        try {
            val alreadyCached = outputFile.exists() && outputFile.length() > 0L
            if (alreadyCached) {
                withContext(Dispatchers.Main) { onProgress(100, context.getString(R.string.appscreen_wine_using_cached, fileName)) }
                delay(400)
            } else {
                withContext(Dispatchers.IO) {
                    val conn = URL(url).openConnection() as HttpURLConnection
                    conn.connectTimeout = 15_000
                    conn.readTimeout = 15_000
                    conn.instanceFollowRedirects = true
                    conn.setRequestProperty("User-Agent", "XoDosArk/1.0")
                    conn.connect()
                    val totalSize = conn.contentLengthLong
                    tmpFile.delete()
                    conn.inputStream.use { input ->
                        tmpFile.outputStream().use { output ->
                            val buf = ByteArray(64 * 1024)
                            var copied = 0L
                            var read: Int
                            while (input.read(buf).also { read = it } != -1) {
                                coroutineContext.ensureActive()
                                output.write(buf, 0, read)
                                copied += read
                                if (totalSize > 0) {
                                    val pct = (copied * 100 / totalSize).toInt()
                                    withContext(Dispatchers.Main) { onProgress(pct, context.getString(R.string.appscreen_downloading_percent, pct)) }
                                }
                            }
                        }
                    }
                }
                if (!tmpFile.renameTo(outputFile)) throw Exception("Failed to rename downloaded file")
            }
            withContext(Dispatchers.Main) { onProgress(100, context.getString(R.string.appscreen_extracting)) }
            val dataDir = context.filesDir
            val usrDir = File(dataDir, "usr")
            val cacheDir = context.cacheDir
            val xzBinary = File(usrDir, "bin/xz").absolutePath
            val pvBinary = File(usrDir, "bin/pv").absolutePath
            val tarBinary = File(usrDir, "bin/tar").absolutePath
            val libDir = File(usrDir, "lib").absolutePath
            val wineceDir = File(usrDir, "opt/winece").absolutePath
            for (p in listOf(xzBinary, pvBinary, tarBinary)) {
                if (!File(p).exists()) throw Exception("Missing binary: $p")
                File(p).setExecutable(true)
            }
            val env = mapOf(
                "PATH" to "${File(usrDir, "bin").absolutePath}:/system/bin:/sbin:/bin",
                "LD_LIBRARY_PATH" to "$libDir:/system/lib64:/lib",
                "TMPDIR" to cacheDir.absolutePath
            )
            val estTotalSize = outputFile.length() * 3
            val shellCmd = (if (isWineComponents) "" else "rm -rf $wineceDir && ") +
                    "$xzBinary -dc ${outputFile.absolutePath} | $pvBinary -n -s $estTotalSize | $tarBinary -xf - -C ${dataDir.absolutePath}"
            withContext(Dispatchers.IO) {
                val process = ProcessBuilder("/system/bin/sh", "-c", shellCmd)
                    .directory(cacheDir)
                    .apply { environment().putAll(env) }
                    .redirectErrorStream(false)
                    .start()
                val progressJob = launch {
                    process.errorStream.bufferedReader().use { reader ->
                        var line = reader.readLine()
                        while (line != null) {
                            val pct = line.toIntOrNull()
                            if (pct != null && pct in 0..100) {
                                withContext(Dispatchers.Main) { onProgress(pct, context.getString(R.string.appscreen_extracting_percent, pct)) }
                            }
                            line = reader.readLine()
                        }
                    }
                }
                val exitCode = process.waitFor()
                progressJob.join()
                coroutineContext.ensureActive()
                withContext(Dispatchers.Main) {
                    if (exitCode == 0) {
                        onProgress(100, context.getString(R.string.appscreen_installed))
                        Toast.makeText(context, context.getString(R.string.appscreen_package_installed), Toast.LENGTH_SHORT).show()
                        onWineInstalled()
                        onWineDialogDismiss()
                    } else {
                        onProgress(-1, context.getString(R.string.appscreen_extraction_failed_exit, exitCode, ""))
                    }
                }
            }
        } catch (e: CancellationException) {
            tmpFile.delete()
            throw e
        } catch (e: Exception) {
            tmpFile.delete()
            withContext(Dispatchers.Main) { onProgress(-1, context.getString(R.string.appscreen_download_failed_with_message, e.message ?: "")) }
        } finally {
            withContext(Dispatchers.Main) {
                onInProgressChange(false)
                onWineDialogDismiss()
            }
        }
    }


fun checkAndPromptPanvkDrivers(
    context: Context,
    hasContainer1: Boolean,
    hasContainer2: Boolean,
    hasContainer3: Boolean,
    onMissing: (List<Int>) -> Unit,
) {
    val missing = mutableListOf<Int>()
    for (id in 1..3) {
        val installed = when (id) { 1 -> hasContainer1; 2 -> hasContainer2; 3 -> hasContainer3; else -> false }
        if (!installed || DisplayOrchestrator.isPanvkDriverInstalled(context, id)) continue
        var distro = DisplayOrchestrator.getContainerDistroType(context, id)
        if (distro == null) {
            distro = NativeInstallCoordinator.detectDistroFromRootfs(context, id)
            if (distro != null) {
                NativeInstallCoordinator.saveContainerDistro(context, id, distro)
                NativeInstallCoordinator.writeContainerEnvironment(context, id, distro)
            }
        }
        if (distro != null) missing.add(id)
    }
    if (missing.isNotEmpty()) onMissing(missing)
}

fun checkAndPromptTurnipDrivers(
    context: Context,
    hasContainer1: Boolean,
    hasContainer2: Boolean,
    hasContainer3: Boolean,
    onMissing: (List<Int>) -> Unit,
) {
    val missing = mutableListOf<Int>()
    for (id in 1..3) {
        val installed = when (id) { 1 -> hasContainer1; 2 -> hasContainer2; 3 -> hasContainer3; else -> false }
        if (!installed || DisplayOrchestrator.isTurnipDriverInstalled(context, id)) continue
        var distro = DisplayOrchestrator.getContainerDistroType(context, id)
        if (distro == null) {
            distro = NativeInstallCoordinator.detectDistroFromRootfs(context, id)
            if (distro != null) {
                NativeInstallCoordinator.saveContainerDistro(context, id, distro)
                NativeInstallCoordinator.writeContainerEnvironment(context, id, distro)
            }
        }
        if (distro != null) missing.add(id)
    }
    if (missing.isNotEmpty()) onMissing(missing)
}

fun injectGraphicsEnvToAllTerminals(
    context: Context,
    prefs: android.content.SharedPreferences,
) {
    val envContent = DisplayOrchestrator.buildSystemGraphicsEnv(prefs)
    val snippet = envContent.lines().filter { it.isNotBlank() }.joinToString(separator = "\n") + "\n"
    val bytes = snippet.toByteArray(Charsets.UTF_8)
    val ids = listOf(
        TerminalSessionIds.ARCH_TERMINAL, TerminalSessionIds.DEBIAN_TERMINAL, TerminalSessionIds.WINE_TERMINAL,
        TerminalSessionIds.ARCH_WAYLAND_DISPLAY, TerminalSessionIds.DEBIAN_X11_DISPLAY,
        TerminalSessionIds.ARCH_X11_DISPLAY, TerminalSessionIds.WINE_X11_DISPLAY
    )
    for (id in ids) if (NativeBridge.isSessionAlive(id)) NativeBridge.writeInput(id, bytes)
}

fun applyAdrenotoolsDrvIfNeeded(
    context: Context,
    desktopVulkanMode: String,
    activeSessionId: Int,
) {
    val adrenotoolsActive = AdrenotoolsDriverManager.activeName(context) != null
    if (!adrenotoolsActive || desktopVulkanMode != "WRAPPER") return
    if (NativeBridge.isSessionAlive(activeSessionId)) {
        NativeBridge.writeInput(activeSessionId, "source ${AdrenotoolsDriverManager.DRV_PATH_IN_CONTAINER}\n".toByteArray())
    }
}

fun setDesktopVulkanMode(
    context: Context,
    prefs: android.content.SharedPreferences,
    mode: String,
    currentVulkan: String,
    currentOpenGL: String,
    activeSessionId: Int,
    hasContainer1: Boolean,
    hasContainer2: Boolean,
    hasContainer3: Boolean,
    onReset: () -> Unit,
    onModesChanged: (String, String) -> Unit,
    onMissingTurnip: (List<Int>) -> Unit,
    onMissingPanvk: (List<Int>) -> Unit,
) {
    val prev = GraphicsModeController.Modes(currentVulkan, currentOpenGL)
    var next = GraphicsModeController.sanitize(
        GraphicsModeController.Modes(vulkan = mode, openGL = currentOpenGL),
        allowedVulkan = VULKAN_MODES_FOR_DOWNLOADERS,
        allowedOpenGL = OPENGL_MODES_FOR_DOWNLOADERS
    )
    if (next.vulkan == "VENUS") next = next.copy(openGL = "LLVMPIPE")
    if (next.vulkan == "WRAPPER" && next.openGL == "VIRGL" && AdrenotoolsDriverManager.activeName(context) != null) {
        next = next.copy(openGL = "LLVMPIPE")
    }
    if (GraphicsModeController.applyAndMaybeToggleVirglHost(prefs, prev, next)) onReset()
    onModesChanged(next.vulkan, next.openGL)
    DisplayOrchestrator.updateContainersSystemEnvironment(context, prefs)
    injectGraphicsEnvToAllTerminals(context, prefs)
    applyAdrenotoolsDrvIfNeeded(context, next.vulkan, activeSessionId)
    if (next.vulkan == "TURNIP") checkAndPromptTurnipDrivers(context, hasContainer1, hasContainer2, hasContainer3, onMissingTurnip)
    if (next.vulkan == "PANVK") checkAndPromptPanvkDrivers(context, hasContainer1, hasContainer2, hasContainer3, onMissingPanvk)
}

fun setDesktopOpenGLMode(
    context: Context,
    prefs: android.content.SharedPreferences,
    mode: String,
    currentVulkan: String,
    currentOpenGL: String,
    activeSessionId: Int,
    onReset: () -> Unit,
    onModesChanged: (String, String) -> Unit,
) {
    val effectiveMode = if (mode == "VIRGL" && AdrenotoolsDriverManager.activeName(context) != null && currentVulkan == "WRAPPER") "LLVMPIPE" else mode
    val prev = GraphicsModeController.Modes(currentVulkan, currentOpenGL)
    val next = GraphicsModeController.sanitize(
        GraphicsModeController.Modes(vulkan = currentVulkan, openGL = effectiveMode),
        allowedVulkan = VULKAN_MODES_FOR_DOWNLOADERS,
        allowedOpenGL = OPENGL_MODES_FOR_DOWNLOADERS
    )
    if (GraphicsModeController.applyAndMaybeToggleVirglHost(prefs, prev, next)) onReset()
    onModesChanged(next.vulkan, next.openGL)
    DisplayOrchestrator.updateContainersSystemEnvironment(context, prefs)
    injectGraphicsEnvToAllTerminals(context, prefs)
    applyAdrenotoolsDrvIfNeeded(context, next.vulkan, activeSessionId)
}

private val VULKAN_MODES_FOR_DOWNLOADERS = listOf("NONE", "LLVMPIPE", "VENUS", "TURNIP", "WRAPPER", "PANVK")
private val OPENGL_MODES_FOR_DOWNLOADERS = listOf("NONE", "LLVMPIPE", "VIRGL", "ZINK", "GL4ES")