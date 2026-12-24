package org.akanework.gramophone.logic.utils

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import androidx.core.app.PendingIntentCompat
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import androidx.media3.common.util.Log
import androidx.preference.PreferenceManager
import org.akanework.gramophone.logic.utils.AmpdacLog

/** Finds a UAC streaming device and asks the system for permission to claim it. */
object AmpdacUsb {
    const val PREF_KEY = "ampdac_usb"
    private const val TAG = "AmpdacUsb"
    private const val ACTION = "org.akanework.gramophone.action.AMPDAC_USB"
    private const val AUDIO_STREAMING = 2

    fun enabled(context: Context): Boolean {
        return PreferenceManager.getDefaultSharedPreferences(context)
            .getBoolean(PREF_KEY, false)
    }

    fun hasPermission(context: Context): Boolean {
        val usb = context.applicationContext.getSystemService<UsbManager>() ?: return false
        val device = find(usb) ?: return false
        return usb.hasPermission(device)
    }

    /** Called on the main thread after the user allows access. */
    var onPermissionGranted: (() -> Unit)? = null

    /** Called on the main thread after the user refuses access. */
    var onPermissionDenied: (() -> Unit)? = null

    /** True while the exclusive-access dialog is on screen. */
    @Volatile
    var awaitingPermission = false
        private set

    /**
     * Exclusive access is asked only after Play. Opening the app, restoring
     * the queue, or preparing a track must leave this false.
     */
    @Volatile
    var playAsked = false

    private var receiver: BroadcastReceiver? = null

    fun hasStreamingInterface(device: UsbDevice): Boolean {
        return (0 until device.interfaceCount).any { index ->
            val iface = device.getInterface(index)
            iface.interfaceClass == UsbConstants.USB_CLASS_AUDIO &&
                iface.interfaceSubclass == AUDIO_STREAMING
        }
    }

    /**
     * A powered-off DAC stays on the bus but only exposes a control gadget.
     * Those interfaces are visible and none of them streams audio, so it must
     * not be claimed. A DAC that is on can still look empty until the user
     * grants access, because Android hides its interfaces; only the device
     * classes a UAC2 DAC uses in that state are worth asking about.
     */
    fun isPlaybackCandidate(device: UsbDevice): Boolean {
        if (hasStreamingInterface(device)) return true
        if (device.interfaceCount > 0) return false
        val deviceClass = device.deviceClass
        return deviceClass == UsbConstants.USB_CLASS_AUDIO ||
            deviceClass == UsbConstants.USB_CLASS_MISC ||
            deviceClass == UsbConstants.USB_CLASS_PER_INTERFACE
    }

    fun find(usb: UsbManager): UsbDevice? {
        val devices = usb.deviceList.values.toList()
        devices.firstOrNull { hasStreamingInterface(it) }?.let { return it }
        return devices.firstOrNull { isPlaybackCandidate(it) }
    }

    fun watch(context: Context) {
        // Starting the player, or plugging the DAC back in, must not ask for
        // exclusive access. Only a Play command does that.
        if (receiver != null) return
        val app = context.applicationContext
        val events = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                if (intent.action != ACTION) return
                val granted = intent.getBooleanExtra(
                    UsbManager.EXTRA_PERMISSION_GRANTED, false
                )
                awaitingPermission = false
                Log.i(TAG, "USB permission granted=$granted")
                AmpdacLog.log("USB permission granted=$granted")
                if (granted) onPermissionGranted?.invoke()
                else onPermissionDenied?.invoke()
            }
        }
        receiver = events
        ContextCompat.registerReceiver(
            app,
            events,
            IntentFilter(ACTION),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    fun unwatch(context: Context) {
        val events = receiver ?: return
        try {
            context.applicationContext.unregisterReceiver(events)
        } catch (_: Throwable) {
        }
        receiver = null
        onPermissionGranted = null
        onPermissionDenied = null
    }

    fun requestPermission(context: Context) {
        AmpdacLog.caller(
            "requestPermission playAsked=$playAsked awaiting=$awaitingPermission"
        )
        if (!playAsked) {
            awaitingPermission = false
            Log.i(TAG, "USB permission waits for Play")
            AmpdacLog.log("USB permission waits for Play")
            return
        }
        val app = context.applicationContext
        val usb = app.getSystemService<UsbManager>() ?: return
        val device = find(usb)
        if (device == null) {
            awaitingPermission = false
            Log.i(TAG, "no audio DAC to claim, attached=${usb.deviceList.size}")
            AmpdacLog.log("no audio DAC to claim, attached=${usb.deviceList.size}")
            usb.deviceList.values.forEach {
                Log.i(
                    TAG,
                    "usb ${it.productName} class=${it.deviceClass} " +
                        "ifaces=${it.interfaceCount} perm=${usb.hasPermission(it)} " +
                        "playback=${isPlaybackCandidate(it)}"
                )
            }
            return
        }
        if (usb.hasPermission(device)) {
            awaitingPermission = false
            AmpdacLog.log("USB permission already granted for ${device.productName}")
            return
        }
        if (awaitingPermission) {
            AmpdacLog.log("USB permission dialog already on screen")
            return
        }
        if (!isPlaybackCandidate(device)) {
            awaitingPermission = false
            Log.i(TAG, "skip non-audio USB ${device.productName}")
            AmpdacLog.log("skip non-audio USB ${device.productName}")
            return
        }
        Log.i(TAG, "request USB permission for ${device.productName}")
        AmpdacLog.log(
            "show USB permission dialog for ${device.productName} " +
                "vid=${device.vendorId} pid=${device.productId} " +
                "ifaces=${device.interfaceCount}"
        )
        awaitingPermission = true
        val intent = Intent(ACTION).setPackage(app.packageName)
        val pending = PendingIntentCompat.getBroadcast(
            app, 0xADC0, intent, PendingIntent.FLAG_UPDATE_CURRENT, true
        ) ?: return
        usb.requestPermission(device, pending)
        AmpdacLog.log("usb.requestPermission sent")
    }

    fun open(context: Context): Pair<UsbDevice, UsbDeviceConnection> {
        if (!AmpdacRecover.awaitReady()) {
            throw IllegalStateException("USB DAC is still returning to Android")
        }
        val usb = context.applicationContext.getSystemService<UsbManager>()
            ?: throw IllegalStateException("USB manager unavailable")
        val device = find(usb) ?: throw IllegalStateException("No USB DAC connected")
        if (!usb.hasPermission(device)) {
            // Opening the output must not raise the dialog by itself. Play asks,
            // and a refusal leaves the DAC with the system.
            AmpdacLog.log("open refused, USB DAC permission required")
            throw IllegalStateException("USB DAC permission required")
        }
        if (!hasStreamingInterface(device)) {
            throw IllegalStateException("USB device is not an audio DAC")
        }
        val connection = usb.openDevice(device)
            ?: throw IllegalStateException("Failed to open USB DAC")
        return device to connection
    }
}
