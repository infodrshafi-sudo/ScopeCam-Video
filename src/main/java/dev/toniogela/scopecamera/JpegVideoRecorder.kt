package dev.toniogela.scopecamera

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

/**
 * Records either JPEG frames (Supercamera) or raw Bitmaps (calibrated UVC preview) into a silent MP4.
 * Applies arbitrary 0–360° rotation plus horizontal/vertical flip on the encoder input Surface canvas.
 * Work runs off the camera/UI thread; if encoding falls behind, the newest frame replaces the pending one.
 */
class JpegVideoRecorder private constructor(
    private val outputFile: File,
    srcWidth: Int,
    srcHeight: Int,
    calibration: CameraCalibration,
    private val onFinished: (Result<File>) -> Unit,
) {
    private val calibration = calibration.normalized()
    private val width: Int
    private val height: Int
    private val codec: MediaCodec
    private val inputSurface: Surface
    private val muxer: MediaMuxer
    private val workerThread = HandlerThread("scope-video-encoder").apply { start() }
    private val worker = Handler(workerThread.looper)
    private val pendingFrame = AtomicReference<PendingFrame?>()
    private val stateLock = Any()
    private var workerScheduled = false
    private var acceptingFrames = true
    private var muxerStarted = false
    private var videoTrack = -1
    private var callbackSent = false

    private sealed class PendingFrame {
        class Jpeg(val bytes: ByteArray) : PendingFrame()
        class RawBitmap(val bitmap: Bitmap) : PendingFrame()
    }

    init {
        require(srcWidth > 1 && srcHeight > 1) { "Invalid camera frame dimensions" }
        val (boundW, boundH) = this.calibration.transformedBounds(srcWidth.toFloat(), srcHeight.toFloat())
        val maxSide = 1920f
        val scale = if (maxOf(boundW, boundH) > maxSide) maxSide / maxOf(boundW, boundH) else 1f
        width = (boundW * scale).roundToInt().coerceAtLeast(2) and -2
        height = (boundH * scale).roundToInt().coerceAtLeast(2) and -2
        require(width > 0 && height > 0) { "Invalid output video dimensions" }
        outputFile.parentFile?.mkdirs()

        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, (width * height * 4).coerceIn(1_500_000, 16_000_000))
            setInteger(MediaFormat.KEY_FRAME_RATE, 20)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val createdCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        var createdSurface: Surface? = null
        var createdMuxer: MediaMuxer? = null
        try {
            createdCodec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            createdSurface = createdCodec.createInputSurface()
            createdMuxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            createdCodec.start()
        } catch (error: Throwable) {
            runCatching { createdCodec.release() }
            runCatching { createdSurface?.release() }
            runCatching { createdMuxer?.release() }
            workerThread.quitSafely()
            throw error
        }
        codec = createdCodec
        inputSurface = createdSurface!!
        muxer = createdMuxer!!
    }

    fun offerFrame(jpeg: ByteArray) {
        enqueueFrame(PendingFrame.Jpeg(jpeg))
    }

    /**
     * Takes ownership of [bitmap] and recycles it after encoding (or immediately if dropped).
     */
    fun offerBitmap(bitmap: Bitmap) {
        enqueueFrame(PendingFrame.RawBitmap(bitmap))
    }

    private fun enqueueFrame(frame: PendingFrame) {
        var dropped: PendingFrame? = null
        synchronized(stateLock) {
            if (!acceptingFrames) {
                recycleIfBitmap(frame)
                return
            }
            dropped = pendingFrame.getAndSet(frame)
            if (!workerScheduled) {
                workerScheduled = true
                worker.post(::processPendingFrames)
            }
        }
        dropped?.let(::recycleIfBitmap)
    }

    private fun processPendingFrames() {
        while (true) {
            val next = pendingFrame.getAndSet(null) ?: break
            try {
                writeFrame(next)
            } catch (error: Throwable) {
                stopWithError(error)
                return
            }
        }
        synchronized(stateLock) {
            workerScheduled = false
            if (acceptingFrames && pendingFrame.get() != null) {
                workerScheduled = true
                worker.post(::processPendingFrames)
            }
        }
    }

    private fun writeFrame(frame: PendingFrame) {
        val bitmap = when (frame) {
            is PendingFrame.Jpeg -> BitmapFactory.decodeByteArray(frame.bytes, 0, frame.bytes.size) ?: return
            is PendingFrame.RawBitmap -> frame.bitmap
        }
        var canvas: Canvas? = null
        try {
            canvas = inputSurface.lockCanvas(null)
            canvas.drawColor(Color.BLACK)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG)
            val srcW = bitmap.width.toFloat()
            val srcH = bitmap.height.toFloat()
            val (boundW, boundH) = calibration.transformedBounds(srcW, srcH)
            val fit = minOf(width / boundW, height / boundH)
            val sx = if (calibration.flipHorizontal) -fit else fit
            val sy = if (calibration.flipVertical) -fit else fit

            canvas.save()
            canvas.translate(width / 2f, height / 2f)
            canvas.rotate(calibration.rotationDegrees)
            canvas.scale(sx, sy)
            canvas.drawBitmap(bitmap, null, RectF(-srcW / 2f, -srcH / 2f, srcW / 2f, srcH / 2f), paint)
            canvas.restore()
        } finally {
            if (canvas != null) inputSurface.unlockCanvasAndPost(canvas)
            bitmap.recycle()
        }
        drainEncoder(endOfStream = false)
    }

    fun stop() {
        synchronized(stateLock) {
            if (!acceptingFrames) return
            acceptingFrames = false
            worker.post { finishRecording(null) }
        }
    }

    private fun stopWithError(error: Throwable) {
        synchronized(stateLock) {
            if (!acceptingFrames) return
            acceptingFrames = false
            worker.post { finishRecording(error) }
        }
    }

    private fun finishRecording(previousError: Throwable?) {
        var failure = previousError
        try {
            pendingFrame.getAndSet(null)?.let { frame ->
                if (failure == null) writeFrame(frame) else recycleIfBitmap(frame)
            }
            if (failure == null) {
                codec.signalEndOfInputStream()
                drainEncoder(endOfStream = true)
            }
        } catch (error: Throwable) {
            if (failure == null) failure = error
        } finally {
            runCatching { codec.stop() }
            runCatching { codec.release() }
            runCatching { inputSurface.release() }
            runCatching { if (muxerStarted) muxer.stop() }
            runCatching { muxer.release() }
            pendingFrame.getAndSet(null)?.let(::recycleIfBitmap)
        }

        if (!callbackSent) {
            callbackSent = true
            if (failure == null && outputFile.exists() && outputFile.length() > 0L) {
                onFinished(Result.success(outputFile))
            } else {
                outputFile.delete()
                onFinished(Result.failure(failure ?: IllegalStateException("No video frames were recorded")))
            }
        }
        workerThread.quitSafely()
    }

    private fun drainEncoder(endOfStream: Boolean) {
        val info = MediaCodec.BufferInfo()
        var idlePolls = 0
        while (true) {
            val index = codec.dequeueOutputBuffer(info, if (endOfStream) 10_000L else 0L)
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream || ++idlePolls >= 100) return
                }
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    check(!muxerStarted) { "Encoder output format changed more than once" }
                    videoTrack = muxer.addTrack(codec.outputFormat)
                    muxer.start()
                    muxerStarted = true
                }
                index >= 0 -> {
                    val buffer = codec.getOutputBuffer(index)
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                    if (info.size > 0) {
                        check(muxerStarted && buffer != null) { "Video encoder did not initialise the MP4 output" }
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        muxer.writeSampleData(videoTrack, buffer, info)
                    }
                    val isEnd = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    codec.releaseOutputBuffer(index, false)
                    if (isEnd) return
                }
            }
        }
    }

    private fun recycleIfBitmap(frame: PendingFrame) {
        if (frame is PendingFrame.RawBitmap && !frame.bitmap.isRecycled) {
            frame.bitmap.recycle()
        }
    }

    companion object {
        fun fromJpeg(
            outputFile: File,
            firstFrame: ByteArray,
            calibration: CameraCalibration,
            onFinished: (Result<File>) -> Unit,
        ): JpegVideoRecorder {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(firstFrame, 0, firstFrame.size, bounds)
            require(bounds.outWidth > 1 && bounds.outHeight > 1) { "Cannot read camera frame dimensions" }
            return JpegVideoRecorder(outputFile, bounds.outWidth, bounds.outHeight, calibration, onFinished).apply {
                offerFrame(firstFrame)
            }
        }

        fun fromBitmap(
            outputFile: File,
            firstBitmap: Bitmap,
            calibration: CameraCalibration,
            onFinished: (Result<File>) -> Unit,
        ): JpegVideoRecorder {
            require(firstBitmap.width > 1 && firstBitmap.height > 1) { "Cannot read camera frame dimensions" }
            return JpegVideoRecorder(outputFile, firstBitmap.width, firstBitmap.height, calibration, onFinished).apply {
                offerBitmap(firstBitmap)
            }
        }
    }
}
