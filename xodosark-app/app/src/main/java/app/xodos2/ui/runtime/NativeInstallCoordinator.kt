package app.xodos2.ui.runtime

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.Environment
import android.util.Log
import app.xodos2.NativeBridge
import app.xodos2.ProgressCallback
import app.xodos2.PulseAssets
import app.xodos2.VirglAssets
import app.xodos2.ui.prefs.AppPrefs
import kotlinx.coroutines.*
import java.io.File
import java.io.FileOutputStream
import java.util.Comparator
import java.util.regex.Pattern
import kotlin.concurrent.thread
import kotlinx.coroutines.TimeoutCancellationException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import app.xodos2.R

object NativeInstallCoordinator {

    // ── DISTRO SOURCES ENUM ─────────────────────────────────
    enum class DistroSource {
        EASYCLI, KALI, CUSTOM
    }

    data class DistroDescriptor(
        val distroName: String,
        val distroType: String,
        val archiveName: String,
        val downloadUrl: String,
        val version: String,
        val size: String = "?",             
        val extractDirName: String = ""     
    )

private const val XODOS_VER_FILENAME   = "XoDos-ver"
private const val XODOS_ENV_FILENAME   = "XoDos-env.sh"

/** Path the container's bash.bashrc uses to source our env script. */
private const val XODOS_ENV_HOST_PATH  = "/data/data/app.xodos2/files/XoDos-env.sh"
    // Cached distros mapped by their source to allow independent, selective fetching
    private var cachedDistros = mutableMapOf<DistroSource, List<DistroDescriptor>>()

private val ARCH_PACMAN_CONF = """
#
# /etc/pacman.conf
#
# See the pacman.conf(5) manpage for option and repository directives

#
# GENERAL OPTIONS
#
[options]
# The following paths are commented out with their default values listed.
# If you wish to use different paths, uncomment and update the paths.
#RootDir     = /
#DBPath      = /var/lib/pacman/
#CacheDir    = /var/cache/pacman/pkg/
#LogFile     = /var/log/pacman.log
#GPGDir      = /etc/pacman.d/gnupg/
#HookDir     = /etc/pacman.d/hooks/
HoldPkg     = pacman glibc
#XferCommand = /usr/bin/curl -L -C - -f -o %o %u
#XferCommand = /usr/bin/wget --passive-ftp -c -O %o %u
#CleanMethod = KeepInstalled
Architecture = aarch64

# Pacman won't upgrade packages listed in IgnorePkg and members of IgnoreGroup
#IgnorePkg   =
#IgnoreGroup =

#NoUpgrade   =
#NoExtract   =

# Misc options
#UseSyslog
#Color
#NoProgressBar
CheckSpace
#VerbosePkgLists
ParallelDownloads = 5
DownloadUser = alpm
DisableSandbox

# By default, pacman accepts packages signed by keys that its local keyring
# trusts (see pacman-key and its man page), as well as unsigned packages.
SigLevel    = Required DatabaseOptional
LocalFileSigLevel = Optional
#RemoteFileSigLevel = Required

# NOTE: You must run `pacman-key --init` before first using pacman; the local
# keyring can then be populated with the keys of all official Arch Linux ARM
# packagers with `pacman-key --populate archlinuxarm`.

#
# REPOSITORIES
#   - can be defined here or included from another file
#   - pacman will search repositories in the order defined here
#   - local/custom mirrors can be added here or in separate files
#   - repositories listed first will take precedence when packages
#     have identical names, regardless of version number
#   - URLs will have ${'$'}repo replaced by the name of the current repo
#   - URLs will have ${'$'}arch replaced by the name of the architecture
#
# Repository entries are of the format:
#       [repo-name]
#       Server = ServerName
#       Include = IncludePath
#
# The header [repo-name] is crucial - it must be present and
# uncommented to enable the repo.
#

# The testing repositories are disabled by default. To enable, uncomment the
# repo name header and Include lines. You can add preferred servers immediately
# after the header, and they will be used before the default mirrors.

[core]
Include = /etc/pacman.d/mirrorlist

[extra]
Include = /etc/pacman.d/mirrorlist

[alarm]
Include = /etc/pacman.d/mirrorlist

[aur]
Include = /etc/pacman.d/mirrorlist

# An example of a custom package repository.  See the pacman manpage for
# tips on creating your own repositories.
#[custom]
#SigLevel = Optional TrustAll
#Server = file:///home/custompkgs
""".trimIndent()



// $PREFIX/bin/nt — native wrapper, written on every distro install
private val NATIVE_WRAPPER_SCRIPT = """
#!/data/data/app.xodos2/files/usr/bin/sh
export PULSE_SERVER=127.0.0.1
export PREFIX="/data/data/app.xodos2/files/usr"
export HOME="/data/data/app.xodos2/files/home"
export WINE_DISABLE_KERNEL_WRITEWATCH=1 
export WINEPREFIX="${'$'}HOME/.wine"
#sed -i 's|^export LD_DEBUG=none${'$'}|#export LD_DEBUG=-all|' "${'$'}PREFIX/bin/xfex"

#export PATH="${'$'}PREFIX/bin:/system/bin:/system/xbin"
#export LD_LIBRARY_PATH="${'$'}PREFIX/lib"
#export LD_PRELOAD="${'$'}PREFIX/lib/libtermux-exec-ld-preload.so"
#export SHELL=/data/data/app.xodos2/files/usr/bin/bash
. ${'$'}PREFIX/opt/drv
HUDD="${'$'}PREFIX/opt/hud"
#export LD_PRELOAD=${'$'}PREFIX/lib/libtermux-exec-ld-preload.so
export DISPLAY="${'$'}{DISPLAY:-:0}"
export FAKE_EVDEV_DIR=${'$'}PREFIX/tmp/fake-input
export LD_PRELOAD=${'$'}PREFIX/lib/sdl2_fakeinput.so:${'$'}LD_PRELOAD
if grep -q 'MANGOHUD_CONFIG' "${'$'}HUDD"; then
    echo "mangohud enabled,,2,"
    . ${'$'}PREFIX/opt/hud
exec mangohud "${'$'}@"
else 
exec  "${'$'}@"
fi


""".trimIndent()


    private suspend fun getFileSizeFromUrl(urlString: String): String = withContext(Dispatchers.IO) {
        try {
            val url = URL(urlString)
            val connection = url.openConnection() as HttpURLConnection
            connection.requestMethod = "HEAD"
            connection.connectTimeout = 1500 // 1.5-second timeout so a dead link doesn't hang the app
            connection.readTimeout = 1600
            connection.connect()

            val length = connection.contentLengthLong
            connection.disconnect()

            if (length > 0) formatBytes(length) else "?"
        } catch (e: Exception) {
            "?"
        }
    }

    private fun formatBytes(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1024.0) {
            String.format(Locale.US, "%.2f GB", mb / 1024.0)
        } else {
            String.format(Locale.US, "%.1f MB", mb)
        }
    }
    
    
    
    
    // ── Add inside `object NativeInstallCoordinator { ... }` ──

data class GithubReleaseAsset(
    val name: String,
    val downloadUrl: String,
    val size: String = "?"
)

/**
 * Fetches downloadable assets from a GitHub release.
 *
 * Accepted URL forms:
 *   https://github.com/owner/repo
 *   https://github.com/owner/repo/releases
 *   https://github.com/owner/repo/releases/latest
 *   https://github.com/owner/repo/releases/tag/<tag>
 *
 * Returns an empty list on any error (network, bad URL, non-2xx).
 * Uses the same 15s timeout + UA convention as fetchAvailableDistros().
 */
suspend fun fetchGithubReleaseAssets(url: String): List<GithubReleaseAsset> =
    withContext(Dispatchers.IO) {
        try {
            val cleaned = url.trim().trimEnd('/')
            val repoMatch = Regex("""github\.com/([^/]+)/([^/?#]+)""").find(cleaned)
                ?: return@withContext emptyList()
            val owner = repoMatch.groupValues[1]
            val repo  = repoMatch.groupValues[2].removeSuffix(".git")

            val tagMatch = Regex("""/releases/tag/([^/?#]+)""").find(cleaned)
            val apiUrl = if (tagMatch != null) {
                "https://api.github.com/repos/$owner/$repo/releases/tags/${tagMatch.groupValues[1]}"
            } else {
                "https://api.github.com/repos/$owner/$repo/releases/latest"
            }

            val conn = URL(apiUrl).openConnection() as HttpURLConnection
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            conn.setRequestProperty("User-Agent", "XoDosArk/1.0")
            conn.connectTimeout = 15_000
            conn.readTimeout    = 15_000
            conn.connect()

            if (conn.responseCode !in 200..299) {
                conn.disconnect()
                return@withContext emptyList()
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()

            val assetsArray = org.json.JSONObject(body).optJSONArray("assets")
                ?: return@withContext emptyList()

            val out = mutableListOf<GithubReleaseAsset>()
for (i in 0 until assetsArray.length()) {
    val a = assetsArray.getJSONObject(i)
    val name = a.optString("name", "")
    val url  = a.optString("browser_download_url", "")
    val sizeBytes = a.optLong("size", 0L)
    if (name.isNotEmpty() && url.isNotEmpty()) {
        out.add(GithubReleaseAsset(
            name = name,
            downloadUrl = url,
            size = if (sizeBytes > 0L) formatBytes(sizeBytes) else "?"
        ))
    }
}
            out
        } catch (e: Exception) {
            Log.e("GithubRelease", "fetch failed: ${e.message}")
            emptyList()
        }
    }

/**
 * Fetch metadata for a direct URL pointing to a rootfs tarball.
 * Used by the custom URL installer dialog.
 */
suspend fun fetchDistroInfoFromUrl(url: String): DistroDescriptor = withContext(Dispatchers.IO) {
    val archiveName = url.substringAfterLast('/')
    val distroType = guessDistroType(archiveName)
    val distroName = archiveName
        .split(Regex("[-_.]"))
        .firstOrNull()
        ?.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString() }
        ?: "Custom URL"
    val version = extractVersion(archiveName)
    val size = getFileSizeFromUrl(url)   // already private, but called from within the object

    DistroDescriptor(
        distroName = "$distroName (URL)",
        distroType = distroType,
        archiveName = archiveName,
        downloadUrl = url,
        version = version,
        size = size,
        extractDirName = ""
    )
}
    /**
     * Fetches available distributions based on the selected source.
     * @param source The platform to scrape or load from.
     * @param customUrls A list of direct tarball URLs. Only used when source is CUSTOM.
     */
    suspend fun fetchAvailableDistros(
        source: DistroSource,
        customUrls: List<String> = emptyList()
    ): List<DistroDescriptor> {
        
        // Custom URLs are dynamic, so we bypass the static cache for them
        if (source == DistroSource.CUSTOM) {
            return withContext(Dispatchers.IO) {
                // Fallback to Alpine if no custom URLs are provided
               val urlsToFetch = customUrls.ifEmpty {
    listOf(
        // Others 
        "https://github.com/xodiosx/XoDos-Ark/releases/download/v2.34.7/nixos-aarch64-pd-v2.34.7.tar.xz",
         "https://github.com/xodiosx/XoDos-Ark/releases/download/rootfs2/termux.tar.xz",
       "https://github.com/xodiosx/XoDos-Ark/releases/download/rootfs2/parrot_7.2_rootfs.tar.xz",
        "https://github.com/xodiosx/XoDos-Ark/releases/download/rootfs2/kali_2026_2_rootfs.tar.xz",
       "https://github.com/xodiosx/XoDos-Ark/releases/download/v4.37.0-kde/archlinux-kde-plasma.tar.xz",
      
        // All aarch64 distros from XoDos-Ark mirror-v4.17.3
        "https://github.com/xodiosx/XoDos-Ark/releases/download/4.37.0/alpine-aarch64-pd-v4.37.0.tar.xz",
         "https://github.com/xodiosx/XoDos-Ark/releases/download/rootfs2/fedora_44_rootfs.tar.xz",
        "https://github.com/xodiosx/XoDos-Ark/releases/download/v4.29.0/ubuntu-plucky-aarch64-pd-v4.29.0.tar.xz",
        "https://github.com/xodiosx/XoDos-Ark/releases/download/v4.33.2/pardus-aarch64-pd-v4.33.2.tar.xz",
        "https://github.com/xodiosx/XoDos-Ark/releases/download/v4.29.0/deepin-aarch64-pd-v4.29.0.tar.xz",
        "https://github.com/xodiosx/XoDos-Ark/releases/download/mirror-v4.17.3/debian-bookworm-aarch64-pd-v4.17.3.tar.xz",
        "https://github.com/xodiosx/XoDos-Ark/releases/download/4.37.0/debian-trixie-aarch64-pd-v4.37.0.tar.xz",
        "https://github.com/xodiosx/XoDos-Ark/releases/download/v4.34.2/opensuse-aarch64-pd-v4.34.2.tar.xz",
        "https://github.com/xodiosx/XoDos-Ark/releases/download/v4.34.2/manjaro-aarch64-pd-v4.34.2.tar.xz",
         "https://github.com/xodiosx/XoDos-Ark/releases/download/rootfs2/archlinux_arm_rootfs.tar.xz",
        "https://github.com/xodiosx/XoDos-Ark/releases/download/v4.34.2/archlinux-aarch64-pd-v4.34.2.tar.xz"
    )
}

                urlsToFetch.map { url ->
                    async {
                        val archiveName = url.substringAfterLast('/')
                        val distroType = guessDistroType(archiveName)
                        val distroName = archiveName.split(Regex("[-_.]")).firstOrNull()?.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString() } ?: "Custom"
                        val version = extractVersion(archiveName)
                        val realSize = getFileSizeFromUrl(url)

                        DistroDescriptor(
                            distroName = "$distroName (Custom)",
                            distroType = distroType,
                            archiveName = archiveName,
                            downloadUrl = url,
                            version = version,
                            size = realSize,
                            extractDirName = ""
                        )
                    }
                }.awaitAll()
            }
        }

        // Use cache for KALI and EASYCLI
        return cachedDistros[source] ?: withContext(Dispatchers.IO) {
            val all = mutableListOf<DistroDescriptor>()

            when (source) {
                DistroSource.KALI -> {
                    // =======================================================
                    // 1. SCRAPE KALI NETHUNTER ROOTFS
                    // =======================================================
                    val kaliUrl = "https://kali.download/nethunter-images/current/rootfs/"
                    try {
                        withTimeout(15_000L) {
                            val doc = org.jsoup.Jsoup.connect(kaliUrl).timeout(10_000).get()
                            val links = doc.select("a[href]")

                            coroutineScope {
                                val kaliDeferred = links.filter { link ->
                                    val href = link.attr("abs:href")
                                    href.contains("arm64", ignoreCase = true) && 
                                    (href.endsWith(".tar.xz", ignoreCase = true) || href.endsWith(".tar.gz", ignoreCase = true))
                                }.map { link ->
                                    async {
                                        val fullUrl = link.attr("abs:href")
                                        val archiveName = fullUrl.substringAfterLast('/')
                                        val version = extractVersion(archiveName)
                                        val realSize = getFileSizeFromUrl(fullUrl)

                                        DistroDescriptor(
                                            distroName = "Kali Nethunter",
                                            distroType = "kali",
                                            archiveName = archiveName,
                                            downloadUrl = fullUrl,
                                            version = version,
                                            size = realSize,
                                            extractDirName = ""
                                        )
                                    }
                                }
                                all.addAll(kaliDeferred.awaitAll())
                            }
                        }
                    } catch (e: Exception) {
                        Log.e("NativeInstall", "Failed to fetch Kali distros", e)
                    }
                }

                                DistroSource.EASYCLI -> {
                    // =======================================================
                    // 2. SCRAPE LXC INDEX (Alternative to EasyCLI)
                    // =======================================================
                    val lxcIndexUrl = "https://images.linuxcontainers.org/meta/1.0/index-system"
                    try {
                        withTimeout(20_000L) {
                            val url = URL(lxcIndexUrl)
                            val connection = url.openConnection() as HttpURLConnection
                            connection.requestMethod = "GET"
                            connection.connectTimeout = 10_000
                            connection.readTimeout = 10_000

                            // The index file is plain text, semicolon-delimited
                            val response = connection.inputStream.bufferedReader().use { it.readText() }
                            
                            coroutineScope {
                                val lxcDeferred = response.lines()
                                    // Filter for arm64 architecture and default variant
                                    .filter { it.contains(";arm64;default;") }
                                    .map { line ->
                                        async {
                                            // Format: distro;release;arch;variant;date;/path
                                            val parts = line.split(';')
                                            if (parts.size >= 5) {
                                                val lxcDistro = parts[0]
                                                val lxcRelease = parts[1]
                                                val arch = parts[2]
                                                val variant = parts[3]
                                                val date = parts[4]

                                                // The LXC server requires the colon in the timestamp to be URL-encoded
                                                val encodedDate = date.replace(":", "%3A")
                                                
                                                // Construct the direct tarball URL
                                                val fullUrl = "https://images.linuxcontainers.org/images/$lxcDistro/$lxcRelease/$arch/$variant/$encodedDate/rootfs.tar.xz"
                                                
                                                // Create a unique local name so cache files don't clash
                                                val archiveName = "${lxcDistro}_${lxcRelease}_${arch}_rootfs.tar.xz"
                                                
                                                val distroName = "${lxcDistro.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString() }} $lxcRelease"
                                                val distroType = guessDistroType(lxcDistro)
                                                
                                                // Fetch file size (can take a moment for many distros, consider skipping if UI is too slow)
                                                val realSize = getFileSizeFromUrl(fullUrl)

                                                DistroDescriptor(
                                                    distroName = distroName,
                                                    distroType = distroType,
                                                    archiveName = archiveName,
                                                    downloadUrl = fullUrl,
                                                    version = lxcRelease,
                                                    size = realSize,
                                                    extractDirName = ""
                                                )
                                            } else {
                                                null
                                            }
                                        }
                                    }
                                all.addAll(lxcDeferred.awaitAll().filterNotNull())
                            }
                        }
                    } catch (e: Exception) {
                        Log.e("NativeInstall", "Failed to fetch LXC distros", e)
                    }
                }

                else -> {}
            }

            // =======================================================
            // SORT AND CACHE RESULTS
            // =======================================================
            val sorted = all.sortedWith(
                Comparator { a, b ->
                    val v = compareVersions(b.version, a.version)
                    if (v != 0) v else a.distroName.compareTo(b.distroName)
                }
            )
            cachedDistros[source] = sorted
            sorted
        }
    }

    fun invalidateDistroCache() {
        cachedDistros.clear()
    }

    // ---------- container helpers ----------
    fun containerPath(context: Context, containerId: Int): File =
        File(context.filesDir, "containers/$containerId")

    fun containerIsOccupied(context: Context, containerId: Int): Boolean {
        val dir = containerPath(context, containerId)
        return dir.isDirectory && dir.list()?.isNotEmpty() == true
    }

    suspend fun deleteContainerContents(context: Context, containerId: Int): Boolean =
        withContext(Dispatchers.IO) {
            val dir = containerPath(context, containerId)
            if (!dir.isDirectory) {
                Log.w("NativeInstall", "deleteContainer: not a directory $dir")
                return@withContext false
            }

            try {
                val pb = ProcessBuilder(
                    "/system/bin/sh", 
                    "-c", 
                    // First try fast delete. If directory still exists, fix permissions and retry.
                   "rm -rf \"\$1\"; if [ -e \"\$1\" ]; then chmod -R 755 \"\$1\" && rm -rf \"\$1\"; fi",
                    "_", 
                    dir.absolutePath 
                ).redirectErrorStream(true)

                val process = pb.start()
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()

                if (exitCode == 0) {
                    Log.i("NativeInstall", "Container $containerId cleared via shell rm -rf")
                    dir.mkdirs()
                    true
                } else {
                    Log.e("NativeInstall", "Shell rm -rf failed with exit $exitCode. Output: $output")
                    false
                }
            } catch (e: Exception) {
                Log.e("NativeInstall", "Failed to delete container $containerId via shell", e)
                false
            }
        }
    
    private fun configureDns(context: Context, containerId: Int) {
    try {
        val rootfsPath = containerPath(context, containerId)
        val resolvConf = File(rootfsPath, "etc/resolv.conf")

        // Remove existing symlink or broken file first
        if (resolvConf.exists() || android.system.Os.lstat(resolvConf.absolutePath) != null) {
            val isSymlink = try {
                android.system.Os.lstat(resolvConf.absolutePath).st_mode and android.system.OsConstants.S_IFMT == android.system.OsConstants.S_IFLNK
            } catch (_: Exception) { false }
            if (isSymlink) {
                resolvConf.delete()
            }
        }

        resolvConf.parentFile?.mkdirs()
        resolvConf.writeText("nameserver 8.8.8.8\nnameserver 1.1.1.1\n")
        Log.i("NativeInstall", "DNS configured for container $containerId")
    } catch (e: Exception) {
        Log.e("NativeInstall", "Failed to write resolv.conf", e)
    }
}

  fun writeContainerEnvironment(context: Context, containerId: Int, distroId: String) {
    val rootfs = containerPath(context, containerId)
    val bashrc = File(rootfs, "etc/bash.bashrc")
    bashrc.parentFile?.mkdirs()
    val distFile = File(rootfs, ".rootfs_type")

    val envLines = """

        # XoDos-ark environment
        unset GALLIUM_DRIVER MESA_DRIVER_PATH MESA_LOADER_DRIVER_OVERRIDE TU_DEBUG VK_ICD_FILENAMES MESA_VK_WSI_PRESENT_MODE MESA_LOADER_DRIVER_OVERRIDE VKD3D_FEATURE_LEVEL VK_DRIVER_FILES VN_DEBUG || true
        export XODOS_XRUN_SOCKET=/tmp/xrun/xrun.sock 
        export WAYLAND_DISPLAY=wayland-xodos2
        if [ -f /.x11 ]; then
         export DISPLAY=:0
         unset WAYLAND_DISPLAY
        fi
        export PULSE_SERVER=127.0.0.1        
        export MOZ_FAKE_NO_SANDBOX=1
        export DISTRO=$distroId
        if [ -f  ~/.bashrc ]; then
        sed -i 's|^ex$|export PATH=${'$'}PATH|' ~/.bashrc
        sed -i '/^ny/d' ~/.bashrc
        sed -i '/^gpus/d' ~/.bashrc
        fi
        export PREFIX="/data/data/app.xodos2/files/usr"
        export PATH=${'$'}PATH:/data/data/app.xodos2/files/usr/bin
        if [ -f ${'$'}PREFIX/bin/xfex ]; then
        sed -i 's|^export LD_DEBUG=none${'$'}|#export LD_DEBUG=-all|' "${'$'}PREFIX/bin/xfex"
        fi
        [ -r "$XODOS_ENV_HOST_PATH" ] && . "$XODOS_ENV_HOST_PATH"
        . /etc/environment
    """.trimIndent()

val envfix = """

        # XoDos-ark environment
        export WAYLAND_DISPLAY=wayland-xodos2
        if [ -f /.x11 ]; then
         export DISPLAY=:0
         unset WAYLAND_DISPLAY
        fi
        export PULSE_SERVER=127.0.0.1        
        export MOZ_FAKE_NO_SANDBOX=1
        export XODOS_XRUN_SOCKET=/tmp/xrun/xrun.sock 
        export DISTRO=$distroId
        if [ -f  ~/.bashrc ]; then
        sed -i 's|^ex$|export PATH=${'$'}PATH|' ~/.bashrc
        sed -i '/^ny/d' ~/.bashrc
        sed -i '/^gpus/d' ~/.bashrc
        fi
        export PREFIX="/data/data/app.xodos2/files/usr"
        export PATH=${'$'}PATH:/data/data/app.xodos2/files/usr/bin
        if [ -f ${'$'}PREFIX/bin/xfex ]; then
        sed -i 's|^export LD_DEBUG=none${'$'}|#export LD_DEBUG=-all|' "${'$'}PREFIX/bin/xfex"
        fi
        [ -r "$XODOS_ENV_HOST_PATH" ] && . "$XODOS_ENV_HOST_PATH"
        . /etc/environment
    """.trimIndent()
    

    val stype = """
        |$distroId
    """.trimMargin()

    distFile.writeText(stype)
    
val profileD = File(rootfs, "etc/profile.d")
profileD.mkdirs()
val pathScript = File(profileD, "xodos2-native-path.sh")
pathScript.writeText(envfix.trimStart())
pathScript.setExecutable(true, false)

    // Only append the environment block if it's not already present
    val existing = if (bashrc.exists()) bashrc.readText() else ""
    if (!existing.contains("# XoDos-ark environment")) {
        try {
            if (bashrc.exists()) {
                bashrc.appendText(envLines)
            } else {
                bashrc.writeText(envLines.trimStart())
            }
            Log.i("NativeInstall", "bash.bashrc updated with environment for container $containerId")
        } catch (e: Exception) {
            Log.e("NativeInstall", "Failed to write to bash.bashrc", e)
        }
    } else {
        Log.d("NativeInstall", "bash.bashrc already contains XoDos-ark environment, skipping")
    }
}

    private const val PREF_CONTAINER_DISTRO = "container_distro_"


/**
 * Writes <filesDir>/XoDos-env.sh — a user-editable shell snippet sourced by
 * every container at shell startup.
 *
 * Regenerated ONLY if it doesn't exist, so edits survive across launches.
 * Version is read live from <filesDir>/XoDos-ver, so it updates automatically.
 */
private fun writeXodosEnvScript(context: Context) {
    try {
        val scriptFile = File(context.filesDir, XODOS_ENV_FILENAME)
        if (scriptFile.exists()) {
            // Preserve the user's edits. Nothing to do.
            Log.d("NativeInstall", "XoDos-env.sh exists, leaving untouched")
            return
        }

        val contents = """
            #!/data/data/app.xodos2/files/usr/bin/sh
            # XoDos-Ark environment — safe to edit.
            # This file is regenerated only if missing. Add your own exports below.

            XODOS_VER_FILE="/data/data/app.xodos2/files/$XODOS_VER_FILENAME"
            if [ -r "${'$'}XODOS_VER_FILE" ]; then
                export TERMUX_VERSION="$(cat "${'$'}XODOS_VER_FILE" 2>/dev/null)"
            else
                export TERMUX_VERSION="unknown"
            fi

            # ── User additions ─────────────────────────────────────────
            # Add exports, aliases, or `source` other scripts here. Examples:
            #
            #   export FOO=bar
            #   [ -f /data/data/app.xodos2/files/my-extra.sh ] && . /data/data/app.xodos2/files/my-extra.sh
            #
            # Everything you put here is sourced by every container shell.
        """.trimIndent() + "\n"

        scriptFile.writeText(contents)
        scriptFile.setReadable(true, false)
        scriptFile.setWritable(true, false)
        scriptFile.setExecutable(false)

        Log.i("NativeInstall", "Wrote ${scriptFile.absolutePath}")
    } catch (e: Exception) {
        Log.e("NativeInstall", "Failed to write XoDos-env.sh", e)
    }
}

/**
 * Maintains filesDir/home/.bashrc for the NATIVE shell, on every refresh:
 *   1. Creates the file if it does not exist.
 *   2. Removes the "    . /data/data/app.xodos2/files/usr/opt/drv" line (idempotent).
 *   3. Ensures the NATIVE block exists exactly once, inserted right after
 *      "export DISPLAY=:0" if that line is present, else appended at EOF.
 *
 * Safe to call on every app launch — running twice produces no change.
 */
private fun cleanNativeBashrc(context: Context) {
    val homeDir = File(context.filesDir, "home").apply { mkdirs() }
    val bashrc  = File(homeDir, ".bashrc")

    // ── 0. Create the file if it's missing ────────────────────────────
    if (!bashrc.isFile) {
        try {
            bashrc.writeText("")          // empty file — fallback below appends the block
            Log.i("NativeInstall", "cleanNativeBashrc: created ${bashrc.absolutePath}")
        } catch (e: Exception) {
            Log.e("NativeInstall", "cleanNativeBashrc: cannot create $bashrc", e)
            return
        }
    }

    // ── 1. Remove the drv source line (idempotent — no-op if absent) ──
    val removeExpr = """\|^    \. /data/data/app\.xodos2/files/usr/opt/drv${'$'}|d"""
    runSed("remove drv", "-i", removeExpr, bashrc.absolutePath)

    // ── 2. Already has the block? Nothing to do. ─────────────────────
    if (grepSubstring(bashrc, "if [  -e /.rootfs_type ] ")) {
        Log.d("NativeInstall", "cleanNativeBashrc: NATIVE block already present")
        return
    }

    // ── 3. Preferred path: insert after the first `export DISPLAY=:0` ─
    if (grepExactLine(bashrc, "export DISPLAY=:0")) {
        val insertExpr =
            """0,/^export DISPLAY=:0${'$'}/s|^export DISPLAY=:0${'$'}|export DISPLAY=:0\nif [  -e /.rootfs_type ] \&\& [  -e /.xodos2_rootfs_ok ]; then\n    export NATIVE=0\nfi|"""
        runSed("insert NATIVE", "-i", insertExpr, bashrc.absolutePath)
    }

    // ── 4. Fallback: append if sed didn't (or no DISPLAY line) ────────
    if (!grepSubstring(bashrc, "export NATIVE=0")) {
        try {
            val existing = bashrc.readText()
            val sep = when {
                existing.isEmpty()        -> ""
                existing.endsWith("\n")   -> ""
                else                      -> "\n"
            }
            bashrc.appendText(
                "${sep}if [  -e /.rootfs_type ] && [  -e /.xodos2_rootfs_ok ]; then\n" +
                "    export NATIVE=0\n" +
                "fi\n"
            )
            Log.i("NativeInstall", "cleanNativeBashrc: appended NATIVE block to ${bashrc.absolutePath}")
        } catch (e: Exception) {
            Log.e("NativeInstall", "cleanNativeBashrc: append failed", e)
        }
    }
}

/** `sed` with a fixed arg list — no shell, so no quoting issues. */
private fun runSed(tag: String, vararg args: String) {
    try {
        val p = ProcessBuilder(listOf("sed") + args)
            .redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().use { it.readText() }
        val code = p.waitFor()
        if (code != 0) Log.e("NativeInstall", "sed [$tag] failed ($code): $out")
        else           Log.d("NativeInstall", "sed [$tag] ok")
    } catch (e: Exception) {
        Log.e("NativeInstall", "sed [$tag] exception", e)
    }
}

/** True if `needle` appears anywhere in the file (substring match). */
private fun grepSubstring(file: File, needle: String): Boolean = try {
    ProcessBuilder("grep", "-qF", needle, file.absolutePath)
        .start().waitFor() == 0
} catch (e: Exception) { false }

/** True if `line` appears as a whole line (`grep -qxF`). */
private fun grepExactLine(file: File, line: String): Boolean = try {
    ProcessBuilder("grep", "-qxF", line, file.absolutePath)
        .start().waitFor() == 0
} catch (e: Exception) { false }

/**
 * Writes $PREFIX/bin/xrun — the native-environment counterpart to the
 * PRoot bridge at assets/usr/bin/xrun.
 *
 * Why an executable and not a bash function:
 *   `.desktop` files run through g_spawn → /bin/sh -c "xrun …".
 *   /bin/sh is dash / busybox / non-interactive bash — none of which
 *   source bash.bashrc, so the `xrun() { "$@"; }` function in
 *   profile.d/00-xodos-env.sh is invisible there.
 *   A binary on $PATH is found by every shell, every launcher.
 *
 * Behaviour:
 *   Native env  → `exec "$@"` (run the command directly)
 *   PRoot env   → assets/usr/bin/xrun still handles the bridge;
 *                 this shim is never copied into containers.
 */
private fun writeNativeXrunShim(context: Context) {
    try {
        val usrBin = File(context.filesDir, "usr/bin").apply { mkdirs() }
        val xrunFile = File(usrBin, "xrun")

        xrunFile.writeText(
            """
            #!/data/data/app.xodos2/files/usr/bin/sh
            # XoDos-Ark native xrun shim.
            # The native environment is already native — no PRoot bridge to
            # cross — so just exec the target directly. Executable so that
            # `Exec=xrun …` in .desktop files works from any launcher.
            exec "${'$'}@"
            """.trimIndent() + "\n"
        )

        xrunFile.setReadable(true, false)
        xrunFile.setWritable(true, false)
        xrunFile.setExecutable(true, false)

        Log.i("NativeInstall", "Wrote native xrun shim → ${xrunFile.absolutePath}")
    } catch (e: Exception) {
        Log.e("NativeInstall", "Failed to write xrun shim", e)
    }
}

/**
 * Makes the app's own usr/ tree (the "native environment") source
 * XoDos-env.sh and every *.sh in usr/etc/profile.d/.
 * Idempotent — safe to call on every launch.
 */
private fun writeNativeEnvironmentHook(context: Context) {
    val usrDir = File(context.filesDir, "usr")
    if (!usrDir.isDirectory) return

    val profileD = File(usrDir, "etc/profile.d").apply { mkdirs() }

    val hook = File(profileD, "00-xodos-env.sh")
    hook.writeText(
        """
        #!/data/data/app.xodos2/files/usr/bin/sh
        # Sourced by the native shell (via bash.bashrc loop).
        [ -r "$XODOS_ENV_HOST_PATH" ] && . "$XODOS_ENV_HOST_PATH"

        # ── xrun: native-only shortcut ──
        # Only define in the native env; inside a distro rootfs this file
        # is never sourced. Guarded anyway in case the user sources it manually.
        if [ ! -e /.rootfs_type ] && [ ! -e /.xodos2_rootfs_ok ]; then
           # xrun() { "${'$'}@"; }
           apt() {
    if [ "$1" = "i" ]; then
        shift
        command apt install "$@"
    else
        command apt "$@"
    fi
}

   MANGO_LIB="/data/data/app.xodos2/files/usr/lib/mangohud/libMangoHud.so"
MANGO_MOCK="/data/data/app.xodos2/files/usr/lib/mangohud/libMangoHud_mock.so"

if [ -f "${'$'}MANGO_LIB" ] && [ -f "${'$'}MANGO_MOCK" ] && command -v patchelf >/dev/null 2>&1; then
    if ! patchelf --print-needed "${'$'}MANGO_LIB" 2>/dev/null | grep -Fq "${'$'}MANGO_MOCK"; then
        patchelf --add-needed "${'$'}MANGO_MOCK" "${'$'}MANGO_LIB"
    fi
fi

    export FAKE_EVDEV_DIR=${'$'}PREFIX/tmp/fake-input
   . ${'$'}PREFIX/opt/drv
lbfakeinput=${'$'}PREFIX/lib/sdl2_fakeinput.so
if [ -e ${'$'}lbfakeinput ]; then
#unset LD_PRELOAD
export CHAMELEON_EARLY_FLIP=0
export LD_PRELOAD=${'$'}PREFIX/lib/sdl2_fakeinput.so:${'$'}LD_PRELOAD
fi
           export NATIVE=1
            
        fi
        """.trimIndent() + "\n"
    )
    hook.setExecutable(true, false)

    // ── Make sure native bash.bashrc sources profile.d/*.sh once ──
    val bashrc = File(usrDir, "etc/bash.bashrc")
    bashrc.parentFile?.mkdirs()
    val marker = "# XoDos-Ark native profile.d loop"
    val existing = if (bashrc.exists()) bashrc.readText() else ""
    if (!existing.contains(marker)) {
        bashrc.appendText(
            """

            $marker
            if [ -d /data/data/app.xodos2/files/usr/etc/profile.d ]; then
                for _x in /data/data/app.xodos2/files/usr/etc/profile.d/*.sh; do
                    [ -r "${'$'}_x" ] && . "${'$'}_x"
                done
                unset _x
            fi
            """.trimIndent() + "\n"
        )
    }
}
/** Ensures XoDos-ver exists with the current app version. */
private fun writeXodosVerFile(context: Context) {
    try {
        val version = context.packageManager
            .getPackageInfo(context.packageName, 0)
            .versionName ?: "unknown"
        val f = File(context.filesDir, XODOS_VER_FILENAME)
        f.writeText(version)
        f.setReadable(true, false)
        f.setWritable(true, false)
        f.setExecutable(false)
        Log.i("NativeInstall", "Wrote ${f.absolutePath} = $version")
    } catch (e: Exception) {
        Log.e("NativeInstall", "Failed to write XoDos-ver", e)
    }
}

// ── Mali GPU detection ────────────────────────────────────────
@Volatile private var cachedIsMali: Boolean? = null

/**
 * True when the device uses an Arm Mali GPU (Panfrost / Bifrost / Valhall).
 *
 * Uses multiple independent probes because Android properties vary per
 * vendor, ROM and Android version:
 *
 *   1. SystemProperties (ro.hardware.egl etc.) — most reliable, needs no
 *      file permissions, works on locked-down ROMs.
 *   2. Driver file existence — catches OEMs that stub out the props.
 *   3. /proc/gpuinfo — Samsung / some MTK ROMs.
 *   4. getprop dump — last-resort fallback for exotic ROMs.
 *
 * Result is cached per process; GPU does not change while the app runs.
 */
fun isMaliGpu(context: Context): Boolean {
    cachedIsMali?.let { return it }
    val result = detectMaliGpu()
    cachedIsMali = result
    Log.i("MaliDetect", "isMaliGpu = $result")
    return result
}

private fun detectMaliGpu(): Boolean {
    // ── 1. System properties (fast + reliable) ───────────────
    for (prop in listOf(
        "ro.hardware.egl", "ro.hardware.vulkan", "ro.hardware.gralloc",
        "ro.board.platform", "ro.hardware"
    )) {
        val v = readSystemProperty(prop)?.lowercase() ?: continue
        if (v.contains("mali") || v.contains("exynos") ||
            v.contains("panfrost") || v.contains("bifrost") ||
            v.contains("valhall")) {
            Log.d("MaliDetect", "hit on $prop = '$v'")
            return true
        }
    }

    // ── 2. Driver file existence ─────────────────────────────
    for (p in listOf(
        "/vendor/lib64/egl/libGLES_mali.so",
        "/vendor/lib/egl/libGLES_mali.so",
        "/system/lib64/egl/libGLES_mali.so",
        "/system/lib/egl/libGLES_mali.so",
        "/vendor/lib64/hw/vulkan.mali.so",
        "/vendor/lib/hw/vulkan.mali.so",
        "/sys/class/misc/mali0",
        "/sys/devices/platform/mali.0"
    )) {
        if (File(p).exists()) {
            Log.d("MaliDetect", "hit on file: $p")
            return true
        }
    }

    // ── 3. /proc/gpuinfo (Samsung, some MTK) ─────────────────
    try {
        val f = File("/proc/gpuinfo")
        if (f.exists()) {
            val txt = f.readText()
            if (txt.contains("mali", ignoreCase = true)) {
                Log.d("MaliDetect", "hit on /proc/gpuinfo")
                return true
            }
        }
    } catch (_: Throwable) {}

    // ── 4. getprop dump fallback ─────────────────────────────
    try {
        val p = ProcessBuilder("/system/bin/getprop")
            .redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().use { it.readText() }
        p.waitFor()
        if (out.contains("mali", ignoreCase = true)) {
            Log.d("MaliDetect", "hit on getprop dump")
            return true
        }
    } catch (_: Throwable) {}

    return false
}

/** Reads an Android system property via reflection, falling back to `getprop`. */
private fun readSystemProperty(key: String): String? = try {
    val cls = Class.forName("android.os.SystemProperties")
    val get = cls.getMethod("get", String::class.java)
    (get.invoke(null, key) as? String)?.takeIf { it.isNotEmpty() }
} catch (_: Throwable) {
    try {
        val p = ProcessBuilder("/system/bin/getprop", key)
            .redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().use { it.readText().trim() }
        p.waitFor()
        out.ifEmpty { null }
    } catch (_: Throwable) { null }
}

/**
 * Writes the native wrapper script to $PREFIX/bin/nt and marks it executable.
 * Safe to call after every distro install — it just overwrites.
 */
private fun writeNativeWrapper(context: Context) {
    try {
        val usrBin = File(context.filesDir, "usr/bin").apply { mkdirs() }
        val ntFile = File(usrBin, "nt")

        ntFile.writeText(NATIVE_WRAPPER_SCRIPT)

        // chmod 0755
        ntFile.setReadable(true, false)   // owner + all
        ntFile.setWritable(true, false)   // owner only
        ntFile.setExecutable(true, false) // owner + all

        Log.i("NativeInstall", "Wrote native wrapper → ${ntFile.absolutePath}")
    } catch (e: Exception) {
        Log.e("NativeInstall", "Failed to write native wrapper", e)
    }
}

/**
 * Syncs the "patched" repo files into filesDir/usr.
 *
 *  - If filesDir/repo/usr exists → copy it into filesDir/usr (user override).
 *  - Otherwise                  → copy the APK bundle assets/wfm/usr into filesDir/usr.
 *  - Both paths overwrite whatever was there before (merge, not replace-all).
 *
 * Finally marks every file under filesDir/usr/bin as executable so
 * pkg / login / nt / xrun etc. keep working after every launch.
 */
private fun writeNativeAptRepos(context: Context) {
    try {
        val destUsr = File(context.filesDir, "usr").apply { mkdirs() }
        val customRepo = File(context.filesDir, "repo/usr")

        if (customRepo.isDirectory) {
            customRepo.copyRecursively(destUsr, overwrite = true)
            Log.i("NativeInstall", "Copied custom repo → ${destUsr.absolutePath}")
        } else {
            copyAssetsDir(context, "wfm/usr", destUsr)
            Log.i("NativeInstall", "Copied assets wfm/usr → ${destUsr.absolutePath}")
        }

        // chmod +x for every entry under usr/bin
        File(destUsr, "bin").listFiles()?.forEach { it.setExecutable(true, false) }
    } catch (e: Exception) {
        Log.e("NativeInstall", "Failed to sync repo files", e)
    }
}

/**
 * Recursively copies an APK asset directory into a host directory.
 *
 * `assets.list()` returns an empty array for files (never populated),
 * so empty children means "this is a file, write it out" and non-empty
 * means "recurse".
 */
private fun copyAssetsDir(context: Context, assetDir: String, destDir: File) {
    val entries = try {
        context.assets.list(assetDir) ?: emptyArray()
    } catch (e: Exception) {
        Log.e("NativeInstall", "assets.list failed for $assetDir", e)
        return
    }
    destDir.mkdirs()

    for (entry in entries) {
        val entryPath = "$assetDir/$entry"
        val subEntries = try {
            context.assets.list(entryPath) ?: emptyArray()
        } catch (e: Exception) { emptyArray() }

        if (subEntries.isEmpty()) {
            val out = File(destDir, entry)
            try {
                context.assets.open(entryPath).use { input ->
                    out.outputStream().use { output -> input.copyTo(output) }
                }
            } catch (e: Exception) {
                Log.e("NativeInstall", "Failed copy $entryPath", e)
            }
        } else {
            copyAssetsDir(context, entryPath, File(destDir, entry))
        }
    }
}

private const val PROOT_OPTIONS_DIR = "proot_options"

data class ProotOptions(
    val username: String = "root",
    val hostname: String = "localhost",
    val sharedHome: Boolean = true,      
    val sharedTmp: Boolean = true,        // always forced
    val kernelRelease: String = "",
    val isolated: Boolean = false,
    val minimal: Boolean = true,
    val noSysvipc: Boolean = false,
    val noLink2symlink: Boolean = false,
    val changeId: String = "",
    val cwd: String = "",
    val binds: List<String> = emptyList(),
    val envs: List<String> = emptyList()
)

fun saveProotOptions(context: Context, containerId: Int, opts: ProotOptions) {
    try {
        val dir = File(context.filesDir, PROOT_OPTIONS_DIR).apply { mkdirs() }
        val file = File(dir, "container_$containerId.json")
        fun esc(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"")
        val binds = opts.binds.joinToString(",") { "\"${esc(it)}\"" }
        val envs  = opts.envs.joinToString(",")  { "\"${esc(it)}\"" }
        val json = """
            {
              "username": "${esc(opts.username)}",
              "hostname": "${esc(opts.hostname)}",
              "shared_home": ${opts.sharedHome},
              "shared_tmp": true,
              "kernel_release": "${esc(opts.kernelRelease)}",
              "isolated": ${opts.isolated},
              "minimal": ${opts.minimal},
              "no_sysvipc": ${opts.noSysvipc},
              "no_link2symlink": ${opts.noLink2symlink},
              "change_id": "${esc(opts.changeId)}",
              "cwd": "${esc(opts.cwd)}",
              "binds": [$binds],
              "envs":  [$envs]
            }
        """.trimIndent()
        file.writeText(json)
        file.setReadable(true, false)
        Log.i("NativeInstall", "Saved proot options c$containerId → ${file.absolutePath}")
    } catch (e: Exception) {
        Log.e("NativeInstall", "saveProotOptions failed", e)
    }
}

fun loadProotOptions(context: Context, containerId: Int): ProotOptions {
    val file = File(context.filesDir, "$PROOT_OPTIONS_DIR/container_$containerId.json")
    if (!file.exists()) return ProotOptions()
    return try {
        val t = file.readText()
        fun f(k: String): String? =
            Regex("\"$k\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").find(t)?.groupValues?.get(1)
                ?.replace("\\\"", "\"")?.replace("\\\\", "\\")
        fun b(k: String, default: Boolean = false): Boolean =
            Regex("\"$k\"\\s*:\\s*(true|false)").find(t)?.groupValues?.get(1) == "true"
        fun arr(k: String): List<String> {
            val m = Regex("\"$k\"\\s*:\\s*\\[([^\\]]*)\\]").find(t) ?: return emptyList()
            return Regex("\"((?:[^\"\\\\]|\\\\.)*)\"").findAll(m.groupValues[1])
                .map { it.groupValues[1].replace("\\\"", "\"").replace("\\\\", "\\") }
                .toList()
        }
        ProotOptions(
            username = f("username") ?: "root",
            hostname = f("hostname") ?: "localhost",
            sharedHome = b("shared_home", true),
            sharedTmp = true,
            kernelRelease = f("kernel_release") ?: "",
            isolated = b("isolated"),
            minimal = b("minimal", true),  
            noSysvipc = b("no_sysvipc"),
            noLink2symlink = b("no_link2symlink"),
            changeId = f("change_id") ?: "",
            cwd = f("cwd") ?: "",
            binds = arr("binds"),
            envs = arr("envs")
        )
    } catch (e: Exception) {
        Log.e("NativeInstall", "loadProotOptions failed", e)
        ProotOptions()
    }
}

    fun saveContainerDistro(context: Context, containerId: Int, distroId: String) {
        context.getSharedPreferences("xodos2_containers", Context.MODE_PRIVATE)
            .edit()
            .putString("$PREF_CONTAINER_DISTRO$containerId", distroId)
            .apply()
    }

    fun getContainerDistro(context: Context, containerId: Int): String? {
        return context.getSharedPreferences("xodos2_containers", Context.MODE_PRIVATE)
            .getString("$PREF_CONTAINER_DISTRO$containerId", null)
    }

    fun getContainerDisplayName(context: Context, containerId: Int): String {
        val distro = getContainerDistro(context, containerId)
        return if (distro != null) {
            distro.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString() }
        } else {
            "Container $containerId"
        }
    }

    fun detectDistroFromRootfs(context: Context, containerId: Int): String? {
    val rootfs = containerPath(context, containerId)

    // Termux detection: look for the Termux installation directory
    if (File(rootfs, "data/data/com.termux/files/usr").isDirectory) return "termux"

    // ... existing checks follow ...
    val etcRelease = File(rootfs, "etc/os-release")
    if (etcRelease.exists() && etcRelease.isFile) {
        return parseOsRelease(etcRelease.readText())
    }

    val usrLibRelease = File(rootfs, "usr/lib/os-release")
    if (usrLibRelease.exists() && usrLibRelease.isFile) {
        return parseOsRelease(usrLibRelease.readText())
    }

    if (File(rootfs, "etc/debian_version").exists()) return "debian"
    if (File(rootfs, "etc/arch-release").exists())  return "archlinux"
    if (File(rootfs, "etc/alpine-release").exists()) return "alpine"
    if (File(rootfs, "etc/void-release").exists())   return "void"
    if (File(rootfs, "etc/fedora-release").exists()) return "fedora"
    if (File(rootfs, "nix/store").isDirectory) return "nixos"
    if (File(rootfs, "gnu/store").isDirectory) return "guix"
    return null
}

    private fun parseOsRelease(content: String): String? {
        val id = content.lines()
            .firstOrNull { it.startsWith("ID=") }
            ?.substringAfter("ID=")
            ?.replace("\"", "")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

        return when (id) {
            "archarm" -> "archlinux"
            else -> id
        }
    }

    suspend fun backupContainerToUri(
        context: Context,
        containerId: Int,
        destUri: Uri,
        onProgress: (pct: Int, msg: String) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        val sourceDir = containerPath(context, containerId)
        if (!sourceDir.isDirectory) {
            Log.w("NativeInstall", "backup: container $containerId is not a directory")
            return@withContext false
        }

        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        val prootExe = File(nativeLibDir, "libproot.so")
        val prootLoader = File(nativeLibDir, "libproot_loader.so")

        if (!prootExe.exists() || !prootLoader.exists()) {
            Log.e("NativeInstall", "proot binary or loader not found in $nativeLibDir")
            return@withContext false
        }

        val prootEnv = mutableMapOf<String, String>()
        prootEnv["PROOT_LOADER"] = prootLoader.absolutePath
        prootEnv["PROOT_TMP_DIR"] = context.cacheDir.absolutePath
        prootEnv["HOME"] = "/root"
        prootEnv["PATH"]  = "/data/data/app.xodos2/files/usr/bin:/system/bin:/sbin:/bin"
        prootEnv["LD_LIBRARY_PATH"] = "/data/data/app.xodos2/files/usr/lib:/system/lib64/:/lib"
        prootEnv["TMPDIR"] = "/tmp"

        val tarCmd = "busybox tar " +
            "--exclude='${sourceDir.name}/system' " +
            "--exclude='${sourceDir.name}/apex' " +
            "--exclude='${sourceDir.name}/data' " +
            "--exclude='${sourceDir.name}/sdcard' " +
            "--exclude='${sourceDir.name}/storage' " +
            "-Jcp -C ${sourceDir.parent} ${sourceDir.name}"
            
        val cmd = mutableListOf(
            prootExe.absolutePath,
            "--change-id=0:0",
            "--pwd=/",
            "--link2symlink",
            "--kill-on-exit",
            "--sysvipc",
            "--bind=/system",
            "--bind=/apex",
            "--bind=/data",
            "--bind=/sdcard",
            "sh", "-c",
            tarCmd
        )

        try {
            onProgress(0, "Starting backup...")

            val pb = ProcessBuilder(cmd)
                .directory(context.cacheDir)
                .apply { environment().putAll(prootEnv) }

            val process = pb.start()

            val errorText = StringBuilder()
            val errorThread = thread {
                process.errorStream.bufferedReader().use { errorText.append(it.readText()) }
            }

            context.contentResolver.openOutputStream(destUri)?.use { outputStream ->
                process.inputStream.use { inputStream ->
                    val buffer = ByteArray(64 * 1024)
                    var bytesRead: Int
                    var totalBytesWritten = 0L
                    
                    val startTime = System.currentTimeMillis()
                    val estimatedDurationMs = 5 * 60 * 1000L
                    var lastReportTime = startTime

                    while (inputStream.read(buffer).also { bytesRead = it } != -1) {
                        outputStream.write(buffer, 0, bytesRead)
                        totalBytesWritten += bytesRead

                        val now = System.currentTimeMillis()
                        if (now - lastReportTime > 200) {
                            val elapsedMs = now - startTime
                            val timeProgress = ((elapsedMs.toDouble() / estimatedDurationMs) * 100).toInt()
                            val safePct = timeProgress.coerceIn(1, 95)
                            val mbWritten = totalBytesWritten / (1024 * 1024)
                            
                            onProgress(safePct, "Compressing: $mbWritten MB written")
                            lastReportTime = now
                        }
                    }
                }
            } ?: throw Exception("Failed to open backup destination stream")

            val exitCode = process.waitFor()
            errorThread.join()

            if (exitCode != 0) {
                Log.e("NativeInstall", "tar failed with exit $exitCode: $errorText")
                onProgress(-1, "Backup failed")
                return@withContext false
            }

            onProgress(100, "Backup saved")
            true
        } catch (e: Exception) {
            Log.e("NativeInstall", "Backup failed", e)
            onProgress(-1, "Backup failed: ${e.message}")
            false
        }
    }

suspend fun cleanCacheTarballs(context: Context): Boolean =
    withContext(Dispatchers.IO) {
        var allOk = true

        // 1. Clear everything inside the cache directory
        val cacheDir = context.cacheDir
        val cacheEntries = cacheDir.listFiles()
        if (cacheEntries == null) {
            Log.e("NativeInstall", "Cache directory cannot be listed")
            allOk = false
        } else {
            for (entry in cacheEntries) {
                try {
                    if (!entry.deleteRecursively()) {
                        allOk = false
                        Log.e("NativeInstall", "Failed to delete cache entry ${entry.name}")
                    }
                } catch (e: Exception) {
                    allOk = false
                    Log.e("NativeInstall", "Failed to delete cache entry ${entry.name}: ${e.message}")
                }
            }
        }

        // 2. Delete the drivers folder (and all its contents)
        val driversDir = File(context.filesDir, "drivers")
        if (driversDir.exists()) {
            try {
                if (!driversDir.deleteRecursively()) {
                    allOk = false
                    Log.e("NativeInstall", "Failed to delete drivers folder")
                }
            } catch (e: Exception) {
                allOk = false
                Log.e("NativeInstall", "Failed to delete drivers folder: ${e.message}")
            }
        }

        if (allOk) Log.i("NativeInstall", "Cache and drivers cleared completely")
        else Log.e("NativeInstall", "Some entries could not be deleted")
        allOk
    }

    // ---------- installation ----------
    suspend fun installDistroToContainer(
        context: Context,
        distro: DistroDescriptor,
        containerId: Int,
        onProgress: (pct: Int, msg: String) -> Unit,
        onConfirmOverwrite: suspend () -> Boolean
    ): Boolean = withContext(Dispatchers.IO) {
        val occupied = containerIsOccupied(context, containerId)
        if (occupied) {
            val confirmed = onConfirmOverwrite()
            if (!confirmed) return@withContext false
            deleteContainerContents(context, containerId)
        }

        val extractPath = containerPath(context, containerId)
        extractPath.mkdirs()
        val ok = NativeBridge.installToContainer(
            containerId = containerId,
            url = distro.downloadUrl,
            tarballName = distro.archiveName,
            callback = object : ProgressCallback {
                override fun onProgress(pct: Int, msg: String) = onProgress(pct, msg)
            }
        )
        if (ok) {
            configureDns(context, containerId)      
            copyAssetFolderToContainer(context, containerId, "usr/bin")
            writeXodosVerFile(context)
            writeXodosEnvScript(context) 
            val detected = detectDistroFromRootfs(context, containerId) ?: distro.distroType
            writeContainerEnvironment(context, containerId, detected)
            applyProotBypasses(context, containerId, detected)
            saveContainerDistro(context, containerId, detected)
            applyArchPacmanFixes(context, containerId, detected)
            applyNixOsFixes(context, containerId, detected)    
            writeNativeWrapper(context)
               
        }
        ok
    }

    suspend fun extractRootfsFromUriToContainer(
        context: Context,
        uri: Uri,
        containerId: Int,
        onProgress: (pct: Int, msg: String) -> Unit,
        onConfirmOverwrite: suspend () -> Boolean
    ): Boolean = withContext(Dispatchers.IO) {
        if (containerIsOccupied(context, containerId)) {
            if (!onConfirmOverwrite()) return@withContext false
            deleteContainerContents(context, containerId)
        }

        var fileName = ""
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (idx != -1) fileName = cursor.getString(idx)
            }
        }
        val ext = if (fileName.lowercase().endsWith(".gz")) ".tar.gz" else ".tar.xz"
        val tempName = "container${containerId}_local$ext"
        val destFile = File(context.cacheDir, tempName)

        context.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(destFile).use { output ->
                input.copyTo(output)
            }
        }

        onProgress(55, "Extracting...")
        val ok = NativeBridge.installToContainer(
            containerId = containerId,
            url = "",
            tarballName = tempName,
            callback = object : ProgressCallback {
                override fun onProgress(pct: Int, msg: String) = onProgress(55 + (pct / 2), msg)
            }
        )

        if (ok) {
            configureDns(context, containerId)
            copyAssetFolderToContainer(context, containerId, "usr/bin")
            writeXodosVerFile(context)
            writeXodosEnvScript(context) 
            val detected = detectDistroFromRootfs(context, containerId) ?: "linux"
            writeContainerEnvironment(context, containerId, detected)
            applyProotBypasses(context, containerId, detected)
            saveContainerDistro(context, containerId, detected)
            applyArchPacmanFixes(context, containerId, detected)
            applyNixOsFixes(context, containerId, detected)    
            writeNativeWrapper(context)
               
        }
        ok
    }

    // ---------- init + symlink setup ----------
    data class InitResult(
        val ok: Boolean,
        val hasArchRootfs: Boolean,
        val hasDebianRootfs: Boolean,
        val hasWineRootfs: Boolean,
        val desktopModes: GraphicsModeController.Modes,
    )

suspend fun initNativeAndSyncAssets(
    context: Context,
    prefs: SharedPreferences,
    allowedVulkan: List<String>,
    allowedOpenGL: List<String>,
    onBootstrapProgress: (suspend (Int, String) -> Unit)? = null,
): InitResult {
    migrateRendererPrefsIfNeeded(prefs)
    val desktopModes = GraphicsModeController.loadFromPrefs(
        prefs = prefs,
        allowedVulkan = allowedVulkan,
        allowedOpenGL = allowedOpenGL,
    )
    val ok = withContext(Dispatchers.IO) {
        if (!NativeBridge.init(
                context.filesDir.absolutePath,
                context.cacheDir.absolutePath,
                context.applicationInfo.nativeLibraryDir,
                Environment.getExternalStorageDirectory()?.absolutePath
            )
        ) return@withContext false

val pkgFile = File(context.filesDir, "usr/bin/pkg")

//   because nativeLibraryDir changed) or missing.
if (symlinksNeedRefresh(context)) {
    Log.i("NativeInstall", "Refreshing helper symlinks → ${context.applicationInfo.nativeLibraryDir}")
    setupNativeEnvironment(context)
}

if (!pkgFile.exists()) {
    // 1. Create the helper symlinks needed to unpack bootstrap.tar.xz
    setupNativeEnvironment(context)

    // 2. Extract bootstrap
    if (onBootstrapProgress == null) {
        Log.e("NativeInstall", "Bootstrap missing but no progress callback supplied")
        return@withContext false
    }
    val bootOk = extractBootstrapFromAssets(context, onBootstrapProgress)
    if (!bootOk) return@withContext false

    // 3. One more pass — recreate symlinks/libs on top of the freshly
    //    extracted bootstrap so usr/bin has the default helper binaries.
    setupNativeEnvironment(context)
}

refreshNativeBinariesAndAssets(context)

        NativeBridge.stopVirglHost()
        PulseAssets.syncFromAssetsIfNeeded(context)
        VirglAssets.syncFromAssetsIfNeeded(context)
        true
    }
    prefs.edit().remove("display_startup_script").apply()
    if (!ok) {
        return InitResult(
            ok = false,
            hasArchRootfs = false, hasDebianRootfs = false, hasWineRootfs = false,
            desktopModes = desktopModes,
        )
    }
    return InitResult(
        ok = true,
        hasArchRootfs = NativeBridge.hasArchRootfs(),
        hasDebianRootfs = NativeBridge.hasDebianRootfs(),
        hasWineRootfs = NativeBridge.hasWineRootfs(),
        desktopModes = desktopModes,
    )
}
    
    private const val NUM_CONTAINERS = 3      // 3 containers

/**
 * Runs on every app launch.
 * - Rewrites `$filesDir/usr/bin/nt` unconditionally, so any edit to
 *   NATIVE_WRAPPER_SCRIPT takes effect without reinstalling a distro.
 * - Re-pushes the APK's assets/<dir> into every container that has a rootfs,
 *   so bundled helper scripts are refreshed on launch too.
 */
private fun refreshNativeBinariesAndAssets(context: Context) {
    // 1. Native wrapper – always rewrite.
    writeNativeWrapper(context)
     writeXodosVerFile(context)
    writeXodosEnvScript(context) 
    writeNativeEnvironmentHook(context)
    writeNativeAptRepos(context)  
    writeNativeXrunShim(context)
    cleanNativeBashrc(context)   

    // 2. Refresh assets + env into every container that already has a rootfs.
    val assetDirsToRefresh = listOf("usr/bin")
    for (containerId in 1..NUM_CONTAINERS) {
        if (!containerIsOccupied(context, containerId)) continue

        // Prefer the persisted distro id; fall back to detection then to "linux".
        val detected = getContainerDistro(context, containerId)
            ?: detectDistroFromRootfs(context, containerId)
            ?: "linux"

        for (assetDir in assetDirsToRefresh) {
            copyAssetFolderToContainer(context, containerId, assetDir)
        }

        writeContainerEnvironment(context, containerId, detected)
        saveContainerDistro(context, containerId, detected)
    }

    Log.i("NativeInstall", "Refreshed native wrapper + container assets")
}

/**
 * True if any helper symlink is missing or dangling.
 * File.exists() follows symlinks, so a link pointing at a stale
 * nativeLibraryDir (old APK hash) returns false → we refresh.
 */
private fun symlinksNeedRefresh(context: Context): Boolean {
    val usrBin = File(context.filesDir, "usr/bin")
    return listOf("busybox", "tar", "xz", "pv", "proot", "gzip", "xodos-host")
        .any { !File(usrBin, it).exists() }
}



    private fun setupNativeEnvironment(context: Context) {
        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        val usrBin = File(context.filesDir, "usr/bin").apply { mkdirs() }
        val usrLib = File(context.filesDir, "usr/lib").apply { mkdirs() }

        val libFiles = mapOf(
            "libbusybox.so" to context.getString(R.string.appscreen_libbusybox_so_1_37_0),
            "liblzma.so" to context.getString(R.string.appscreen_liblzma_so_5),
            "libproot_loader.so" to "libproot_loader.so",
             "libtalloc.so" to context.getString(R.string.appscreen_libtalloc_so_2),
             "libandroid-shmem.so" to "libandroid-shmem.so",
               "libpcre2-8.so" to "libpcre2-8.so",
                 "libandroid-support.so" to "libandroid-support.so",
                   "libiconv.so" to "libiconv.so",
                     "libandroid-selinux.so" to "libandroid-selinux.so",
                       "libandroid-glob.so" to "libandroid-glob.so",
                       "libacl.so" to "libacl.so"
                     //    "libpcre2-8.so" to "libpcre2-8.so",
                       //    "libandroid-glob.so.so" to "libandroid-glob.so.so",
                          //   "libpcre2-8.so" to "libpcre2-8.so"
                 
        )
        for ((src, dst) in libFiles) {
            val srcFile = File(nativeLibDir, src)
            val dstFile = File(usrLib, dst)
            if (srcFile.exists() && !dstFile.exists()) {
                try {
                    srcFile.inputStream().use { input ->
                        dstFile.outputStream().use { output -> input.copyTo(output) }
                    }
                } catch (e: Exception) {
                    Log.e("NativeInstall", "Failed to copy $src -> $dst", e)
                }
            }
        }

        val symlinks = mapOf(
            "libexec_busybox.so" to "busybox",
            "libexec_tar.so"    to "tar",
            "libproot.so"       to "proot",
            "libxz.so"          to "xz",
            "libpv.so"          to "pv",
            "libgzip.so"        to "gzip",
            "libxodosh.so"          to context.getString(R.string.appscreen_xodos_host)
        )
        for ((target, linkName) in symlinks) {
            val targetPath = "$nativeLibDir/$target"
            val linkPath = File(usrBin, linkName).absolutePath
            try {
                val pb = ProcessBuilder(
                    "/system/bin/sh", "-c",
                    "ln -sf $targetPath $linkPath && chmod +x $targetPath"
                ).redirectErrorStream(true)
                val p = pb.start()
                p.waitFor()
            } catch (e: Exception) {
                Log.e("NativeInstall", "Failed to create symlink $linkName", e)
            }
        }
    }

    // ---------- private utilities ----------
    private fun guessDistroType(name: String): String {
        val n = name.lowercase()
        return when {
            "archlinux" in n -> "archlinux"
            "debian" in n -> "debian"
            "ubuntu" in n -> "ubuntu"
            "fedora" in n -> "fedora"
            "alpine" in n -> "alpine"
            "opensuse" in n -> "opensuse"
            "kali" in n -> "kali"
            "manjaro" in n -> "manjaro"
            "deepin" in n -> "deepin"
            "alma" in n -> "almalinux"
            "artix" in n -> "artix"
            "rocky" in n -> "rocky"
            "void" in n -> "voidx"
            "trisquel" in n -> "trisquel"
            "nixos" in n -> "nixos"
            else -> "linux"
        }
    }

    private fun extractVersion(name: String): String =
        Pattern.compile("v(\\d+(\\.\\d+)*)").matcher(name).let {
            if (it.find()) it.group() else "0.0"
        }

    private fun compareVersions(a: String, b: String): Int {
        val partsA = a.removePrefix("v").split('.').map { it.toIntOrNull() ?: 0 }
        val partsB = b.removePrefix("v").split('.').map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(partsA.size, partsB.size)
        for (i in 0 until maxLen) {
            val numA = partsA.getOrElse(i) { 0 }
            val numB = partsB.getOrElse(i) { 0 }
            if (numA != numB) return numA.compareTo(numB)
        }
        return 0
    }

/**
 * Copies an asset file from the APK into the container's root directory.
 */
/**
 * Recursively copies a folder from APK assets into the container rootfs.
 * - Creates nested directories as needed
 * - Overwrites existing files (merge, not replace-all)
 * - Preserves executable bit on files under bin/, sbin/, usr/bin/, usr/sbin/
 *
 * @param assetDir  path inside assets/, e.g. "usr/bin/xrun"
 * @param destDir   destination folder inside the rootfs; defaults to assetDir
 */
private fun copyAssetFolderToContainer(
    context: Context,
    containerId: Int,
    assetDir: String,
    destDir: String = assetDir
) {
    val rootfs = containerPath(context, containerId)
    if (!rootfs.isDirectory) {
        Log.w("NativeInstall", "copyAssetFolder: container $containerId missing")
        return
    }

    val destRoot = File(rootfs, destDir).apply { mkdirs() }
    var copiedCount = 0

    fun copyOne(assetPath: String, outFile: File) {
        try {
            context.assets.open(assetPath).use { input ->
                FileOutputStream(outFile).use { output ->
                    input.copyTo(output, 128 * 1024)
                }
            }
            val parentName = outFile.parentFile?.name.orEmpty()
            val grandName  = outFile.parentFile?.parentFile?.name.orEmpty()
            if (parentName == "bin" || parentName == "sbin" ||
                grandName  == "bin" || grandName  == "sbin") {
                outFile.setExecutable(true, false)
            }
            copiedCount++
        } catch (e: Exception) {
            Log.e("NativeInstall", "Failed copying asset $assetPath", e)
        }
    }

    fun walk(assetPath: String, outDir: File) {
        val children: Array<String> = try {
            context.assets.list(assetPath) ?: emptyArray<String>()
        } catch (e: Exception) {
            Log.e("NativeInstall", "assets.list failed for $assetPath", e)
            return
        }

        if (children.isEmpty()) {
            val outFile = File(outDir, assetPath.substringAfterLast('/'))
            copyOne(assetPath, outFile)
        } else {
            val subDir = File(outDir, assetPath.substringAfterLast('/')).apply { mkdirs() }
            for (child in children) {
                walk("$assetPath/$child", subDir)
            }
        }
    }

    val top: Array<String> = try {
        context.assets.list(assetDir) ?: emptyArray<String>()
    } catch (e: Exception) {
        Log.e("NativeInstall", "assets.list failed for $assetDir", e)
        return
    }

    if (top.isEmpty()) {
        val outFile = File(destRoot, assetDir.substringAfterLast('/'))
        copyOne(assetDir, outFile)
    } else {
        for (child in top) {
            walk("$assetDir/$child", destRoot)
        }
    }

    Log.i("NativeInstall", "Copied $copiedCount asset(s) from $assetDir to $destRoot")
}

private fun applyNixOsFixes(context: Context, containerId: Int, distroType: String) {
    Log.d("NativeInstall", "applyNixOsFixes called: container=$containerId, distro=$distroType")

    if (!distroType.lowercase().contains("nix")) {
        Log.d("NativeInstall", "Not a NixOS distro, skipping")
        return
    }

    val rootfs = containerPath(context, containerId)
    val homeDir = File(rootfs, "root")
    if (!homeDir.exists()) homeDir.mkdirs()

    val bashrc = File(homeDir, ".bashrc")
    val bashProfile = File(homeDir, ".bash_profile")

    val bashrcContent = "echo ' Welcome to NixOS '\n" +
            "# Override nix-channel to make --update safe\n" +
            "nix-channel() {\n" +
            "export NATIVE_LIB=/data/data/app.xodos2/files/usr\n" +
            "    if [ \"\$1\" = \"--update\" ]; then\n" +
            "        # Use the second argument as channel name, default to nixos-unstable\n" +
            "        CHANNEL=\"\${2:-nixos-24.11}\"\n" +
            "        TARBALL_URL=\"https://channels.nixos.org/\$CHANNEL/nixexprs.tar.xz\"\n" +
            "        TARGET_DIR=\"\$HOME/.nix-defexpr/channels/nixpkgs\"\n" +
            "        TMP_DIR=\$(mktemp -d)\n" +
            "\n" +
            "        echo \"🔄 Updating \$CHANNEL channel safely...\"\n" +
            "        curl -L \"\$TARBALL_URL\" -o \"\$TMP_DIR/nixpkgs.tar.xz\" || {\n" +
            "            echo \"Download failed\"; rm -rf \"\$TMP_DIR\"; return 1\n" +
            "        }\n" +
            "       PATH=\"\$NATIVE_LIB/bin:\$PATH\" LD_LIBRARY_PATH=\"\$NATIVE_LIB/lib:\$LD_LIBRARY_PATH\" tar -xJf \"\$TMP_DIR/nixpkgs.tar.xz\" -C \"\$TMP_DIR\" || {\n" +
            "            echo \"Extraction failed\"; rm -rf \"\$TMP_DIR\"; return 1\n" +
            "        }\n" +
            "        EXTRACTED=\$(find \"\$TMP_DIR\" -maxdepth 1 -type d -name \"nixos-*\" | head -n1)\n" +
            "        if [ -z \"\$EXTRACTED\" ]; then\n" +
            "            echo \"Error: extracted folder not found\"; rm -rf \"\$TMP_DIR\"; return 1\n" +
            "        fi\n" +
            "        rm -rf \"\$TARGET_DIR\"\n" +
            "        mv \"\$EXTRACTED\" \"\$TARGET_DIR\"\n" +
            "        rm -rf \"\$TMP_DIR\"\n" +
            "        echo \"✅ Channel updated to \$CHANNEL\"\n" +
            "        echo \"💡 Ensure NIX_PATH is set: export NIX_PATH=nixpkgs=~/.nix-defexpr/channels/nixpkgs\"\n" +
            "    else\n" +
            "        # Forward all other arguments to the real nix-channel\n" +
            "        command nix-channel \"\$@\"\n" +
            "    fi\n" +
            "}\n" +
            "\n" +
            "# XoDos-ark environment\n" +
            "unset GALLIUM_DRIVER MESA_DRIVER_PATH MESA_LOADER_DRIVER_OVERRIDE TU_DEBUG VK_ICD_FILENAMES MESA_VK_WSI_PRESENT_MODE MESA_LOADER_DRIVER_OVERRIDE VKD3D_FEATURE_LEVEL VK_DRIVER_FILES VN_DEBUG || true\n" +
            "export WAYLAND_DISPLAY=wayland-xodos2\n" +
            "if [ -f /.x11 ]; then\n" +
            " export DISPLAY=:0\n" +
            " unset WAYLAND_DISPLAY\n" +
            "fi\n" +
            "export PULSE_SERVER=127.0.0.1\n" +
            "export MOZ_FAKE_NO_SANDBOX=1\n" +
            "export DISTRO=nixos\n" +
            "source /etc/environment\n"

    val bashProfileContent = "if [ -f ~/.bashrc ]; then\n" +
            "    . ~/.bashrc\n" +
            "fi\n"

    try {
        bashrc.writeText(bashrcContent)
        bashrc.setReadable(true, false)
        bashrc.setWritable(true, false)
        bashrc.setExecutable(false)

        bashProfile.writeText(bashProfileContent)
        bashProfile.setReadable(true, false)
        bashProfile.setWritable(true, false)
        bashProfile.setExecutable(false)

        Log.i("NativeInstall", "Wrote NixOS .bashrc and .bash_profile for container $containerId")
    } catch (e: Exception) {
        Log.e("NativeInstall", "Failed to write NixOS shell config", e)
    }
}

private fun applyArchPacmanFixes(context: Context, containerId: Int, distroType: String) {
    Log.d("NativeInstall", "applyArchPacmanFixes called: container=$containerId, distro=$distroType")

    if (!distroType.lowercase().contains("arch")) {
        Log.d("NativeInstall", "Not an Arch distro, skipping")
        return
    }

    val rootfs = containerPath(context, containerId)
    val nativeLibDir = context.applicationInfo.nativeLibraryDir
    val prootBinary = File(nativeLibDir, "libproot.so")
    if (!prootBinary.exists()) {
        Log.e("NativeInstall", "proot binary not found at ${prootBinary.absolutePath}")
        return
    }

    // 1. Write known-good pacman.conf (only DisableSandbox) with correct permissions
    try {
        val pacmanConf = File(rootfs, "etc/pacman.conf")
        pacmanConf.parentFile?.mkdirs()
        pacmanConf.writeText(ARCH_PACMAN_CONF)
        pacmanConf.setReadable(true, false)   // owner readable
        pacmanConf.setWritable(true, false)  // owner writable
        pacmanConf.setExecutable(false)      // not executable
        Log.i("NativeInstall", "Wrote pacman.conf with permissions for container $containerId")
    } catch (e: Exception) {
        Log.e("NativeInstall", "Failed to write pacman.conf", e)
        return
    }

    // 2. Create one-time startup script for keyring initialization (chmod 755)
    val profileDir = File(rootfs, "etc/profile.d")
    if (!profileDir.exists()) profileDir.mkdirs()
    val startupScript = File(profileDir, "zz-fix-pacman.sh")
    try {
        startupScript.writeText("""
            #!/bin/sh
            # One-time pacman keyring initializer for XoDos-Ark
         

            echo "Initializing pacman keyring (one-time)..."
            pacman-key --init
            pacman-key --populate archlinuxarm 2>/dev/null || pacman-key --populate archlinux

            mv /etc/profile.d/zz-fix-pacman.sh /etc/profile.d/zz-fix-pacman.sh.disabled
        """.trimIndent())

        // Set permissions: -rwxr-xr-x (755)
        startupScript.setReadable(true, false)   // owner read
        startupScript.setWritable(true, false)  // owner write
        startupScript.setExecutable(true, false) // owner execute
        startupScript.setReadable(true, true)    // group read
        startupScript.setExecutable(true, true)  // group execute
        startupScript.setReadable(true, true)    // others read
        startupScript.setExecutable(true, true)  // others execute

        Log.i("NativeInstall", "Wrote startup script with 755 permissions for container $containerId")
    } catch (e: Exception) {
        Log.e("NativeInstall", "Failed to write startup script", e)
        return
    }

    // 3. Run the script immediately via PRoot so keyring is ready now
    File(rootfs, "tmp").mkdirs()
    val fixScript = """
        sh /etc/profile.d/zz-fix-pacman.sh
    """.trimIndent()

    val cmd = listOf(
        prootBinary.absolutePath,
        "--change-id=0:0",
        "--link2symlink",
        "--kill-on-exit",
        "--sysvipc",
        "--rootfs=${rootfs.absolutePath}",
        "--bind=/dev",
        "--bind=/proc",
        "--bind=/sys",
        "--bind=/dev/urandom:/dev/random",
        "--bind=${rootfs.absolutePath}/tmp:/tmp",
        "--cwd=/root",
        "/bin/sh", "-c", fixScript
    )

    try {
        val process = ProcessBuilder(cmd)
            .directory(context.cacheDir)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        val exitCode = process.waitFor()
        if (exitCode != 0) {
            Log.w("NativeInstall", "Pacman keyring init exit $exitCode: $output")
        } else {
            Log.i("NativeInstall", "Pacman keyring initialized successfully for container $containerId")
        }
    } catch (e: Exception) {
        Log.e("NativeInstall", "Failed to run pacman fix", e)
    }
}


    private fun migrateRendererPrefsIfNeeded(prefs: SharedPreferences) {
        val rawLegacy = prefs.getString("desktop_renderer_mode", "") ?: ""
        val (migrated, shouldRemoveLegacy) = AppPrefs.migrateLegacyRendererMode(rawLegacy)
        if (migrated != null) {
            prefs.edit()
                .remove("desktop_renderer_mode")
                .putString("desktop_vulkan_mode", migrated.first)
                .putString("desktop_opengl_mode", migrated.second)
                .apply()
        } else if (shouldRemoveLegacy) {
            prefs.edit().remove("desktop_renderer_mode").apply()
        }
    }
        private fun applyProotBypasses(context: Context, containerId: Int, distroType: String) {
        // These bypasses are specific to Debian-based package managers (apt/dpkg)
        val debianBased = listOf("kali", "debian", "ubuntu", "deepin")
        if (distroType !in debianBased) return

        val rootfs = containerPath(context, containerId)

        try {
            // 1. Fake ischroot to always return 0 (true)
            val usrBin = File(rootfs, "usr/bin")
            usrBin.mkdirs()
            val ischroot = File(usrBin, "ischroot")
            if (ischroot.exists()) ischroot.delete() // Remove the real one if it exists
            
            // Writing a tiny bash script is safer than Os.symlink for PRoot translation
            ischroot.writeText("#!/bin/sh\nexit 0\n")
            ischroot.setExecutable(true, false) // Make it executable for everyone

            // 2. Policy-rc.d shield to block systemd services from starting during apt installs
            val usrSbin = File(rootfs, "usr/sbin")
            usrSbin.mkdirs()
            val policyRc = File(usrSbin, "policy-rc.d")
            
            policyRc.writeText("#!/bin/sh\nexit 101\n")
            policyRc.setExecutable(true, false)

            Log.i("NativeInstall", "Applied PRoot dpkg bypasses for $distroType in container $containerId")
        } catch (e: Exception) {
            Log.e("NativeInstall", "Failed to apply PRoot bypasses", e)
        }
    }
    
    
/**
 * Extracts assets/bootstrap.tar.xz into filesDir/ using the app's own
 * usr/bin/xz | pv | tar pipeline (same as the old picker flow).
 * Returns true on success.
 */

 
suspend fun extractBootstrapFromAssets(
    context: Context,
    onProgress: suspend (Int, String) -> Unit
): Boolean = withContext(Dispatchers.IO) {
    val dataDir    = context.filesDir
    val usrDir     = File(dataDir, "usr")
    val cacheDir   = context.cacheDir
    val tmpArchive = File(cacheDir, "bootstrap_auto.tar.xz")

    try {
        // Read the real archive size from the APK without copying yet.
        val archiveBytes = context.assets.openFd("bootstrap.tar.xz").use { it.length }
        if (archiveBytes <= 0L) throw Exception("Bootstrap archive is empty")

        val archiveMb = archiveBytes / (1024.0 * 1024.0)
        val requiredMb = when {
            archiveMb < 50.0  -> 350L    // small bootstrap-only build
            archiveMb > 700.0 -> 5120L   // full build with Wine + desktop
            else              -> 1024L   // mid-size
        }
        val dataFree = dataDir.usableSpace
        val requiredBytes = requiredMb * 1024L * 1024L
        if (dataFree < requiredBytes) {
            throw Exception(
                "Not enough free storage. Archive: %.1f MB — requires %d MB free, %d MB available.".format(
                    archiveMb,
                    requiredMb,
                    dataFree / (1024L * 1024L)
                )
            )
        }

        // ── Copy phase: 0% → 50% ─────────────────────────────
        onProgress(0, "Copying bootstrap… 0%")
        var copied = 0L
        context.assets.open("bootstrap.tar.xz").use { input ->
            tmpArchive.outputStream().use { output ->
                val buf = ByteArray(256 * 1024)
                var read: Int
                while (input.read(buf).also { read = it } != -1) {
                    output.write(buf, 0, read)
                    copied += read
                    val pct = (copied * 50 / archiveBytes).toInt().coerceIn(0, 50)
                    onProgress(pct, "Copying bootstrap… $pct%")
                }
            }
        }

        // ── Extraction phase: 50% → 100% ─────────────────────
        val xzBinary  = File(usrDir, "bin/xz").absolutePath
        val pvBinary  = File(usrDir, "bin/pv").absolutePath
        val tarBinary = File(usrDir, "bin/tar").absolutePath
        val libDir    = File(usrDir, "lib").absolutePath

        for (p in listOf(xzBinary, pvBinary, tarBinary)) {
            val f = File(p)
            if (!f.exists()) throw Exception("Missing binary: $p")
            f.setExecutable(true, false)
        }

        val env = mapOf(
            "PATH"            to "${File(usrDir, "bin").absolutePath}:/system/bin:/sbin:/bin",
            "LD_LIBRARY_PATH" to "$libDir:/system/lib64:/lib",
            "TMPDIR"          to cacheDir.absolutePath
        )

        // Estimate uncompressed size for pv (falls back to 3× compressed).
        val totalSize = try {
            val out = ProcessBuilder(
                "/system/bin/sh", "-c",
                "$xzBinary --robot --list ${tmpArchive.absolutePath}"
            ).redirectErrorStream(true).start()
                .inputStream.bufferedReader().use { it.readText() }
            out.lineSequence()
                .map { it.split('\t') }
                .firstOrNull { it.firstOrNull() == "stream" }
                ?.let { it.lastOrNull()?.toLongOrNull() }
                ?: (archiveBytes * 3L)
        } catch (_: Exception) {
            archiveBytes * 3L
        }

        val shellCmd = "rm -rf ${dataDir.absolutePath}/usr/share/X11/xkb && " +
                "$xzBinary -dc ${tmpArchive.absolutePath} | " +
                "$pvBinary -n -s $totalSize | " +
                "$tarBinary -xf - -C ${dataDir.absolutePath}"

        val process = ProcessBuilder("/system/bin/sh", "-c", shellCmd)
            .directory(cacheDir)
            .apply { environment().putAll(env) }
            .redirectErrorStream(false)
            .start()

        val stderrLines = ArrayDeque<String>()
        val MAX_LINES = 500
        process.errorStream.bufferedReader().use { reader ->
            var line = reader.readLine()
            while (line != null) {
                if (stderrLines.size >= MAX_LINES) stderrLines.removeFirst()
                stderrLines.add(line)
                line.toIntOrNull()?.let { pct ->
                    if (pct in 0..100) {
                        val mapped = 50 + pct / 2   // 50 → 100
                        onProgress(mapped, "Extracting bootstrap… $pct%")
                    }
                }
                line = reader.readLine()
            }
        }

        val exit = process.waitFor()
        tmpArchive.delete()

        if (exit != 0) throw Exception("tar exited $exit: ${stderrLines.joinToString("\n")}")

        File(usrDir, "bin").listFiles()?.forEach { it.setExecutable(true, false) }
        writeNativeAptRepos(context)

        onProgress(100, "Bootstrap installed")
        true
    } catch (e: Exception) {
        Log.e("Bootstrap", "Auto-install failed", e)
        tmpArchive.delete()
        onProgress(-1, "Bootstrap failed: ${e.message}")
        false
    }
}
    
        
}