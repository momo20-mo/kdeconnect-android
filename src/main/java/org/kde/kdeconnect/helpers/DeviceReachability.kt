/*
 * SPDX-FileCopyrightText: 2026 KDE Connect contributors
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect.helpers

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import org.kde.kdeconnect.BackgroundService
import org.kde.kdeconnect.Device
import org.kde.kdeconnect.backends.lan.LanLinkProvider
import org.kde.kdeconnect_tp.R
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Background ICMP check of send targets. The check never blocks or gates a send: it only
 * marks an unresponsive device offline after the fact, so the user can retry explicitly.
 */
object DeviceReachability {

    private const val TAG = "DeviceReachability"
    private const val PING_TIMEOUT_MS = 2_000
    private const val PING_INTERVAL_MS = 200
    private const val PING_ATTEMPTS = 3
    private const val RETRY_WAIT_TIMEOUT_MS = 5_000
    private const val RETRY_POLL_INTERVAL_MS = 200

    const val ACTION_RETRY_SEND = "org.kde.kdeconnect.RETRY_SEND"
    const val EXTRA_RETRY_ID = "retryId"
    private const val NOTIFICATION_TAG = "send_retry"

    private class PendingSend(val device: Device, val retryAction: () -> Unit) {
        /** Guards against double-taps while a retry is already waiting for the device. */
        val retrying = AtomicBoolean(false)
    }

    private val pendingSends = ConcurrentHashMap<Int, PendingSend>()
    private val nextRetryId = AtomicInteger(1)

    /**
     * Schedules a check without delaying the caller. Devices with no known LAN address are skipped.
     */
    fun checkIfOffline(device: Device, retryAction: () -> Unit) {
        Log.d(TAG, "checkIfOffline: entered for ${device.deviceId}")
        // A ping only tells us something about an IP connection. If the device is reachable
        // through Bluetooth only, skip the check instead of reporting a false offline state.
        if (!device.hasActiveIpLink()) {
            Log.d(TAG, "checkIfOffline: no active IP link for ${device.deviceId}, skipping ping")
            return
        }
        val address = LanLinkProvider.getDeviceAddress(device.deviceId)
        if (address == null) {
            Log.d(TAG, "checkIfOffline: no LAN address for ${device.deviceId}, skipping ping")
            return
        }
        Log.d(TAG, "checkIfOffline: device=${device.deviceId} address=$address")
        ThreadHelper.runOnNewThread {
            val done = CountDownLatch(PING_ATTEMPTS)
            val anyReachable = AtomicBoolean(false)

            for (attempt in 0 until PING_ATTEMPTS) {
                if (attempt > 0) {
                    try {
                        Thread.sleep(PING_INTERVAL_MS.toLong())
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return@runOnNewThread
                    }
                }
                ThreadHelper.runOnNewThread {
                    try {
                        val host = address.hostAddress
                        if (host == null) {
                            Log.w(TAG, "ping $attempt for ${device.deviceId}: no host address")
                        } else {
                            val ok = pingOnce(host)
                            Log.i(TAG, "ping $attempt for ${device.deviceId} ($host): reachable=$ok")
                            if (ok) {
                                anyReachable.set(true)
                            }
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "ping $attempt for ${device.deviceId} threw", e)
                    } finally {
                        done.countDown()
                    }
                }
            }

            try {
                done.await()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return@runOnNewThread
            }

            Log.i(TAG, "checkIfOffline: finished for ${device.deviceId}, anyReachable=${anyReachable.get()}")
            if (!anyReachable.get()) {
                onOffline(device, retryAction)
            }
        }
    }

    /**
     * Uses the system ping binary: InetAddress.isReachable() falls back to TCP echo on Android,
     * which makes an offline VPN peer look reachable.
     */
    private fun pingOnce(host: String): Boolean {
        val timeoutSeconds = (PING_TIMEOUT_MS / 1000).toString()
        val process = Runtime.getRuntime().exec(
            arrayOf("/system/bin/ping", "-c", "1", "-W", timeoutSeconds, host)
        )
        process.inputStream.use { it.readBytes() }
        process.errorStream.use { it.readBytes() }
        val exitCode = process.waitFor()
        Log.d(TAG, "ping process for $host exited with $exitCode")
        return exitCode == 0
    }

    private fun onOffline(device: Device, retryAction: () -> Unit) {
        val context = device.context
        val retryId = nextRetryId.getAndIncrement()
        pendingSends[retryId] = PendingSend(device, retryAction)
        Log.i(TAG, "onOffline: device=${device.deviceId} retryId=$retryId, disconnecting IP links only")
        device.disconnectIpLinks()
        Log.i(TAG, "onOffline: disconnectIpLinks() returned for ${device.deviceId}, requesting refresh")
        BackgroundService.ForceRefreshConnections(context)
        try {
            showRetryNotification(context, device, retryId)
            Log.i(TAG, "onOffline: retry notification posted for ${device.deviceId}")
        } catch (e: Exception) {
            Log.w(TAG, "onOffline: failed to post retry notification for ${device.deviceId}", e)
        }
    }

    private fun showRetryNotification(context: Context, device: Device, retryId: Int) {
        val retryIntent = Intent(context, RetrySendReceiver::class.java).apply {
            action = ACTION_RETRY_SEND
            putExtra(EXTRA_RETRY_ID, retryId)
        }
        val retryPendingIntent = PendingIntent.getBroadcast(
            context,
            retryId,
            retryIntent,
            PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, NotificationHelper.Channels.FILETRANSFER_ERROR)
            .setContentTitle(device.name)
            .setContentText(context.getString(R.string.send_failed_device_offline))
            .setSmallIcon(R.drawable.ic_notification)
            .addAction(R.drawable.ic_action_refresh_24dp, context.getString(R.string.retry), retryPendingIntent)
            .setAutoCancel(true)
            .build()
        // Use a distinct tag: the foreground service notification also uses small numeric ids.
        NotificationManagerCompat.from(context).notify(NOTIFICATION_TAG, retryId, notification)
    }

    /**
     * Called when the user taps the notification's Retry action. The old notification is
     * dismissed immediately, connections are refreshed, and the device is then polled via
     * [Device.isReachable] for up to [RETRY_WAIT_TIMEOUT_MS]. If it does not come back in
     * time, the same notification is posted again.
     */
    fun retry(retryId: Int) {
        val pending = pendingSends[retryId] ?: return
        if (!pending.retrying.compareAndSet(false, true)) {
            Log.d(TAG, "retry: retryId=$retryId already in progress, ignoring")
            return
        }

        val context = pending.device.context
        NotificationManagerCompat.from(context).cancel(NOTIFICATION_TAG, retryId)
        Log.i(TAG, "retry: retryId=$retryId notification dismissed, refreshing connections")
        BackgroundService.ForceRefreshConnections(context)

        ThreadHelper.runOnNewThread {
            val deadline = SystemClock.elapsedRealtime() + RETRY_WAIT_TIMEOUT_MS
            while (true) {
                if (pending.device.isReachable) {
                    Log.i(TAG, "retry: device=${pending.device.deviceId} is reachable, resending (retryId=$retryId)")
                    pendingSends.remove(retryId)
                    pending.retrying.set(false)
                    try {
                        pending.retryAction()
                    } catch (e: Exception) {
                        Log.w(TAG, "retry: resend failed for ${pending.device.deviceId}", e)
                    }
                    return@runOnNewThread
                }
                if (SystemClock.elapsedRealtime() >= deadline) {
                    Log.i(TAG, "retry: device=${pending.device.deviceId} timed out, reposting notification (retryId=$retryId)")
                    pending.retrying.set(false)
                    showRetryNotification(context, pending.device, retryId)
                    return@runOnNewThread
                }
                try {
                    Thread.sleep(RETRY_POLL_INTERVAL_MS.toLong())
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    pending.retrying.set(false)
                    showRetryNotification(context, pending.device, retryId)
                    return@runOnNewThread
                }
            }
        }
    }
}

class RetrySendReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val retryId = intent.getIntExtra(DeviceReachability.EXTRA_RETRY_ID, -1)
        if (retryId >= 0) {
            DeviceReachability.retry(retryId)
        }
    }
}
