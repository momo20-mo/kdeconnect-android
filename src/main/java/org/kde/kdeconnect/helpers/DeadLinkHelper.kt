package org.kde.kdeconnect.helpers

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import org.kde.kdeconnect.BackgroundService
import org.kde.kdeconnect.Device
import org.kde.kdeconnect_tp.R

/**
 * Probes the current link before sending. A stale link is treated as a disconnect:
 * refresh connections and wait briefly for the device to come back online.
 *
 * Must be called from a background thread.
 */
object DeadLinkHelper {
    private const val PROBE_TIMEOUT_MS = 10_000
    private const val RECONNECT_TIMEOUT_MS = 10_000
    private const val POLL_INTERVAL_MS = 300L
    private const val RETRY_PROBE_TIMEOUT_MS = 1_000

    fun ensureOnline(device: Device, context: Context): Boolean {
        if (device.isReachable && device.isLinkAlive(PROBE_TIMEOUT_MS)) {
            return true
        }

        Handler(Looper.getMainLooper()).post {
            Toast.makeText(context, R.string.device_reconnecting, Toast.LENGTH_SHORT).show()
        }
        BackgroundService.ForceRefreshConnections(context)

        val deadline = SystemClock.elapsedRealtime() + RECONNECT_TIMEOUT_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            try {
                Thread.sleep(POLL_INTERVAL_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
            if (device.isReachable && device.isLinkAlive(RETRY_PROBE_TIMEOUT_MS)) {
                return true
            }
        }
        return false
    }
}
