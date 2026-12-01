package com.ozidesk.agent

import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

class ScreenEncoder(
    private val mediaProjection: MediaProjection,
    private val displayWidth: Int,
    private val displayHeight: Int,
    private val densityDpi: Int,
    private val maxSize: Int = 960,
    private val bitrate: Int = 2_500_000,
    private val fps: Int = 30,
    private val onVideoInfo: (width: Int, height: Int, fps: Int) -> Unit,
    private val onFrame: (ByteArray) -> Unit,
    private val onError: (String) -> Unit
) {
    private val tag = "OziDeskEncoder"
    private val running = AtomicBoolean(false)
    private var codec: MediaCodec? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var inputSurface: Surface? = null
    private var workerThread: Thread? = null

    @Volatile
    private var lastSpsPps: ByteArray? = null

    var encodedWidth: Int = 720
        private set
    var encodedHeight: Int = 1280
        private set

    fun start() {
        if (!running.compareAndSet(false, true)) return

        val (w, h) = computeAlignedSize(displayWidth, displayHeight, maxSize)
        encodedWidth = w
        encodedHeight = h

        try {
            val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                )
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                setInteger(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    setInteger(MediaFormat.KEY_PRIORITY, 0) // Realtime priority
                }
            }

            try {
                encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            } catch (e: Exception) {
                Log.w(tag, "Low-latency configure failed, retrying with basic AVC format: ${e.message}")
                val basic = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
                    setInteger(
                        MediaFormat.KEY_COLOR_FORMAT,
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                    )
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                    setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                }
                encoder.configure(basic, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }

            val surface = encoder.createInputSurface()
            encoder.start()

            val vd = mediaProjection.createVirtualDisplay(
                "oziDesk-Display",
                w,
                h,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface,
                null,
                null
            )

            codec = encoder
            inputSurface = surface
            virtualDisplay = vd

            onVideoInfo(w, h, fps)
            Log.i(tag, "Encoder started: ${w}x${h} @ ${fps}fps, ${bitrate / 1000}kbps")

            workerThread = Thread({ drainLoop(encoder) }, "OziDesk-Encoder").apply {
                priority = Thread.MAX_PRIORITY
                start()
            }
        } catch (e: Exception) {
            Log.e(tag, "Failed to start encoder", e)
            running.set(false)
            cleanup()
            onError("Failed to start screen encoder: ${e.message}")
        }
    }

    fun requestKeyframe() {
        try {
            lastSpsPps?.let { onFrame(it) }
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
            codec?.setParameters(params)
        } catch (e: Exception) {
            Log.w(tag, "requestKeyframe failed: ${e.message}")
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        try {
            workerThread?.join(500)
        } catch (_: InterruptedException) {}
        cleanup()
        Log.i(tag, "Encoder stopped")
    }

    private fun drainLoop(encoder: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (running.get()) {
            val outIndex = try {
                encoder.dequeueOutputBuffer(info, 25_000)
            } catch (e: Exception) {
                if (running.get()) Log.w(tag, "dequeueOutputBuffer error: ${e.message}")
                break
            }

            if (outIndex >= 0) {
                try {
                    val outBuf = encoder.getOutputBuffer(outIndex)
                    if (outBuf != null && info.size > 0) {
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)

                        val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0

                        if (isConfig) {
                            val packet = ByteArray(1 + info.size)
                            packet[0] = 0x01
                            outBuf.get(packet, 1, info.size)
                            lastSpsPps = packet
                            onFrame(packet)
                        } else {
                            val packet = ByteArray(9 + info.size)
                            packet[0] = if (isKey) 0x02 else 0x03
                            writeLongBE(packet, 1, info.presentationTimeUs)
                            outBuf.get(packet, 9, info.size)
                            onFrame(packet)
                        }
                    }
                } finally {
                    try {
                        encoder.releaseOutputBuffer(outIndex, false)
                    } catch (_: Exception) {}
                }
            }
        }
    }

    private fun cleanup() {
        try { virtualDisplay?.release() } catch (_: Exception) {}
        virtualDisplay = null
        try { codec?.stop() } catch (_: Exception) {}
        try { codec?.release() } catch (_: Exception) {}
        codec = null
        try { inputSurface?.release() } catch (_: Exception) {}
        inputSurface = null
    }

    private fun computeAlignedSize(srcW: Int, srcH: Int, maxDim: Int): Pair<Int, Int> {
        val longest = maxOf(srcW, srcH).coerceAtLeast(1)
        val scale = if (longest > maxDim) maxDim.toFloat() / longest.toFloat() else 1f
        var w = ((srcW * scale).toInt() / 16) * 16
        var h = ((srcH * scale).toInt() / 16) * 16
        w = w.coerceAtLeast(160)
        h = h.coerceAtLeast(160)
        return w to h
    }

    private fun writeLongBE(dst: ByteArray, offset: Int, value: Long) {
        dst[offset] = ((value ushr 56) and 0xFF).toByte()
        dst[offset + 1] = ((value ushr 48) and 0xFF).toByte()
        dst[offset + 2] = ((value ushr 40) and 0xFF).toByte()
        dst[offset + 3] = ((value ushr 32) and 0xFF).toByte()
        dst[offset + 4] = ((value ushr 24) and 0xFF).toByte()
        dst[offset + 5] = ((value ushr 16) and 0xFF).toByte()
        dst[offset + 6] = ((value ushr 8) and 0xFF).toByte()
        dst[offset + 7] = (value and 0xFF).toByte()
    }
}
