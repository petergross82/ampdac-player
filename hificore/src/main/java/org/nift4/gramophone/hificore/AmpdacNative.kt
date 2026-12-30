package org.nift4.gramophone.hificore

import java.nio.ByteBuffer

/** JNI bindings for libampdac. The caller keeps the UsbDeviceConnection that owns [fd]. */
object AmpdacNative {
    const val PCM_S16LE = 0
    const val PCM_S32LE = 1
    const val PCM_S24_3LE = 3

    const val ERR_BUSY = -4
    const val ERR_UNSUPPORTED = -5
    const val ERR_FORMAT = -6
    const val ERR_TIMEOUT = -9

    init {
        System.loadLibrary("hificore")
    }

    external fun open(fd: Int): Long
    external fun configurePcm(session: Long, rate: Int, channels: Int, format: Int, volume: Float): Int
    external fun start(session: Long): Int
    external fun hold(hold: Boolean)
    external fun write(session: Long, buffer: ByteBuffer, position: Int, length: Int): Int
    external fun drop(session: Long): Int
    external fun pollDrain(session: Long): Int
    external fun pendingFrames(session: Long): Long
    external fun diagnostics(session: Long): String?
    external fun setVolume(session: Long, volume: Float)
    external fun setFeatureVolume(session: Long, position: Float)
    external fun hostOwnsVolume(session: Long): Boolean
    external fun featureSafePosition(session: Long): Float
    external fun featureNeedsAlign(session: Long): Boolean
    external fun featurePosition(session: Long): Float
    external fun close(session: Long)
    external fun resetFd(fd: Int): Int
    external fun lastError(): String
    external fun setLogSink(sink: LogSink?)

    fun interface LogSink {
        fun line(text: String)
    }
}
