package org.akanework.gramophone.logic.utils

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.media3.common.Player
import androidx.media3.common.util.Log
import org.akanework.gramophone.logic.GramophonePlaybackService
import org.akanework.gramophone.logic.utils.exoplayer.AmpdacAudioOutput

/**
 * A phone call needs the USB interface back so the system can play it
 * through the DAC. Music pauses. The ringtone also plays on the phone
 * speaker. Notifications are not handled here.
 */
object AmpdacCall {
    private const val TAG = "AmpdacCall"
    private val main = Handler(Looper.getMainLooper())
    private var app: Context? = null
    private var player: Player? = null
    private var audioMode = Int.MIN_VALUE
    private var inCall = false
    private var resumeAfterCall = false
    private var polling = false
    private var modeListener: AudioManager.OnModeChangedListener? = null
    private var speakerRing: MediaPlayer? = null
    private var dacRing: MediaPlayer? = null

    fun watch(context: Context, target: Player) {
        app = context.applicationContext
        player = target
        val manager = app?.getSystemService(AudioManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= 31 && modeListener == null) {
            val listener = AudioManager.OnModeChangedListener { mode -> handle(mode) }
            modeListener = listener
            manager.addOnModeChangedListener(context.mainExecutor, listener)
        }
        ensurePoll()
    }

    fun isInCall(): Boolean = inCall

    fun stop() {
        polling = false
        val manager = app?.getSystemService(AudioManager::class.java)
        val listener = modeListener
        if (Build.VERSION.SDK_INT >= 31 && manager != null && listener != null) {
            manager.removeOnModeChangedListener(listener)
        }
        modeListener = null
        inCall = false
        resumeAfterCall = false
        stopRings()
        AmpdacAudioOutput.suppressReopen = false
        player = null
        app = null
    }

    private fun ensurePoll() {
        if (polling) return
        polling = true
        main.post(object : Runnable {
            override fun run() {
                val context = app
                if (context == null) {
                    polling = false
                    return
                }
                val mode = context.getSystemService(AudioManager::class.java)?.mode
                    ?: AudioManager.MODE_NORMAL
                handle(mode)
                if (inCall || AmpdacUsb.enabled(context) || AmpdacAudioOutput.isHoldingUsb()) {
                    main.postDelayed(this, 400)
                } else {
                    polling = false
                }
            }
        })
    }

    private fun callMode(mode: Int): Boolean {
        return mode == AudioManager.MODE_RINGTONE ||
            mode == AudioManager.MODE_IN_CALL ||
            mode == AudioManager.MODE_IN_COMMUNICATION
    }

    private fun handle(mode: Int) {
        if (mode == audioMode) return
        audioMode = mode
        val context = app ?: return
        if (!AmpdacUsb.enabled(context) && !AmpdacAudioOutput.isHoldingUsb() && !inCall) return
        if (callMode(mode)) {
            if (!inCall) {
                inCall = true
                val current = player
                resumeAfterCall = current?.playWhenReady == true &&
                    !GramophonePlaybackService.userPaused
                AmpdacAudioOutput.suppressReopen = true
                AmpdacAudioOutput.relinquishOpen()
                current?.pause()
                // pause() is reported as a user request. A call that interrupted
                // playback must still be allowed to resume.
                if (resumeAfterCall) GramophonePlaybackService.userPaused = false
                Log.i(TAG, "call started, USB DAC released")
            }
            routeCall(mode)
            ensurePoll()
            return
        }
        if (!inCall) return
        clearRoute()
        inCall = false
        AmpdacAudioOutput.suppressReopen = false
        val resume = resumeAfterCall
        resumeAfterCall = false
        Log.i(TAG, "call ended")
        if (resume) {
            main.postDelayed({
                if (!inCall && !GramophonePlaybackService.userPaused) player?.play()
            }, 600)
        } else {
            GramophonePlaybackService.refreshUsbHold()
        }
    }

    /** Voice goes to the DAC. While the phone is still ringing, its speaker rings too. */
    private fun routeCall(mode: Int) {
        val context = app ?: return
        val manager = context.getSystemService(AudioManager::class.java) ?: return
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                val usb = manager.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                        it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_USB_ACCESSORY
                }
                if (usb != null) manager.setCommunicationDevice(usb)
            }
        } catch (error: Throwable) {
            Log.w(TAG, "call route failed", error)
        }
        if (mode == AudioManager.MODE_RINGTONE) startRings(context, manager) else stopRings()
    }

    private fun startRings(context: Context, manager: AudioManager) {
        if (speakerRing != null || dacRing != null) return
        val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE) ?: return
        val outputs = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        speakerRing = outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            ?.let { startRing(context, uri, it) }
        dacRing = outputs.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                it.type == AudioDeviceInfo.TYPE_USB_HEADSET
        }?.let { startRing(context, uri, it) }
    }

    private fun startRing(
        context: Context,
        uri: android.net.Uri,
        device: AudioDeviceInfo,
    ): MediaPlayer? {
        return try {
            val player = MediaPlayer()
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            player.setDataSource(context, uri)
            if (Build.VERSION.SDK_INT >= 28) player.setPreferredDevice(device)
            player.isLooping = true
            player.setOnPreparedListener { it.start() }
            player.prepareAsync()
            player
        } catch (error: Throwable) {
            Log.w(TAG, "ringtone failed", error)
            null
        }
    }

    private fun stopRings() {
        speakerRing?.release()
        dacRing?.release()
        speakerRing = null
        dacRing = null
    }

    private fun clearRoute() {
        stopRings()
        if (Build.VERSION.SDK_INT < 31) return
        try {
            app?.getSystemService(AudioManager::class.java)?.clearCommunicationDevice()
        } catch (error: Throwable) {
            Log.w(TAG, "clear call route failed", error)
        }
    }
}
