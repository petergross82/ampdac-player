/*
 *     Copyright (C) 2025 nift4
 *
 *     Gramophone is free software: you can redistribute it and/or modify
 *     it under the terms of the GNU General Public License as published by
 *     the Free Software Foundation, either version 3 of the License, or
 *     (at your option) any later version.
 *
 *     Gramophone is distributed in the hope that it will be useful,
 *     but WITHOUT ANY WARRANTY; without even the implied warranty of
 *     MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *     GNU General Public License for more details.
 *
 *     You should have received a copy of the GNU General Public License
 *     along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package org.akanework.gramophone.logic.utils

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.audiofx.AudioEffect
import android.media.audiofx.DynamicsProcessing
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioManagerCompat
import androidx.media3.common.util.Log
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioOutput
import androidx.media3.exoplayer.audio.ForwardingAudioOutputProvider
import org.akanework.gramophone.logic.getSystemProperty
import org.akanework.gramophone.logic.utils.AudioFormatDetector.audioDeviceTypeToString
import org.akanework.gramophone.logic.utils.ReplayGainUtil.Mode
import org.akanework.gramophone.logic.utils.exoplayer.ExtendedAudioOutput
import org.nift4.gramophone.hificore.AudioSystemHiddenApi
import org.nift4.gramophone.hificore.ReflectionAudioEffect
import kotlin.math.max
import kotlin.math.min

// TODO: less hacky https://github.com/nift4/media/commit/22d2156bec74542a0764bf0ec27c839cc70874ed
// TODO: less hacky https://github.com/nift4/media/commit/2988651676987cfd42affc21e1939d6cacbfbe7f
class PostAmpAudioOutputProvider(
    val sink: AudioOutputProvider, val rgAp: ReplayGainAudioProcessor, val context: Context
) : ForwardingAudioOutputProvider(sink), AudioSystemHiddenApi.VolumeChangeListener {
    companion object {
        private const val TAG = "PostAmpAOP"
        val isVolumeAvailable by lazy {
            try {
                if (!getSystemProperty("ro.vivo.os.version").isNullOrBlank())
                    false /* Volume shouldn't be used on OriginOS for some reason */
                else
                    Volume.isAvailable()
            } catch (e: Throwable) {
                Log.e(TAG, "failed to check if volume is available", e)
                false
            }
        }
        val isDpeAvailable by lazy {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    ReflectionAudioEffect.isEffectTypeAvailable(
                        AudioEffect.EFFECT_TYPE_DYNAMICS_PROCESSING,
                        ReflectionAudioEffect.EFFECT_TYPE_NULL
                    )
                } else {
                    false
                }
            } catch (e: Throwable) {
                Log.e(TAG, "failed to check if DPE is available", e)
                false
            }
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            // TODO: what is com.lge.media.EXTRA_VOLUME_STREAM_HIFI_VALUE, and is it needed for
            //  volume change tracking on LG stock ROM?
            if (intent?.action == "android.media.VOLUME_CHANGED_ACTION"
                || intent?.action == "android.media.MASTER_VOLUME_CHANGED_ACTION"
                || intent?.action == "android.media.MASTER_MUTE_CHANGED_ACTION"
                || intent?.action == "android.media.STREAM_MUTE_CHANGED_ACTION"
            ) {
                myOnReceiveBroadcast(intent)
            }
        }
    }
    private val audioManager = context.getSystemService<AudioManager>()!!
    private var handler: Handler? = null
    private val isDpeOffloadable by lazy {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                ReflectionAudioEffect.isEffectTypeOffloadable(
                    AudioEffect.EFFECT_TYPE_DYNAMICS_PROCESSING,
                    ReflectionAudioEffect.EFFECT_TYPE_NULL
                )
            } else {
                false
            }
        } catch (e: Throwable) {
            Log.e(TAG, "failed to check if DPE is offloadable", e)
            false
        }
    }
    private var currentAudioOutput: InnerAudioOutput? = null
    private var volumeEffect: VolumeEffectWrapper? = null
    private var dpeEffect: DynamicsProcessingEffectWrapper? = null
    private var needToLogWhyNoEffect = true
    private var offloadEnabled: Boolean? = null
    private var format: Format? = null
    private var tags: ReplayGainUtil.ReplayGainInfo? = null
    private var pendingFormat: Format? = null
    private var lastAppliedGain: Pair<Float, Float?>? = null
    private var deviceType: Int? = null
    private var audioSessionId = 0
    private var lastOutput: Int? = null
    private var rgVolume = 1f

    init {
        var forVolumeChanged = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
        if (!forVolumeChanged) {
            try {
                AudioSystemHiddenApi.addVolumeCallback(context, this)
            } catch (e: Exception) {
                Log.e(TAG, "failed to register volume cb", e)
                forVolumeChanged = true
            }
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter().apply {
                if (forVolumeChanged) // only register if better native callback doesn't work
                    addAction("android.media.VOLUME_CHANGED_ACTION")
                addAction("android.media.MASTER_VOLUME_CHANGED_ACTION")
                addAction("android.media.MASTER_MUTE_CHANGED_ACTION")
                addAction("android.media.STREAM_MUTE_CHANGED_ACTION")
            },
            @SuppressLint("WrongConstant") // why is this needed?
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        synchronized(rgAp) {
            rgAp.settingsChangedListener = {
                handler?.post { // if null, there are no effects that need to be notified anyway
                    calculateGain()
                }
            }
            rgAp.boostGainChangedListener = {
                handler?.post { // if null, there are no effects that need to be notified anyway
                    if (dpeEffect != null) {
                        calculateGain()
                    } else if (volumeEffect != null) {
                        updateVolumeEffect()
                    }
                }
            }
            rgAp.offloadEnabledChangedListener = {
                needToLogWhyNoEffect = true
                if (offloadEnabled != null) {
                    handler!!.post {
                        mySetAudioSessionId(null)
                    }
                }
            }
        }
    }

    fun getExtendedAudioOutput() = currentAudioOutput?.ao

    override fun getOutputConfig(formatConfig: AudioOutputProvider.FormatConfig): AudioOutputProvider.OutputConfig {
        pendingFormat = formatConfig.format
        return super.getOutputConfig(formatConfig)
    }

    override fun getAudioOutput(config: AudioOutputProvider.OutputConfig): AudioOutput {
        // if we can set session ID before AO creation it might lead to smoother results wrt offload
        // tracks getting torn down on effect creation being avoided
        if (config.audioSessionId != C.AUDIO_SESSION_ID_UNSET)
            mySetAudioSessionId(config.audioSessionId)
        val ao = super.getAudioOutput(config) as ExtendedAudioOutput
        // No AudioTrack, ReplayGain, volume effects or startup ramp on USB.
        // Keep the marker visible to DefaultAudioSink instead of wrapping it.
        if (ao is DefaultAudioSink.BitPerfectOutput) {
            currentAudioOutput = null
            pendingFormat = null
            return ao
        }
        ao.audioSessionId.let {
            if (it != C.AUDIO_SESSION_ID_UNSET)
                mySetAudioSessionId(it)
        }
        if (pendingFormat != null) {
            format = pendingFormat
            tags = ReplayGainUtil.parse(pendingFormat)
            pendingFormat = null
        }
        calculateGain() // parse new tags and apply to DPE/setVolume()
        return InnerAudioOutput(ao).also { currentAudioOutput = it }
    }

    private inner class InnerAudioOutput(val ao: ExtendedAudioOutput) :
        ForwardingAudioOutput(ao) {
        var volume = 1f
            private set

        init {
            ao.addOnRoutingChangedListener(
                {
                    if (ao === currentAudioOutput?.ao)
                        myOnRoutingChanged(it.routedDevice)
                    else
                        updateVolumeEffect()
                }, Handler(Looper.myLooper()!!)
            )

            ao.addListener(object : AudioOutput.Listener {
                override fun onPositionAdvancing(playoutStartSystemTimeMs: Long) {
                    updateVolumeEffect() // TODO: why was this needed again?
                }

                override fun onOffloadDataRequest() {
                    // do nothing
                }

                override fun onOffloadPresentationEnded() {
                    // do nothing
                }

                override fun onUnderrun() {
                    // do nothing
                }

                override fun onReleased() {
                    // do nothing
                }
            })
        }

        private fun myOnRoutingChanged(routedDevice: AudioDeviceInfo?) {
            Log.d(
                TAG, "routed device is now ${routedDevice?.productName} " +
                        "(${routedDevice?.type?.let { audioDeviceTypeToString(context, it) }})"
            )
            deviceType = routedDevice?.type
            if (dpeEffect != null) {
                calculateGain() // device change may have changed available headroom, recalculate boost
            } else {
                updateVolumeEffect() // device change reset the Volume effect state, configure it again
            }
        }

        override fun play() {
            updateVolumeEffect() // play() will have reset volume effect state, configure it again
            super.play()
        }

        override fun pause() {
            updateVolumeEffect() // pause() will have reset volume effect state, configure it again
            super.pause()
        }

        override fun flush() {
            updateVolumeEffect() // flush() will have reset volume effect state, configure it again
            super.flush()
        }

        override fun stop() {
            updateVolumeEffect() // stop() will have reset volume effect state, configure it again
            super.stop()
        }

        override fun release() {
            if (ao === currentAudioOutput?.ao)
                currentAudioOutput = null
            super.release()
        }

        override fun setVolume(volume: Float) {
            if (this.volume != volume) {
                // Only call setVolume() if data changed to avoid needlessly resetting Volume effect
                this.volume = volume
                setVolumeInternal()
            }
        }

        fun setVolumeInternal() {
            super.setVolume(volume * rgVolume)
            updateVolumeEffect() // setVolume() will reset volume effect state, so configure it again
        }

        override fun canReuseAudioOutput(
            currentConfig: AudioOutputProvider.OutputConfig,
            newFormat: AudioOutputProvider.FormatConfig,
            newConfig: AudioOutputProvider.OutputConfig
        ): Boolean {
            return super.canReuseAudioOutput(currentConfig, newFormat, newConfig) &&
                    canReuse(newFormat.format)
        }
    }

    // These can be created once handler is created and offloadEnabled is loaded, and then never
    // need to be recycled until we get released.
    private fun createEffectsIfNeeded() {
        val offloadEnabled = Flags.TEST_RG_OFFLOAD || offloadEnabled!!
        val handler = handler!!
        val hasOffloadDpe = isDpeAvailable && isDpeOffloadable && offloadEnabled
        val useDpeForVolume = !isVolumeAvailable && !offloadEnabled && isDpeAvailable
        // Set a lower priority when creating effects - we are willing to share.
        // (User story "EQ is not working and I have to change a obscure setting to fix it"
        // is worse than user story "it's too quiet when I enable my EQ, but gets louder
        // when I disable it").
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            (hasOffloadDpe || useDpeForVolume)
        ) {
            if (volumeEffect != null) {
                volumeEffect?.releaseSafe()
                volumeEffect = null
            }
            if (dpeEffect != null)
                return // we already have what we need
            dpeEffect = DynamicsProcessingEffectWrapper(handler) { audioSessionId ->
                DynamicsProcessing(
                    -100000, audioSessionId,
                    DynamicsProcessing.Config.Builder(
                        DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                        1, false, 0,
                        false, 0, false,
                        0, true
                    )
                        .setAllChannelsTo(
                            DynamicsProcessing.Channel(
                                0f, false,
                                0, false, 0,
                                false, 0, true
                            ).apply {
                                mbc = DynamicsProcessing.Mbc(
                                    false, false, 0
                                )
                                limiter = DynamicsProcessing.Limiter(
                                    true, false, 0,
                                    ReplayGainUtil.TAU_ATTACK * 1000f,
                                    ReplayGainUtil.TAU_RELEASE * 1000f,
                                    ReplayGainUtil.RATIO, 0f, 0f
                                )
                                preEq = DynamicsProcessing.Eq(
                                    false, false, 0
                                )
                                postEq = DynamicsProcessing.Eq(
                                    false, false, 0
                                )
                            })
                        .build()
                )
            }
            dpeEffect!!.hasControlListener = {
                calculateGain() // switch between DPE and setVolume as relevant
            }
            dpeEffect!!.audioSessionId = audioSessionId
        } else {
            if (isVolumeAvailable && !offloadEnabled) {
                if (dpeEffect != null) {
                    dpeEffect?.releaseSafe()
                    dpeEffect = null
                }
                if (volumeEffect != null)
                    return // we already have what we need
                volumeEffect = VolumeEffectWrapper(-100000)
                volumeEffect!!.hasControlListener = {
                    updateVolumeEffect()
                }
                volumeEffect!!.audioSessionId = audioSessionId
            } else {
                if (volumeEffect != null) {
                    volumeEffect?.releaseSafe()
                    volumeEffect = null
                }
                if (dpeEffect != null) {
                    dpeEffect?.releaseSafe()
                    dpeEffect = null
                }
                if (needToLogWhyNoEffect)
                    Log.i(TAG, "didn't init volume or dpe, e=$isVolumeAvailable " +
                            "E=$isDpeAvailable o=${isDpeAvailable && isDpeOffloadable} O=$offloadEnabled")
                needToLogWhyNoEffect = false
            }
        }
    }

    private fun canReuse(reuseFormat: Format): Boolean {
        val reuseTags = ReplayGainUtil.parse(reuseFormat)
        val mode: Mode
        val rgGain: Int
        val reduceGain: Boolean
        synchronized(rgAp) {
            mode = rgAp.mode
            rgGain = rgAp.rgGain
            reduceGain = rgAp.reduceGain
        }
        // we won't be called if offload state changes, one can't reuse audio track in that case
        val isOffload = Flags.TEST_RG_OFFLOAD ||
                format?.let { it.sampleMimeType != MimeTypes.AUDIO_RAW } == true ||
                reuseFormat.sampleMimeType != MimeTypes.AUDIO_RAW
        if (isOffload) {
            val hasDpe = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && dpeEffect?.hasControl == true
            if (!hasDpe)
                return true
            val calcGainAfter = ReplayGainUtil.calculateGain(
                reuseTags, mode, rgGain, reduceGain,
                ReplayGainUtil.RATIO
            )
            // DPE logic relies on flush() when tags change in a way that changes the audio.
            // (Use cached gain as mode may have changed without listener being modified, so a
            // re-calculation would give wrong results.)
            return lastAppliedGain == calcGainAfter
        } else {
            // ReplayGainAudioProcessor must be re-configured when compressor state changes.
            val compressorOnBefore = ReplayGainUtil.calculateGain(
                tags, mode, rgGain, reduceGain, ReplayGainUtil.RATIO
            )?.second != null
            val compressorOnAfter = ReplayGainUtil.calculateGain(
                reuseTags, mode, rgGain, reduceGain, ReplayGainUtil.RATIO
            )?.second != null
            return compressorOnBefore == compressorOnAfter
        }
    }

    private fun myOnReceiveBroadcast(intent: Intent) {
        if (intent.action == "android.media.VOLUME_CHANGED_ACTION") {
            onVolumeChanged() // The volume changed, notify Volume/DPE to avoid clipping.
        } else if (volumeEffect != null) {
            updateVolumeEffect() // Someone may have reset volume effect state, configure it again
        }
    }

    override fun onVolumeChanged(
        groupId: Int,
        flags: Int
    ) {
        // TODO use below class to find out which group id corresponds to music and only listen to
        //  those change events (or maybe not? we don't for broadcasts? should we, there, too?)
        // https://cs.android.com/android/platform/superproject/main/+/main:frameworks/base/media/java/android/media/audiopolicy/AudioProductStrategy.java;l=80?q=getAudioProductStrategies&ss=android%2Fplatform%2Fsuperproject%2Fmain
        Log.i(TAG, "volume changed: $groupId, $flags")
        // if null, there are no effects that need to be notified anyway
        handler?.post(::onVolumeChanged)
    }

    private fun onVolumeChanged() {
        if (dpeEffect != null) {
            // have to recalculate gain to avoid clipping if boost headroom just got too small
            calculateGain()
        } else if (volumeEffect != null) {
            updateVolumeEffect() // external volume change will reset volume effect
        }
    }

    private fun calculateGain() {
        val lastRgVolume = rgVolume
        // Nonchalantly borrow settings from ReplayGainAudioProcessor
        val mode: Mode
        val rgGain: Int
        val nonRgGain: Int
        val boostGainDb: Int
        val reduceGain: Boolean
        synchronized(rgAp) {
            mode = rgAp.mode
            rgGain = rgAp.rgGain
            nonRgGain = rgAp.nonRgGain
            boostGainDb = rgAp.boostGain
            reduceGain = rgAp.reduceGain
        }
        dpeEffect?.created = isDpeAvailable && isDpeOffloadable && offloadEnabled!!
                || boostGainDb > 0
        val useDpe = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && dpeEffect?.hasControl == true
        val isOffload = Flags.TEST_RG_OFFLOAD ||
                format?.let { it.sampleMimeType != MimeTypes.AUDIO_RAW } == true
        if (useDpe) {
            val enable = isOffload || boostGainDb > 0
            try {
                dpeEffect!!.effect!!.enabled = enable
            } catch (e: IllegalStateException) {
                Log.e(TAG, "dpe enable=$enable failed", e)
            }
        }
        val boostGainDbLimited =
            if (useDpe && boostGainDb > 0) {
                val headroomDb = getHeadroomDb()
                min(headroomDb, boostGainDb.toFloat())
            } else 0f
        if (isOffload) {
            val calcGain = ReplayGainUtil.calculateGain(
                tags, mode, rgGain, reduceGain || !useDpe,
                if (useDpe) ReplayGainUtil.RATIO else null
            )
            lastAppliedGain = calcGain
            val gain = calcGain?.first ?: ReplayGainUtil.dbToAmpl(nonRgGain.toFloat())
            val kneeThresholdDb = calcGain?.second
            rgVolume = if (useDpe) 1f else min(gain, 1f)
            try {
                if (useDpe) {
                    dpeEffect!!.effect!!.setInputGainAllChannelsTo(ReplayGainUtil.amplToDb(gain) + boostGainDbLimited)
                    dpeEffect!!.effect!!.setLimiterAllChannelsTo(
                        DynamicsProcessing.Limiter(
                            true, kneeThresholdDb != null, 0,
                            ReplayGainUtil.TAU_ATTACK * 1000f,
                            ReplayGainUtil.TAU_RELEASE * 1000f,
                            ReplayGainUtil.RATIO, kneeThresholdDb ?: 999999f, 0f
                        )
                    )
                }
            } catch (e: UnsupportedOperationException) {
                Log.e(TAG, "we raced with someone else about DPE and we lost", e)
            }
        } else {
            if (useDpe && boostGainDb > 0) {
                dpeEffect!!.effect!!.setInputGainAllChannelsTo(boostGainDbLimited)
                dpeEffect!!.effect!!.setLimiterAllChannelsTo(
                    DynamicsProcessing.Limiter(
                        true, false, 0,
                        ReplayGainUtil.TAU_ATTACK * 1000f,
                        ReplayGainUtil.TAU_RELEASE * 1000f,
                        ReplayGainUtil.RATIO, 999999f, 0f
                    )
                )
            }
            lastAppliedGain = null
            rgVolume = 1f // ReplayGainAudioProcessor will apply volume for non-offload
        }
        if (lastRgVolume != rgVolume) {
            // Only call setVolume() if data changed to avoid needlessly resetting Volume effect
            currentAudioOutput?.setVolumeInternal()
        }
    }

    // null = offload enabled changed
    private fun mySetAudioSessionId(id: Int?) {
        if (handler == null)
            handler = Handler(Looper.myLooper()!!)
        val offloadEnabled: Boolean
        synchronized(rgAp) {
            offloadEnabled = rgAp.offloadEnabled
        }
        this.offloadEnabled = offloadEnabled
        if (id != null && id != audioSessionId) {
            Log.i(TAG, "set session id to $id")
            audioSessionId = id
            dpeEffect?.audioSessionId = id
            volumeEffect?.audioSessionId = id
        }
        createEffectsIfNeeded()
    }

    private fun updateVolumeEffect() {
        if (volumeEffect == null) return
        val boostGainDb: Int
        synchronized(rgAp) {
            boostGainDb = rgAp.boostGain
        }
        volumeEffect!!.created = boostGainDb > 0
        if (!volumeEffect!!.hasControl /* implied: || boostGainDb <= 0 */) return
        try {
            val curVolumeDb = getCurrentMixerVolume()
            try {
                volumeEffect!!.effect!!.enabled = curVolumeDb != null
            } catch (e: IllegalStateException) {
                Log.e(TAG, "volume enable failed", e)
            }
            if (curVolumeDb == null) return
            val theVolume = min(
                volumeEffect!!.effect!!.maxLevel.toInt().toFloat(),
                (curVolumeDb + ReplayGainUtil.amplToDb(currentAudioOutput?.volume ?: 1f) +
                        boostGainDb) * 100f
            ).toInt().toShort()
            repeat(20) { // yes, this is stupid.
                volumeEffect!!.effect!!.level = theVolume
            }
        } catch (e: Throwable) {
            Log.e(TAG, "failed to update volume effect state", e)
        }
    }

    override fun release() {
        synchronized(rgAp) {
            rgAp.settingsChangedListener = null
            rgAp.boostGainChangedListener = null
            rgAp.offloadEnabledChangedListener = null
        }
        dpeEffect?.releaseSafe()
        dpeEffect = null
        volumeEffect?.releaseSafe()
        volumeEffect = null
        context.unregisterReceiver(receiver)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                AudioSystemHiddenApi.removeVolumeCallback(context, this)
            } catch (e: Exception) {
                Log.w(TAG, "failed to remove volume cb", e)
            }
        }
        super.release()
    }

    private fun getHeadroomDb(): Float {
        // The headroom is the negative master*stream*shaper volume. However as shapers are
        // inherently temporary, and completely controlled only by us, we can ignore them here.
        val masterVolume = AudioSystemHiddenApi.getMasterVolume()
        val masterBalance = AudioSystemHiddenApi.getMasterBalance()
        if (masterVolume != null && masterVolume != 1f &&
            masterBalance != null && masterBalance != 0.5f
        ) {
            // TODO: this could actually adjust computed headroom instead of bailing. But it'd need
            //  good testing first.
            Log.w(TAG, "unsupported master config v=$masterVolume b=$masterBalance")
            return 0f
        }
        val headroomDb = -(getCurrentMixerVolume() ?: 0f)
        if (headroomDb !in 0f..16f) {
            Log.e(TAG, "had to limit headroom db $headroomDb")
            return headroomDb.coerceIn(0f, 16f) // avoid getting insanely loud due to a bug.
        }
        return headroomDb
    }

    // To get the real volume of mixer taking into account absolute volume:
    // - 15 QPR0 and earlier: use AudioFlinger.streamVolume() to get volume after any prescale or
    //                        force to max done in java (A2DP/HDMI/LEA/ASHA). Returns dB since M.
    //  also, just on 15 QPR0, getStreamVolumeDb(publicApiIndex) will return real volume (ie 0dB) for
    //  A2DP/LEA/ASHA, but not HDMI. but can't differentiate between 15 QPR0 and 15 QPR1 in public
    //  API so this is not useful fallback for case where private API bypass somehow ends up broken.
    // - 15 QPR1 and later: HDMI can no longer be detected at all, so got to be pessimistic.
    //   - 15 QPR1: have to apply adjustDeviceAttenuationForAbsVolume(), ie force 0dB except if the
    //              index is zero and device is not BLE broadcast, then min volume dB, in app code
    //              based on the result of isAbsoluteVolume().
    //   - 15 QPR2: getOutputForAttr() returns real volume as amplification, but it's reserved for
    //              AudioFlinger - no luck here. do same as QPR1.
    // Alternatively, to avoid pessimism on 15 QPR1 and later, if Volume is offloadable (or offload
    // is disabled) we can create a stopped mixed track (mustn't be offload to avoid wasting
    // resources) and Volume effect and read Volume.level property.
    // TODO: Poweramp does something like this in AbsVolDetectorViaVolume but I don't understand it.
    //  How does it work, and is it really worth it?
    // If hidden API is not available, we have to be pessimistic and assume no prescale and apply
    // force max based on result of isAbsoluteVolume().
    private fun getCurrentMixerVolume(): Float? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA) { // until incl 15 QPR0
            val ao = currentAudioOutput?.ao
            var output: Int? = lastOutput
            if (ao != null) {
                output = ao.getOutputPort()
                lastOutput = output
            }
            if (output != null) {
                val streamVolume = AudioSystemHiddenApi.getStreamVolume(
                    AudioManager.STREAM_MUSIC, output
                )
                if (streamVolume != null) {
                    return streamVolume // streamVolume is -96f..0f dB
                }
            }
        }
        // TODO: expose a2dp/cec overrides
        if (deviceType == null || isAbsoluteVolume(deviceType!!)) {
            return null
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            // TODO: this could support O MR1 with AudioSystem java
            val maxIndex =
                AudioManagerCompat.getStreamMaxVolume(audioManager, C.STREAM_TYPE_MUSIC)
            val curIndex = AudioManagerCompat.getStreamVolume(audioManager, C.STREAM_TYPE_MUSIC)
            val minIndex =
                AudioManagerCompat.getStreamMinVolume(audioManager, C.STREAM_TYPE_MUSIC)
            val minVolumeDb =
                max(
                    audioManager.getStreamVolumeDb(
                        AudioManager.STREAM_MUSIC, minIndex,
                        deviceType!!
                    ), -96f
                )
            var maxVolumeDb = audioManager.getStreamVolumeDb(
                AudioManager.STREAM_MUSIC, maxIndex,
                deviceType!!
            )
            var curVolumeDb = max(
                audioManager.getStreamVolumeDb(
                    AudioManager.STREAM_MUSIC, curIndex,
                    deviceType!!
                ), -96f
            )
            if (maxVolumeDb - minVolumeDb == 1f && curVolumeDb <= 1f && curVolumeDb >= 0f) {
                maxVolumeDb = ReplayGainUtil.amplToDb(maxVolumeDb)
                curVolumeDb = ReplayGainUtil.amplToDb(curVolumeDb)
            }
            return -(maxVolumeDb - curVolumeDb)
        }
        // We have no way left to know.
        return null
    }

    private fun isAbsoluteVolume(
        deviceType: Int,
        isA2dpAbsoluteVolumeOff: Boolean = false,
        isHdmiCecVolumeOff: Boolean = false
    ): Boolean {
        // TODO: try detecting absence of bluetooth absolute volume using old AVRCP (oreo era) class
        // LEA having abs vol is a safe assumption, as LEA absolute volume is forced. Same for ASHA.
        return !isA2dpAbsoluteVolumeOff && deviceType == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                !isHdmiCecVolumeOff && (deviceType == AudioDeviceInfo.TYPE_LINE_DIGITAL ||
                deviceType == AudioDeviceInfo.TYPE_HDMI ||
                deviceType == AudioDeviceInfo.TYPE_HDMI_ARC) ||
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                deviceType == AudioDeviceInfo.TYPE_HEARING_AID ||
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                ((Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                        && deviceType == AudioDeviceInfo.TYPE_BLE_BROADCAST) ||
                        deviceType == AudioDeviceInfo.TYPE_BLE_SPEAKER ||
                        deviceType == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                        !isHdmiCecVolumeOff && deviceType == AudioDeviceInfo.TYPE_HDMI_EARC)
    }
}
