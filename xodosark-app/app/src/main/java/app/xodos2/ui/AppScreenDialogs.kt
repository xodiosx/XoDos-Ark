package app.xodos2.ui

import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AddCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.xodos2.R
import app.xodos2.ui.glass.GlassButton
import app.xodos2.ui.glass.glassBlurModifier
import app.xodos2.ui.runtime.DisplayOrchestrator
import app.xodos2.ui.runtime.NativeInstallCoordinator
import app.xodos2.ui.runtime.NativeInstallCoordinator.DistroDescriptor
import app.xodos2.ui.util.FitText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class AppScreenDialogState(
    val hasContainer1: Boolean,
    val hasContainer2: Boolean,
    val hasContainer3: Boolean,

    // Bootstrap error
    val bootstrapError: String?,
    val onDismissBootstrapError: () -> Unit,

    // Wine downloads
    val showWineDownloadDialog: Boolean,
    val onDismissWineDownloadDialog: () -> Unit,
    val showWineMoreComponentsDialog: Boolean,
    val onOpenWineMoreComponents: () -> Unit,
    val onDismissWineMoreComponentsDialog: () -> Unit,
    val wineDownloadInProgress: Boolean,
    val wineDownloadProgress: Pair<Int, String>,
    val onDownloadAndInstallWine: (url: String, fileName: String, isWineComponents: Boolean) -> Unit,
    val onCancelWineDownload: () -> Unit,
    val onPickWineComponent: () -> Unit,

    

    // PANVK & Turnip drivers
    val showPanvkDriverDialog: Boolean,
    val onDismissPanvkDriverDialog: () -> Unit,
    val panvkMissingContainers: List<Int>,
    val panvkDownloadInProgress: Boolean,
    val panvkDownloadProgress: Pair<Int, String>,
    val onStartPanvkDownload: () -> Unit,

    val showTurnipDriverDialog: Boolean,
    val onDismissTurnipDriverDialog: () -> Unit,
    val turnipMissingContainers: List<Int>,
    val turnipDownloadInProgress: Boolean,
    val turnipDownloadProgress: Pair<Int, String>,
    val onStartTurnipDownload: () -> Unit,

    // Slot picker & Overwrite confirmation
    val showSlotPicker: Boolean,
    val pendingDistro: DistroDescriptor?,
    val pendingLocalUri: Uri?,
    val onDismissSlotPicker: () -> Unit,
    val onSelectSlot: (Int) -> Unit,
    val pendingOverwriteSlot: Int?,
    val onResolveOverwrite: (Boolean) -> Unit,

    // Container Manager
    val showContainerManager: Boolean,
    val onCloseContainerManager: () -> Unit,
    val onContainerInstallClick: (Int) -> Unit,
    val onRequestDeleteContainer: (Int) -> Unit,
    val onRequestBackupContainer: (Int) -> Unit,
    val onPickBootstrapFile: () -> Unit,
    val onOpenWineDownloadFromManager: () -> Unit,
    val onRequestCleanCache: () -> Unit,
    val onRequestRemoveNativeEnv: () -> Unit,

    // Delete confirmation
    val showDeleteConfirmation: Int?,
    val onDismissDeleteConfirmation: () -> Unit,
    val onConfirmDeleteContainer: (Int) -> Unit,

    // Native container prompt
    val showNativeContainerPrompt: Int?,
    val onDismissNativeContainerPrompt: () -> Unit,
    val onConfirmNativeContainer: (Int) -> Unit,
    val onDeclineNativeContainer: (Int) -> Unit,

    // Clean cache & Remove native env
    val showCleanCacheConfirmation: Boolean,
    val onDismissCleanCache: () -> Unit,
    val onConfirmCleanCache: () -> Unit,
    val showRemoveNativeEnvConfirmation: Boolean,
    val onDismissRemoveNativeEnv: () -> Unit,
    val onConfirmRemoveNativeEnv: () -> Unit,

    // Exit dialog
    val showExitDialog: Boolean,
    val onDismissExitDialog: () -> Unit,
    val onConfirmExit: () -> Unit,

    // Distro selection screen
    val showDistroSelection: Boolean,
    val availableDistros: List<DistroDescriptor>,
    val distroFetchState: DistroFetchState,
    val onFetchDistros: (NativeInstallCoordinator.DistroSource) -> Unit,
    val onPickLocalDistroFile: () -> Unit,
    val onSelectDistro: (DistroDescriptor) -> Unit,
    val onContinueWithoutInstalling: () -> Unit
)

@Composable
fun WineDownloadOption(title: String, hint: String, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp, horizontal = 4.dp)
    ) {
        FitText(
            text = title,
            color = Color(0xFFC3B6F9),
            fontWeight = FontWeight.Bold,
            style = MaterialTheme.typography.bodyLarge,
            maxFontSize = 16.sp,
            minFontSize = 11.sp,
        )
        FitText(
            text = hint,
            color = Color.White.copy(alpha = 0.55f),
            style = MaterialTheme.typography.bodySmall,
            maxFontSize = 12.sp,
            minFontSize = 9.sp,
        )
    }
}

/**
 * Renders all dialogs and full-screen overlays for [AppScreen].
 * @return `true` if a full-screen blocking overlay (Container Manager or Distro Selection)
 * is currently active and the caller should return early.
 */
@Composable
fun AppScreenOverlaysAndDialogs(state: AppScreenDialogState): Boolean {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // ── Bootstrap error dialog ──────────────────────────────────
    if (state.bootstrapError != null) {
        AlertDialog(
            onDismissRequest = state.onDismissBootstrapError,
            containerColor = Color.Transparent,
            modifier = Modifier.glassDialogStyle(),
            title = {
                Text(
                    stringResource(R.string.appscreen_package_installation),
                    fontWeight = FontWeight.Bold,
                    color = Color.White
                )
            },
            text = { Text(state.bootstrapError, color = Color.White.copy(alpha = 0.85f)) },
            confirmButton = {
                GlassButton(onClick = state.onDismissBootstrapError) {
                    Text(
                        stringResource(R.string.appscreen_ok),
                        color = Color(0xFFC3B6F9),
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        )
    }

    // ── Wine download dialog ────────────────────────────────────
    if (state.showWineDownloadDialog) {
        val busy = state.wineDownloadInProgress
        AlertDialog(
            onDismissRequest = { if (!busy) state.onDismissWineDownloadDialog() },
            containerColor = Color.Transparent,
            modifier = Modifier.glassDialogStyle(),
            title = {
                FitText(
                    text = stringResource(R.string.appscreen_download_wine_250mb),
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                    style = MaterialTheme.typography.titleLarge,
                    maxFontSize = 20.sp,
                    minFontSize = 13.sp,
                )
            },
            text = {
                Column(modifier = Modifier.fillMaxWidth()) {
                    if (!busy) {
                        WineDownloadOption(
                            title = stringResource(
                                R.string.appscreen_numbered_option,
                                1,
                                stringResource(R.string.appscreen_wine_components)
                            ),
                            hint = stringResource(R.string.appscreen_wine_components_hint),
                            onClick = {
                                state.onDownloadAndInstallWine(
                                    "https://github.com/xodiosx/XoDos-Ark/releases/download/vwine10.6/wcomp.tar.xz",
                                    "wcomp.tar.xz",
                                    true
                                )
                            }
                        )
                        Spacer(Modifier.height(12.dp))
                        WineDownloadOption(
                            title = stringResource(
                                R.string.appscreen_numbered_option,
                                2,
                                stringResource(R.string.appscreen_wine_bionic)
                            ),
                            hint = stringResource(R.string.appscreen_wine_bionic_hint),
                            onClick = {
                                state.onDownloadAndInstallWine(
                                    "https://github.com/xodiosx/XoDos-Ark/releases/download/vwine10.6/xfex-bio.tar.xz",
                                    "xfex-bio.tar.xz",
                                    false
                                )
                            }
                        )
                        Spacer(Modifier.height(20.dp))
                        HorizontalDivider(color = Color.White.copy(alpha = 0.1f), thickness = 1.dp)
                        Spacer(Modifier.height(16.dp))
                        GlassButton(
                            onClick = state.onOpenWineMoreComponents,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            FitText(
                                text = stringResource(R.string.appscreen_install_more_components),
                                color = Color(0xFFC3B6F9),
                                fontWeight = FontWeight.Bold,
                                style = MaterialTheme.typography.bodyMedium,
                                maxFontSize = 14.sp,
                                minFontSize = 9.sp,
                            )
                        }
                    } else {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            if (state.wineDownloadProgress.first >= 0) {
                                LinearProgressIndicator(
                                    progress = { state.wineDownloadProgress.first / 100f },
                                    modifier = Modifier.fillMaxWidth(),
                                    color = Color(0xFFC3B6F9),
                                    trackColor = Color.White.copy(alpha = 0.1f)
                                )
                                Spacer(Modifier.height(8.dp))
                            }
                            FitText(
                                text = state.wineDownloadProgress.second,
                                color = if (state.wineDownloadProgress.first >= 0)
                                    Color.White.copy(alpha = 0.85f) else Color(0xFFFF6B6B),
                                style = MaterialTheme.typography.bodyMedium,
                                maxFontSize = 14.sp,
                                minFontSize = 9.sp,
                            )
                        }
                    }
                }
            },
            confirmButton = {
                GlassButton(onClick = {
                    if (busy) state.onCancelWineDownload() else state.onDismissWineDownloadDialog()
                }) {
                    FitText(
                        text = stringResource(R.string.appscreen_cancel),
                        color = if (busy) Color(0xFFFF6B6B) else Color.White.copy(alpha = 0.8f),
                        fontWeight = if (busy) FontWeight.Bold else FontWeight.Normal,
                        style = MaterialTheme.typography.bodyMedium,
                        maxFontSize = 14.sp,
                        minFontSize = 9.sp,
                    )
                }
            }
        )
    }

    // ── Wine more components dialog ─────────────────────────────
    if (state.showWineMoreComponentsDialog) {
        val busy = state.wineDownloadInProgress
        AlertDialog(
            onDismissRequest = { if (!busy) state.onDismissWineMoreComponentsDialog() },
            containerColor = Color.Transparent,
            modifier = Modifier.glassDialogStyle(),
            title = {
                FitText(
                    text = stringResource(R.string.appscreen_install_more_components),
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                    style = MaterialTheme.typography.titleLarge,
                    maxFontSize = 18.sp,
                    minFontSize = 12.sp,
                )
            },
            text = {
    val ctx = LocalContext.current
    var assets by remember { mutableStateOf<List<NativeInstallCoordinator.GithubReleaseAsset>?>(null) }
    var loadError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(state.showWineMoreComponentsDialog) {
        if (state.showWineMoreComponentsDialog && assets == null) {
            try {
                assets = withContext(Dispatchers.IO) {
                    NativeInstallCoordinator.fetchGithubReleaseAssets(
                        "https://github.com/xodiosx/XoDos-Ark/releases/tag/vwine10.6"
                    )
                }
            } catch (e: Exception) {
                loadError = e.message ?: "Failed to load components"
                assets = emptyList()
            }
        }
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        if (!busy) {
            when {
                assets == null -> {
                    Box(
                        modifier = Modifier.fillMaxWidth().height(80.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator(color = Color(0xFFC3B6F9))
                    }
                }
                loadError != null -> {
                    Text(
                        text = loadError ?: "",
                        color = Color(0xFFFF6B6B),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                assets!!.isEmpty() -> {
                    Text(
                        text = "No components found for this release.",
                        color = Color.White.copy(alpha = 0.7f),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                else -> {
                    assets!!.forEach { asset ->
                        WineDownloadOption(
                            title = asset.name,
                            hint = asset.downloadUrl.substringAfterLast('/'),
                            onClick = {
                                state.onDownloadAndInstallWine(
                                    asset.downloadUrl,
                                    asset.name,
                                    false
                                )
                            }
                        )
                        Spacer(Modifier.height(8.dp))
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
            HorizontalDivider(color = Color.White.copy(alpha = 0.1f), thickness = 1.dp)
            Spacer(Modifier.height(12.dp))
                GlassButton(
        onClick = state.onPickWineComponent,
        modifier = Modifier.fillMaxWidth()
    ) {
        FitText(
            text = stringResource(R.string.appscreen_wine_custom_pick_file),
            color = Color(0xFFC3B6F9),
            fontWeight = FontWeight.Bold,
            style = MaterialTheme.typography.bodyMedium,
            maxFontSize = 14.sp,
            minFontSize = 9.sp,
        )
    }
} else {
    Column(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            if (state.wineDownloadProgress.first >= 0) {
                                LinearProgressIndicator(
                                    progress = { state.wineDownloadProgress.first / 100f },
                                    modifier = Modifier.fillMaxWidth(),
                                    color = Color(0xFFC3B6F9),
                                    trackColor = Color.White.copy(alpha = 0.1f)
                                )
                                Spacer(Modifier.height(8.dp))
                            }
                            FitText(
                                text = state.wineDownloadProgress.second,
                                color = if (state.wineDownloadProgress.first >= 0)
                                    Color.White.copy(alpha = 0.85f) else Color(0xFFFF6B6B),
                                style = MaterialTheme.typography.bodyMedium,
                                maxFontSize = 14.sp,
                                minFontSize = 9.sp,
                            )
                        }
                    }
                }
            },
            confirmButton = {
                GlassButton(onClick = {
                    if (busy) state.onCancelWineDownload() else state.onDismissWineMoreComponentsDialog()
                }) {
                    FitText(
                        text = stringResource(R.string.appscreen_cancel),
                        color = if (busy) Color(0xFFFF6B6B) else Color.White.copy(alpha = 0.8f),
                        fontWeight = if (busy) FontWeight.Bold else FontWeight.Normal,
                        style = MaterialTheme.typography.bodyMedium,
                        maxFontSize = 14.sp,
                        minFontSize = 9.sp,
                    )
                }
            }
        )
    }

    //
    // ── PANVK driver dialog ─────────────────────────────────────
    if (state.showPanvkDriverDialog) {
        val isDownloading = state.panvkDownloadInProgress
        AlertDialog(
            onDismissRequest = { if (!isDownloading) state.onDismissPanvkDriverDialog() },
            containerColor = Color.Transparent,
            modifier = Modifier.glassDialogStyle(),
            title = {
                Text(
                    stringResource(R.string.appscreen_panvk_drivers_needed),
                    fontWeight = FontWeight.Bold,
                    color = Color.White
                )
            },
            text = {
                Column {
                    if (!isDownloading) {
                        Text(
                            stringResource(R.string.appscreen_panvk_vulkan_driver_not_found_for_containers),
                            color = Color.White.copy(alpha = 0.85f)
                        )
                        Spacer(Modifier.height(8.dp))
                        state.panvkMissingContainers.forEach { id ->
                            val distro = DisplayOrchestrator.getContainerDistroType(context, id) ?: "unknown"
                            Text(
                                stringResource(R.string.appscreen_bullet_container, id, distro),
                                color = Color.White.copy(alpha = 0.85f)
                            )
                        }
                        Text(
                            stringResource(R.string.appscreen_do_you_want_to_download_and_install_them_now),
                            color = Color.White.copy(alpha = 0.85f)
                        )
                    } else {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            CircularProgressIndicator(modifier = Modifier.size(48.dp), color = Color(0xFFC3B6F9))
                            Spacer(Modifier.height(16.dp))
                            Text(state.panvkDownloadProgress.second, color = Color.White.copy(alpha = 0.85f))
                            Spacer(Modifier.height(12.dp))
                            LinearProgressIndicator(
                                progress = { state.panvkDownloadProgress.first / 100f },
                                modifier = Modifier.fillMaxWidth(),
                                color = Color(0xFFC3B6F9),
                                trackColor = Color.White.copy(alpha = 0.1f)
                            )
                            Text(
                                stringResource(R.string.appscreen_percent, state.panvkDownloadProgress.first),
                                color = Color.White.copy(alpha = 0.65f)
                            )
                        }
                    }
                }
            },
            confirmButton = {
                if (isDownloading) {
                    GlassButton(onClick = {}) {
                        Text(stringResource(R.string.appscreen_downloading), color = Color.White.copy(alpha = 0.5f))
                    }
                } else {
                    GlassButton(onClick = state.onStartPanvkDownload) {
                        FitText(
                            text = stringResource(R.string.appscreen_download_install),
                            color = Color(0xFFC3B6F9),
                            fontWeight = FontWeight.Bold,
                            style = MaterialTheme.typography.bodyMedium,
                            maxFontSize = 14.sp,
                            minFontSize = 9.sp,
                            modifier = Modifier.padding(horizontal = 4.dp),
                        )
                    }
                }
            },
            dismissButton = {
                if (!isDownloading) {
                    GlassButton(onClick = state.onDismissPanvkDriverDialog) {
                        Text(
                            stringResource(R.string.appscreen_cancel),
                            color = Color(0xFFFF6B6B),
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        )
    }

    // ── Turnip driver dialog ────────────────────────────────────
    if (state.showTurnipDriverDialog) {
        val isDownloading = state.turnipDownloadInProgress
        AlertDialog(
            onDismissRequest = { if (!isDownloading) state.onDismissTurnipDriverDialog() },
            containerColor = Color.Transparent,
            modifier = Modifier.glassDialogStyle(),
            title = {
                Text(
                    stringResource(R.string.appscreen_turnip_drivers_needed),
                    fontWeight = FontWeight.Bold,
                    color = Color.White
                )
            },
            text = {
                Column {
                    if (!isDownloading) {
                        Text(
                            stringResource(R.string.appscreen_turnip_vulkan_driver_not_found_for_containers),
                            color = Color.White.copy(alpha = 0.85f)
                        )
                        Spacer(Modifier.height(8.dp))
                        state.turnipMissingContainers.forEach { id ->
                            val distro = DisplayOrchestrator.getContainerDistroType(context, id) ?: "unknown"
                            Text(
                                stringResource(R.string.appscreen_bullet_container, id, distro),
                                color = Color.White.copy(alpha = 0.85f)
                            )
                        }
                        Text(
                            stringResource(R.string.appscreen_do_you_want_to_download_and_install_them_now),
                            color = Color.White.copy(alpha = 0.85f)
                        )
                    } else {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            CircularProgressIndicator(modifier = Modifier.size(48.dp), color = Color(0xFFC3B6F9))
                            Spacer(Modifier.height(16.dp))
                            Text(
                                state.turnipDownloadProgress.second,
                                color = Color.White.copy(alpha = 0.85f),
                                style = MaterialTheme.typography.bodyMedium
                            )
                            Spacer(Modifier.height(12.dp))
                            LinearProgressIndicator(
                                progress = { state.turnipDownloadProgress.first / 100f },
                                modifier = Modifier.fillMaxWidth(),
                                color = Color(0xFFC3B6F9),
                                trackColor = Color.White.copy(alpha = 0.1f)
                            )
                            Text(
                                stringResource(R.string.appscreen_percent, state.turnipDownloadProgress.first),
                                color = Color.White.copy(alpha = 0.65f),
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.padding(top = 4.dp)
                            )
                        }
                    }
                }
            },
            confirmButton = {
                if (isDownloading) {
                    GlassButton(onClick = {}) {
                        Text(stringResource(R.string.appscreen_downloading), color = Color.White.copy(alpha = 0.5f))
                    }
                } else {
                    GlassButton(onClick = state.onStartTurnipDownload) {
                        Text(
                            stringResource(R.string.appscreen_download_install),
                            color = Color(0xFFC3B6F9),
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            },
            dismissButton = {
                if (!isDownloading) {
                    GlassButton(onClick = state.onDismissTurnipDriverDialog) {
                        Text(
                            stringResource(R.string.appscreen_cancel),
                            color = Color(0xFFFF6B6B),
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        )
    }

    // ── Slot picker dialog ──────────────────────────────────────
    if (state.showSlotPicker) {
        AlertDialog(
            onDismissRequest = state.onDismissSlotPicker,
            containerColor = Color.Transparent,
            modifier = Modifier.glassDialogStyle(),
            title = {
                Text(
                    stringResource(R.string.appscreen_select_installation_slot),
                    fontWeight = FontWeight.Bold,
                    color = Color.White
                )
            },
            text = {
                Column {
                    val target = state.pendingDistro?.distroName ?: "archive"
                    Text(
                        stringResource(R.string.appscreen_install_target_to_which_container, target),
                        color = Color.White.copy(alpha = 0.85f)
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    for (id in 1..3) {
                        val occupied = when (id) {
                            1 -> state.hasContainer1
                            2 -> state.hasContainer2
                            3 -> state.hasContainer3
                            else -> false
                        }
                        val label = stringResource(
                            R.string.appscreen_container_label,
                            id,
                            stringResource(if (occupied) R.string.appscreen_container_occupied else R.string.appscreen_container_empty)
                        )
                        Button(
                            onClick = { state.onSelectSlot(id) },
                            modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                            colors = if (occupied) ButtonDefaults.buttonColors(
                                containerColor = Color(0xFFFF6B6B).copy(alpha = 0.15f),
                                contentColor = Color(0xFFFF8B8B)
                            ) else ButtonDefaults.buttonColors(
                                containerColor = Color(0xFFC3B6F9).copy(alpha = 0.15f),
                                contentColor = Color(0xFFE2DCF9)
                            ),
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(
                                width = 1.dp,
                                brush = Brush.verticalGradient(
                                    colors = if (occupied) listOf(
                                        Color(0xFFFF6B6B).copy(alpha = 0.3f),
                                        Color(0xFFFF6B6B).copy(alpha = 0.05f)
                                    ) else listOf(
                                        Color(0xFFC3B6F9).copy(alpha = 0.3f),
                                        Color(0xFFC3B6F9).copy(alpha = 0.05f)
                                    )
                                )
                            )
                        ) {
                            FitText(
                                text = label,
                                fontWeight = FontWeight.SemiBold,
                                style = MaterialTheme.typography.bodyMedium,
                                maxFontSize = 14.sp,
                                minFontSize = 10.sp,
                                modifier = Modifier.padding(horizontal = 8.dp),
                            )
                        }
                    }
                }
            },
            confirmButton = {
                GlassButton(onClick = state.onDismissSlotPicker) {
                    Text(stringResource(R.string.appscreen_cancel), color = Color.White.copy(alpha = 0.8f))
                }
            }
        )
    }

    // ── Overwrite confirmation dialog ───────────────────────────
    if (state.pendingOverwriteSlot != null) {
        val slot = state.pendingOverwriteSlot
        AlertDialog(
            onDismissRequest = { state.onResolveOverwrite(false) },
            containerColor = Color.Transparent,
            modifier = Modifier.glassDialogStyle(),
            title = {
                Text(
                    stringResource(R.string.appscreen_overwrite_container_title, slot),
                    fontWeight = FontWeight.Bold,
                    color = Color.White
                )
            },
            text = {
                Text(
                    stringResource(R.string.appscreen_this_container_already_has_a_rootfs_installed_al),
                    color = Color.White.copy(alpha = 0.85f)
                )
            },
            confirmButton = {
                GlassButton(onClick = { state.onResolveOverwrite(true) }) {
                    Text(
                        stringResource(R.string.appscreen_overwrite),
                        color = Color(0xFFFF6B6B),
                        fontWeight = FontWeight.Bold
                    )
                }
            },
            dismissButton = {
                GlassButton(onClick = { state.onResolveOverwrite(false) }) {
                    Text(stringResource(R.string.appscreen_cancel), color = Color.White.copy(alpha = 0.8f))
                }
            }
        )
    }

    // ── Container Manager Full-Screen Overlay ───────────────────
    if (state.showContainerManager) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = Color.Transparent
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        brush = Brush.verticalGradient(
                            colors = listOf(Color(0xFF07040E), Color(0xFF140D2F))
                        )
                    )
            ) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(24.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    item {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column {
                                Text(
                                    text = stringResource(R.string.appscreen_container_manager),
                                    fontWeight = FontWeight.Black,
                                    color = Color.White,
                                    style = MaterialTheme.typography.headlineMedium.copy(fontSize = 32.sp)
                                )
                                Text(
                                    text = stringResource(R.string.appscreen_manage_installed_environments),
                                    color = Color(0xFF9F92EC),
                                    style = MaterialTheme.typography.bodyMedium
                                )
                            }
                            IconButton(onClick = state.onCloseContainerManager) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = stringResource(R.string.appscreen_close),
                                    tint = Color.White
                                )
                            }
                        }
                    }
                    for (id in 1..3) {
                        item {
                            val occupied = when (id) {
                                1 -> state.hasContainer1
                                2 -> state.hasContainer2
                                3 -> state.hasContainer3
                                else -> false
                            }
                            Card(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .then(glassBlurModifier()),
                                shape = RoundedCornerShape(16.dp),
                                colors = CardDefaults.cardColors(containerColor = Color.White.copy(alpha = 0.05f)),
                                border = BorderStroke(
                                    width = 1.dp,
                                    brush = Brush.verticalGradient(
                                        colors = listOf(
                                            Color.White.copy(alpha = 0.22f),
                                            Color.White.copy(alpha = 0.03f)
                                        )
                                    )
                                )
                            ) {
                                Row(
                                    modifier = Modifier.padding(16.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = stringResource(
                                            R.string.appscreen_container_label,
                                            id,
                                            stringResource(if (occupied) R.string.appscreen_container_installed else R.string.appscreen_container_empty)
                                        ),
                                        color = Color.White,
                                        style = MaterialTheme.typography.titleMedium,
                                        modifier = Modifier.weight(1f)
                                    )
                                    IconButton(onClick = { state.onContainerInstallClick(id) }) {
                                        Icon(
                                            imageVector = Icons.Default.AddCircle,
                                            contentDescription = stringResource(R.string.appscreen_install_to_container_desc, id),
                                            tint = Color(0xFFC3B6F9)
                                        )
                                    }
                                    if (occupied) {
                                        IconButton(onClick = { state.onRequestDeleteContainer(id) }) {
                                            Icon(
                                                Icons.Default.Delete,
                                                stringResource(R.string.appscreen_delete),
                                                tint = Color(0xFFFF6B6B)
                                            )
                                        }
                                        IconButton(onClick = { state.onRequestBackupContainer(id) }) {
                                            Icon(
                                                Icons.Default.Save,
                                                stringResource(R.string.appscreen_backup),
                                                tint = Color(0xFFE9D5FF)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                    item {
                        HorizontalDivider(color = Color(0xFF2A1E4A), thickness = 1.dp)
                    }
                    item {
                        Button(
                            onClick = state.onPickBootstrapFile,
                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color.White.copy(alpha = 0.07f),
                                contentColor = Color.White
                            ),
                            shape = RoundedCornerShape(16.dp),
                            border = BorderStroke(
                                width = 1.dp,
                                brush = Brush.verticalGradient(
                                    colors = listOf(Color.White.copy(alpha = 0.22f), Color.White.copy(alpha = 0.03f))
                                )
                            )
                        ) {
                            Text(
                                stringResource(R.string.appscreen_install_native_packages_wine),
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                    item {
                        Button(
                            onClick = state.onOpenWineDownloadFromManager,
                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color.White.copy(alpha = 0.07f),
                                contentColor = Color.White
                            ),
                            shape = RoundedCornerShape(16.dp),
                            border = BorderStroke(
                                width = 1.dp,
                                brush = Brush.verticalGradient(
                                    colors = listOf(Color.White.copy(alpha = 0.22f), Color.White.copy(alpha = 0.03f))
                                )
                            )
                        ) {
                            Text(
                                stringResource(R.string.appscreen_download_wine_250mb),
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                    item {
                        Button(
                            onClick = state.onRequestCleanCache,
                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color.White.copy(alpha = 0.07f),
                                contentColor = Color.White
                            ),
                            shape = RoundedCornerShape(16.dp),
                            border = BorderStroke(
                                width = 1.dp,
                                brush = Brush.verticalGradient(
                                    colors = listOf(Color.White.copy(alpha = 0.22f), Color.White.copy(alpha = 0.03f))
                                )
                            )
                        ) {
                            Text(
                                stringResource(R.string.appscreen_clean_cache_and_downloaded_packages),
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                    item {
                        Button(
                            onClick = state.onRequestRemoveNativeEnv,
                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFFFF6B6B).copy(alpha = 0.15f),
                                contentColor = Color(0xFFFF8B8B)
                            ),
                            shape = RoundedCornerShape(16.dp),
                            border = BorderStroke(
                                width = 1.dp,
                                brush = Brush.verticalGradient(
                                    colors = listOf(Color(0xFFFF6B6B).copy(alpha = 0.3f), Color(0xFFFF6B6B).copy(alpha = 0.05f))
                                )
                            )
                        ) {
                            Text(
                                stringResource(R.string.appscreen_remove_native_environment),
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }
        }
        return true
    }

    // ── Delete container confirmation dialog ────────────────────
    if (state.showDeleteConfirmation != null) {
        val containerId = state.showDeleteConfirmation
        AlertDialog(
            onDismissRequest = state.onDismissDeleteConfirmation,
            containerColor = Color.Transparent,
            modifier = Modifier.glassDialogStyle(),
            title = {
                Text(
                    stringResource(R.string.appscreen_delete_container_title, containerId),
                    fontWeight = FontWeight.Bold,
                    color = Color.White
                )
            },
            text = {
                Text(
                    stringResource(R.string.appscreen_delete_container_warning, containerId),
                    color = Color.White.copy(alpha = 0.85f)
                )
            },
            confirmButton = {
                GlassButton(onClick = { state.onConfirmDeleteContainer(containerId) }) {
                    Text(
                        stringResource(R.string.appscreen_delete),
                        color = Color(0xFFFF6B6B),
                        fontWeight = FontWeight.Bold
                    )
                }
            },
            dismissButton = {
                GlassButton(onClick = state.onDismissDeleteConfirmation) {
                    Text(stringResource(R.string.appscreen_cancel), color = Color.White.copy(alpha = 0.8f))
                }
            }
        )
    }

    // ── Native-container prompt dialog ──────────────────────────
    if (state.showNativeContainerPrompt != null) {
        val containerId = state.showNativeContainerPrompt
        AlertDialog(
            onDismissRequest = state.onDismissNativeContainerPrompt,
            containerColor = Color.Transparent,
            modifier = Modifier.glassDialogStyle(),
            title = {
                Text(
                    stringResource(R.string.appscreen_use_as_native_terminal),
                    fontWeight = FontWeight.Bold,
                    color = Color.White
                )
            },
            text = {
                Text(
                    stringResource(R.string.appscreen_use_native_body, containerId),
                    color = Color.White.copy(alpha = 0.85f)
                )
            },
            confirmButton = {
                GlassButton(onClick = { state.onConfirmNativeContainer(containerId) }) {
                    FitText(
                        text = stringResource(R.string.appscreen_yes_use_as_native),
                        color = Color(0xFFC3B6F9),
                        fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.bodyMedium,
                        maxFontSize = 14.sp,
                        minFontSize = 9.sp,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }
            },
            dismissButton = {
                GlassButton(onClick = { state.onDeclineNativeContainer(containerId) }) {
                    FitText(
                        text = stringResource(R.string.appscreen_no_install_a_distro),
                        color = Color.White.copy(alpha = 0.8f),
                        style = MaterialTheme.typography.bodyMedium,
                        maxFontSize = 14.sp,
                        minFontSize = 9.sp,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }
            }
        )
    }

    // ── Clean cache confirmation dialog ─────────────────────────
    if (state.showCleanCacheConfirmation) {
        AlertDialog(
            onDismissRequest = state.onDismissCleanCache,
            containerColor = Color.Transparent,
            modifier = Modifier.glassDialogStyle(),
            title = {
                Text(
                    stringResource(R.string.appscreen_clean_downloaded_archives),
                    fontWeight = FontWeight.Bold,
                    color = Color.White
                )
            },
            text = {
                Text(
                    stringResource(R.string.appscreen_all_distribution_tarballs_tar_xz_stored_in_the_a),
                    color = Color.White.copy(alpha = 0.85f)
                )
            },
            confirmButton = {
                GlassButton(onClick = state.onConfirmCleanCache) {
                    Text(
                        stringResource(R.string.appscreen_clean),
                        color = Color(0xFFFF6B6B),
                        fontWeight = FontWeight.Bold
                    )
                }
            },
            dismissButton = {
                GlassButton(onClick = state.onDismissCleanCache) {
                    Text(stringResource(R.string.appscreen_cancel), color = Color.White.copy(alpha = 0.8f))
                }
            }
        )
    }

    // ── Remove native environment confirmation dialog ───────────
    if (state.showRemoveNativeEnvConfirmation) {
        AlertDialog(
            onDismissRequest = state.onDismissRemoveNativeEnv,
            containerColor = Color.Transparent,
            modifier = Modifier.glassDialogStyle(),
            title = {
                Text(
                    stringResource(R.string.appscreen_remove_native_environment_2),
                    fontWeight = FontWeight.Bold,
                    color = Color.White
                )
            },
            text = {
                Text(
                    stringResource(R.string.appscreen_this_will_delete_the_installed_native_rootfs_pre),
                    color = Color.White.copy(alpha = 0.85f)
                )
            },
            confirmButton = {
                GlassButton(onClick = state.onConfirmRemoveNativeEnv) {
                    Text(
                        stringResource(R.string.appscreen_remove),
                        color = Color(0xFFFF6B6B),
                        fontWeight = FontWeight.Bold
                    )
                }
            },
            dismissButton = {
                GlassButton(onClick = state.onDismissRemoveNativeEnv) {
                    Text(stringResource(R.string.appscreen_cancel), color = Color.White.copy(alpha = 0.8f))
                }
            }
        )
    }

    // ── Exit dialog ─────────────────────────────────────────────
    if (state.showExitDialog) {
        AlertDialog(
            onDismissRequest = state.onDismissExitDialog,
            containerColor = Color.Transparent,
            modifier = Modifier.glassDialogStyle(),
            title = {
                Text(
                    stringResource(R.string.appscreen_exit),
                    fontWeight = FontWeight.Bold,
                    color = Color.White
                )
            },
            text = {
                Text(
                    stringResource(R.string.appscreen_are_you_sure_you_want_to_exit),
                    color = Color.White.copy(alpha = 0.85f)
                )
            },
            confirmButton = {
                GlassButton(onClick = state.onConfirmExit) {
                    Text(
                        stringResource(R.string.appscreen_yes),
                        color = Color(0xFFFF6B6B),
                        fontWeight = FontWeight.Bold
                    )
                }
            },
            dismissButton = {
                GlassButton(onClick = state.onDismissExitDialog) {
                    Text(stringResource(R.string.appscreen_no), color = Color.White.copy(alpha = 0.8f))
                }
            }
        )
    }

    // ── Distro Selection Full-Screen Overlay ────────────────────
    if (state.showDistroSelection) {
        var selectedSource by remember { mutableStateOf(NativeInstallCoordinator.DistroSource.CUSTOM) }
        var customUrlText by remember { mutableStateOf("") }
        var customUrlError by remember { mutableStateOf("") }
        var isFetchingCustomUrl by remember { mutableStateOf(false) }
        var showCustomUrlDialog by remember { mutableStateOf(false) }
        var fetchedDistro by remember { mutableStateOf<DistroDescriptor?>(null) }

        Surface(
            modifier = Modifier.fillMaxSize(),
            color = Color.Transparent
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        brush = Brush.verticalGradient(
                            colors = listOf(Color(0xFF07040E), Color(0xFF140D2F))
                        )
                    )
            ) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(24.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    item {
                        Spacer(modifier = Modifier.height(16.dp))
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalAlignment = Alignment.Start
                        ) {
                            Text(
                                text = stringResource(R.string.appscreen_xodos_ark),
                                fontWeight = FontWeight.Black,
                                color = Color.White,
                                style = MaterialTheme.typography.headlineMedium.copy(
                                    fontSize = 38.sp,
                                    letterSpacing = (-1.5).sp
                                )
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = stringResource(R.string.appscreen_select_environment),
                                fontWeight = FontWeight.ExtraBold,
                                color = Color(0xFFC3B6F9),
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontSize = 18.sp,
                                    letterSpacing = 1.5.sp
                                )
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = stringResource(R.string.appscreen_choose_your_workspace_template_to_install_into_y),
                                color = Color(0xFF9F92EC),
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                    }
                    item {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .then(glassBlurModifier())
                                .background(
                                    brush = Brush.verticalGradient(
                                        colors = listOf(
                                            Color.White.copy(alpha = 0.08f),
                                            Color.White.copy(alpha = 0.02f)
                                        )
                                    ),
                                    shape = RoundedCornerShape(16.dp)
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
                                .padding(4.dp),
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            val tabs = listOf(
                                stringResource(R.string.appscreen_tab_latest) to NativeInstallCoordinator.DistroSource.EASYCLI,
                                stringResource(R.string.appscreen_tab_kali) to NativeInstallCoordinator.DistroSource.KALI,
                                stringResource(R.string.appscreen_tab_custom) to NativeInstallCoordinator.DistroSource.CUSTOM
                            )
                            tabs.forEach { (label, source) ->
                                val isActive = selectedSource == source
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(38.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(if (isActive) Color(0xCE7C3AED) else Color.Transparent)
                                        .clickable {
                                            if (!isActive) {
                                                selectedSource = source
                                                state.onFetchDistros(source)
                                            }
                                        },
                                    contentAlignment = Alignment.Center
                                ) {
                                    FitText(
                                        text = label,
                                        fontWeight = if (isActive) FontWeight.Bold else FontWeight.Medium,
                                        color = if (isActive) Color.White else Color(0xFF9F92EC),
                                        style = MaterialTheme.typography.bodyMedium,
                                        maxFontSize = 14.sp,
                                        minFontSize = 9.sp,
                                    )
                                }
                            }
                        }
                    }
                    if (selectedSource == NativeInstallCoordinator.DistroSource.CUSTOM) {
                        item {
                            Card(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .then(glassBlurModifier()),
                                shape = RoundedCornerShape(16.dp),
                                colors = CardDefaults.cardColors(containerColor = Color.White.copy(alpha = 0.05f)),
                                border = BorderStroke(
                                    width = 1.dp,
                                    brush = Brush.verticalGradient(
                                        colors = listOf(
                                            Color.White.copy(alpha = 0.22f),
                                            Color.White.copy(alpha = 0.03f)
                                        )
                                    )
                                )
                            ) {
                                Column(modifier = Modifier.padding(16.dp)) {
                                    Text(
                                        text = stringResource(R.string.appscreen_direct_url_install),
                                        fontWeight = FontWeight.SemiBold,
                                        color = Color.White,
                                        style = MaterialTheme.typography.titleMedium
                                    )
                                    Spacer(modifier = Modifier.height(8.dp))
                                    OutlinedTextField(
                                        value = customUrlText,
                                        onValueChange = {
                                            customUrlText = it
                                            customUrlError = ""
                                        },
                                        modifier = Modifier.fillMaxWidth(),
                                        placeholder = {
                                            Text("https://.../distro.tar.xz", color = Color(0xFF9F92EC))
                                        },
                                        singleLine = true,
                                        colors = OutlinedTextFieldDefaults.colors(
                                            focusedTextColor = Color.White,
                                            unfocusedTextColor = Color.White,
                                            focusedBorderColor = Color(0xFFC3B6F9),
                                            unfocusedBorderColor = Color(0xFF9F92EC),
                                            cursorColor = Color(0xFFC3B6F9),
                                            focusedContainerColor = Color.Transparent,
                                            unfocusedContainerColor = Color.Transparent
                                        )
                                    )
                                    if (customUrlError.isNotEmpty()) {
                                        Spacer(modifier = Modifier.height(4.dp))
                                        Text(
                                            text = customUrlError,
                                            color = Color(0xFFFF6B6B),
                                            style = MaterialTheme.typography.bodySmall
                                        )
                                    }
                                    Spacer(modifier = Modifier.height(12.dp))
                                    GlassButton(
                                        onClick = {
                                            if (!isFetchingCustomUrl) {
                                                val trimmedUrl = customUrlText.trim()
                                                val pattern = Regex(
                                                    "^https?://.*\\.(tar\\.xz|tar\\.gz)$",
                                                    RegexOption.IGNORE_CASE
                                                )
                                                if (!pattern.matches(trimmedUrl)) {
                                                    customUrlError = context.getString(R.string.appscreen_invalid_url)
                                                } else {
                                                    customUrlError = ""
                                                    scope.launch {
                                                        isFetchingCustomUrl = true
                                                        try {
                                                            val descriptor = withContext(Dispatchers.IO) {
                                                                NativeInstallCoordinator.fetchDistroInfoFromUrl(trimmedUrl)
                                                            }
                                                            fetchedDistro = descriptor
                                                            showCustomUrlDialog = true
                                                        } catch (e: Exception) {
                                                            customUrlError = context.getString(
                                                                R.string.appscreen_failed_to_fetch_url,
                                                                e.message ?: ""
                                                            )
                                                        } finally {
                                                            isFetchingCustomUrl = false
                                                        }
                                                    }
                                                }
                                            }
                                        },
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        if (isFetchingCustomUrl) {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(20.dp),
                                                color = Color.White,
                                                strokeWidth = 2.dp
                                            )
                                        } else {
                                            Text(
                                                text = stringResource(R.string.appscreen_get_it),
                                                color = Color.White,
                                                fontWeight = FontWeight.Bold
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                    item {
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .then(glassBlurModifier())
                                .clickable(onClick = state.onPickLocalDistroFile),
                            shape = RoundedCornerShape(16.dp),
                            colors = CardDefaults.cardColors(containerColor = Color.White.copy(alpha = 0.05f)),
                            border = BorderStroke(
                                width = 1.dp,
                                brush = Brush.verticalGradient(
                                    colors = listOf(
                                        Color.White.copy(alpha = 0.22f),
                                        Color.White.copy(alpha = 0.03f)
                                    )
                                )
                            )
                        ) {
                            Row(
                                modifier = Modifier.padding(16.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(44.dp)
                                        .background(Color(0xFF2A1E4A), shape = RoundedCornerShape(12.dp)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Folder,
                                        contentDescription = stringResource(R.string.appscreen_select_local_file),
                                        modifier = Modifier.size(24.dp),
                                        tint = Color(0xFF7C3AED)
                                    )
                                }
                                Spacer(modifier = Modifier.width(16.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = stringResource(R.string.appscreen_select_local_distro),
                                        fontWeight = FontWeight.SemiBold,
                                        color = Color.White,
                                        style = MaterialTheme.typography.titleMedium
                                    )
                                    Text(
                                        text = stringResource(R.string.appscreen_install_from_a_local_tar_xz_archive),
                                        color = Color(0xFF9F92EC),
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontSize = 12.sp
                                    )
                                }
                            }
                        }
                    }
                    item {
                        HorizontalDivider(color = Color(0xFF2A1E4A), thickness = 1.dp)
                    }
                    when {
                        state.distroFetchState == DistroFetchState.LOADING -> {
                            item {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(200.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    CircularProgressIndicator(color = Color(0xFF7C3AED))
                                }
                            }
                        }
                        state.distroFetchState == DistroFetchState.ERROR && state.availableDistros.isEmpty() -> {
                            item {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(24.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Warning,
                                        contentDescription = null,
                                        modifier = Modifier.size(48.dp),
                                        tint = Color(0xFFEF4444)
                                    )
                                    Spacer(modifier = Modifier.height(16.dp))
                                    Text(
                                        text = stringResource(R.string.appscreen_connection_offline),
                                        style = MaterialTheme.typography.titleMedium,
                                        color = Color.White
                                    )
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Text(
                                        text = stringResource(R.string.appscreen_check_your_internet_connection_and_try_again),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = Color(0xFF9F92EC),
                                        textAlign = TextAlign.Center
                                    )
                                    Spacer(modifier = Modifier.height(12.dp))
                                    GlassButton(onClick = {
                                        NativeInstallCoordinator.invalidateDistroCache()
                                        state.onFetchDistros(selectedSource)
                                    }) {
                                        Text(
                                            stringResource(R.string.appscreen_retry_connection),
                                            color = Color(0xFFC3B6F9),
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                }
                            }
                        }
                        else -> {
                            items(state.availableDistros) { distro ->
                                Card(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .then(glassBlurModifier())
                                        .clickable { state.onSelectDistro(distro) },
                                    shape = RoundedCornerShape(16.dp),
                                    colors = CardDefaults.cardColors(containerColor = Color.White.copy(alpha = 0.05f)),
                                    border = BorderStroke(
                                        width = 1.dp,
                                        brush = Brush.verticalGradient(
                                            colors = listOf(
                                                Color.White.copy(alpha = 0.22f),
                                                Color.White.copy(alpha = 0.03f)
                                            )
                                        )
                                    )
                                ) {
                                    Row(
                                        modifier = Modifier.padding(16.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        val resourceName = distro.distroType.lowercase(Locale.ROOT).trim()
                                        val iconResId = context.resources.getIdentifier(
                                            resourceName, "drawable", context.packageName
                                        )
                                        Box(
                                            modifier = Modifier
                                                .size(48.dp)
                                                .background(Color(0xFF2A1E4A), shape = RoundedCornerShape(12.dp)),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            if (iconResId != 0) {
                                                Image(
                                                    painter = painterResource(iconResId),
                                                    contentDescription = distro.distroType,
                                                    modifier = Modifier.size(32.dp)
                                                )
                                            } else {
                                                val fallbackResId = context.resources.getIdentifier(
                                                    "linux", "drawable", context.packageName
                                                )
                                                if (fallbackResId != 0) {
                                                    Image(
                                                        painter = painterResource(fallbackResId),
                                                        contentDescription = stringResource(R.string.appscreen_linux_fallback),
                                                        modifier = Modifier.size(32.dp)
                                                    )
                                                } else {
                                                    Icon(
                                                        imageVector = Icons.Default.Folder,
                                                        contentDescription = stringResource(R.string.appscreen_generic_distro),
                                                        modifier = Modifier.size(28.dp),
                                                        tint = Color(0xFF9F92EC)
                                                    )
                                                }
                                            }
                                        }
                                        Spacer(modifier = Modifier.width(16.dp))
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = distro.distroName.replaceFirstChar {
                                                    if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString()
                                                },
                                                fontWeight = FontWeight.Bold,
                                                color = Color.White,
                                                style = MaterialTheme.typography.titleMedium.copy(fontSize = 19.sp)
                                            )
                                            Spacer(modifier = Modifier.height(2.dp))
                                            Text(
                                                text = distro.archiveName,
                                                color = Color(0xFF9F92EC),
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontSize = 11.sp,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Spacer(modifier = Modifier.height(4.dp))
                                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                Box(
                                                    modifier = Modifier
                                                        .background(Color(0xFF2A1E4A), shape = RoundedCornerShape(6.dp))
                                                        .padding(horizontal = 8.dp, vertical = 2.dp)
                                                ) {
                                                    Text(
                                                        text = "v${distro.version}",
                                                        color = Color(0xFFC3B6F9),
                                                        style = MaterialTheme.typography.labelSmall,
                                                        fontSize = 10.sp
                                                    )
                                                }
                                                Box(
                                                    modifier = Modifier
                                                        .background(Color(0xFF2A1E4A), shape = RoundedCornerShape(6.dp))
                                                        .padding(horizontal = 8.dp, vertical = 2.dp)
                                                ) {
                                                    Text(
                                                        text = distro.size,
                                                        color = Color(0xFFC3B6F9),
                                                        style = MaterialTheme.typography.labelSmall,
                                                        fontSize = 10.sp
                                                    )
                                                }
                                            }
                                        }
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Icon(
                                            imageVector = Icons.Default.AddCircle,
                                            contentDescription = stringResource(R.string.appscreen_install_distro),
                                            tint = Color(0xFF7C3AED),
                                            modifier = Modifier.size(24.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                    item {
                        Button(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .then(glassBlurModifier()),
                            onClick = state.onContinueWithoutInstalling,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color.White.copy(alpha = 0.09f),
                                contentColor = Color.White
                            ),
                            shape = RoundedCornerShape(16.dp),
                            border = BorderStroke(
                                width = 1.dp,
                                brush = Brush.verticalGradient(
                                    colors = listOf(
                                        Color.White.copy(alpha = 0.25f),
                                        Color.White.copy(alpha = 0.04f)
                                    )
                                )
                            )
                        ) {
                            FitText(
                                text = stringResource(R.string.appscreen_continue_without_installing),
                                fontWeight = FontWeight.SemiBold,
                                style = MaterialTheme.typography.bodyMedium,
                                maxFontSize = 14.sp,
                                minFontSize = 10.sp,
                                modifier = Modifier.padding(horizontal = 8.dp),
                            )
                        }
                    }
                }
            }
        }

        // ── Custom URL metadata dialog ──────────────────────────
        if (showCustomUrlDialog && fetchedDistro != null) {
            val descriptor = fetchedDistro!!
            AlertDialog(
                onDismissRequest = { showCustomUrlDialog = false },
                containerColor = Color.Transparent,
                modifier = Modifier.glassDialogStyle(),
                title = {
                    Text(
                        stringResource(R.string.appscreen_install_from_url),
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                },
                text = {
                    Column {
                        Text(
                            text = stringResource(R.string.appscreen_you_are_about_to_install),
                            color = Color.White.copy(alpha = 0.8f),
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = descriptor.distroName,
                            fontWeight = FontWeight.Bold,
                            color = Color.White,
                            style = MaterialTheme.typography.titleMedium
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = stringResource(R.string.appscreen_version_prefix, descriptor.version),
                            color = Color(0xFFC3B6F9),
                            style = MaterialTheme.typography.bodySmall
                        )
                        Text(
                            text = stringResource(R.string.appscreen_size_prefix, descriptor.size),
                            color = Color(0xFFC3B6F9),
                            style = MaterialTheme.typography.bodySmall
                        )
                        Text(
                            text = stringResource(R.string.appscreen_archive_prefix, descriptor.archiveName),
                            color = Color(0xFF9F92EC),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                },
                confirmButton = {
                    GlassButton(onClick = {
                        showCustomUrlDialog = false
                        state.onSelectDistro(descriptor)
                    }) {
                        Text(
                            stringResource(R.string.appscreen_install),
                            color = Color(0xFFC3B6F9),
                            fontWeight = FontWeight.Bold
                        )
                    }
                },
                dismissButton = {
                    GlassButton(onClick = { showCustomUrlDialog = false }) {
                        Text(stringResource(R.string.appscreen_cancel), color = Color.White.copy(alpha = 0.8f))
                    }
                }
            )
        }
        return true
    }

    return false
}