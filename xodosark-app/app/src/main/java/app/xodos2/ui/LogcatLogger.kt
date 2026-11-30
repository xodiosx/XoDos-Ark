package app.xodos2.ui

import android.content.Context
import android.os.Build
import android.os.Process
import android.util.Log
import java.io.BufferedReader
import java.io.File
import java.io.FileWriter
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Captures logcat output for this app's PID into app.txt.
 *
 * The previous implementation ran `logcat -c` to clear the buffer, then
 * started a fresh `logcat -v time` stream. Anything logged in the window
 * between "buffer cleared" and "new logcat reader is actually attached"
 * was lost forever — which is exactly why the very first
 * "Starting native init and asset sync" line never appeared in the file,
 * while later entries like "Saved proot options c1" did.
 *
 * The fix:
 *   1. Never clear the logcat buffer.
 *   2. Use `logcat -T <timestamp>` with a timestamp a couple of seconds in
 *      the past. logcat replays everything logged from that moment forward,
 *      including lines written while logcat itself was still starting up.
 *   3. Use `--pid=<pid>` to filter at the logcat level (API 24+). This is
 *      more precise than a Kotlin-side `line.contains(pid.toString())` check,
 *      which also matched arbitrary numbers inside timestamps / messages.
 */
object LogcatLogger {
    private const val TAG = "LogcatLogger"

    /** How far back in time to replay logs on start(). */
    private const val LOOKBACK_MS = 2_000L

    private var captureThread: Thread? = null

    @Volatile
    private var running = false

    // NOTE: must be java.lang.Process, not android.os.Process (which is
    // imported above for Process.myPid()).
    private var logcatProcess: java.lang.Process? = null
    private var writer: FileWriter? = null

    fun start(context: Context) {
        if (running) return
        running = true

        val myPid = Process.myPid()

        captureThread = Thread({
            try {
                // Prefer external storage (matches previous behaviour) but fall
                // back to internal if external is unavailable (some emulators).
                val baseDir = context.getExternalFilesDir(null) ?: context.filesDir
                val logDir = File(baseDir, "logs")
                if (!logDir.exists()) logDir.mkdirs()

                val logFile = File(logDir, "app.txt")
                writer = FileWriter(logFile, /* append = */ false)

                // Timestamp slightly in the past. `logcat -T <time>` replays
                // everything logged from that moment forward, so any lines
                // written between now and when logcat finishes starting up
                // are still captured.
                val lookback = Date(System.currentTimeMillis() - LOOKBACK_MS)
                val timestamp = SimpleDateFormat(
                    "yyyy-MM-dd HH:mm:ss.SSS", Locale.US
                ).format(lookback)

                // --pid is available on Android 7.0+ (API 24). On older versions
                // fall back to filtering in Kotlin by the "( pid):" token.
                val usePidFilter = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N

                val cmd = if (usePidFilter) {
                    arrayOf("logcat", "-v", "time", "--pid=$myPid", "-T", timestamp)
                } else {
                    arrayOf("logcat", "-v", "time", "-T", timestamp)
                }

                val proc = Runtime.getRuntime().exec(cmd)
                logcatProcess = proc

                val reader = BufferedReader(InputStreamReader(proc.inputStream))

                // Fallback filter (API < 24 only): logcat formats each line as
                //   MM-DD HH:MM:SS.mmm P/Tag(   pid): message
                // Match the "( pid):" segment, not the raw number (which also
                // appears inside timestamps like ".1238").
                val pidPattern = Regex("""\(\s*$myPid\s*\)\s*:""")

                var line: String?
                while (running) {
                    line = reader.readLine() ?: break
                    val keep = usePidFilter || pidPattern.containsMatchIn(line)
                    if (keep) {
                        writer?.write(line)
                        writer?.write("\n")
                        writer?.flush()
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Logcat capture error", e)
            } finally {
                cleanup()
            }
        }, "LogcatLogger-capture")

        captureThread!!.start()
        Log.d(TAG, "Logcat capture started")
    }

    fun stop() {
        running = false
        cleanup()
    }

    private fun cleanup() {
        try {
            logcatProcess?.destroy()
        } catch (_: Exception) {}
        logcatProcess = null

        try {
            writer?.flush()
            writer?.close()
        } catch (_: Exception) {}
        writer = null

        captureThread?.interrupt()
        captureThread = null
    }
}