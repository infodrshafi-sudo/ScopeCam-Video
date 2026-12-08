package dev.toniogela.scopecamera

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.view.Surface
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import android.os.Handler
import android.os.HandlerThread

/**
 * Records the JPEG frames produced by the non-UVC Geek Szitman camera protocol as a silent MP4.
 * Frames are drawn to a MediaCodec input surface and encoded as H.264. Work is kept off the USB
 * reader thread; if encoding falls behind, the newest frame replaces the pending frame.
 */
class JpegVideoRecorder(
    private val outputFile: File,
    firstFrame: ByteArray,
    rotationDegrees: Int = 0,
    private val onFinished: (Result<File>) -> Unit,
) {
    private val width: Int
    private val height: Int
    private val rotationDegrees = ((rotationDegrees % 360) + 360) % 360
    private val codec: MediaCodec
    private val inputSurface: Surface
    private val muxer: MediaMuxer
    private val workerThread = HandlerThread("scope-video-encoder").apply { start() }
    private val worker = Handler(workerThread.looper)
    private val pendingFrame = AtomicReference<ByteArray?>()
    private val stateLock = Any()
    private var workerScheduled = false
    private var acceptingFrames = true
    private var muxerStarted = false
    private var videoTrack = -1
    private var callbackSent = false

    init {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(firstFrame, 0, firstFrame.size, bounds)
        require(bounds.outWidth > 1 && bounds.outHeight > 1) { "Cannot read camera frame dimensions" }
        val sourceWidth = bounds.outWidth and -2
        val sourceHeight = bounds.outHeight and -2
        val swapsDimensions = rotationDegrees == 90 || rotationDegrees == 270
        width = if (swapsDimensions) sourceHeight else sourceWidth
        height = if (swapsDimensions) sourceWidth else sourceHeight
        require(width > 0 && height > 0) { "Invalid camera frame dimensions" }
        outputFile.parentFile?.mkdirs()

        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, (width * height * 4).coerceIn(1_500_000, 16_000_000))
            setInteger(MediaFormat.KEY_FRAME_RATE, 20)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        inputSurface = codec.createInputSurface()
        muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        codec.start()
        offerFrame(firstFrame)
    }

    fun offerFrame(jpeg: ByteArray) {
        synchronized(stateLock) {
            if (!acceptingFrames) return
            pendingFrame.set(jpeg)
            if (!workerScheduled) {
                workerScheduled = true
                worker.post(::processPendingFrames)
            }
        }
    }

    private fun processPendingFrames() {
        while (true) {
            val jpeg = pendingFrame.getAndSet(null) ?: break
            try {
                writeFrame(jpeg)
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

    private fun writeFrame(jpeg: ByteArray) {
        val bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return
        var canvas: Canvas? = null
        try {
            canvas = inputSurface.lockCanvas(null)
            canvas.drawColor(Color.BLACK)

            val radians = Math.toRadians(rotationDegrees.toDouble())
            val rotatedBoundsWidth = kotlin.math.abs(bitmap.width * kotlin.math.cos(radians)) +
                kotlin.math.abs(bitmap.height * kotlin.math.sin(radians))
            val rotatedBoundsHeight = kotlin.math.abs(bitmap.width * kotlin.math.sin(radians)) +
                kotlin.math.abs(bitmap.height * kotlin.math.cos(radians))
            val scale = minOf(width / rotatedBoundsWidth, height / rotatedBoundsHeight)

            canvas.save()
            canvas.translate(width / 2f, height / 2f)
            canvas.rotate(rotationDegrees.toFloat())
            canvas.scale(scale.toFloat(), scale.toFloat())
            canvas.drawBitmap(
                bitmap,
                -bitmap.width / 2f,
                -bitmap.height / 2f,
                Paint(Paint.FILTER_BITMAP_FLAG),
            )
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
            worker.post {
                finishRecording(null)
            }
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
            pendingFrame.getAndSet(null)?.let(::writeFrame)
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
}
