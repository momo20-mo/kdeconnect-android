package org.kde.kdeconnect.plugins.clipboard

import android.util.Log
import org.kde.kdeconnect_tp.BuildConfig
import java.io.BufferedReader
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Shizuku user service that only reports that the clipboard changed. The app then reads the
 * clipboard itself through the same path used for image clips: a floating activity gains focus
 * and calls [ClipboardListener.onClipboardChanged].
 */
class ClipboardMonitorUserService @JvmOverloads constructor(
    @Suppress("UNUSED_PARAMETER") context: android.content.Context? = null
) : IClipboardMonitorService.Stub() {

    @Volatile
    private var callback: IClipboardMonitorCallback? = null

    @Volatile
    private var worker: Thread? = null

    @Volatile
    private var process: Process? = null

    private val lock = Any()

    private fun clipboardLogcatFilter(): String {
        return if (android.os.Build.VERSION.SDK_INT > android.os.Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            "E ClipboardService"
        } else {
            "ClipboardService:E"
        }
    }

    private fun clipboardLogcatSince(): String {
        return SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
    }

    override fun start(callback: IClipboardMonitorCallback?) {
        synchronized(lock) {
            this.callback = callback

            val existing = worker
            if (existing != null && existing.isAlive) {
                Log.d(TAG, "start(): worker already alive")
                return
            }

            Log.d(TAG, "start(): launching logcat watcher")
            worker = Thread(
                { runLoop() },
                "kdeconnect-clipboard-monitor"
            ).apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun runLoop() {
        while (!Thread.currentThread().isInterrupted) {
            var localProcess: Process? = null

            try {
                Log.d(
                    TAG,
                    "runLoop(): starting watcher uid=${android.os.Process.myUid()} pid=${android.os.Process.myPid()}"
                )

                localProcess = ProcessBuilder(
                    "logcat",
                    "-T", clipboardLogcatSince(),
                    clipboardLogcatFilter(),
                    "*:S"
                )
                    .redirectErrorStream(true)
                    .start()

                synchronized(lock) {
                    process = localProcess
                }

                BufferedReader(InputStreamReader(localProcess.inputStream)).useLines { lines ->
                    for (line in lines) {
                        if (Thread.currentThread().isInterrupted) break
                        if (!line.contains(BuildConfig.APPLICATION_ID)) continue

                        Log.d(TAG, "Observed clipboard denial line: $line")

                        try {
                            callback?.onClipboardChanged()
                            Log.d(TAG, "Delivered clipboard change trigger to app callback")
                        } catch (t: Throwable) {
                            Log.w(TAG, "Callback delivery failed", t)
                        }
                    }
                }

                try {
                    localProcess.waitFor()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }

                if (!Thread.currentThread().isInterrupted) {
                    try {
                        Thread.sleep(1000)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "runLoop() failure", t)
                if (!Thread.currentThread().isInterrupted) {
                    try {
                        Thread.sleep(1500)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    }
                }
            } finally {
                try {
                    localProcess?.destroy()
                } catch (_: Throwable) {
                }

                synchronized(lock) {
                    if (process === localProcess) {
                        process = null
                    }
                }
            }
        }
    }

    override fun stop() {
        synchronized(lock) {
            try {
                worker?.interrupt()
            } catch (_: Throwable) {
            }

            try {
                process?.destroy()
            } catch (_: Throwable) {
            }

            worker = null
            process = null
            callback = null
            Log.d(TAG, "stop(): stopped")
        }
    }

    override fun destroy() {
        Log.d(TAG, "destroy()")
        stop()
        System.exit(0)
    }

    companion object {
        private const val TAG = "KDEClipboardService"
    }
}
