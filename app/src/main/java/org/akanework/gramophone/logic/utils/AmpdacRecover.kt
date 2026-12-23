package org.akanework.gramophone.logic.utils

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import androidx.media3.common.util.Log
import androidx.preference.PreferenceManager
import org.akanework.gramophone.R
import org.akanework.gramophone.logic.utils.exoplayer.AmpdacAudioOutput
import org.akanework.gramophone.ui.MainActivity
import org.nift4.gramophone.hificore.AmpdacNative
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * After a killed process the USB audio driver stays detached. The next start
 * tries to give the DAC back to Android, and asks to reconnect it only if that
 * fails.
 */
object AmpdacRecover {
    private const val TAG = "AmpdacRecover"
    const val PREF_HELD = "ampdac_usb_held"
    private const val CHANNEL = "ampdac_recover"
    private const val NOTIFY_ID = 0xADC1
    private val started = AtomicBoolean(false)
    private val idle = CountDownLatch(1)
    private val main = Handler(Looper.getMainLooper())
    @Volatile
    private var liveActivity: WeakReference<MainActivity>? = null
    @Volatile
    var needsUserReconnect = false
        private set

    fun bindActivity(activity: MainActivity) {
        liveActivity = WeakReference(activity)
        showDialogIfNeeded(activity)
    }

    fun markHeld(context: Context) {
        PreferenceManager.getDefaultSharedPreferences(context)
            .edit()
            .putBoolean(PREF_HELD, true)
            .commit()
    }

    fun markReleased(context: Context) {
        PreferenceManager.getDefaultSharedPreferences(context)
            .edit()
            .putBoolean(PREF_HELD, false)
            .commit()
    }

    fun held(context: Context): Boolean {
        return PreferenceManager.getDefaultSharedPreferences(context)
            .getBoolean(PREF_HELD, false)
    }

    fun schedule(context: Context) {
        val app = context.applicationContext
        if (!started.compareAndSet(false, true)) return
        AmpdacLog.log("recovery scheduled held=${held(app)}")
        watchAttach(app)
        Thread({
            try {
                recover(app)
            } catch (error: Throwable) {
                Log.e(TAG, "DAC recovery failed", error)
                needsUserReconnect = held(app)
                if (needsUserReconnect) notifyUser(app)
            } finally {
                idle.countDown()
            }
        }, "ampdac-recover").start()
    }

    fun awaitReady(timeoutMs: Long = 15_000): Boolean {
        if (!started.get()) return true
        return try {
            idle.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            idle.count == 0L
        }
    }

    private fun recover(context: Context) {
        if (AmpdacAudioOutput.isHoldingUsb()) {
            Log.i(TAG, "skip recovery, player already holds the DAC")
            AmpdacLog.log("skip recovery, player already holds the DAC")
            return
        }
        val usb = context.getSystemService<UsbManager>() ?: return
        val device = AmpdacUsb.find(usb)
        val dirty = held(context)
        AmpdacLog.log(
            "recovery dirty=$dirty device=${device?.productName} " +
                "perm=${device != null && usb.hasPermission(device)}"
        )
        if (!dirty) return
        if (device == null) {
            Log.i(TAG, "held DAC is gone, waiting for the cable")
            needsUserReconnect = true
            notifyUser(context)
            return
        }
        if (systemSeesUsbAudio(context) && AmpdacUsb.hasStreamingInterface(device)) {
            finishOk(context)
            return
        }
        if (!usb.hasPermission(device)) {
            Log.i(TAG, "orphan DAC without USB permission")
            AmpdacLog.log("orphan DAC without USB permission")
            needsUserReconnect = true
            notifyUser(context)
            return
        }
        Log.i(TAG, "recovering USB DAC ${device.productName} dirty=$dirty")
        if (playerTookDac()) return
        if (handBack(usb, device) && waitForSystemAudio(context, 2_000)) {
            finishOk(context)
            return
        }
        if (playerTookDac()) return
        val current = AmpdacUsb.find(usb) ?: device
        if (usb.hasPermission(current) && resetDevice(usb, current) &&
            waitForSystemAudio(context, 3_000)
        ) {
            finishOk(context)
            return
        }
        if (playerTookDac()) return
        if (isBox(context)) {
            AmpdacAudioOutput.reopenSystemOutput(context)
            if (waitForSystemAudio(context, 2_000)) {
                finishOk(context)
                return
            }
        }
        if (playerTookDac()) return
        Log.i(TAG, "USB DAC still missing from Android audio")
        needsUserReconnect = true
        notifyUser(context)
    }

    private fun playerTookDac(): Boolean {
        if (!AmpdacAudioOutput.isHoldingUsb()) return false
        Log.i(TAG, "stop recovery, player claimed the DAC")
        return true
    }

    private fun finishOk(context: Context) {
        markReleased(context)
        needsUserReconnect = false
        context.getSystemService<NotificationManager>()?.cancel(NOTIFY_ID)
        Log.i(TAG, "USB DAC returned to the system")
    }

    private fun handBack(usb: UsbManager, device: UsbDevice): Boolean {
        val connection = usb.openDevice(device) ?: return false
        var released = 0
        try {
            for (index in 0 until device.interfaceCount) {
                val iface = device.getInterface(index)
                if (iface.interfaceClass != UsbConstants.USB_CLASS_AUDIO) continue
                if (!connection.claimInterface(iface, true)) {
                    Log.i(TAG, "claim failed iface=${iface.id}")
                    continue
                }
                if (connection.releaseInterface(iface)) released++
            }
        } finally {
            connection.close()
        }
        Log.i(TAG, "hand-back released=$released ifaces=${device.interfaceCount}")
        return released > 0
    }

    private fun resetDevice(usb: UsbManager, device: UsbDevice): Boolean {
        val connection = usb.openDevice(device) ?: return false
        return try {
            val rc = AmpdacNative.resetFd(connection.fileDescriptor)
            Log.i(TAG, "USBDEVFS_RESET rc=$rc")
            rc == 0
        } catch (error: Throwable) {
            Log.e(TAG, "USB reset failed", error)
            false
        } finally {
            try {
                connection.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun waitForSystemAudio(context: Context, timeoutMs: Long): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (systemSeesUsbAudio(context)) return true
            try {
                Thread.sleep(150)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return systemSeesUsbAudio(context)
            }
        }
        return systemSeesUsbAudio(context)
    }

    fun systemSeesUsbAudio(context: Context): Boolean {
        val audio = context.getSystemService<AudioManager>() ?: return false
        return audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { device ->
            device.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                device.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                device.type == AudioDeviceInfo.TYPE_USB_ACCESSORY
        }
    }

    private fun notifyUser(context: Context) {
        val nm = context.getSystemService<NotificationManager>() ?: return
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL,
                    context.getString(R.string.dac_recover_channel),
                    NotificationManager.IMPORTANCE_HIGH
                )
            )
        }
        val open = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        nm.notify(
            NOTIFY_ID,
            NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_error)
                .setContentTitle(context.getString(R.string.dac_recover_title))
                .setContentText(context.getString(R.string.dac_recover_text))
                .setStyle(
                    NotificationCompat.BigTextStyle()
                        .bigText(context.getString(R.string.dac_recover_text))
                )
                .setContentIntent(open)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build()
        )
        val activity = liveActivity?.get()
        if (activity != null) {
            main.post { showDialogIfNeeded(activity) }
        }
    }

    private fun showDialogIfNeeded(activity: MainActivity) {
        if (!needsUserReconnect || activity.isFinishing) return
        activity.showDacRecoverDialog()
    }

    private fun watchAttach(context: Context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                if (intent.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) {
                    return
                }
                Thread({
                    try {
                        Thread.sleep(800)
                    } catch (_: InterruptedException) {
                        return@Thread
                    }
                    if (held(ctx) &&
                        !AmpdacAudioOutput.isHoldingUsb() &&
                        systemSeesUsbAudio(ctx)
                    ) {
                        finishOk(ctx)
                    }
                }, "ampdac-reattach").start()
            }
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED),
            ContextCompat.RECEIVER_EXPORTED
        )
    }

    private fun isBox(context: Context): Boolean {
        val ui = context.resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK
        if (ui == Configuration.UI_MODE_TYPE_TELEVISION ||
            ui == Configuration.UI_MODE_TYPE_APPLIANCE
        ) {
            return true
        }
        val pm = context.packageManager
        return pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK) ||
            pm.hasSystemFeature("android.hardware.type.television")
    }
}
