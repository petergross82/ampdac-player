package org.akanework.gramophone.logic.utils.exoplayer

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.os.Handler
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.Log
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.ForwardingAudioOutputProvider
import org.akanework.gramophone.logic.GramophonePlaybackService
import org.akanework.gramophone.logic.utils.AmpdacUsb
import org.nift4.gramophone.hificore.AmpdacNative
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.min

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
    private var session: Long,
    private var connection: android.hardware.usb.UsbDeviceConnection?,
) : ExtendedAudioOutput {
    private val listeners = CopyOnWriteArrayList<AudioOutput.Listener>()
    private val routingListeners =
        CopyOnWriteArrayList<ExtendedAudioOutput.RoutingChangedListener>()
    private val bytesPerFrame = bytesPerFrame(config.encoding)
    private var writtenBytes = 0L
    private var anchorPositionUs = 0L
    private var anchorElapsedNs = 0L
    private var playing = false
    private var advancingReported = false
    private var released = false
    /** Silence until play(). Prefill during prepare() must not reach the DAC. */
    @Volatile private var holding = true
    private var startRequested = false
    /** After the first play(), a pause must not keep filling the ring. */
    private var playedOnce = false
    private var nextOpenAttemptNs = 0L

    override fun play() {
        if (suppressReopen) return
        synchronized(gate) {
            if (released) return
            startRequested = true
            holding = false
            playedOnce = true
            if (session == 0L && !reopenLocked(hold = false)) return
            AmpdacNative.hold(false)
            anchorPositionUs = positionUsLocked()
            anchorElapsedNs = System.nanoTime()
            playing = true
        }
        if (!advancingReported) {
            advancingReported = true
            val now = System.currentTimeMillis()
            listeners.forEach { it.onPositionAdvancing(now) }
        }
    }

    override fun pause() {
        // Take the same lock as play(). Otherwise a play() already inside the
        // lock clears the silence hold after this pause and the DAC keeps going
        // while the player still says it is paused.
        synchronized(gate) {
            startRequested = false
            holding = true
            AmpdacNative.hold(true)
            if (released) return
            anchorPositionUs = positionUsLocked()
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
        val written = synchronized(gate) {
            if (released) {
                throw AudioOutput.WriteException(AmpdacNative.ERR_TIMEOUT, true)
            }
            // The exclusive-access dialog can make the first claim fail. Keep
            // trying from the playback thread once the user has allowed it.
            if (session == 0L && startRequested && !holding && !suppressReopen &&
                reopenLocked(hold = false)
            ) {
                AmpdacNative.hold(false)
                anchorPositionUs = positionUsLocked()
                anchorElapsedNs = System.nanoTime()
                playing = true
            }
            // Hold only silences the USB callback. The ring still accepts
            // audio: ExoPlayer pauses the sink while it rebuffers, and
            // rejecting those writes leaves the renderer not ready, so
            // play() is never called again and the track stops.
            if (session == 0L) return@synchronized 0
            val count = AmpdacNative.write(session, buffer, buffer.position(), remaining)
            if (count > 0) writtenBytes += count
            count
        }
        if (written == 0) return false
        if (written < 0) {
            throw AudioOutput.WriteException(
                written,
                written == AmpdacNative.ERR_TIMEOUT
            )
        }
        buffer.position(buffer.position() + written)
        return buffer.remaining() == 0
    }

    override fun flush() {
        synchronized(gate) {
            if (session != 0L) AmpdacNative.drop(session)
            writtenBytes = 0L
            anchorPositionUs = 0L
            playing = false
            advancingReported = false
        }
    }

    override fun stop() {
        synchronized(gate) {
            anchorPositionUs = writtenDurationUs()
            playing = false
        }
    }

    override fun release() {
        val notify = synchronized(gate) {
            if (released) {
                false
            } else {
                if (openOutput === this) openOutput = null
                closeSession()
                true
            }
        }
        if (notify) listeners.forEach { it.onReleased() }
    }

    /** Close the USB device but keep this output. A phone call needs the interface back. */
    fun relinquish() {
        startRequested = false
        holding = true
        AmpdacNative.hold(true)
        synchronized(gate) {
            if (released) return
            detachUsb()
        }
    }

    private fun detachUsb() {
        playing = false
        if (session != 0L) {
            AmpdacNative.close(session)
            session = 0L
        }
        val held = connection
        connection = null
        val reopen = held != null &&
            !GramophonePlaybackService.keepsDacWhenInBackground(appContext)
        held?.close()
        if (reopen) {
            // The box HAL keeps the old pcm open after the card comes back,
            // and every write fails with ENODEV until that stream is closed.
            Handler(Looper.getMainLooper()).postDelayed({
                reopenSystemOutput(appContext)
            }, 400)
        }
    }

    private fun retryAfterPermission() {
        synchronized(gate) {
            if (released || session != 0L) return
            // The dialog can pause the sink before the user answers. Yes is
            // still the play request, so claim the DAC even if pause() ran.
            startRequested = true
            holding = false
            playedOnce = true
            nextOpenAttemptNs = 0L
            if (!reopenLocked(hold = false)) return
            AmpdacNative.hold(false)
            anchorPositionUs = positionUsLocked()
            anchorElapsedNs = System.nanoTime()
            playing = true
        }
    }

    private fun reopenLocked(hold: Boolean): Boolean {
        val now = System.nanoTime()
        if (now < nextOpenAttemptNs) return false
        return try {
            AmpdacNative.hold(hold)
            val (device, reopened) = AmpdacUsb.open(appContext)
            val format = pcmFormat(config.encoding)
                ?: throw IllegalStateException("PCM format")
            val channels = Integer.bitCount(config.channelMask)
            val next = AmpdacNative.open(reopened.fileDescriptor)
            if (next == 0L) {
                reopened.close()
                Log.e(TAG, AmpdacNative.lastError())
                nextOpenAttemptNs = System.nanoTime() + 500_000_000L
                return false
            }
            if (AmpdacNative.configurePcm(next, config.sampleRate, channels, format, 1f) != 0 ||
                AmpdacNative.start(next) != 0
            ) {
                val error = AmpdacNative.lastError()
                AmpdacNative.close(next)
                reopened.close()
                Log.e(TAG, error)
                nextOpenAttemptNs = System.nanoTime() + 500_000_000L
                return false
            }
            AmpdacNative.hold(hold)
            session = next
            connection = reopened
            nextOpenAttemptNs = 0L
            Log.i(TAG, "USB DAC reopened ${device.productName}")
            true
        } catch (error: Throwable) {
            nextOpenAttemptNs = System.nanoTime() + 500_000_000L
            Log.e(TAG, "USB DAC reopen failed", error)
            false
        }
    }

    private fun closeSession() {
        released = true
        detachUsb()
    }

    override fun setVolume(volume: Float) {
        synchronized(gate) {
            if (session != 0L) AmpdacNative.setVolume(session, volume.coerceIn(0f, 1f))
        }
    }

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

    private fun positionUsLocked(): Long {
        val writtenUs = writtenDurationUs()
        if (!playing) return min(anchorPositionUs, writtenUs)
        val elapsedUs = (System.nanoTime() - anchorElapsedNs) / 1_000L
        return min(anchorPositionUs + elapsedUs, writtenUs)
    }

    private fun writtenDurationUs(): Long {
        if (bytesPerFrame <= 0 || config.sampleRate <= 0) return 0L
        return writtenBytes * 1_000_000L / bytesPerFrame / config.sampleRate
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
                previous?.closeSession()
                previous
            }
            stale?.listeners?.forEach { it.onReleased() }
            val format = pcmFormat(config.encoding)
                ?: throw IllegalStateException("libampdac does not play this PCM encoding")
            val channels = Integer.bitCount(config.channelMask)
            if (channels != 2) {
                throw IllegalStateException("libampdac plays stereo only")
            }
            val claimed = try {
                claim(context, config, format, channels)
            } catch (error: IllegalStateException) {
                // No permission yet: the system dialog is up. Keep the output so
                // play() can claim the DAC once the user allows it.
                if (error.message?.contains("permission") != true) throw error
                Log.i(TAG, "waiting for USB permission")
                null
            }
            val created = if (claimed == null) {
                AmpdacAudioOutput(context.applicationContext, config, 0L, null)
            } else {
                AmpdacAudioOutput(
                    context.applicationContext, config, claimed.first, claimed.second
                )
            }
            synchronized(gate) { openOutput = created }
            return created
        }

        private fun claim(
            context: Context,
            config: AudioOutputProvider.OutputConfig,
            format: Int,
            channels: Int
        ): Pair<Long, android.hardware.usb.UsbDeviceConnection> {
            AmpdacNative.hold(true)
            val (device, connection) = AmpdacUsb.open(context)
            val session = AmpdacNative.open(connection.fileDescriptor)
            if (session == 0L) {
                val error = AmpdacNative.lastError()
                connection.close()
                throw IllegalStateException(
                    if (error.isBlank()) "ampdac_open_fd failed" else error
                )
            }
            if (AmpdacNative.configurePcm(
                    session, config.sampleRate, channels, format, 1f
                ) != 0 || AmpdacNative.start(session) != 0
            ) {
                val error = AmpdacNative.lastError()
                AmpdacNative.close(session)
                connection.close()
                throw IllegalStateException(
                    if (error.isBlank()) "ampdac_start failed" else error
                )
            }
            // The stream is up, but prepare() writes prefill before play().
            // Hold that as silence until the user actually starts playback.
            AmpdacNative.hold(true)
            Log.i(
                TAG,
                "USB DAC ${device.productName} ${config.sampleRate} Hz ${encodingName(config.encoding)}"
            )
            return session to connection
        }

        private fun encodingName(encoding: Int): String = when (encoding) {
            C.ENCODING_PCM_16BIT -> "16-bit"
            C.ENCODING_PCM_24BIT -> "24-bit"
            C.ENCODING_PCM_32BIT -> "32-bit"
            C.ENCODING_PCM_FLOAT -> "float"
            else -> "encoding $encoding"
        }

        private fun pcmFormat(encoding: Int): Int? = when (encoding) {
            C.ENCODING_PCM_16BIT -> AmpdacNative.PCM_S16LE
            C.ENCODING_PCM_32BIT -> AmpdacNative.PCM_S32LE
            C.ENCODING_PCM_FLOAT -> AmpdacNative.PCM_F32LE
            C.ENCODING_PCM_24BIT -> AmpdacNative.PCM_S24_3LE
            else -> null
        }

        private fun bytesPerFrame(encoding: Int): Int = when (encoding) {
            C.ENCODING_PCM_16BIT -> 4
            C.ENCODING_PCM_24BIT -> 6
            C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 8
            else -> 0
        }
    }
}
