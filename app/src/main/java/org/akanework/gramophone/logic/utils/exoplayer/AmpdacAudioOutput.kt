package org.akanework.gramophone.logic.utils.exoplayer

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.Log
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioOutputProvider
import org.akanework.gramophone.logic.GramophonePlaybackService
import org.akanework.gramophone.logic.utils.AmpdacLog
import org.akanework.gramophone.logic.utils.AmpdacRecover
import org.akanework.gramophone.logic.utils.AmpdacUsb
import org.nift4.gramophone.hificore.AmpdacNative
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList

/**
 * PCM output through libampdac. One USB session at a time. Closing it releases
 * the DAC so the system USB audio driver can claim it again.
 */
class AmpdacSwitchingAudioOutputProvider(
    private val context: Context,
    system: AudioOutputProvider,
) : ForwardingAudioOutputProvider(system) {
    override fun getFormatSupport(
        formatConfig: AudioOutputProvider.FormatConfig
    ): AudioOutputProvider.FormatSupport {
        if (!AmpdacUsb.enabled(context)) return super.getFormatSupport(formatConfig)
        val level = if (AmpdacAudioOutput.supports(formatConfig.format))
            AudioOutputProvider.FORMAT_SUPPORTED_DIRECTLY
        else
            AudioOutputProvider.FORMAT_UNSUPPORTED
        return AudioOutputProvider.FormatSupport.Builder()
            .setFormatSupportLevel(level)
            .build()
    }

    override fun getOutputConfig(
        formatConfig: AudioOutputProvider.FormatConfig
    ): AudioOutputProvider.OutputConfig {
        if (!AmpdacUsb.enabled(context)) return super.getOutputConfig(formatConfig)
        val format = formatConfig.format
        if (!AmpdacAudioOutput.supports(format)) {
            throw AudioOutputProvider.ConfigurationException(
                "libampdac plays stereo PCM only"
            )
        }
        return AudioOutputProvider.OutputConfig.Builder()
            .setEncoding(format.pcmEncoding)
            .setSampleRate(format.sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .setBufferSize(BUFFER_BYTES)
            .setAudioAttributes(formatConfig.audioAttributes)
            .setAudioSessionId(C.AUDIO_SESSION_ID_UNSET)
            .setIsOffload(false)
            .setIsTunneling(false)
            .setUsePlaybackParameters(false)
            .build()
    }

    override fun getAudioOutput(config: AudioOutputProvider.OutputConfig): AudioOutput {
        if (!AmpdacUsb.enabled(context)) return super.getAudioOutput(config)
        return try {
            AmpdacAudioOutput.open(context, config)
        } catch (error: Throwable) {
            throw AudioOutputProvider.InitializationException(error)
        }
    }

    companion object {
        private const val BUFFER_BYTES = 256 * 1024
    }
}

class AmpdacAudioOutput private constructor(
    private val appContext: Context,
    private val config: AudioOutputProvider.OutputConfig,
    @Volatile private var session: Long,
    private var connection: android.hardware.usb.UsbDeviceConnection?,
) : ExtendedAudioOutput, DefaultAudioSink.BitPerfectOutput {
    private val listeners = CopyOnWriteArrayList<AudioOutput.Listener>()
    private val routingListeners =
        CopyOnWriteArrayList<ExtendedAudioOutput.RoutingChangedListener>()
    private val bytesPerFrame = bytesPerFrame(config.encoding)
    private val pcm = UsbPcmQueue(bytesPerFrame, config.sampleRate, config.bufferSize)
    private var draining = false
    private var drainFinished = false
    private var nextReportNs = 0L
    private var playing = false
    private var advancingReported = false
    @Volatile private var released = false
    /** Silence until play(). Prefill during prepare() must not reach the DAC. */
    @Volatile private var holding = true
    @Volatile private var startRequested = false
    private var nextOpenAttemptNs = 0L
    @Volatile private var formatError = 0
    /** USB open can take seconds on KA17. Pause must not wait for that. */
    private val openLock = Any()
    private val volumeHandler = Handler(Looper.getMainLooper())
    private var lastStreamVolume = -1
    private val watchStreamVolume = object : Runnable {
        override fun run() {
            applyHostVolume()
            val report = synchronized(gate) {
                val now = System.nanoTime()
                if (session != 0L && playing && now >= nextReportNs) {
                    nextReportNs = now + 15_000_000_000L
                    diagnostics("running")
                } else null
            }
            if (report != null) AmpdacLog.log(report)
            if (!released && session != 0L) {
                volumeHandler.postDelayed(this, 400L)
            }
        }
    }

    override fun play() {
        if (released || !shouldClaim()) return
        startRequested = true
        holding = false
        if (session == 0L && !ensureOpen()) return
        applyPlayState()
        if (!advancingReported && playing) {
            advancingReported = true
            val now = System.currentTimeMillis()
            listeners.forEach { it.onPositionAdvancing(now) }
        }
    }

    override fun pause() {
        // Set the flags before taking any lock. KA17 open holds openLock for
        // about two seconds; pause() used to wait, then retryAfterPermission()
        // started the stream the user had already stopped.
        startRequested = false
        holding = true
        AmpdacNative.hold(true)
        synchronized(gate) {
            if (released) return
            playing = false
        }
    }

    override fun write(
        buffer: ByteBuffer,
        encodedAccessUnitCount: Int,
        presentationTimeUs: Long
    ): Boolean {
        val remaining = buffer.remaining()
        if (remaining == 0) return true
        if (released) {
            throw AudioOutput.WriteException(AmpdacNative.ERR_TIMEOUT, true)
        }
        // The exclusive-access dialog can make the first claim fail. Keep
        // trying from the playback thread once the user has allowed it.
        // play() itself runs only after the renderer is ready, and the
        // renderer is not ready while this closed sink rejects writes.
        if (session == 0L && shouldClaim() && ensureOpen()) {
            applyPlayState()
        }
        // A rejected strict format cannot be fixed by repeatedly claiming USB.
        if (formatError != 0) throw AudioOutput.WriteException(formatError, false)
        val written = synchronized(gate) {
            if (released) {
                throw AudioOutput.WriteException(AmpdacNative.ERR_TIMEOUT, true)
            }
            // Hold only silences the USB callback. The ring still accepts
            // audio: ExoPlayer pauses the sink while it rebuffers, and
            // rejecting those writes leaves the renderer not ready, so
            // play() is never called again and the track stops.
            if (session == 0L || GramophonePlaybackService.userPaused) return@synchronized 0
            val replay = replayLocked()
            if (replay <= 0) return@synchronized replay
            pcm.update(AmpdacNative.pendingFrames(session))
            val bytes = minOf(remaining, pcm.writableBytes)
            if (bytes == 0) return@synchronized 0
            val count = AmpdacNative.write(session, buffer, buffer.position(), bytes)
            if (count > 0) pcm.record(buffer, count)
            count
        }
        if (written == 0) return false
        if (written < 0) {
            throw AudioOutput.WriteException(
                written,
                written == AmpdacNative.ERR_TIMEOUT
            )
        }
        return buffer.remaining() == 0
    }

    override fun flush() {
        synchronized(gate) {
            if (session != 0L) AmpdacNative.drop(session)
            pcm.clear()
            draining = false
            drainFinished = false
            playing = false
            advancingReported = false
        }
    }

    override fun stop() {
        synchronized(gate) {
            // Media3 polls getPositionUs until the last OUT completes.
            // A short track may never have reached the prefill threshold.
            draining = true
            positionUsLocked()
        }
    }

    override fun release() {
        val notify = synchronized(openLock) {
            synchronized(gate) {
                if (released) {
                    false
                } else {
                    if (openOutput === this) openOutput = null
                    closeSession()
                    true
                }
            }
        }
        if (notify) listeners.forEach { it.onReleased() }
    }

    /** Close the USB device but keep this output. A phone call needs the interface back. */
    fun relinquish() {
        startRequested = false
        holding = true
        AmpdacNative.hold(true)
        synchronized(openLock) {
            synchronized(gate) {
                if (released) return
                detachUsb()
            }
        }
    }

    private fun applyHostVolume() = synchronized(gate) {
        val current = session
        if (current == 0L || !AmpdacNative.hostOwnsVolume(current)) return
        val audio = appContext.getSystemService(AudioManager::class.java) ?: return
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (max <= 0) return
        var level = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        if (AmpdacNative.featureNeedsAlign(current)) {
            val held = AmpdacNative.featurePosition(current)
            if (held >= 0f && level.toFloat() / max > held) {
                val lowered = (held * max).toInt().coerceIn(0, max)
                if (lowered != level) {
                    audio.setStreamVolume(
                        AudioManager.STREAM_MUSIC,
                        lowered,
                        AudioManager.FLAG_SHOW_UI
                    )
                    level = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
                }
            }
        }
        if (level == lastStreamVolume && !AmpdacNative.featureNeedsAlign(current)) return
        lastStreamVolume = level
        AmpdacNative.setFeatureVolume(current, level.toFloat() / max)
    }

    private fun detachUsb() {
        playing = false
        volumeHandler.removeCallbacks(watchStreamVolume)
        lastStreamVolume = -1
        if (session != 0L) {
            pcm.update(AmpdacNative.pendingFrames(session))
            AmpdacLog.log(diagnostics("closing"))
            pcm.disconnect()
            AmpdacNative.close(session)
            session = 0L
        }
        val held = connection
        connection = null
        val reopen = held != null &&
            !GramophonePlaybackService.keepsDacWhenInBackground(appContext)
        held?.close()
        if (held != null) AmpdacRecover.markReleased(appContext)
        if (reopen) {
            // The box HAL keeps the old pcm open after the card comes back,
            // and every write fails with ENODEV until that stream is closed.
            Handler(Looper.getMainLooper()).postDelayed({
                reopenSystemOutput(appContext)
            }, 400)
        }
    }

    private fun retryAfterPermission() {
        if (released || session != 0L) return
        // The dialog can pause the sink before the user answers. Yes is
        // still the play request, unless pause arrived after the grant.
        if (!shouldClaim()) return
        startRequested = true
        holding = false
        nextOpenAttemptNs = 0L
        if (!ensureOpen()) return
        applyPlayState()
    }

    private fun wantsPlay(): Boolean {
        return startRequested && !holding && !GramophonePlaybackService.userPaused
    }

    /** Play was accepted. The DAC may be claimed even before the sink is started. */
    private fun shouldClaim(): Boolean {
        return !suppressReopen &&
            !GramophonePlaybackService.userPaused &&
            AmpdacUsb.playAsked &&
            AmpdacUsb.enabled(appContext)
    }

    private fun applyPlayState() {
        synchronized(gate) {
            if (released || session == 0L) return
            if (!wantsPlay()) {
                AmpdacNative.hold(true)
                playing = false
                return
            }
            AmpdacNative.hold(false)
            playing = true
            positionUsLocked()
        }
    }

    private fun ensureOpen(): Boolean {
        synchronized(openLock) {
            if (released || formatError != 0 || !shouldClaim()) return false
            if (session != 0L) return true
            return reopenUsb()
        }
    }

    private fun reopenUsb(): Boolean {
        val now = System.nanoTime()
        if (now < nextOpenAttemptNs) return false
        var claimed: android.hardware.usb.UsbDeviceConnection? = null
        var next = 0L
        return try {
            AmpdacNative.hold(true)
            AmpdacLog.log("claim DAC rate=${config.sampleRate} encoding=${config.encoding}")
            val (device, reopened) = AmpdacUsb.open(appContext)
            claimed = reopened
            AmpdacRecover.markHeld(appContext)
            val format = pcmFormat(config.encoding)
                ?: throw IllegalStateException("PCM format")
            val channels = Integer.bitCount(config.channelMask)
            next = AmpdacNative.open(reopened.fileDescriptor)
            if (next == 0L) {
                reopened.close()
                AmpdacRecover.markReleased(appContext)
                Log.e(TAG, AmpdacNative.lastError())
                nextOpenAttemptNs = System.nanoTime() + 500_000_000L
                return false
            }
            val status = AmpdacNative.configurePcm(next, config.sampleRate, channels, format, 1f)
            if (status != 0 || AmpdacNative.start(next) != 0) {
                val error = AmpdacNative.lastError()
                AmpdacNative.close(next)
                reopened.close()
                AmpdacRecover.markReleased(appContext)
                if (status == AmpdacNative.ERR_FORMAT || status == AmpdacNative.ERR_UNSUPPORTED) {
                    formatError = status
                    AmpdacLog.log("Strict PCM rejected: $error")
                }
                Log.e(TAG, error)
                nextOpenAttemptNs = System.nanoTime() + 500_000_000L
                return false
            }
            synchronized(gate) {
                if (released || !shouldClaim()) {
                    AmpdacNative.close(next)
                    reopened.close()
                    AmpdacRecover.markReleased(appContext)
                    return false
                }
                session = next
                connection = reopened
                nextReportNs = System.nanoTime() + 1_000_000_000L
            }
            claimed = null
            next = 0L
            nextOpenAttemptNs = 0L
            AmpdacNative.hold(!wantsPlay())
            lastStreamVolume = -1
            applyHostVolume()
            volumeHandler.removeCallbacks(watchStreamVolume)
            volumeHandler.post(watchStreamVolume)
            Log.i(TAG, "USB DAC reopened ${device.productName}")
            true
        } catch (error: Throwable) {
            if (next != 0L) AmpdacNative.close(next)
            claimed?.close()
            if (claimed != null) AmpdacRecover.markReleased(appContext)
            nextOpenAttemptNs = System.nanoTime() + 500_000_000L
            Log.e(TAG, "USB DAC reopen failed", error)
            false
        }
    }

    private fun closeSession() {
        released = true
        detachUsb()
    }

    // Strict PCM keeps software gain at unity. Feature Unit volume is independent.
    override fun setVolume(volume: Float) = Unit

    override fun isOffloadedPlayback(): Boolean = false

    override fun getAudioSessionId(): Int = C.AUDIO_SESSION_ID_UNSET

    override fun getSampleRate(): Int = config.sampleRate

    override fun getBufferSizeInFrames(): Long {
        if (bytesPerFrame <= 0) return 0L
        return config.bufferSize.toLong() / bytesPerFrame
    }

    override fun getPositionUs(): Long {
        synchronized(gate) { return positionUsLocked() }
    }

    override fun getPlaybackParameters(): PlaybackParameters = PlaybackParameters.DEFAULT

    override fun isStalled(): Boolean = false

    override fun addListener(listener: AudioOutput.Listener) {
        listeners.add(listener)
    }

    override fun removeListener(listener: AudioOutput.Listener) {
        listeners.remove(listener)
    }

    override fun setPlaybackParameters(playbackParams: PlaybackParameters) = Unit

    override fun setOffloadDelayPadding(delayInFrames: Int, paddingInFrames: Int) = Unit

    override fun setOffloadEndOfStream() = Unit

    override fun attachAuxEffect(effectId: Int) = Unit

    override fun setAuxEffectSendLevel(level: Float) = Unit

    override fun setPreferredDevice(preferredDevice: AudioDeviceInfo?) = Unit

    override val routedDevice: AudioDeviceInfo? = null
    override val isInitialized: Boolean
        get() = !released

    override fun addOnRoutingChangedListener(
        listener: ExtendedAudioOutput.RoutingChangedListener,
        handler: Handler
    ) {
        routingListeners.add(listener)
    }

    override fun removeOnRoutingChangedListener(
        listener: ExtendedAudioOutput.RoutingChangedListener
    ) {
        routingListeners.remove(listener)
    }

    override fun getOutputPort(): Int? = null
    override fun getLatency(): Int? = null
    override fun getHalSampleRate(): UInt? = null
    override fun getGrantedFlags(): Int? = null
    override fun dump(): String? = null
    override fun getHalFormat(): UInt? = null
    override fun getHalChannelCount(): Int? = null
    override fun getPtr(): Long = 0L

    private fun diagnostics(state: String): String =
        "USB $state ${pcm.diagnostics()} ${AmpdacNative.diagnostics(session)}"

    private fun replayLocked(): Int {
        if (!pcm.replayPending) return 1
        return pcm.replay { buffer, offset, bytes ->
            AmpdacNative.write(session, buffer, offset, bytes)
        }
    }

    private fun positionUsLocked(): Long {
        if (drainFinished) return pcm.endUs
        if (session == 0L) return pcm.positionUs
        if (playing && !holding) {
            val replay = replayLocked()
            if (draining && replay != 0) {
                val status = if (replay < 0) replay else AmpdacNative.pollDrain(session)
                if (status != AmpdacNative.ERR_BUSY) {
                    drainFinished = true
                    playing = false
                    pcm.update(AmpdacNative.pendingFrames(session))
                    AmpdacLog.log(diagnostics("drain status=$status"))
                    // No further writes at EOF to propagate a terminal error.
                    // End the sink instead of leaving Media3 waiting forever.
                    if (status != 0) return pcm.endUs
                }
            }
        }
        pcm.update(AmpdacNative.pendingFrames(session))
        return pcm.positionUs
    }

    companion object {
        private const val TAG = "AmpdacAudio"
        private val gate = Any()

        /**
         * The Amlogic USB HAL keeps a dead pcm after the card disappears.
         * Only restarting audioserver makes it open the card again. A normal
         * app is usually not allowed to do that; the result is logged.
         */
        fun reopenSystemOutput(context: Context) {
            try {
                val process = ProcessBuilder("setprop", "ctl.restart", "audioserver")
                    .redirectErrorStream(true)
                    .start()
                val text = process.inputStream.bufferedReader().readText().trim()
                val code = process.waitFor()
                Log.i(TAG, "audioserver restart rc=$code $text ${context.packageName}")
            } catch (error: Throwable) {
                Log.e(TAG, "audioserver restart failed", error)
            }
        }

        private var openOutput: AmpdacAudioOutput? = null

        /** While a call owns the audio path, play() must not claim the DAC again. */
        @Volatile
        var suppressReopen = false

        fun relinquishOpen() {
            val current = synchronized(gate) { openOutput }
            current?.relinquish()
        }

        fun isHoldingUsb(): Boolean {
            return synchronized(gate) { (openOutput?.session ?: 0L) != 0L }
        }

        /** Permission arrived after play() already tried to open the DAC. */
        fun retryOpen() {
            val output = synchronized(gate) { openOutput } ?: return
            output.retryAfterPermission()
        }

        fun supports(format: Format): Boolean {
            return format.sampleMimeType == MimeTypes.AUDIO_RAW &&
                format.channelCount == 2 &&
                format.sampleRate > 0 &&
                pcmFormat(format.pcmEncoding) != null
        }

        fun open(
            context: Context,
            config: AudioOutputProvider.OutputConfig
        ): AmpdacAudioOutput {
            val stale = synchronized(gate) {
                val previous = openOutput
                openOutput = null
                previous
            }
            if (stale != null) {
                synchronized(stale.openLock) {
                    synchronized(gate) { stale.closeSession() }
                }
            }
            stale?.listeners?.forEach { it.onReleased() }
            if (pcmFormat(config.encoding) == null) {
                throw IllegalStateException("libampdac does not play this PCM encoding")
            }
            if (Integer.bitCount(config.channelMask) != 2) {
                throw IllegalStateException("libampdac plays stereo only")
            }
            // prepare() builds the sink. The DAC itself is claimed on play().
            val created = AmpdacAudioOutput(context.applicationContext, config, 0L, null)
            synchronized(gate) { openOutput = created }
            return created
        }

        private fun pcmFormat(encoding: Int): Int? = when (encoding) {
            C.ENCODING_PCM_16BIT -> AmpdacNative.PCM_S16LE
            C.ENCODING_PCM_32BIT -> AmpdacNative.PCM_S32LE
            C.ENCODING_PCM_24BIT -> AmpdacNative.PCM_S24_3LE
            else -> null
        }

        private fun bytesPerFrame(encoding: Int): Int = when (encoding) {
            C.ENCODING_PCM_16BIT -> 4
            C.ENCODING_PCM_24BIT -> 6
            C.ENCODING_PCM_32BIT -> 8
            else -> 0
        }
    }
}
