/*
 *     Copyright (C) 2024 Akane Foundation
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

package org.akanework.gramophone.logic

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.bluetooth.BluetoothCodecStatus
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.media.AudioManager
import android.media.AudioDeviceInfo
import android.media.audiofx.AudioEffect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.provider.MediaStore
import androidx.concurrent.futures.CallbackToFutureAdapter
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.core.content.edit
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.DeviceInfo
import androidx.media3.common.Format
import androidx.media3.common.HeartRating
import androidx.media3.common.IllegalSeekPositionException
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Rating
import androidx.media3.common.Timeline
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.util.BitmapLoader
import androidx.media3.common.util.Log
import androidx.media3.common.util.Util
import androidx.media3.common.util.Util.isBitmapFactorySupportedMimeType
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.util.EventLogger
import androidx.media3.extractor.mp3.Mp3Extractor
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSession.MediaItemsWithStartPosition
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import androidx.media3.session.addToCommandQueueThenFlush
import androidx.preference.PreferenceManager
import androidx.media3.session.CacheBitmapLoader
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaBrowser
import androidx.media3.session.MediaController
import androidx.media3.session.MediaConstants
import coil3.BitmapImage
import coil3.imageLoader
import coil3.request.ImageRequest
import coil3.request.allowHardware
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.guava.future
import kotlinx.coroutines.guava.await
import org.akanework.gramophone.R
import org.akanework.gramophone.logic.ui.MeiZuLyricsMediaNotificationProvider
import org.akanework.gramophone.logic.ui.isManualNotificationUpdate
import org.akanework.gramophone.logic.utils.AmpdacCall
import org.akanework.gramophone.logic.utils.AmpdacLog
import org.akanework.gramophone.logic.utils.AmpdacUsb
import org.akanework.gramophone.logic.utils.exoplayer.AmpdacAudioOutput
import org.akanework.gramophone.logic.utils.AfFormatInfo
import org.akanework.gramophone.logic.utils.AfFormatTracker
import org.akanework.gramophone.logic.utils.AudioTrackInfo
import org.akanework.gramophone.logic.utils.BtCodecInfo
import org.akanework.gramophone.logic.utils.CircularShuffleOrder
import org.akanework.gramophone.logic.utils.Flags
import org.akanework.gramophone.logic.utils.LastPlayedManager
import org.akanework.gramophone.logic.utils.LrcUtils.LrcParserOptions
import org.akanework.gramophone.logic.utils.LrcUtils.extractAndParseLyrics
import org.akanework.gramophone.logic.utils.LrcUtils.loadAndParseLyricsFile
import org.akanework.gramophone.logic.utils.MediaItemList
import org.akanework.gramophone.logic.utils.ReplayGainAudioProcessor
import org.akanework.gramophone.logic.utils.ReplayGainUtil
import org.akanework.gramophone.logic.utils.SemanticLyrics

import org.akanework.gramophone.logic.utils.exoplayer.EndedWorkaroundPlayer
import org.akanework.gramophone.logic.utils.exoplayer.GramophoneExtractorsFactory
import org.akanework.gramophone.logic.utils.exoplayer.GramophoneMediaSourceFactory
import org.akanework.gramophone.logic.utils.exoplayer.GramophoneRenderFactory
import org.akanework.gramophone.ui.AudioPreviewActivity
import org.akanework.gramophone.ui.LyricWidgetProvider
import org.akanework.gramophone.ui.MainActivity
import org.akanework.gramophone.ui.fragments.compose.MqState.Companion.CLIENT_QB_REFRESH_ALL
import org.akanework.gramophone.ui.fragments.compose.MqState.Companion.CLIENT_QB_REFRESH_CLEAR
import org.akanework.gramophone.ui.fragments.compose.MqState.Companion.CLIENT_QB_REFRESH_ITEM
import org.akanework.gramophone.ui.fragments.compose.MqState.Companion.CLIENT_QB_REFRESH_LIST
import org.akanework.gramophone.ui.fragments.compose.MqState.Companion.CLIENT_QB_REFRESH_QUEUES
import org.nift4.mediastorecompat.MediaStoreCompat
import uk.akane.libphonograph.dynamicitem.Favorite
import uk.akane.libphonograph.items.albumId
import uk.akane.libphonograph.manipulator.ItemManipulator
import uk.akane.libphonograph.manipulator.PlaylistSerializer
import uk.akane.libphonograph.manipulator.PlaylistSerializer.Entry
import java.util.concurrent.Executor
import kotlin.collections.emptyList
import kotlin.collections.map
import kotlin.collections.plus
import kotlin.random.Random


/**
 * [GramophonePlaybackService] is a server service.
 * It's using exoplayer2 as its player backend.
 */
class GramophonePlaybackService : MediaLibraryService(), MediaSessionService.Listener,
    MediaLibrarySession.Callback, Player.Listener, AnalyticsListener,
    SharedPreferences.OnSharedPreferenceChangeListener {

    companion object {
        private const val TAG = "GramoPlaybackService"
        const val NOTIFY_CHANNEL_ID = "serviceFgsError"
        const val NOTIFY_ID = 1
        private const val FAVE_ID = 2
        private const val PENDING_INTENT_SESSION_ID = 0
        const val PENDING_INTENT_NOTIFY_ID = 1
        const val PENDING_INTENT_WIDGET_ID = 2
        const val PENDING_INTENT_FAVE_ID = 3

        /** True after the user presses pause, until they press play themselves. */
        @Volatile
        var userPaused = false

        /**
         * False until the on-screen player starts playback in this process.
         * Opening the app must not treat a system or notification resume as Play.
         */
        @Volatile
        var playbackStartedByUser = false

        /**
         * The TV launcher can deliver the OK that opened the app as a click on
         * Play or on the first song. Ignore Play until that launch input is gone.
         */
        private const val LAUNCH_GUARD_MS = 1_200L
        @Volatile
        private var launchGuardUntil = 0L

        fun armLaunchGuard() {
            launchGuardUntil = SystemClock.elapsedRealtime() + LAUNCH_GUARD_MS
        }

        fun launchGuardActive(): Boolean {
            return SystemClock.elapsedRealtime() < launchGuardUntil
        }

        /** True while any activity of this process is started (visible). */
        @Volatile
        var appInForeground = false

        /** True while one of our activities is resumed, not merely visible underneath another window. */
        @Volatile
        var appInteractive = false

        /** True while the visible player is sharing the screen with another app. */
        @Volatile
        var appInMultiWindow = false

        fun onAppVisibility(foreground: Boolean) {
            appInForeground = foreground
            val service = instanceForWidgetAndLyricsOnly
            service?.syncUsbToVisibility()
        }

        fun onAppInteractive(interactive: Boolean) {
            appInteractive = interactive
            instanceForWidgetAndLyricsOnly?.syncUsbToVisibility()
        }

        fun onMultiWindow(inMultiWindow: Boolean) {
            if (appInMultiWindow == inMultiWindow) return
            appInMultiWindow = inMultiWindow
            instanceForWidgetAndLyricsOnly?.syncUsbToVisibility()
        }

        fun refreshUsbHold() {
            instanceForWidgetAndLyricsOnly?.syncUsbToVisibility()
        }

        /**
         * A phone keeps the DAC while music is actually playing in the
         * background. A television or a set-top box has no such session:
         * leaving the player is closing it, and the USB interface has to
         * come back to the system. Otherwise the kernel driver stays
         * detached until the DAC is unplugged.
         */
        fun keepsDacWhenInBackground(context: Context): Boolean {
            val pm = context.packageManager
            val ui = context.resources.configuration.uiMode and
                Configuration.UI_MODE_TYPE_MASK
            if (ui == Configuration.UI_MODE_TYPE_TELEVISION ||
                ui == Configuration.UI_MODE_TYPE_APPLIANCE ||
                ui == Configuration.UI_MODE_TYPE_DESK ||
                pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK) ||
                pm.hasSystemFeature("android.hardware.type.television")
            ) {
                return false
            }
            val characteristics = systemProperty("ro.build.characteristics")
            if (characteristics.split(',').any {
                    val item = it.trim()
                    item == "tv" || item == "tablet"
                }
            ) {
                return false
            }
            val hardware = systemProperty("ro.hardware")
            if (hardware.contains("amlogic") || hardware.contains("rockchip")) return false
            return pm.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)
        }

        private fun systemProperty(key: String): String {
            return try {
                val clazz = Class.forName("android.os.SystemProperties")
                val get = clazz.getMethod("get", String::class.java)
                get.invoke(null, key) as? String ?: ""
            } catch (_: Throwable) {
                ""
            }
        }

        /** Back or otherwise leaving the activity. Keep a minimized player that is still playing. */
        fun onMainActivityClosed() {
            // The USB permission dialog covers the player and this box reports
            // that as leaving. The answer has not been given yet, so the play
            // request stays alive until the user chooses Yes or No.
            if (AmpdacUsb.awaitingPermission) return
            userPaused = true
            instanceForWidgetAndLyricsOnly?.stopAfterUserClosed()
        }

        const val PREF_SUPPRESS_AUTOPLAY = "suppress_auto_play"

        const val SERVICE_SET_TIMER = "set_timer"
        const val SERVICE_QUERY_TIMER = "query_timer"
        const val SERVICE_GET_AUDIO_FORMAT = "get_audio_format"
        const val SERVICE_GET_LYRICS = "get_lyrics"
        const val SERVICE_TIMER_CHANGED = "changed_timer"
        const val SERVICE_SET_MEDIA_ITEMS_SEAMLESSLY = "set_media_items_seamlessly"
        const val SERVICE_SET_MEDIA_ITEMS_ATOMIC = "set_media_items_atomic"

        const val SERVICE_QB_GET_INACTIVE_LIST = "qb_get_inactive_list"
        const val SERVICE_QB_LOAD_QUEUE = "qb_load"
        const val SERVICE_QB_GET_QUEUE_FOR_UI = "qb_get_queue_for_ui"
        const val SERVICE_QB_DEL = "qb_delete"
        const val SERVICE_QB_REORDER = "qb_reorder"
        const val SERVICE_QB_PIN_QUEUE = "qb_pin_queue"
        const val SERVICE_QB_UNPIN_QUEUE = "qb_unpin_queue"
        const val SERVICE_QB_RENAME_QUEUE = "qb_rename"

        const val SERVICE_QB_AGE = "qb_age"

        var instanceForWidgetAndLyricsOnly: GramophonePlaybackService? = null
    }

    private var lastSessionId = 0
    private val internalPlaybackThread =
        HandlerThread("ExoPlayer:Playback", Process.THREAD_PRIORITY_AUDIO)
    private var mediaSession: MediaLibrarySession? = null
    val endedWorkaroundPlayer
        get() = mediaSession?.player as EndedWorkaroundPlayer?

    private lateinit var libraryTreeLoader: LibraryTreeLoader

    private var controller: MediaBrowser? = null
    lateinit var qb: QueueBoard
    private val sendLyrics = Runnable { scheduleSendingLyrics(false) }
    var lyrics: SemanticLyrics? = null
        private set
    val syncedLyrics
        get() = lyrics as? SemanticLyrics.SyncedLyrics
    private lateinit var customCommands: List<CommandButton>
    private lateinit var handler: Handler
    private var foreignPlayback = false
    private var foreignPlaybackEndedAt = 0L
    private var watchingForeignPlayback = false
    private var closingTask = false
    private var releasingOnLeave = false
    private lateinit var mainExecutor: Executor
    private lateinit var playbackHandler: Handler
    private lateinit var nm: NotificationManagerCompat
    private lateinit var lastPlayedManager: LastPlayedManager
    private lateinit var prefs: SharedPreferences
    private var lastSentHighlightedLyric: String? = null
    private var lastSentNotificationLyric: String? = null
    private lateinit var afFormatTracker: AfFormatTracker
    private lateinit var rgAp: ReplayGainAudioProcessor
    private var rgMode = 0 // 0 = disabled, 1 = track, 2 = album, 3 = smart
    private var updatedLyricAtLeastOnce = false
    private val downstreamFormat = hashSetOf<Pair<Any, Pair<Int, Format>>>()
    private val pendingDownstreamFormat = hashSetOf<Pair<Any, Pair<Int, Format>>>()
    private var afTrackFormat: Pair<Any, AfFormatInfo>? = null
    private val pendingAfTrackFormats = hashMapOf<Any, AfFormatInfo>()
    private var audioSinkInputFormat: Format? = null
    private var audioTrackInfo: AudioTrackInfo? = null
    private var audioTrackInfoCounter = 0
    private var audioTrackReleaseCounter = 0

    // only used for formats where this is significant for quality, but not in header (opus)
    private var bitrate: Int? = null
    private var btInfo: BtCodecInfo? = null
    private var proxy: BtCodecInfo.Companion.Proxy? = null
    private val scope = CoroutineScope(Dispatchers.Main)
    private val lastPlaylistLoaded = CompletableDeferred<Unit>()
    private val lyricsFetcher = CoroutineScope(Dispatchers.IO.limitedParallelism(1))
    private val bitrateFetcher = CoroutineScope(Dispatchers.IO.limitedParallelism(1))

    private fun getRepeatCommand() =
        when (controller!!.repeatMode) {
            Player.REPEAT_MODE_OFF -> customCommands[2]
            Player.REPEAT_MODE_ALL -> customCommands[3]
            Player.REPEAT_MODE_ONE -> customCommands[4]
            else -> throw IllegalArgumentException()
        }

    private fun getShufflingCommand() =
        if (controller!!.shuffleModeEnabled)
            customCommands[1]
        else
            customCommands[0]

    private fun getFavoriteCommand(): CommandButton {
        val isFavorite = (controller?.currentMediaItem?.mediaMetadata?.userRating as? HeartRating)?.isHeart == true
        return if (isFavorite) {
            customCommands[6]
        } else {
            customCommands[5]
        }
    }

    private val timer: Runnable = Runnable {
        if (timerPauseOnEnd) {
            endedWorkaroundPlayer!!.exoPlayer.pauseAtEndOfMediaItems = true
        } else {
            controller!!.pause()
        }
        timerDuration = null
    }
    private var timerPauseOnEnd = false
    private var timerDuration: Long? = null
        set(value) {
            field = value
            if (value != null && value > 0) {
                handler.postDelayed(timer, value - SystemClock.elapsedRealtime())
            } else {
                handler.removeCallbacks(timer)
            }
            mediaSession!!.broadcastCustomCommand(
                SessionCommand(SERVICE_TIMER_CHANGED, Bundle.EMPTY),
                Bundle.EMPTY
            )
        }

    private val seekReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val to =
                intent.extras?.getLong("seekTo", C.INDEX_UNSET.toLong()) ?: C.INDEX_UNSET.toLong()
            if (to != C.INDEX_UNSET.toLong())
                controller?.seekTo(to)
        }
    }

    private val btReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action.equals("android.bluetooth.a2dp.profile.action.CODEC_CONFIG_CHANGED") &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.O /* before 8, only sbc was supported */
            ) {
                btInfo = BtCodecInfo.fromCodecConfig(
                    @SuppressLint("NewApi") IntentCompat.getParcelableExtra(
                        intent,
                        "android.bluetooth.extra.CODEC_STATUS",
                        BluetoothCodecStatus::class.java
                    )?.codecConfig
                )
                Log.d(TAG, "new bluetooth codec config $btInfo")
            }
        }
    }

    override fun onCreate() {
        Log.i(TAG, "+onCreate()")
        super.onCreate()
        instanceForWidgetAndLyricsOnly = this
        internalPlaybackThread.start()
        playbackHandler = Handler(internalPlaybackThread.looper)
        handler = Handler(Looper.getMainLooper())
        AmpdacUsb.onPermissionGranted = {
            handler.post {
                val player = endedWorkaroundPlayer ?: return@post
                Log.i(TAG, "USB permission granted, playWhenReady=${player.playWhenReady}")
                AmpdacLog.log("USB permission granted, playWhenReady=${player.playWhenReady}")
                // A delayed permission result must not undo an explicit pause.
                if (userPaused || !AmpdacUsb.playAsked || !AmpdacUsb.enabled(this)) return@post
                if (player.playerError != null ||
                    player.playbackState == Player.STATE_IDLE
                ) {
                    player.prepare()
                }
                player.play()
                playbackHandler.post {
                    // Pause during the KA17 open must win over this retry.
                    if (!userPaused) AmpdacAudioOutput.retryOpen()
                }
            }
        }
        AmpdacUsb.onPermissionDenied = {
            handler.post {
                Log.i(TAG, "USB permission refused, playback stays stopped")
                AmpdacLog.log("USB permission refused, playback stays stopped")
                userPaused = true
                endedWorkaroundPlayer?.pause()
            }
        }
        AmpdacUsb.watch(this)
        mainExecutor = ContextCompat.getMainExecutor(this)
        nm = NotificationManagerCompat.from(this)
        prefs = PreferenceManager.getDefaultSharedPreferences(applicationContext)
        // A fresh process must not resume audio. Only the in-app button or the
        // notification play control may clear this.
        userPaused = true
        playbackStartedByUser = false
        AmpdacUsb.playAsked = false
        armLaunchGuard()
        AmpdacLog.log("service start usb=${AmpdacUsb.enabled(this)}")
        Log.i(TAG, "USB background hold=${keepsDacWhenInBackground(this)}")
        qb = QueueBoard(this)
        setListener(this)
        setMediaNotificationProvider(
            MeiZuLyricsMediaNotificationProvider(this) { lastSentHighlightedLyric }
        )
        setForegroundServiceTimeoutMs(120000)
        setShowNotificationForEmptyPlayer(SHOW_NOTIFICATION_FOR_EMPTY_PLAYER_AFTER_STOP_OR_ERROR)
        nm.createNotificationChannel(
            NotificationChannelCompat.Builder(
                NOTIFY_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_HIGH
            ).apply {
                setName(getString(R.string.error_in_bg))
                setVibrationEnabled(true)
                setVibrationPattern(longArrayOf(0L, 200L))
                setLightsEnabled(false)
                setShowBadge(false)
                setSound(null, null)
            }.build()
        )

        customCommands =
            listOf(
                CommandButton.Builder(CommandButton.ICON_SHUFFLE_OFF) // shuffle currently disabled, click will enable
                    .setDisplayName(getString(R.string.shuffle))
                    .setPlayerCommand(Player.COMMAND_SET_SHUFFLE_MODE, true)
                    .build(),
                CommandButton.Builder(CommandButton.ICON_SHUFFLE_ON) // shuffle currently enabled, click will disable
                    .setDisplayName(getString(R.string.shuffle))
                    .setPlayerCommand(Player.COMMAND_SET_SHUFFLE_MODE, false)
                    .build(),
                CommandButton.Builder(CommandButton.ICON_REPEAT_OFF) // repeat currently disabled, click will repeat all
                    .setDisplayName(getString(R.string.repeat_mode))
                    .setPlayerCommand(Player.COMMAND_SET_REPEAT_MODE, Player.REPEAT_MODE_ALL)
                    .build(),
                CommandButton.Builder(CommandButton.ICON_REPEAT_ALL) // repeat all currently enabled, click will repeat one
                    .setDisplayName(getString(R.string.repeat_mode))
                    .setPlayerCommand(Player.COMMAND_SET_REPEAT_MODE, Player.REPEAT_MODE_ONE)
                    .build(),
                CommandButton.Builder(CommandButton.ICON_REPEAT_ONE) // repeat one currently enabled, click will disable
                    .setDisplayName(getString(R.string.repeat_mode))
                    .setPlayerCommand(Player.COMMAND_SET_REPEAT_MODE, Player.REPEAT_MODE_OFF)
                    .build(),
                CommandButton.Builder(CommandButton.ICON_HEART_UNFILLED) // not favorite, click will favorite
                    .setDisplayName(getString(R.string.favorite))
                    .setSessionCommand(SessionCommand(SessionCommand.COMMAND_CODE_SESSION_SET_RATING), HeartRating(true))
                    .build(),
                CommandButton.Builder(CommandButton.ICON_HEART_FILLED) // favorite, click will unfavorite
                    .setDisplayName(getString(R.string.unfavorite))
                    .setSessionCommand(SessionCommand(SessionCommand.COMMAND_CODE_SESSION_SET_RATING), HeartRating(false))
                    .build(),
            )
        afFormatTracker = AfFormatTracker(this, playbackHandler, handler)
        afFormatTracker.formatChangedCallback = { format, period ->
            if (period != null) {
                handler.post {
                    val currentPeriod = endedWorkaroundPlayer?.exoPlayer?.currentPeriodIndex
                        ?.takeIf { it != C.INDEX_UNSET && (endedWorkaroundPlayer?.exoPlayer
                            ?.currentTimeline?.periodCount ?: 0) > it }?.let {
                                endedWorkaroundPlayer!!.exoPlayer.currentTimeline
                                    .getUidOfPeriod(it) }
                    if (currentPeriod != period) {
                        if (format != null) {
                            pendingAfTrackFormats[period] = format
                        } else {
                            pendingAfTrackFormats.remove(period)
                        }
                    } else {
                        afTrackFormat = format?.let { period to it }
                        mediaSession?.broadcastCustomCommand(
                            SessionCommand(SERVICE_GET_AUDIO_FORMAT, Bundle.EMPTY),
                            Bundle.EMPTY
                        )
                    }
                }
            } else {
                Log.e(TAG, "mediaPeriodId is NULL in formatChangedCallback!!")
            }
        }
        rgAp = ReplayGainAudioProcessor()
        prefs.registerOnSharedPreferenceChangeListener(this)
        onSharedPreferenceChanged(prefs, null) // read initial values
        val player = EndedWorkaroundPlayer(
            this,
            prefs,
            exoPlayer = ExoPlayer.Builder(
                this,
                GramophoneRenderFactory(
                    this, rgAp, this::onAudioSinkInputFormatChanged,
                    afFormatTracker::setAudioSink
                )
                    .setEnableHighResolutionPcmOutput(true)
                    .setEnableDecoderFallback(true)
                    .setEnableAudioOutputPlaybackParameters(true)
                    .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER),
                GramophoneMediaSourceFactory(
                    DefaultDataSource.Factory(this),
                    GramophoneExtractorsFactory().also {
                        it.setConstantBitrateSeekingEnabled(true)
                        it.setMp3ExtractorFlags(Mp3Extractor.FLAG_ENABLE_INDEX_SEEKING)
                    })
            )
                .setWakeMode(C.WAKE_MODE_LOCAL)
                .setAudioAttributes(
                    AudioAttributes
                        .Builder()
                        .setUsage(C.USAGE_MEDIA)
                        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                        .build(), true
                )
                .setHandleAudioBecomingNoisy(true)
                .setTrackSelector(DefaultTrackSelector(this).apply {
                    setParameters(
                        buildUponParameters()
                        .setAllowInvalidateSelectionsOnRendererCapabilitiesChange(true)
                        .setAudioOffloadPreferences(
                            TrackSelectionParameters.AudioOffloadPreferences.Builder()
                                .apply {
                                    val config =
                                        prefs.getStringStrict("offload", "0")?.toIntOrNull()
                                    if (config != null && config > 0 && Flags.OFFLOAD) {
                                        rgAp.setOffloadEnabled(true)
                                        setAudioOffloadMode(TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_ENABLED)
                                        setIsGaplessSupportRequired(config == 2)
                                    }
                                }
                                .build()))
                })
                .setPlaybackLooper(internalPlaybackThread.looper)
                .build(),
            { lyrics },
            queueBoard = qb,
            getNotificationLyric = { lastSentNotificationLyric }
        )
        player.exoPlayer.addAnalyticsListener(EventLogger())
        player.exoPlayer.addAnalyticsListener(afFormatTracker)
        player.exoPlayer.addAnalyticsListener(this)
        player.exoPlayer.setShuffleOrder(CircularShuffleOrder(player, 0, 0, Random.nextLong()))
        // Fresh process stays paused. Play is the only command that may ask for the DAC.
        player.pause()
        AmpdacCall.watch(this, player)
        lastPlayedManager = LastPlayedManager(this, player)
        lastPlayedManager.allowSavingState = false
        libraryTreeLoader = LibraryTreeLoader(
            this,
            gramophoneApplication,
            lifecycleScope,
            prefs
        )

        mediaSession =
            MediaLibrarySession
                .Builder(this, player, this)
                // CacheBitmapLoader is required for MeiZuLyricsMediaNotificationProvider
                .setBitmapLoader(CacheBitmapLoader(object : BitmapLoader {
                    // Coil-based bitmap loader to reuse Coil's caching and to make sure we use
                    // the same cover art as the rest of the app, ie MediaStore's cover

                    private val limit by lazy { MediaSession.getBitmapDimensionLimit(this@GramophonePlaybackService) }

                    // the suppression is correct, we want identity of the byte array as it will
                    // stay the same over one song's lifetime
                    @Suppress("KotlinArrayHashCode")
                    override fun decodeBitmap(data: ByteArray): ListenableFuture<Bitmap> {
                        return CallbackToFutureAdapter.getFuture { completer ->
                            imageLoader.enqueue(
                                ImageRequest.Builder(this@GramophonePlaybackService)
                                    .data(data)
                                    .memoryCacheKey(data.hashCode().toString())
                                    .size(limit, limit)
                                    .allowHardware(false)
                                    .target(
                                        onStart = { _ ->
                                            // We don't need or want a placeholder.
                                        },
                                        onSuccess = { result ->
                                            completer.set((result as BitmapImage).bitmap)
                                        },
                                        onError = { _ ->
                                            completer.setException(
                                                Exception(
                                                    "coil onError called for byte array"
                                                )
                                            )
                                        }
                                    )
                                    .build())
                                .also {
                                    completer.addCancellationListener(
                                        { it.dispose() },
                                        mainExecutor
                                    )
                                }
                            "coil load for ${data.hashCode()}"
                        }
                    }

                    override fun loadBitmap(
                        uri: Uri
                    ): ListenableFuture<Bitmap> {
                        return CallbackToFutureAdapter.getFuture { completer ->
                            imageLoader.enqueue(
                                ImageRequest.Builder(this@GramophonePlaybackService)
                                    .data(uri)
                                    .size(limit, limit)
                                    .allowHardware(false)
                                    .target(
                                        onStart = { _ ->
                                            // We don't need or want a placeholder.
                                        },
                                        onSuccess = { result ->
                                            completer.set((result as BitmapImage).bitmap)
                                        },
                                        onError = { _ ->
                                            completer.setException(
                                                Exception(
                                                    "coil onError called" +
                                                            " (normal if no album art exists)"
                                                )
                                            )
                                        }
                                    )
                                    .build())
                                .also {
                                    completer.addCancellationListener(
                                        { it.dispose() },
                                        mainExecutor
                                    )
                                }
                            "coil load for $uri"
                        }
                    }

                    override fun supportsMimeType(mimeType: String): Boolean {
                        return isBitmapFactorySupportedMimeType(mimeType)
                    }

                    override fun loadBitmapFromMetadata(metadata: MediaMetadata): ListenableFuture<Bitmap>? {
                        return metadata.artworkUri?.let { loadBitmap(it) }
                    }
                }))
                .setSessionActivity(
                    PendingIntent.getActivity(
                        this,
                        PENDING_INTENT_SESSION_ID,
                        Intent(this, MainActivity::class.java),
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                    )
                )
                .setSystemUiPlaybackResumptionOptIn(false)
                // Workaround for AA bug where content cannot be scrolled (androidx/media#2192)
                .setPeriodicPositionUpdateEnabled(false)
                .build()
        addSession(mediaSession!!)
        controller = MediaBrowser.Builder(this, mediaSession!!.token).buildAsync().get()
        controller!!.addListener(this)
        if (controller!!.audioSessionId != C.AUDIO_SESSION_ID_UNSET) {
            onAudioSessionIdChanged(controller!!.audioSessionId)
        }
        ContextCompat.registerReceiver(
            this,
            seekReceiver,
            IntentFilter("$packageName.SEEK_TO"),
            @SuppressLint("WrongConstant") // why is this needed?
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        ContextCompat.registerReceiver(
            this,
            btReceiver,
            IntentFilter("android.bluetooth.a2dp.profile.action.CODEC_CONFIG_CHANGED"),
            @SuppressLint("WrongConstant") // why is this needed?
            ContextCompat.RECEIVER_EXPORTED
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O /* before 8, only sbc was supported */) {
            proxy = BtCodecInfo.getCodec(this) {
                Log.d(TAG, "first bluetooth codec config $btInfo")
                btInfo = it
                mediaSession?.broadcastCustomCommand(
                    SessionCommand(SERVICE_GET_AUDIO_FORMAT, Bundle.EMPTY),
                    Bundle.EMPTY
                )
            }
        }
        scope.launch {
            lastPlayedManager.restore { items ->
                if (mediaSession == null) return@restore
                if (items != null) {
                    val list = mapMediaItemsForFavorites(items.items.mediaItems)
                    withContext(Dispatchers.Main) {
                        if (lastPlayedManager.allowSavingState)
                            return@withContext // media items were already applied to player
                        try {
                            if (list.size >= items.items.startIndex) {
                                endedWorkaroundPlayer?.setMediaItems(
                                    list,
                                    items.items.startIndex,
                                    items.items.startPositionMs,
                                    items.title,
                                    false, /* TODO(MQ) */
                                    true, /* TODO(MQ) */
                                    items.isEnded,
                                    items.repeatMode,
                                    items.shuffle,
                                    items.seed,
                                    items.playbackParameters,
                                )
                            } else {
                                endedWorkaroundPlayer?.setMediaItems(
                                    list,
                                    C.INDEX_UNSET,
                                    C.TIME_UNSET,
                                    items.title,
                                    false, /* TODO(MQ) */
                                    true, /* TODO(MQ) */
                                    items.isEnded,
                                    items.repeatMode,
                                    items.shuffle,
                                    items.seed,
                                    items.playbackParameters,
                                )
                                Log.w(TAG, "failed to restore index")
                            }
                        } catch (e: IllegalSeekPositionException) {
                            Log.e(TAG, "failed to restore", e)
                        }
                        // Prefill stays silent and the DAC stays closed until play().
                        endedWorkaroundPlayer?.prepare()
                    }
                } else
                    lastPlaylistLoaded.complete(Unit)
            }
        }
        scope.launch(Dispatchers.Default) {
            lastPlaylistLoaded.await()
            gramophoneApplication.reader.songListFlow.collect { songs ->
                withContext(Dispatchers.Main) {
                    applyCueSplit(songs)
                }
            }
        }
        scope.launch(Dispatchers.Default) {
            gramophoneApplication.reader.playlistListFlow.map { it.find { p -> p is Favorite } }
                .collect { list ->
                    val ids = list?.songList?.map { it.mediaId } ?: emptyList()
                    withContext(Dispatchers.Main + NonCancellable) {
                        controller?.let { controller ->
                            for (i in 0..<controller.mediaItemCount) {
                                val item = controller.getMediaItemAt(i)
                                val isHeart = (item.mediaMetadata.userRating as? HeartRating)
                                    ?.isHeart == true
                                val shouldBeHeart = ids.contains(item.mediaId)
                                if (isHeart != shouldBeHeart ||
                                    item.mediaMetadata.userRating !is HeartRating
                                ) {
                                    controller.replaceMediaItem(
                                        i, item
                                            .buildUpon().setMediaMetadata(
                                                item.mediaMetadata.buildUpon()
                                                    .setUserRating(HeartRating(shouldBeHeart))
                                                    .build()
                                            ).build()
                                    )
                                }
                            }
                        }
                    }
                }
        }
        Log.i(TAG, "-onCreate()")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        var extras = intent?.extras
        // Deserialize all extras to be able to log them.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            extras = extras?.deepCopy()
        } else {
            if (extras != null) {
                for (i in extras.keySet()) {
                    @Suppress("deprecation") extras.get(i)
                }
            }
        }
        Log.i(TAG, "onStartCommand(): $intent, ${extras?.toString()}")
        return super.onStartCommand(intent, flags, startId)
    }

    override fun onSetRating(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
        mediaId: String,
        rating: Rating
    ): ListenableFuture<SessionResult> {
        if (rating !is HeartRating) {
            return Futures.immediateFuture(SessionResult(
                SessionResult.RESULT_ERROR_BAD_VALUE))
        }
        val completion = SettableFuture.create<SessionResult>()
        lifecycleScope.launch(Dispatchers.Default) {
            val item = gramophoneApplication.reader.songListFlow.map {
                it.find { s -> s.mediaId == mediaId } }.first()
            if (item == null) {
                completion.set(SessionResult(SessionResult.RESULT_ERROR_BAD_VALUE))
                return@launch
            }
            val song = Entry.ofMediaItem(item)
            if (song == null) {
                completion.set(SessionResult(SessionResult.RESULT_ERROR_BAD_VALUE))
                return@launch
            }
            val uriIn = gramophoneApplication.reader.playlistListFlow.map { it.find { p ->
                p is Favorite } }.first()?.id?.let {
                ContentUris.withAppendedId(@Suppress("deprecation")
                MediaStore.Audio.Playlists.EXTERNAL_CONTENT_URI, it)
            }
            val token = if (uriIn != null) {
                MediaStoreCompat.needRequestBytesWrite(this@GramophonePlaybackService,
                    uriIn)
            } else {
                MediaStoreCompat.needRequestCreate(this@GramophonePlaybackService,
                    ItemManipulator.getDefaultPlaylistFile(
                        ItemManipulator.FAVORITES).path)
            }
            var error: Exception? = null
            if (token == null) {
                try {
                    val uri = uriIn ?: ItemManipulator.createPlaylist(
                        this@GramophonePlaybackService, ItemManipulator
                            .getDefaultPlaylistFile(ItemManipulator.FAVORITES))
                    val readback = if (uriIn != null) ItemManipulator.readbackPlaylist(
                        this@GramophonePlaybackService, uri) else
                            PlaylistSerializer.Playlist.create()
                    val newSongs = if (rating.isHeart) {
                        readback.entries + song
                    } else {
                        readback.entries.filter { !song.fuzzyEquals(it) }
                    }
                    ItemManipulator.setPlaylistContent(this@GramophonePlaybackService, uri,
                        readback.copy(entries = newSongs), uriIn == null)
                } catch (e: Exception) {
                    Log.e(TAG, "failed to set $rating on $mediaId", e)
                    error = e
                }
            }
            if (token == null && error == null) {
                completion.set(SessionResult(SessionResult.RESULT_SUCCESS))
            } else {
                if (!supportsNotificationPermission() || hasNotificationPermission()) {
                    @SuppressLint("MissingPermission") // false positive
                    nm.notify(FAVE_ID, NotificationCompat.Builder(
                        this@GramophonePlaybackService, NOTIFY_CHANNEL_ID).apply {
                        setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                        setAutoCancel(true)
                        setCategory(NotificationCompat.CATEGORY_ERROR)
                        setSmallIcon(R.drawable.ic_error)
                        setContentTitle(this@GramophonePlaybackService.getString(R.string.favorite_failed_title))
                        setContentText(this@GramophonePlaybackService.getString(R.string.favorite_failed_text))
                        setContentIntent(
                            PendingIntent.getActivity(
                                this@GramophonePlaybackService,
                                PENDING_INTENT_FAVE_ID,
                                Intent(this@GramophonePlaybackService, MainActivity::class.java)
                                    .putExtra(MainActivity.FAVORITE_ENTRY, song)
                                    .putExtra(MainActivity.FAVORITE_STATE, rating.isHeart),
                                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                            )
                        )
                        setVibrate(longArrayOf(0L, 200L))
                        setLights(0, 0, 0)
                        setBadgeIconType(NotificationCompat.BADGE_ICON_NONE)
                        setSound(null)
                    }.build())
                }
                completion.set(SessionResult(SessionError.ERROR_IO))
                return@launch
            }
        }
        return completion
    }

    override fun onSetRating(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
        rating: Rating
    ): ListenableFuture<SessionResult> {
        val mediaItemId =
            this.controller?.currentMediaItem?.mediaId ?: return Futures.immediateFuture(
                SessionResult(SessionError.ERROR_INVALID_STATE)
            )
        return onSetRating(session, controller, mediaItemId, rating)
    }

    // When destroying, we should release server side player
    // alongside with the mediaSession.
    override fun onDestroy() {
        Log.i(TAG, "+onDestroy()")
        instanceForWidgetAndLyricsOnly = null
        AmpdacCall.stop()
        AmpdacUsb.unwatch(this)
        watchingForeignPlayback = false
        handler.removeCallbacks(foreignPlaybackWatch)
        unregisterReceiver(seekReceiver)
        unregisterReceiver(btReceiver)
        prefs.unregisterOnSharedPreferenceChangeListener(this)
        // Important: this must happen before sending stop() as that changes state ENDED -> IDLE
        lastPlayedManager.save()
        scope.cancel()
        endedWorkaroundPlayer!!.stop()
        handler.removeCallbacks(timer)
        handler.removeCallbacks(sendLyrics)
        mediaSession!!.setOptOutOfMediaButtonPlaybackResumption(
            prefs.getBoolean(PREF_SUPPRESS_AUTOPLAY, false) ||
                controller!!.currentTimeline.isEmpty
        )
        proxy?.let {
            it.adapter.closeProfileProxy(BluetoothProfile.A2DP, it.a2dp)
        }
        controller!!.release()
        controller = null
        mediaSession!!.release()
        endedWorkaroundPlayer!!.release()
        mediaSession = null
        broadcastAudioSessionClose()
        LyricWidgetProvider.update(this)
        internalPlaybackThread.quitSafely()
        super.onDestroy()
        Log.i(TAG, "-onDestroy()")
    }

    // This onGetSession is a necessary method override needed by
    // MediaSessionService.
    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? =
        mediaSession

    // Configure commands available to the controller in onConnect()
    override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo)
            : MediaSession.ConnectionResult {
        Log.i(TAG, "onConnect(): $controller")
        val builder = MediaSession.ConnectionResult.AcceptedResultBuilder(session)
        val availableSessionCommands =
            MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS.buildUpon()
        if (session.isMediaNotificationController(controller)
            || session.isAutoCompanionController(controller)
            || session.isAutomotiveController(controller)
        ) {
            if (this.controller?.currentTimeline?.isEmpty == false) {
                builder.setMediaButtonPreferences(
                    ImmutableList.of(
                        getRepeatCommand(),
                        getShufflingCommand(),
                        getFavoriteCommand()
                    )
                )
            }
        }
        availableSessionCommands.add(SessionCommand.COMMAND_CODE_SESSION_SET_RATING)
        availableSessionCommands.add(SessionCommand(SERVICE_SET_TIMER, Bundle.EMPTY))
        availableSessionCommands.add(SessionCommand(SERVICE_QUERY_TIMER, Bundle.EMPTY))
        availableSessionCommands.add(SessionCommand(SERVICE_GET_LYRICS, Bundle.EMPTY))
        availableSessionCommands.add(SessionCommand(SERVICE_GET_AUDIO_FORMAT, Bundle.EMPTY))
        availableSessionCommands.add(SessionCommand(SERVICE_SET_MEDIA_ITEMS_SEAMLESSLY, Bundle.EMPTY))
        availableSessionCommands.add(SessionCommand(SERVICE_SET_MEDIA_ITEMS_ATOMIC, Bundle.EMPTY))
        availableSessionCommands.add(SessionCommand(SERVICE_QB_GET_INACTIVE_LIST, Bundle.EMPTY))
        availableSessionCommands.add(SessionCommand(SERVICE_QB_GET_QUEUE_FOR_UI, Bundle.EMPTY))
        availableSessionCommands.add(SessionCommand(SERVICE_QB_LOAD_QUEUE, Bundle.EMPTY))
        availableSessionCommands.add(SessionCommand(SERVICE_QB_DEL, Bundle.EMPTY))
        availableSessionCommands.add(SessionCommand(SERVICE_QB_REORDER, Bundle.EMPTY))
        availableSessionCommands.add(SessionCommand(SERVICE_QB_PIN_QUEUE, Bundle.EMPTY))
        availableSessionCommands.add(SessionCommand(SERVICE_QB_UNPIN_QUEUE, Bundle.EMPTY))
        availableSessionCommands.add(SessionCommand(SERVICE_QB_RENAME_QUEUE, Bundle.EMPTY))
        availableSessionCommands.add(SessionCommand(SERVICE_QB_AGE, Bundle.EMPTY))
        return builder.setAvailableSessionCommands(availableSessionCommands.build()).build()
    }

    override fun onPostConnect(session: MediaSession, controller: MediaSession.ControllerInfo) {
        Log.i(TAG, "onPostConnect(): $controller")
        session.sendCustomCommand(
            controller,
            SessionCommand(SERVICE_GET_LYRICS, Bundle.EMPTY),
            Bundle.EMPTY
        )
        session.sendCustomCommand(
            controller,
            SessionCommand(SERVICE_GET_AUDIO_FORMAT, Bundle.EMPTY),
            Bundle.EMPTY
        )
    }

    override fun onDisconnected(session: MediaSession, controller: MediaSession.ControllerInfo) {
        Log.i(TAG, "onDisconnected(): $controller")
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences, key: String?) {
        var restart = false
        if (key == null || key == "notification_lyrics" || key == "status_bar_lyrics") {
            scheduleSendingLyrics(false)
            endedWorkaroundPlayer?.updateLyricNow()
        }
        if (key == null || key == "rg_mode") {
            rgMode = prefs.getStringStrict("rg_mode", "0")!!.toInt()
            restart = !computeRgMode(true)
        }
        if (key == null || key == "rg_drc") {
            val drc = prefs.getBooleanStrict("rg_drc", true)
            restart = !rgAp.setReduceGain(!drc) || restart
        }
        if (key == null || key == "rg_rg_gain") {
            val rgGain = prefs.getIntStrict("rg_rg_gain", 19)
            restart = !rgAp.setRgGain(rgGain - 15) || restart
        }
        if (key == null || key == "rg_no_rg_gain") {
            val nonRgGain = prefs.getIntStrict("rg_no_rg_gain", 0)
            restart = !rgAp.setNonRgGain(-nonRgGain) || restart
        }
        if (key == null || key == "rg_boost_gain") {
            val boostGain = prefs.getIntStrict("rg_boost_gain", 0)
            restart = !rgAp.setBoostGain(boostGain) || restart
        }
        if (key == "ampdac_usb") {
            if (prefs.getBoolean("ampdac_usb", false) &&
                playbackStartedByUser &&
                controller?.playWhenReady == true
            ) {
                AmpdacUsb.playAsked = true
                AmpdacUsb.requestPermission(this)
            }
            val browser = controller
            if (browser != null && browser.mediaItemCount > 0) {
                val index = browser.currentMediaItemIndex
                val position = browser.currentPosition
                val play = browser.playWhenReady
                browser.stop()
                browser.prepare()
                browser.seekTo(index, position)
                browser.playWhenReady = play
            }
        }
        if (restart) {
            controller?.stop()
            controller?.prepare()
        }
    }

    private fun computeRgMode(force: Boolean): Boolean {
        return rgAp.setMode(
            when (rgMode) {
                0 -> ReplayGainUtil.Mode.None
                1 -> ReplayGainUtil.Mode.Track
                2 -> ReplayGainUtil.Mode.Album
                3 -> {
                    val item = controller?.currentMediaItem
                    val idx = controller?.currentMediaItemIndex ?: 0
                    val count = controller?.mediaItemCount ?: 0
                    val next = if (idx + 1 >= count) null else
                        controller?.getMediaItemAt(idx + 1)
                    val prev = if (idx - 1 < 0 || count == 0) null else
                        controller?.getMediaItemAt(idx - 1)
                    if (item != null && (item.mediaMetadata.albumId == next?.mediaMetadata?.albumId ||
                                item.mediaMetadata.albumId == prev?.mediaMetadata?.albumId)
                    )
                        ReplayGainUtil.Mode.Album
                    else ReplayGainUtil.Mode.Track
                }

                else -> throw IllegalArgumentException("invalid rg mode $rgMode")
            }, !force
        )
    }

    override fun onAudioSessionIdChanged(audioSessionId: Int) {
        if (audioSessionId != lastSessionId) {
            broadcastAudioSessionClose()
            lastSessionId = audioSessionId
            broadcastAudioSession()
        }
    }

    private fun broadcastAudioSession() {
        if (lastSessionId != 0) {
            Log.i(TAG, "broadcast audio session open: $lastSessionId")
            sendBroadcast(Intent(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION).apply {
                putExtra(AudioEffect.EXTRA_PACKAGE_NAME, packageName)
                putExtra(AudioEffect.EXTRA_AUDIO_SESSION, lastSessionId)
                putExtra(AudioEffect.EXTRA_CONTENT_TYPE, AudioEffect.CONTENT_TYPE_MUSIC)
            })
        } else {
            Log.e(TAG, "session id is 0? why????? THIS MIGHT BREAK EQUALIZER")
        }
    }

    private fun broadcastAudioSessionClose() {
        if (lastSessionId != 0) {
            Log.i(TAG, "broadcast audio session close: $lastSessionId")
            sendBroadcast(Intent(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION).apply {
                putExtra(AudioEffect.EXTRA_PACKAGE_NAME, packageName)
                putExtra(AudioEffect.EXTRA_AUDIO_SESSION, lastSessionId)
            })
            lastSessionId = 0
        }
    }

    override fun onCustomCommand(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
        customCommand: SessionCommand,
        args: Bundle
    ): ListenableFuture<SessionResult> {
        if (customCommand.customAction == SERVICE_SET_MEDIA_ITEMS_SEAMLESSLY
            || customCommand.customAction == SERVICE_SET_MEDIA_ITEMS_ATOMIC) {
            val songList = MediaItemList.getList(
                customCommand.customExtras.getBinder("items")!!)
            val position = customCommand.customExtras.getInt("position")
            val title = customCommand.customExtras.getString("title")!!
            val seamless = customCommand.customAction == SERVICE_SET_MEDIA_ITEMS_SEAMLESSLY
            val itemsFuture = Futures.transform(
                onAddMediaItems(session, controller, songList),
                { songList ->
                    if (seamless) {
                        endedWorkaroundPlayer!!.setMediaItemsSeamlessly(songList,
                            position, null, title, pinned = false, original = true,
                            repeatMode = null, shuffleModeEnabled = null, newShuffleOrder = null,
                            playbackParameters = null, ended = false,
                             )
                    } else {
                        val shuffleModeEnabled = if (customCommand.customExtras.containsKey("shuffleEnabled"))
                            customCommand.customExtras.getBoolean("shuffleEnabled") else null
                        val repeatMode = if (customCommand.customExtras.containsKey("repeatMode"))
                            customCommand.customExtras.getInt("repeatMode") else null
                        endedWorkaroundPlayer!!.setMediaItems(songList, startIndex = position,
                            startPositionMs = C.TIME_UNSET, title, pinned = false, original = true,
                            newShuffleOrder = null, ended = false, repeatMode = repeatMode,
                            shuffleModeEnabled = shuffleModeEnabled, playbackParameters = null)
                    }
                    SessionResult(SessionResult.RESULT_SUCCESS)
                },
                mainExecutor
            )
            // Ensure no further player commands (such as play) are executed until we're done.
            session.addToCommandQueueThenFlush(controller) { Futures.transform(itemsFuture,
                { null }, MoreExecutors.directExecutor()) }
            return itemsFuture
        }

        fun buildMqCustomCommand(action: String, queueId: Long?): SessionCommand {
            return SessionCommand(action, Bundle.EMPTY).apply {
                val plr = endedWorkaroundPlayer!!
                queueId?.let {
                    customExtras.putLong("queueId", it)
                }
                if (action != CLIENT_QB_REFRESH_CLEAR) {
                    customExtras.putBinder(
                        "activeQueue",
                        MultiQueueList(listOf(plr.getActiveQueue()))
                    )
                    customExtras.putBinder(
                        "inactiveQueues",
                        MultiQueueList(qb.getInactiveQueues().map { it.copy(queue = ArrayList()) })
                    )
                }
            }
        }

        return Futures.immediateFuture(
            when (customCommand.customAction) {
                SERVICE_SET_TIMER -> {
                    // 0 = clear timer; 0 with pauseOnEnd true will pause on end of current song
                    val duration = customCommand.customExtras.getInt("duration")
                    val pauseOnEnd = customCommand.customExtras.getBoolean("pauseOnEnd")
                    if (duration > 0) {
                        timerPauseOnEnd = pauseOnEnd
                        timerDuration = SystemClock.elapsedRealtime() + duration
                    } else {
                        val currentPauseOnEnd = this.endedWorkaroundPlayer!!.exoPlayer.pauseAtEndOfMediaItems
                        this.endedWorkaroundPlayer!!.exoPlayer.pauseAtEndOfMediaItems = pauseOnEnd
                        if (timerDuration != null) {
                            timerDuration = null
                        } else if (pauseOnEnd != currentPauseOnEnd) {
                            mediaSession!!.broadcastCustomCommand(
                                SessionCommand(SERVICE_TIMER_CHANGED, Bundle.EMPTY),
                                Bundle.EMPTY
                            )
                        }
                    }
                    if (duration > 0 || pauseOnEnd) {
                        prefs.edit {
                            putBoolean("lastTimerEos", pauseOnEnd)
                        }
                    }
                    SessionResult(SessionResult.RESULT_SUCCESS)
                }

                SERVICE_QUERY_TIMER -> {
                    SessionResult(SessionResult.RESULT_SUCCESS).also {
                        timerDuration?.let { td ->
                            it.extras.putInt(
                                "duration",
                                (td - SystemClock.elapsedRealtime()).toInt()
                            )
                            it.extras.putBoolean("pauseOnEnd", timerPauseOnEnd)
                        } ?: it.extras.putBoolean(
                            "pauseOnEnd",
                            this.endedWorkaroundPlayer!!.exoPlayer.pauseAtEndOfMediaItems
                        )
                    }
                }

                SERVICE_GET_AUDIO_FORMAT -> {
                    SessionResult(SessionResult.RESULT_SUCCESS).also { res ->
                        if (downstreamFormat.isNotEmpty()) {
                            res.extras.putParcelableArrayList(
                                "file_format",
                                ArrayList(downstreamFormat.map {
                                    Bundle().apply {
                                        putInt("type", it.second.first)
                                        val bitrate = bitrate
                                        // TODO: should this be done here? this will create a new format object every query
                                        val format = if (it.second.first == C.TRACK_TYPE_AUDIO &&
                                            bitrate != null &&
                                            it.second.second.sampleMimeType == MimeTypes.AUDIO_OPUS
                                        ) {
                                            it.second.second.buildUpon().setAverageBitrate(bitrate)
                                                .build()
                                        } else it.second.second
                                        putBundle("format", format.toBundle())
                                        putBundle("rg", ReplayGainUtil.parse(format).toBundle())
                                    }
                                })
                            )
                        }
                        res.extras.putBundle("sink_format", audioSinkInputFormat?.toBundle())
                        res.extras.putParcelable("track_format", audioTrackInfo)
                        res.extras.putParcelable("hal_format", afTrackFormat?.second)
                        if (afFormatTracker.format?.routedDeviceType == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) {
                            res.extras.putParcelable("bt", btInfo)
                        }
                    }
                }

                SERVICE_GET_LYRICS -> {
                    SessionResult(SessionResult.RESULT_SUCCESS).also {
                        it.extras.putParcelable("lyrics", lyrics)
                    }
                }

                SERVICE_QB_GET_INACTIVE_LIST -> {
                    SessionResult(SessionResult.RESULT_SUCCESS).also { res ->
                        val queueList: List<MultiQueueObject> = qb.getInactiveQueues().map { it.copy(queue = ArrayList()) }
                        val binder = MultiQueueList(queueList)
                        res.extras.putBinder("allQueues", binder)
                    }
                }

                SERVICE_QB_GET_QUEUE_FOR_UI -> {
                    try {
                        val queueId = customCommand.customExtras.getLong("queueId")
                        val queue: MultiQueueObject = if (queueId != -1L) {
                            qb.getInactiveQueue(queueId)
                        } else {
                            endedWorkaroundPlayer!!.getActiveQueue()
                        }!!
                        SessionResult(SessionResult.RESULT_SUCCESS).also { res ->
                            val binder = MultiQueueList(listOf(queue))
                            res.extras.putBinder("allQueues", binder)
                        }
                    } catch (e: IllegalStateException) {
                        SessionResult(SessionResult.RESULT_ERROR_BAD_VALUE)
                    }
                }

                SERVICE_QB_LOAD_QUEUE -> {
                    val queueId = customCommand.customExtras.getLong("queueId")
                    val startIndex = customCommand.customExtras.getInt("startIndex")

                    val index = qb.masterQueues.indexOfFirst { it.id == queueId }

                    if (index != -1) {
                        qb.commitQueue(index, startIndex)

                        for (controller in mediaSession!!.connectedControllers) {
                            val customCommand = buildMqCustomCommand(CLIENT_QB_REFRESH_ALL, null)
                            mediaSession!!.sendCustomCommand(
                                controller,
                                customCommand,
                                Bundle.EMPTY
                            )
                        }
                        SessionResult(SessionResult.RESULT_SUCCESS)
                    } else {
                        SessionResult(SessionResult.RESULT_ERROR_BAD_VALUE)
                    }
                }

                SERVICE_QB_PIN_QUEUE -> {
                    val plr = endedWorkaroundPlayer!!
                    val queueId = customCommand.customExtras.getLong("queueId")
                    val status = if (queueId == plr.currentQueueId) {
                        plr.currentIsPinned = true
                        true
                    } else {
                        val index = qb.masterQueues.indexOfFirst { it.id == queueId }
                        if (index == -1) {
                            false
                        } else {
                            qb.pinQueue(index)
                        }
                    }
                    if (status) {
                        for (controller in mediaSession!!.connectedControllers) {
                            val customCommand = buildMqCustomCommand(CLIENT_QB_REFRESH_ITEM, queueId)
                            mediaSession!!.sendCustomCommand(controller, customCommand, Bundle.EMPTY)
                        }
                    }
                    SessionResult(SessionResult.RESULT_SUCCESS)
                }

                SERVICE_QB_UNPIN_QUEUE -> {
                    val plr = endedWorkaroundPlayer!!
                    val queueId = customCommand.customExtras.getLong("queueId")
                    val status = if (queueId == plr.currentQueueId) {
                        endedWorkaroundPlayer!!.currentIsPinned = false
                        true
                    } else {
                        val index = qb.masterQueues.indexOfFirst { it.id == queueId }
                        if (index == -1) {
                            false
                        } else {
                            qb.unpinQueue(index)
                        }
                    }
                    if (status) {
                        for (controller in mediaSession!!.connectedControllers) {
                            val customCommand = buildMqCustomCommand(CLIENT_QB_REFRESH_ITEM, queueId)
                            mediaSession!!.sendCustomCommand(controller, customCommand, Bundle.EMPTY)
                        }
                    }
                    SessionResult(SessionResult.RESULT_SUCCESS)
                }

                SERVICE_QB_DEL -> {
                    val plr = endedWorkaroundPlayer!!
                    val queueId = customCommand.customExtras.getLong("queueId")
                    var refreshLevel = CLIENT_QB_REFRESH_ALL

                    val status: Boolean = if (queueId == plr.currentQueueId) {
                        // active queue
                        try {
                            val nextQueueIndex = qb.getInactiveQueues().size - 1
                            if (nextQueueIndex < 0) {
                                plr.clearMediaItems()
                                refreshLevel = CLIENT_QB_REFRESH_CLEAR
                                true
                            } else {
                                val currentQueueId = plr.currentQueueId
                                val nextQueue = qb.getInactiveQueue(nextQueueIndex)!!
                                qb.commitQueue(nextQueueIndex, nextQueue.startIndex)
                                currentQueueId?.let {
                                    // TODO: nick plz do delete active queue if this is too cursed
                                    qb.deleteQueue(currentQueueId)
                                }
                                refreshLevel = CLIENT_QB_REFRESH_ALL
                                true
                            }
                        } catch (e: Exception) {
                            Log.w(TAG, e.message.toString(), e)
                            false
                        }

                    } else {
                        // inactive queues
                        refreshLevel = CLIENT_QB_REFRESH_QUEUES
                        val ret = qb.deleteQueue(queueId)
                        ret
                    }

                    if (status) {
                        for (controller in mediaSession!!.connectedControllers) {
                            val customCommand = buildMqCustomCommand(refreshLevel, null)
                            mediaSession!!.sendCustomCommand(controller, customCommand, Bundle.EMPTY)
                        }
                    }
                    SessionResult(SessionResult.RESULT_SUCCESS)
                }

                SERVICE_QB_RENAME_QUEUE -> {
                    val plr = endedWorkaroundPlayer!!
                    val queueId = customCommand.customExtras.getLong("queueId")
                    val title = customCommand.customExtras.getString("title")
                    val dryRun = customCommand.customExtras.getBoolean("dryRun")

                    val status = if (title.isNullOrBlank()) {
                        false
                    } else if (queueId == plr.currentQueueId) {
                        if (qb.masterQueues.any { it.title == title }) {
                            false
                        } else {
                            if (!dryRun) {
                                plr.currentTitle = title
                            }
                            true
                        }
                    } else {
                        val index = qb.masterQueues.indexOfFirst { it.id == queueId }
                        qb.renameQueue(index, title, dryRun)
                    }
                    if (status) {
                        for (controller in mediaSession!!.connectedControllers) {
                            val customCommand = buildMqCustomCommand(CLIENT_QB_REFRESH_ITEM, queueId)
                            mediaSession!!.sendCustomCommand(controller, customCommand, Bundle.EMPTY)
                        }
                    }
                    SessionResult(SessionResult.RESULT_SUCCESS).also { res ->
                        res.extras.putBoolean("status", status)
                    }
                }

                SERVICE_QB_AGE -> {
                    qb.age()
                    SessionResult(SessionResult.RESULT_SUCCESS)
                }

                else -> {
                    SessionResult(SessionError.ERROR_BAD_VALUE)
                }
            })
    }

    override fun onPlayerCommandRequest(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
        playerCommand: Int
    ): Int {
        if (playerCommand == Player.COMMAND_PLAY_PAUSE && userPaused &&
            endedWorkaroundPlayer?.playWhenReady != true
        ) {
            if (launchGuardActive()) {
                Log.i(TAG, "ignore launch play from ${controller.packageName}")
                AmpdacLog.log("ignore launch play from ${controller.packageName}")
                return SessionResult.RESULT_ERROR_INVALID_STATE
            }
            if (!isUserPlayController(controller) || !acceptsPlayAfterUserPause(controller)) {
                Log.i(TAG, "ignore automatic play from ${controller.packageName}")
                AmpdacLog.log("ignore automatic play from ${controller.packageName}")
                return SessionResult.RESULT_ERROR_INVALID_STATE
            }
            // A fresh process may restore the last queue. Play, and the USB
            // permission dialog, wait until the on-screen player asks.
            if (!playbackStartedByUser && !isInAppController(controller)) {
                Log.i(TAG, "ignore launch play from ${controller.packageName}")
                AmpdacLog.log("ignore launch play from ${controller.packageName}")
                return SessionResult.RESULT_ERROR_INVALID_STATE
            }
            prefs.edit { putBoolean(PREF_SUPPRESS_AUTOPLAY, false) }
            userPaused = false
            playbackStartedByUser = true
            AmpdacUsb.playAsked = true
            AmpdacLog.log(
                "accept play from ${controller.packageName} " +
                    "inApp=${isInAppController(controller)}"
            )
            if (AmpdacUsb.enabled(this)) AmpdacUsb.requestPermission(this)
        }
        return SessionResult.RESULT_SUCCESS
    }

    private fun stopAfterUserClosed() {
        if (releasingOnLeave) return
        releasingOnLeave = true
        prefs.edit(commit = true) { putBoolean(PREF_SUPPRESS_AUTOPLAY, true) }
        userPaused = true
        mediaSession?.setOptOutOfMediaButtonPlaybackResumption(true)
        abandonMusicFocus()
        AmpdacAudioOutput.relinquishOpen()
        endedWorkaroundPlayer?.pause()
        if (!keepsDacWhenInBackground(this)) {
            // Home on a set-top box does not remove the task. The service
            // would keep the USB interface, and a later kill never rebinds
            // the kernel driver. Stop after the interface is released.
            closingTask = true
            Log.i(TAG, "player left, USB DAC released")
            handler.post {
                if (!closingTask) return@post
                if (appInForeground) {
                    closingTask = false
                    return@post
                }
                pauseAllPlayersAndStopSelf()
            }
        }
        releasingOnLeave = false
    }

    private fun isInAppController(controller: MediaSession.ControllerInfo): Boolean {
        return controller.packageName == packageName &&
            controller.controllerVersion != MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION &&
            !controller.connectionHints.getBoolean(
                MediaController.KEY_MEDIA_NOTIFICATION_CONTROLLER_FLAG, false
            )
    }

    /**
     * The on-screen player (it connects with PrepareWhenReady) or an explicit
     * tap on the media notification. A same-package resume controller is neither.
     */
    private fun isUserPlayController(controller: MediaSession.ControllerInfo): Boolean {
        return controller.connectionHints.getBoolean("PrepareWhenReady", false) ||
            mediaSession?.isMediaNotificationController(controller) == true
    }

    private fun acceptsPlayAfterUserPause(controller: MediaSession.ControllerInfo): Boolean {
        val inApp = isInAppController(controller)
        if (inApp) return true
        if (foreignPlayback) return false
        val sinceForeign = SystemClock.elapsedRealtime() - foreignPlaybackEndedAt
        return foreignPlaybackEndedAt == 0L || sinceForeign > 2_000L
    }

    private val foreignPlaybackWatch = object : Runnable {
        override fun run() {
            if (!userPaused) {
                watchingForeignPlayback = false
                return
            }
            val active = getSystemService(AudioManager::class.java)?.isMusicActive == true
            if (active) {
                foreignPlayback = true
            } else if (foreignPlayback) {
                foreignPlayback = false
                foreignPlaybackEndedAt = SystemClock.elapsedRealtime()
            }
            handler.postDelayed(this, 400)
        }
    }

    private fun ensureForeignPlaybackWatch() {
        if (watchingForeignPlayback) return
        watchingForeignPlayback = true
        foreignPlayback = false
        handler.post(foreignPlaybackWatch)
    }

    override fun onPlayWhenReadyChanged(
        playWhenReady: Boolean,
        reason: @Player.PlayWhenReadyChangeReason Int
    ) {
        AmpdacLog.log(
            "playWhenReady=$playWhenReady reason=$reason userPaused=$userPaused " +
                "guard=${launchGuardActive()} playAsked=${AmpdacUsb.playAsked}"
        )
        if (playWhenReady && (userPaused || launchGuardActive())) {
            Log.i(TAG, "undo resume after user pause")
            handler.post {
                if (userPaused || launchGuardActive()) endedWorkaroundPlayer?.pause()
            }
            return
        }
        if (!playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) {
            userPaused = true
            ensureForeignPlaybackWatch()
        } else if (playWhenReady) {
            userPaused = false
            if (playbackStartedByUser && AmpdacUsb.playAsked && AmpdacUsb.enabled(this)) {
                AmpdacUsb.requestPermission(this)
                // The first Play opens the DAC from the permission result.
                // A later Play already has permission, and the sink stays
                // unopened until play() — which ExoPlayer calls only after
                // the renderer is ready. The renderer never becomes ready
                // while the closed sink rejects writes, so playback sits in
                // buffering with no sound. Open the DAC as soon as Play is
                // accepted and access is already granted.
                if (!AmpdacUsb.awaitingPermission && AmpdacUsb.hasPermission(this)) {
                    playbackHandler.post {
                        if (!userPaused) AmpdacAudioOutput.retryOpen()
                    }
                }
            }
        }
        if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM) {
            this.endedWorkaroundPlayer?.exoPlayer?.pauseAtEndOfMediaItems = false
            mediaSession!!.broadcastCustomCommand(
                SessionCommand(SERVICE_TIMER_CHANGED, Bundle.EMPTY),
                Bundle.EMPTY
            )
        }
        syncUsbToVisibility()
    }

    /**
     * The DAC stays claimed only while music is actually playing, including
     * in the background on a phone. Any pause returns it to the system.
     * A set-top box also stops playback when the player leaves the screen,
     * because that launcher often never stops the activity. The DAC is
     * claimed again only when playback starts.
     */
    private fun syncUsbToVisibility() {
        if (closingTask) {
            abandonMusicFocus()
            if (AmpdacAudioOutput.isHoldingUsb()) AmpdacAudioOutput.relinquishOpen()
            return
        }
        if (!AmpdacUsb.enabled(this)) return
        if (AmpdacCall.isInCall()) {
            abandonMusicFocus()
            return
        }
        val playing = endedWorkaroundPlayer?.playWhenReady == true
        // The permission dialog is not the user leaving the player.
        if (AmpdacUsb.awaitingPermission) return
        if (!keepsDacWhenInBackground(this) && !appInteractive && playing) {
            stopAfterUserClosed()
            return
        }
        if (playing) {
            holdMusicFocus()
            return
        }
        if (AmpdacAudioOutput.isHoldingUsb()) {
            Log.i(TAG, "paused, USB DAC released")
            abandonMusicFocus()
            AmpdacAudioOutput.relinquishOpen()
        } else {
            abandonMusicFocus()
        }
    }

    private var musicFocusHeld = true

    private val musicAttributes: AudioAttributes by lazy {
        AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()
    }

    /** Drop music focus so a voice message can take the DAC we just released. */
    private fun abandonMusicFocus() {
        if (!musicFocusHeld) return
        musicFocusHeld = false
        endedWorkaroundPlayer?.exoPlayer?.setAudioAttributes(musicAttributes, false)
    }

    private fun holdMusicFocus() {
        if (musicFocusHeld) return
        musicFocusHeld = true
        endedWorkaroundPlayer?.exoPlayer?.setAudioAttributes(musicAttributes, true)
    }

    override fun onPlaybackResumption(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
        isForPlayback: Boolean
    ): ListenableFuture<MediaItemsWithStartPosition> {
        val settable = SettableFuture.create<MediaItemsWithStartPosition>()
        if (isForPlayback) {
            // Opening the app or a system resume must not start audio.
            scope.launch {
                lastPlaylistLoaded.await()
                Log.i(TAG, "skip playback resumption")
                settable.setException(MediaSession.ManuallyHandlePlaybackResumption())
            }
            return settable
        }
        val job = scope.launch {
            lastPlayedManager.restore { items ->
                if (items == null) {
                    settable.setException(
                        NullPointerException(
                            "null MediaItemsWithStartPosition, see former logs for root cause"
                        ).also { Log.e(TAG, Log.getThrowableString(it)!!) }
                    )
                } else {
                    if (items.items.mediaItems.isNotEmpty()) {
                        var theItem = items.items.mediaItems[items.items.startIndex]
                        if (theItem.mediaMetadata.durationMs != null &&
                            theItem.mediaMetadata.durationMs!! > 0 &&
                            items.items.startPositionMs != C.TIME_UNSET
                        ) {
                            theItem = theItem.buildUpon()
                                .setMediaMetadata(
                                    theItem.mediaMetadata.buildUpon()
                                    .setExtras(Bundle(theItem.mediaMetadata.extras).apply {
                                        if (items.items.startPositionMs == 0L) {
                                            putInt(
                                                MediaConstants.EXTRAS_KEY_COMPLETION_STATUS,
                                                MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_NOT_PLAYED
                                            )
                                        } else if (items.items.startPositionMs != theItem.mediaMetadata.durationMs!!) {
                                            putInt(
                                                MediaConstants.EXTRAS_KEY_COMPLETION_STATUS,
                                                MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_PARTIALLY_PLAYED
                                            )
                                            putDouble(
                                                MediaConstants.EXTRAS_KEY_COMPLETION_PERCENTAGE,
                                                (items.items.startPositionMs.toDouble() /
                                                        theItem.mediaMetadata.durationMs!!)
                                                    .coerceIn(0.0, 1.0)
                                            )
                                        } else {
                                            putInt(
                                                MediaConstants.EXTRAS_KEY_COMPLETION_STATUS,
                                                MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_FULLY_PLAYED
                                            )
                                        }
                                    }).build()
                                ).build()
                        }
                        settable.set(
                            MediaItemsWithStartPosition(
                                listOf(theItem),
                                0, items.items.startPositionMs
                            )
                        )
                    } else {
                        settable.set(items.items)
                    }
                }
            }
        }
        job.invokeOnCompletion { t ->
            if (t is CancellationException && !settable.isDone) {
                settable.setException(t)
            }
        }
        return settable
    }


    override fun onTracksChanged(tracks: Tracks) {
        if (!tracks.isEmpty && !tracks.isTypeSelected(C.TRACK_TYPE_AUDIO)) {
            Log.e(TAG, "No audio track selected: $tracks")
            controller!!.stop()
        }

        val mediaItem = controller?.currentMediaItem
        lyricsFetcher.launch {
            val trim = prefs.getBoolean("trim_lyrics", true)
            val options = LrcParserOptions(
                trim = trim, multiLine = true,
                errorText = getString(R.string.failed_to_parse_lyric)
            )
            // TODO: allow multiple lyric files/tags combining them for translations...maybe?
            val format = tracks.getFirstSelectedTrackFormatByType(C.TRACK_TYPE_AUDIO)
            var lrc: SemanticLyrics? = null
            if (format != null) {
                lrc = loadAndParseLyricsFile(
                    applicationContext,
                    mediaItem?.getFile(),
                    format.sampleMimeType, options
                )
                if (lrc == null) {
                    // note: wav files can have null metadata
                    val trackMetadata = format.metadata
                    if (trackMetadata != null) {
                        lrc = extractAndParseLyrics(
                            format.sampleRate.takeIf { it != Format.NO_VALUE } ?: 0,
                            format.sampleMimeType,
                            trackMetadata,
                            options).firstOrNull()
                    }
                }
            }
            withContext(Dispatchers.Main) {
                mediaSession?.let {
                    lyrics = lrc
                    it.broadcastCustomCommand(
                        SessionCommand(SERVICE_GET_LYRICS, Bundle.EMPTY),
                        Bundle.EMPTY
                    )
                    scheduleSendingLyrics(true)
                }
            }
        }
    }

    override fun onAudioDecoderInitialized(
        eventTime: AnalyticsListener.EventTime,
        decoderName: String,
        initializedTimestampMs: Long,
        initializationDurationMs: Long
    ) {
        if (AmpdacUsb.enabled(this)) AmpdacLog.log("audio decoder=$decoderName")
    }

    override fun onAudioTrackInitialized(
        eventTime: AnalyticsListener.EventTime,
        audioTrackConfig: AudioSink.AudioTrackConfig
    ) {
        audioTrackInfoCounter++
        audioTrackInfo = AudioTrackInfo.fromMedia3AudioTrackConfig(audioTrackConfig)
        mediaSession?.broadcastCustomCommand(
            SessionCommand(SERVICE_GET_AUDIO_FORMAT, Bundle.EMPTY),
            Bundle.EMPTY
        )
    }

    override fun onAudioTrackReleased(
        eventTime: AnalyticsListener.EventTime,
        audioTrackConfig: AudioSink.AudioTrackConfig
    ) {
        // Normally called after the replacement has been initialized, but if old track is released
        // without replacement, we want to instantly know that instead of keeping stale data.
        if (++audioTrackReleaseCounter == audioTrackInfoCounter) {
            audioTrackInfo = null
            mediaSession?.broadcastCustomCommand(
                SessionCommand(SERVICE_GET_AUDIO_FORMAT, Bundle.EMPTY),
                Bundle.EMPTY
            )
        }
    }

    override fun onDownstreamFormatChanged(
        eventTime: AnalyticsListener.EventTime,
        mediaLoadData: MediaLoadData
    ) {
        if (eventTime.mediaPeriodId == null) { // https://github.com/androidx/media/issues/2812
            Log.e(TAG, "mediaPeriodId is NULL in onDownstreamFormatChanged()!!")
            return
        }
        val currentPeriod = endedWorkaroundPlayer?.exoPlayer?.currentPeriodIndex?.takeIf {
            it != C.INDEX_UNSET &&
                    (endedWorkaroundPlayer?.exoPlayer?.currentTimeline?.periodCount ?: 0) > it
        }?.let { endedWorkaroundPlayer!!.exoPlayer.currentTimeline.getUidOfPeriod(it) }
        val item = eventTime.mediaPeriodId!!.periodUid to
                (mediaLoadData.trackType to mediaLoadData.trackFormat!!)
        if (currentPeriod != item.first) {
            pendingDownstreamFormat += item
        } else {
            downstreamFormat += item
            mediaSession?.broadcastCustomCommand(
                SessionCommand(SERVICE_GET_AUDIO_FORMAT, Bundle.EMPTY),
                Bundle.EMPTY
            )
        }
    }

    private fun onAudioSinkInputFormatChanged(inputFormat: Format?) {
        audioSinkInputFormat = inputFormat
        mediaSession?.broadcastCustomCommand(
            SessionCommand(SERVICE_GET_AUDIO_FORMAT, Bundle.EMPTY),
            Bundle.EMPTY
        )
    }

    override fun onPlaybackStateChanged(state: Int) {
        if (state == Player.STATE_ENDED && AmpdacAudioOutput.isHoldingUsb()) {
            AmpdacAudioOutput.relinquishOpen()
        }
        if (state == Player.STATE_IDLE) {
            var changed = false
            if (afTrackFormat != null) {
                Log.e(TAG, "leaked track format: $afTrackFormat")
                afTrackFormat = null
                changed = true
            }
            if (pendingAfTrackFormats.isNotEmpty()) {
                Log.e(TAG, "leaked pending track formats: $pendingAfTrackFormats")
                pendingAfTrackFormats.clear()
            }
            if (downstreamFormat.isNotEmpty()) {
                Log.e(TAG, "leaked downstream formats: $downstreamFormat")
                downstreamFormat.clear()
                changed = true
            }
            if (pendingDownstreamFormat.isNotEmpty()) {
                Log.e(TAG, "leaked pending downstream formats: $pendingDownstreamFormat")
                pendingDownstreamFormat.clear()
            }
            if (changed) {
                mediaSession?.broadcastCustomCommand(
                    SessionCommand(SERVICE_GET_AUDIO_FORMAT, Bundle.EMPTY),
                    Bundle.EMPTY
                )
            }
        }
    }

    override fun onPlaybackParametersChanged(
        eventTime: AnalyticsListener.EventTime,
        playbackParameters: PlaybackParameters
    ) {
        scheduleSendingLyrics(false) // if speed changes
    }

    override fun onPlayerError(error: PlaybackException) {
        // TODO
    }

    override fun onDeviceInfoChanged(deviceInfo: DeviceInfo) {
        if (deviceInfo.playbackType == DeviceInfo.PLAYBACK_TYPE_REMOTE) {
            handler.postDelayed({
                setShowNotificationForEmptyPlayer(SHOW_NOTIFICATION_FOR_EMPTY_PLAYER_NEVER)
            }, 2000) // TODO lol
        } else {
            setShowNotificationForEmptyPlayer(SHOW_NOTIFICATION_FOR_EMPTY_PLAYER_AFTER_STOP_OR_ERROR)
        }
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT) {
            bitrate = null
            bitrateFetcher.launch {
                bitrate = mediaItem?.getBitrate(this@GramophonePlaybackService) // TODO subtract cover size
                this@GramophonePlaybackService.mediaSession?.broadcastCustomCommand(
                    SessionCommand(SERVICE_GET_AUDIO_FORMAT, Bundle.EMPTY),
                    Bundle.EMPTY
                )
            }
            // TODO: re-enable this when https://github.com/androidx/media/issues/3248 is fixed
            //lyrics = null
            //scheduleSendingLyrics(true)
        }
        lastSentNotificationLyric = null
        lastSentHighlightedLyric = null

        // reshuffle queue when shuffle AND repeat all are enabled
        val player = endedWorkaroundPlayer
        if (player != null && player.currentMediaItemIndex == player.exoPlayer.shuffleOrder.lastIndex &&
            reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO &&
            player.shuffleModeEnabled && player.repeatMode == Player.REPEAT_MODE_ALL
        ) {
            player.exoPlayer.setShuffleOrder(
                CircularShuffleOrder(
                    player,
                    player.exoPlayer.shuffleOrder.lastIndex,
                    player.exoPlayer.mediaItemCount,
                    Random.nextLong()
                )
            )
            for (controller in mediaSession!!.connectedControllers) {
                val customCommand = SessionCommand(CLIENT_QB_REFRESH_LIST, Bundle.EMPTY).apply {
                    val plr = endedWorkaroundPlayer!!
                    customExtras.putBinder(
                        "activeQueue",
                        MultiQueueList(listOf(plr.getActiveQueue()))
                    )
                    customExtras.putBinder(
                        "inactiveQueues",
                        MultiQueueList(qb.getInactiveQueues().map { it.copy(queue = ArrayList()) })
                    )
                }
                mediaSession!!.sendCustomCommand(
                    controller,
                    customCommand,
                    Bundle.EMPTY
                )
            }
        }

        lastPlayedManager.save()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val preview = rootIntent?.component ==
            ComponentName(this, AudioPreviewActivity::class.java)
        val stopOnDismiss = prefs.getBooleanStrict("stopPlayingWhenDismissTask", false)
        if (!preview && (stopOnDismiss || AmpdacUsb.enabled(this))) {
            closingTask = true
            prefs.edit(commit = true) { putBoolean(PREF_SUPPRESS_AUTOPLAY, true) }
            userPaused = true
            mediaSession?.setOptOutOfMediaButtonPlaybackResumption(true)
            abandonMusicFocus()
            AmpdacAudioOutput.relinquishOpen()
            pauseAllPlayersAndStopSelf()
        } else {
            super.onTaskRemoved(rootIntent)
        }
    }

    override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
        refreshMediaButtonCustomLayout()
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        scheduleSendingLyrics(false)
        lastPlayedManager.save()
    }

    override fun onEvents(player: Player, events: Player.Events) {
        super<Player.Listener>.onEvents(player, events)
        // if timeline changed, shuffle order is handled elsewhere instead (cloneAndInsert called by
        // ExoPlayer for common case and nextShuffleOrder for resumption case)
        if (events.contains(Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED)
            && !events.contains(Player.EVENT_TIMELINE_CHANGED)
        ) {
            // when enabling shuffle, re-shuffle lists so that the first index is up to date
            Log.i(TAG, "re-shuffling playlist")
            endedWorkaroundPlayer?.let {
                it.exoPlayer.setShuffleOrder(
                    CircularShuffleOrder(
                        it,
                        it.exoPlayer.currentMediaItemIndex,
                        it.exoPlayer.mediaItemCount,
                        Random.nextLong()
                    )
                )
            }
        }
    }

    /**
     * Last queue or a file opened on its own can still be the unsplit album
     * image. Once the library has the cue tracks, put them in the player
     * before Play so the queue is already split.
     */
    private fun applyCueSplit(songs: List<MediaItem>) {
        val player = endedWorkaroundPlayer ?: return
        if (player.mediaItemCount == 0 || player.playWhenReady) return
        val current = List(player.mediaItemCount) { player.getMediaItemAt(it) }
        val expanded = ArrayList<MediaItem>(current.size)
        var newIndex = 0
        var newPos = player.currentPosition
        val currentIndex = player.currentMediaItemIndex
        var changed = false
        current.forEachIndexed { index, item ->
            val tracks = cueTracksFor(item, songs)
            if (tracks.size != 1 || tracks[0].mediaId != item.mediaId) changed = true
            if (index < currentIndex) {
                newIndex += tracks.size
            } else if (index == currentIndex && tracks.size >= 2 &&
                !item.mediaId.contains(":cue:")
            ) {
                val posUs = newPos * 1000
                val hit = tracks.indexOfFirst { track ->
                    val start = track.clippingConfiguration.startPositionUs
                    val end = track.clippingConfiguration.endPositionUs
                    posUs >= start && (end == C.TIME_END_OF_SOURCE || posUs < end)
                }.coerceAtLeast(0)
                newIndex += hit
                val startMs = tracks[hit].clippingConfiguration.startPositionUs / 1000
                newPos = (newPos - startMs).coerceAtLeast(0)
            }
            expanded.addAll(tracks)
        }
        if (!changed) return
        Log.i(TAG, "cue split: ${current.size} -> ${expanded.size} items")
        player.setMediaItems(
            expanded,
            newIndex,
            newPos,
            player.currentTitle ?: "",
            player.currentIsPinned,
            player.currentIsOriginal,
            false,
            player.repeatMode,
            player.shuffleModeEnabled,
            null,
            player.playbackParameters,
        )
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
    }

    private fun cueTracksFor(item: MediaItem, songs: List<MediaItem>): List<MediaItem> {
        if (item.mediaId.contains(":cue:")) return listOf(item)
        val id = item.mediaId.toMediaStoreId() ?: return listOf(item)
        val prefix = "MediaStore:$id:cue:"
        val tracks = songs.filter { it.mediaId.startsWith(prefix) }
        return if (tracks.size >= 2) tracks else listOf(item)
    }

    private suspend fun mapMediaItemsForFavorites(mediaItems: List<MediaItem>): List<MediaItem> {
        val favorites = gramophoneApplication.reader.playlistListFlow.map { it.find { p ->
            p is Favorite } }.first()?.songList?.map { it.mediaId } ?: emptyList()
        return mediaItems.map { item ->
            val isHeart = (item.mediaMetadata.userRating as? HeartRating)
                ?.isHeart == true
            val shouldBeHeart = favorites.contains(item.mediaId)
            if (isHeart != shouldBeHeart ||
                item.mediaMetadata.userRating !is HeartRating) {
                item.buildUpon().setMediaMetadata(item.mediaMetadata.buildUpon().setUserRating(
                    HeartRating(shouldBeHeart)).build()).build()
            } else item
        }
    }
    override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
        refreshMediaButtonCustomLayout()
        if (needsMissingOnDestroyCallWorkarounds()) {
            handler.post { lastPlayedManager.save() }
        }
    }

    override fun onRepeatModeChanged(repeatMode: Int) {
        refreshMediaButtonCustomLayout()
        if (needsMissingOnDestroyCallWorkarounds()) {
            handler.post { lastPlayedManager.save() }
        }
    }

    override fun onTimelineChanged(timeline: Timeline, reason: @Player.TimelineChangeReason Int) {
        if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) {
            lastPlayedManager.allowSavingState = true
            lastPlaylistLoaded.complete(Unit)
            refreshMediaButtonCustomLayout()
            if (!computeRgMode(false))
                throw IllegalStateException("unreachable, mode failed with force=false")
        }
        // if it's a remotable timeline, it's a temporary masking timeline and real one will follow
        if (timeline !is Timeline.RemotableTimeline) {
            pendingDownstreamFormat.toSet().forEach {
                if (timeline.getIndexOfPeriod(it.first) == C.INDEX_UNSET) {
                    // This period is going away.
                    pendingDownstreamFormat.remove(it)
                }
            }
            pendingAfTrackFormats.toMap().forEach { (key, _) ->
                if (timeline.getIndexOfPeriod(key) == C.INDEX_UNSET) {
                    // This period is going away.
                    pendingAfTrackFormats.remove(key)
                }
            }
        }
    }

    private fun refreshMediaButtonCustomLayout() {
        val isEmpty = controller?.currentTimeline?.isEmpty != false
        mediaSession!!.connectedControllers.forEach {
            if (mediaSession!!.isMediaNotificationController(it)
                || mediaSession!!.isAutoCompanionController(it)
                || mediaSession!!.isAutomotiveController(it)
            ) {
                mediaSession!!.setMediaButtonPreferences(
                    it, if (isEmpty) emptyList() else
                        ImmutableList.of(getRepeatCommand(), getShufflingCommand(), getFavoriteCommand())
                )
            }
        }
    }

    override fun onLoadCanceled(
        eventTime: AnalyticsListener.EventTime,
        loadEventInfo: LoadEventInfo,
        mediaLoadData: MediaLoadData
    ) {
        pendingDownstreamFormat.removeAll { eventTime.mediaPeriodId?.periodUid == it.first }
    }

    var lastKnownPeriodUid: Any? = null // TODO: file upstream bug, maybe? this seems a bit weird
    override fun onPositionDiscontinuity(
        oldPosition: Player.PositionInfo,
        newPosition: Player.PositionInfo,
        reason: Int
    ) {
        if (lastKnownPeriodUid != newPosition.periodUid || oldPosition.periodUid != newPosition.periodUid) {
            var changed = false
            downstreamFormat.toSet().forEach {
                if (newPosition.periodUid != it.first) {
                    downstreamFormat.remove(it)
                    changed = true
                }
            }
            pendingDownstreamFormat.toSet().forEach {
                if (newPosition.periodUid == it.first) {
                    downstreamFormat.add(it)
                    pendingDownstreamFormat.remove(it)
                    changed = true
                }
            }
            if (afTrackFormat?.first != newPosition.periodUid) {
                afTrackFormat = null
                changed = true
            }
            pendingAfTrackFormats[newPosition.periodUid]?.let { format ->
                afTrackFormat = newPosition.periodUid!! to format
                pendingAfTrackFormats.remove(newPosition.periodUid)
                changed = true
            }
            if (changed) {
                mediaSession?.broadcastCustomCommand(
                    SessionCommand(SERVICE_GET_AUDIO_FORMAT, Bundle.EMPTY),
                    Bundle.EMPTY
                )
            }
            lastKnownPeriodUid = newPosition.periodUid
        }
        scheduleSendingLyrics(false)
    }

    private fun getActiveNotificationLyric(): String? {
        val isNotificationLyricsEnabled = prefs.getBooleanStrict("notification_lyrics", false)
        if (!isNotificationLyricsEnabled) return null
        if (controller?.playbackState == Player.STATE_ENDED || controller?.playbackState == Player.STATE_IDLE) return null

        val cPos = (controller?.contentPosition ?: 0).toULong()
        val lines = syncedLyrics?.text?.filter {
            it.start <= cPos && !it.isTranslated
        }
        val currentLine = lines?.maxByOrNull { it.start } ?: return null
        if (currentLine.text.isBlank()) return null
        return currentLine.text
    }

    private fun scheduleSendingLyrics(new: Boolean) {
        handler.removeCallbacks(sendLyrics)
        sendLyricNow(new || !updatedLyricAtLeastOnce)
        updatedLyricAtLeastOnce = true
        if (new) {
            endedWorkaroundPlayer?.updateLyricNow()
        }
        val isStatusBarLyricsEnabled = prefs.getBooleanStrict("status_bar_lyrics", false)
        val isNotificationLyricsEnabled = prefs.getBooleanStrict("notification_lyrics", false)
        val hnw = !LyricWidgetProvider.hasWidget(this)
        if (controller?.isPlaying != true || (!isStatusBarLyricsEnabled && !isNotificationLyricsEnabled && hnw)) return
        val cPos = (controller?.contentPosition ?: 0).toULong()
        val nextUpdate = syncedLyrics?.text?.flatMap { line ->
            if (hnw && line.start <= cPos) listOf() else if (hnw) listOf(line.start) else
                (line.words?.map { it.timeRange.first }?.filter { it > cPos } ?: listOf())
                    .let { i -> if (line.start > cPos) i + line.start else i }
        }?.minOrNull()
        nextUpdate?.let {
            handler.postDelayed(
                sendLyrics, ((it - cPos).toLong()
                        / (controller?.playbackParameters?.speed ?: 1f)).toLong()
            )
        }
    }

    private fun sendLyricNow(new: Boolean) {
        if (new)
            LyricWidgetProvider.update(this)
        else
            LyricWidgetProvider.adapterUpdate(this)
        val isStatusBarLyricsEnabled = prefs.getBooleanStrict("status_bar_lyrics", false)
        val highlightedLyric = if (isStatusBarLyricsEnabled && controller?.playWhenReady == true)
            getCurrentLyricIndex(false)?.let {
                syncedLyrics?.text?.get(it)?.text
            }
        else null
        val notificationLyric = getActiveNotificationLyric()
        if (lastSentHighlightedLyric != highlightedLyric || lastSentNotificationLyric != notificationLyric) {
            val notifLyricChanged = lastSentNotificationLyric != notificationLyric
            lastSentHighlightedLyric = highlightedLyric
            lastSentNotificationLyric = notificationLyric
            handler.post {
                endedWorkaroundPlayer?.let {
                    if (notifLyricChanged) {
                        it.updateLyricNow()
                    }
                    // This will access the media notification controller's getters. But because
                    // controller callback ordering is undefined and in practice our service
                    // controller sometimes gets called first, this would cause us to access a stale
                    // PlaybackInfo in the media notification controller which causes wrong decision
                    // for startInForegroundRequired and that leads to crash.
                    if (Looper.myLooper() != it.applicationLooper)
                        throw UnsupportedOperationException("wrong looper for triggerNotificationUpdate")
                    isManualNotificationUpdate = true
                    triggerNotificationUpdate()
                    isManualNotificationUpdate = false
                }
            }
        }
    }

    fun getCurrentLyricIndex(withTranslation: Boolean): Int? {
        val lines = syncedLyrics?.text?.mapIndexed { i, it -> i to it }?.filter {
            it.second.start <= (controller?.currentPosition ?: 0).toULong()
                    && (!it.second.isTranslated || withTranslation)
        }
        // return first non-blank line if there are are multiple lines, else the first blank like
        val max = lines?.maxByOrNull { it.second.start }
        if (max == null) {
            return null
        }
        val maxLines =
            lines.filter { it.second.start == max.second.start && it.second.text.isNotBlank() }
        return maxLines.firstOrNull()?.first ?: max.first
    }

    override fun onForegroundServiceStartNotAllowedException() {
        Log.w(TAG, "Failed to resume playback :/")
        if (mayThrowForegroundServiceStartNotAllowed()
            || mayThrowForegroundServiceStartNotAllowedMiui()
        ) {
            if (supportsNotificationPermission() && !hasNotificationPermission()) {
                Log.e(
                    TAG, Log.getThrowableString(
                        IllegalStateException(
                            "onForegroundServiceStartNotAllowedException shouldn't be called on T+"
                        )
                    )!!
                )
                return
            }
            @SuppressLint("MissingPermission") // false positive
            nm.notify(NOTIFY_ID, NotificationCompat.Builder(this, NOTIFY_CHANNEL_ID).apply {
                setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                setAutoCancel(true)
                setCategory(NotificationCompat.CATEGORY_ERROR)
                setSmallIcon(R.drawable.ic_error)
                setContentTitle(this@GramophonePlaybackService.getString(R.string.fgs_failed_title))
                setContentText(this@GramophonePlaybackService.getString(R.string.fgs_failed_text))
                setContentIntent(
                    PendingIntent.getActivity(
                        this@GramophonePlaybackService,
                        PENDING_INTENT_NOTIFY_ID,
                        Intent(this@GramophonePlaybackService, MainActivity::class.java)
                            .putExtra(MainActivity.PLAYBACK_AUTO_START_FOR_FGS, true),
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                    )
                )
                setVibrate(longArrayOf(0L, 200L))
                setLights(0, 0, 0)
                setBadgeIconType(NotificationCompat.BADGE_ICON_NONE)
                setSound(null)
            }.build())
        } else {
            handler.post {
                throw IllegalStateException("onForegroundServiceStartNotAllowedException shouldn't be called on T+")
            }
        }
    }

    // --- MediaLibrarySession.Callback Implementation ---

    override fun onGetLibraryRoot(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        params: LibraryParams?
    ): ListenableFuture<LibraryResult<MediaItem>> {
        val tabCount = params?.extras?.getInt(MediaConstants.EXTRAS_KEY_ROOT_CHILDREN_LIMIT,
            4) ?: 4
        return libraryTreeLoader.getLibraryRoot(tabCount)
    }

    override fun onGetChildren(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        parentId: String,
        page: Int,
        pageSize: Int,
        params: LibraryParams?
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
        return libraryTreeLoader.getChildren(parentId, page, pageSize, params)
    }

    override fun onGetItem(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        mediaId: String
    ): ListenableFuture<LibraryResult<MediaItem>> {
        return libraryTreeLoader.getItem(mediaId)
    }

    override fun onSearch(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        query: String,
        params: LibraryParams?
    ): ListenableFuture<LibraryResult<Void>> {
        session.notifySearchResultChanged(browser, query, 0, params)
        return Futures.immediateFuture(LibraryResult.ofVoid())
    }

    override fun onGetSearchResult(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        query: String,
        page: Int,
        pageSize: Int,
        params: LibraryParams?
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
        return libraryTreeLoader.getSearchResult(query, page, pageSize, params)
    }

    override fun onAddMediaItems(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
        mediaItems: List<MediaItem>
    ): ListenableFuture<List<MediaItem>> = lifecycleScope.future(Dispatchers.Default) {
        val expanded = libraryTreeLoader.addMediaItems(mediaItems).await()
        mapMediaItemsForFavorites(expanded.mediaItems)
    }

    override fun onSetMediaItems(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
        mediaItems: List<MediaItem>,
        startIndex: Int,
        startPositionMs: Long
    ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = lifecycleScope.future(Dispatchers.Default) {
        val expanded = libraryTreeLoader.addMediaItems(mediaItems).await()
        val mapped = mapMediaItemsForFavorites(expanded.mediaItems)
        MediaSession.MediaItemsWithStartPosition(mapped, expanded.startIndex ?: startIndex, startPositionMs)
    }
}
