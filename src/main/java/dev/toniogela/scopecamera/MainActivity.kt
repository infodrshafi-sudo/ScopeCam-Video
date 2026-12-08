package dev.toniogela.scopecamera

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Bitmap
import android.graphics.Matrix
import java.io.ByteArrayOutputStream
import android.net.Uri
import android.graphics.Color
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.FrameLayout
import android.widget.FrameLayout.LayoutParams
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.herohan.uvcapp.CameraHelper
import com.herohan.uvcapp.ICameraHelper
import com.herohan.uvcapp.IImageCapture
import com.herohan.uvcapp.VideoCapture
import com.serenegiant.usb.Size
import com.serenegiant.usb.UVCCamera
import com.serenegiant.widget.AspectRatioSurfaceView
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

class MainActivity : Activity() {

    private lateinit var usb: UsbManager
    private lateinit var uvcView: AspectRatioSurfaceView
    private lateinit var imageView: ImageView
    private lateinit var status: TextView
    private lateinit var sizeSpinner: Spinner
    private lateinit var lockButton: ImageButton
    private lateinit var screenshotButton: ImageButton
    private lateinit var recordButton: ImageButton
    private lateinit var captureControls: LinearLayout
    private lateinit var rotationSlider: VerticalRotationSlider
    private lateinit var rotationValue: TextView

    @Volatile private var cameraRotationDegrees = 0
    @Volatile private var uvcRecordingRotation = 0
    @Volatile private var isRecording = false
    @Volatile private var recordingMode: RecordingMode? = null
    private var uvcRecordingFile: File? = null
    @Volatile private var superVideoRecorder: JpegVideoRecorder? = null

    private enum class RecordingMode { UVC, SUPERCAMERA }

    private var uvc: ICameraHelper? = null
    private var superCam: Supercamera? = null
    private val decoder = Handler(HandlerThread("jpeg-decode").apply { start() }.looper)
    private val pendingJpeg = AtomicReference<ByteArray?>()
    @Volatile private var lastJpeg: ByteArray? = null

    private val permissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) openSupercamera()
            else showStatus("USB permission denied")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        usb = getSystemService(UsbManager::class.java)

        uvcView = AspectRatioSurfaceView(this).apply { visibility = View.GONE }
        imageView = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; visibility = View.GONE }
        status = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 18f; gravity = Gravity.CENTER; setPadding(48, 0, 48, 0); text = HINT
        }
        sizeSpinner = Spinner(this).apply { setBackgroundColor(0x80000000.toInt()); visibility = View.GONE }
        lockButton = ImageButton(this).apply {
            setBackgroundColor(0x80000000.toInt())
            setOnClickListener { toggleOrientationLock() }
        }
        showLockState(locked = false)
        screenshotButton = ImageButton(this).apply {
            setBackgroundColor(0x99000000.toInt())
            setImageResource(R.drawable.ic_photo_camera)
            contentDescription = "Capture screenshot"
            setPadding(dp(14), dp(14), dp(14), dp(14))
            visibility = View.GONE
            setOnClickListener { takeScreenshot() }
        }
        recordButton = ImageButton(this).apply {
            setBackgroundColor(0x99000000.toInt())
            setImageResource(R.drawable.ic_record)
            contentDescription = "Start video recording"
            setPadding(dp(14), dp(14), dp(14), dp(14))
            visibility = View.GONE
            setOnClickListener { toggleVideoRecording() }
        }
        captureControls = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            orientation = LinearLayout.VERTICAL
            addView(screenshotButton, LinearLayout.LayoutParams(dp(56), dp(56)).apply { bottomMargin = dp(18) })
            addView(recordButton, LinearLayout.LayoutParams(dp(56), dp(56)))
            visibility = View.GONE
        }
        val controls = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(sizeSpinner)
            addView(lockButton)
            // Keep the buttons clear of the punch-hole and rounded corners even while the bars are hidden.
            setOnApplyWindowInsetsListener { v, insets ->
                val i = insets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(i.left, i.top, i.right, 0)
                insets
            }
        }

        rotationValue = TextView(this).apply {
            text = "0°"
            setTextColor(Color.WHITE)
            textSize = 14f
            gravity = Gravity.CENTER
            contentDescription = "Current camera rotation"
        }
        rotationSlider = VerticalRotationSlider(this).apply {
            setRotationDegrees(cameraRotationDegrees)
            onRotationChanged = { degrees -> applyCameraRotation(degrees) }
            contentDescription = "Vertical camera rotation slider, 0 to 360 degrees"
        }
        val rotate90Button = TextView(this).apply {
            text = "90°"
            textSize = 15f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setBackgroundColor(0xFF147FC1.toInt())
            contentDescription = "Rotate camera by 90 degrees"
            setOnClickListener { applyCameraRotation((cameraRotationDegrees + 90) % 360) }
        }
        val rotationPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(0xFF071D2B.toInt())
            addView(TextView(this@MainActivity).apply {
                text = "ROTATE"
                textSize = 10f
                setTextColor(0xFFB8DDF3.toInt())
                gravity = Gravity.CENTER
            }, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(30)))
            addView(rotationValue, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(24)))
            addView(rotationSlider, LinearLayout.LayoutParams(dp(64), 0, 1f))
            addView(rotate90Button, LinearLayout.LayoutParams(dp(58), dp(52)).apply {
                topMargin = dp(6)
                bottomMargin = dp(14)
            })
            setOnApplyWindowInsetsListener { v, insets ->
                val i = insets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(i.left, i.top, 0, i.bottom)
                insets
            }
        }

        val previewContainer = FrameLayout(this).apply {
            addView(uvcView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER))
            addView(imageView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            addView(status, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))
            addView(controls, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END))
        }
        val capturePanel = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(captureControls, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))
            setOnApplyWindowInsetsListener { v, insets ->
                val i = insets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(0, i.top, i.right, i.bottom)
                insets
            }
        }
        val mainContent = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(rotationPanel, LinearLayout.LayoutParams(dp(76), LayoutParams.MATCH_PARENT))
            addView(previewContainer, LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
            addView(capturePanel, LinearLayout.LayoutParams(dp(92), LayoutParams.MATCH_PARENT))
        }
        setContentView(FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(mainContent, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        })

        // Immersive fullscreen: draw edge to edge (also under the camera cutout), bars come back on swipe.
        window.setDecorFitsSystemWindows(false)
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        window.insetsController?.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE

        uvcView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) { uvc?.addSurface(holder.surface, false) }
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
            override fun surfaceDestroyed(holder: SurfaceHolder) { uvc?.removeSurface(holder.surface) }
        })

        val filter = IntentFilter(ACTION_USB_PERMISSION)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(permissionReceiver, filter, RECEIVER_NOT_EXPORTED)
        else registerReceiver(permissionReceiver, filter)
    }

    // Re-hide after anything that brings the bars back (permission dialogs, recents, the notification shade).
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) window.insetsController?.hide(WindowInsets.Type.systemBars())
    }

    private fun toggleOrientationLock() {
        val locked = requestedOrientation != ActivityInfo.SCREEN_ORIENTATION_LOCKED
        requestedOrientation = if (locked) ActivityInfo.SCREEN_ORIENTATION_LOCKED else ActivityInfo.SCREEN_ORIENTATION_SENSOR
        showLockState(locked)
    }

    private fun showLockState(locked: Boolean) {
        lockButton.setImageResource(if (locked) R.drawable.ic_lock else R.drawable.ic_lock_open)
        lockButton.contentDescription = if (locked) "Unlock orientation" else "Lock orientation"
    }

    override fun onDestroy() {
        if (isRecording) stopVideoRecording()
        unregisterReceiver(permissionReceiver)
        decoder.looper.quitSafely()
        super.onDestroy()
    }

    override fun onStart() {
        super.onStart()
        // Android 9+ denies USB permission for UVC devices unless the app holds CAMERA.
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startUvc()
        else requestPermissions(arrayOf(Manifest.permission.CAMERA), REQUEST_CAMERA)
        openSupercamera()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (requestCode != REQUEST_CAMERA) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startUvc()
        else if (superCam == null) showStatus("Camera permission is needed for UVC cameras")
    }

    private fun startUvc() {
        if (uvc == null) uvc = CameraHelper().apply {
            setStateCallback(uvcCallback)
            // Video is intentionally silent; no microphone permission or audio track is used.
            setVideoCaptureConfig(
                getVideoCaptureConfig()
                    .setAudioCaptureEnable(false)
                    .setVideoFrameRate(25)
                    .setIFrameInterval(1)
            )
        }
    }

    override fun onStop() {
        if (isRecording) stopVideoRecording()
        uvc?.release()
        uvc = null
        superCam?.stop()
        superCam = null
        super.onStop()
    }

    // Launched again by USB_DEVICE_ATTACHED (singleTop): the UVC helper notices by itself, the supercamera doesn't.
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openSupercamera()
    }

    private fun showStatus(text: String?) {
        status.text = text
        status.visibility = if (text == null) View.GONE else View.VISIBLE
    }

    // --- Supercamera (vendor protocol) ---

    private fun openSupercamera() {
        if (superCam != null) return
        val device = usb.deviceList.values.firstOrNull(Supercamera::isSupported) ?: return
        if (!usb.hasPermission(device)) {
            val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            usb.requestPermission(device, PendingIntent.getBroadcast(this, 0, Intent(ACTION_USB_PERMISSION).setPackage(packageName), flags))
            return
        }
        val cam = Supercamera(usb, device)
        try {
            cam.start(
                onFrame = { jpeg ->
                    lastJpeg = jpeg
                    if (recordingMode == RecordingMode.SUPERCAMERA) superVideoRecorder?.offerFrame(jpeg)
                    // Decode off the USB thread so reads never stall; frames arriving mid-decode replace the pending one.
                    if (pendingJpeg.getAndSet(jpeg) == null) decoder.post {
                        val next = pendingJpeg.getAndSet(null) ?: return@post
                        // ponytail: new Bitmap per frame; reuse via inBitmap if GC stutters show up
                        BitmapFactory.decodeByteArray(next, 0, next.size)?.let { runOnUiThread { imageView.setImageBitmap(it) } }
                    }
                },
                // The camera's frames are already JPEGs: save the pressed one as is.
                onButton = { lastJpeg?.let { jpeg -> decoder.post { saveJpeg(jpeg) } } },
                onStopped = { _ ->
                    runOnUiThread {
                        cam.stop()
                        if (superCam === cam) {
                            if (recordingMode == RecordingMode.SUPERCAMERA) stopVideoRecording()
                            superCam = null
                            imageView.visibility = View.GONE
                            showCaptureControls(uvcView.visibility == View.VISIBLE)
                            if (uvcView.visibility != View.VISIBLE) showStatus(HINT)
                            // Unplugging also lands here, so an error message would just be noise.
                        }
                    }
                },
            )
        } catch (e: IOException) {
            showStatus("Supercamera: ${e.message}")
            return
        }
        superCam = cam
        imageView.rotation = cameraRotationDegrees.toFloat()
        imageView.visibility = View.VISIBLE
        showCaptureControls(true)
        showStatus(null)
    }

    // --- UVC ---

    private val uvcCallback = object : ICameraHelper.StateCallback {
        // The helper reports every USB device, supercameras included; those aren't UVC and are handled by openSupercamera().
        override fun onAttach(device: UsbDevice) { if (!Supercamera.isSupported(device)) uvc?.selectDevice(device) }
        override fun onDeviceOpen(device: UsbDevice, isFirstOpen: Boolean) { uvc?.openCamera() }

        override fun onCameraOpen(device: UsbDevice) {
            val h = uvc ?: return
            val sizes = h.supportedSizeList.orEmpty()
                .sortedWith(
                    compareByDescending<Size> { it.width.toLong() * it.height.toLong() }
                        .thenBy { it.type != UVCCamera.UVC_VS_FRAME_MJPEG }
                        .thenByDescending { it.fps }
                )

            // This Lightswim camera is advertised as 1920x1440 (2 MP). Select that mode
            // automatically when the camera actually advertises it; prefer MJPEG at the
            // same resolution because it is much more USB-bandwidth efficient than YUYV.
            // If 1920x1440 is not exposed by this particular camera/firmware, use the
            // highest-resolution mode the UVC device reports, with MJPEG as the tie-breaker.
            val bestSize = sizes.firstOrNull {
                it.width == 1920 && it.height == 1440 && it.type == UVCCamera.UVC_VS_FRAME_MJPEG
            } ?: sizes.firstOrNull { it.width == 1920 && it.height == 1440 }
                ?: sizes.firstOrNull()

            bestSize?.takeIf { !same(it, h.previewSize) }?.let(h::setPreviewSize)
            applyUvcPreviewRotation(h, cameraRotationDegrees)
            h.startPreview()
            h.previewSize?.let { uvcView.setAspectRatio(it.width, it.height) }
            h.addSurface(uvcView.holder.surface, false)
            // UVC still-image button; state 1 = pressed, 0 = released.
            h.setButtonCallback { _, state -> if (state == 1) runOnUiThread(::takeUvcPhoto) }
            uvcView.visibility = View.VISIBLE
            showCaptureControls(true)
            showStatus(null)
            showSizes(sizes)
        }

        override fun onCameraClose(device: UsbDevice) {
            uvc?.removeSurface(uvcView.holder.surface)
            if (recordingMode == RecordingMode.UVC) stopVideoRecording()
            uvcView.visibility = View.GONE
            sizeSpinner.visibility = View.GONE
            if (superCam == null) {
                showCaptureControls(false)
                showStatus(HINT)
            }
        }

        override fun onDeviceClose(device: UsbDevice) {}
        override fun onDetach(device: UsbDevice) {}
        override fun onCancel(device: UsbDevice) { showStatus("USB permission denied") }
    }

    private fun showSizes(sizes: List<Size>) {
        sizeSpinner.onItemSelectedListener = null
        sizeSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, sizes.map(::label))
        sizeSpinner.setSelection(sizes.indexOfFirst { same(it, uvc?.previewSize) }.coerceAtLeast(0), false)
        sizeSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val h = uvc ?: return
                val size = sizes[position]
                if (same(size, h.previewSize)) return
                h.stopPreview()
                h.setPreviewSize(size)
                h.startPreview()
                uvcView.setAspectRatio(size.width, size.height)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        sizeSpinner.visibility = View.VISIBLE
    }

    // --- On-screen screenshot and silent video controls ---

    private fun takeScreenshot() {
        when {
            uvcView.visibility == View.VISIBLE && uvc != null -> takeUvcPhoto()
            superCam != null -> {
                val jpeg = lastJpeg
                if (jpeg == null) toast("Camera frame is not ready")
                else decoder.post { saveJpeg(jpeg) }
            }
            else -> toast("Connect a USB camera first")
        }
    }

    private fun toggleVideoRecording() {
        if (isRecording) stopVideoRecording() else startVideoRecording()
    }

    private fun startVideoRecording() {
        when {
            uvcView.visibility == View.VISIBLE && uvc != null -> startUvcVideoRecording()
            superCam != null -> startSupercameraVideoRecording()
            else -> toast("Connect a USB camera first")
        }
    }

    private fun startUvcVideoRecording() {
        val helper = uvc ?: return
        val file = newTemporaryVideoFile()
        try {
            val options = VideoCapture.OutputFileOptions.Builder(file).build()
            uvcRecordingFile = file
            recordingMode = RecordingMode.UVC
            uvcRecordingRotation = cameraRotationDegrees
            isRecording = true
            updateRecordingButton()
            helper.startRecording(options, object : VideoCapture.OnVideoCaptureCallback {
                override fun onStart() {
                    runOnUiThread { toast("Video recording started") }
                }

                override fun onVideoSaved(outputFileResults: VideoCapture.OutputFileResults) {
                    val savedFile = uvcRecordingFile ?: file
                    uvcRecordingFile = null
                    recordingMode = null
                    isRecording = false
                    runOnUiThread { updateRecordingButton() }
                    publishVideo(savedFile, uvcRecordingRotation)
                }

                override fun onError(videoCaptureError: Int, message: String, cause: Throwable?) {
                    file.delete()
                    uvcRecordingFile = null
                    recordingMode = null
                    isRecording = false
                    runOnUiThread {
                        updateRecordingButton()
                        toast("Video recording failed: $message")
                    }
                }
            })
        } catch (error: Exception) {
            file.delete()
            uvcRecordingFile = null
            recordingMode = null
            isRecording = false
            updateRecordingButton()
            toast("Cannot start video: ${error.message}")
        }
    }

    private fun startSupercameraVideoRecording() {
        val firstFrame = lastJpeg ?: run {
            toast("Camera frame is not ready")
            return
        }
        val file = newTemporaryVideoFile()
        try {
            val recorder = JpegVideoRecorder(file, firstFrame, cameraRotationDegrees) { result ->
                runOnUiThread {
                    superVideoRecorder = null
                    recordingMode = null
                    isRecording = false
                    updateRecordingButton()
                    result.fold(
                        onSuccess = { savedFile -> publishVideo(savedFile, 0) },
                        onFailure = {
                            file.delete()
                            toast("Video recording failed: ${it.message}")
                        },
                    )
                }
            }
            superVideoRecorder = recorder
            recordingMode = RecordingMode.SUPERCAMERA
            isRecording = true
            updateRecordingButton()
            toast("Video recording started")
        } catch (error: Exception) {
            file.delete()
            superVideoRecorder = null
            recordingMode = null
            isRecording = false
            updateRecordingButton()
            toast("Cannot start video: ${error.message}")
        }
    }

    private fun stopVideoRecording() {
        when (recordingMode) {
            RecordingMode.UVC -> runCatching { uvc?.stopRecording() }
                .onFailure { toast("Cannot stop video: ${it.message}") }
            RecordingMode.SUPERCAMERA -> superVideoRecorder?.stop()
            null -> Unit
        }
    }

    private fun newTemporaryVideoFile(): File {
        val directory = File(getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: filesDir, "ScopeCam")
        if (!directory.exists()) directory.mkdirs()
        val name = "ScopeCam_${SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())}.mp4"
        return File(directory, name)
    }

    private fun publishVideo(file: File, orientationDegrees: Int = 0) {
        Thread {
            var uri: Uri? = null
            try {
                val displayName = file.name
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/ScopeCam")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                    put(MediaStore.Video.Media.ORIENTATION, ((orientationDegrees % 360 + 360) % 360 / 90) * 90)
                }
                uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                    ?: throw IOException("Could not create video in MediaStore")
                val output = contentResolver.openOutputStream(uri)
                    ?: throw IOException("Could not open saved video")
                output.use { stream -> file.inputStream().use { input -> input.copyTo(stream) } }
                val completed = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                contentResolver.update(uri, completed, null, null)
                file.delete()
                runOnUiThread { toast("Video saved to Movies/ScopeCam") }
            } catch (error: Exception) {
                uri?.let { runCatching { contentResolver.delete(it, null, null) } }
                file.delete()
                runOnUiThread { toast("Could not save video: ${error.message}") }
            }
        }.start()
    }

    private fun applyCameraRotation(degrees: Int) {
        val normalized = ((degrees % 360) + 360) % 360
        cameraRotationDegrees = normalized
        if (::rotationSlider.isInitialized) rotationSlider.setRotationDegrees(normalized)
        if (::rotationValue.isInitialized) rotationValue.text = "${normalized}°"
        if (::imageView.isInitialized) imageView.rotation = normalized.toFloat()
        uvc?.let { helper -> applyUvcPreviewRotation(helper, normalized) }
    }

    private fun applyUvcPreviewRotation(helper: ICameraHelper, degrees: Int) {
        runCatching {
            val config = helper.getPreviewConfig()
            config.setRotation(degrees)
            helper.setPreviewConfig(config)
        }.onFailure {
            runOnUiThread { toast("Could not rotate UVC preview: ${it.message}") }
        }
    }

    private fun showCaptureControls(visible: Boolean) {
        captureControls.visibility = if (visible) View.VISIBLE else View.GONE
        screenshotButton.visibility = if (visible) View.VISIBLE else View.GONE
        recordButton.visibility = if (visible) View.VISIBLE else View.GONE
        updateRecordingButton()
    }

    private fun updateRecordingButton() {
        if (!::recordButton.isInitialized) return
        recordButton.setImageResource(if (isRecording) R.drawable.ic_stop else R.drawable.ic_record)
        recordButton.contentDescription = if (isRecording) "Stop video recording" else "Start video recording"
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    // --- Photos (Pictures/ScopeCam; MediaStore needs no storage permission on Android 10+) ---

    private fun takeUvcPhoto() {
        if (recordingMode == RecordingMode.UVC) {
            toast("Stop video recording before taking a screenshot")
            return
        }
        val h = uvc ?: return
        val options = IImageCapture.OutputFileOptions.Builder(contentResolver, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, photoValues()).build()
        h.takePicture(options, object : IImageCapture.OnImageCaptureCallback {
            override fun onImageSaved(outputFileResults: IImageCapture.OutputFileResults) {
                outputFileResults.savedUri?.let { rotateSavedPhoto(it, cameraRotationDegrees) }
                runOnUiThread { toast("Photo saved") }
            }
            override fun onError(imageCaptureError: Int, message: String, cause: Throwable?) { runOnUiThread { toast("Photo failed: $message") } }
        })
    }

    private fun saveJpeg(jpeg: ByteArray) {
        val saved = runCatching {
            val outputBytes = rotateJpegBytes(jpeg, cameraRotationDegrees)
            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, photoValues())!!
            contentResolver.openOutputStream(uri)!!.use { it.write(outputBytes) }
        }
        runOnUiThread { toast(if (saved.isSuccess) "Photo saved" else "Photo failed: ${saved.exceptionOrNull()?.message}") }
    }

    private fun rotateJpegBytes(jpeg: ByteArray, degrees: Int): ByteArray {
        val normalized = ((degrees % 360) + 360) % 360
        if (normalized == 0) return jpeg
        val bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
            ?: throw IOException("Could not decode camera image")
        val matrix = Matrix().apply { postRotate(normalized.toFloat()) }
        val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        val output = ByteArrayOutputStream()
        rotated.compress(Bitmap.CompressFormat.JPEG, 95, output)
        if (rotated !== bitmap) rotated.recycle()
        bitmap.recycle()
        return output.toByteArray()
    }

    private fun rotateSavedPhoto(uri: Uri, degrees: Int) {
        val normalized = ((degrees % 360) + 360) % 360
        if (normalized == 0) return
        Thread {
            runCatching {
                val source = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
                    ?: throw IOException("Could not read captured photo")
                val matrix = Matrix().apply { postRotate(normalized.toFloat()) }
                val rotated = Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
                contentResolver.openOutputStream(uri, "wt")?.use {
                    if (!rotated.compress(Bitmap.CompressFormat.JPEG, 95, it)) {
                        throw IOException("Could not rotate captured photo")
                    }
                } ?: throw IOException("Could not update captured photo")
                if (rotated !== source) rotated.recycle()
                source.recycle()
            }.onFailure { error -> runOnUiThread { toast("Photo rotation failed: ${error.message}") } }
        }.start()
    }

    private fun photoValues() = ContentValues().apply {
        put(MediaStore.Images.Media.DISPLAY_NAME, "ScopeCam_${SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())}.jpg")
        put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
        put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/ScopeCam")
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    private fun same(a: Size, b: Size?) = b != null && a.type == b.type && a.width == b.width && a.height == b.height

    private fun label(s: Size): String {
        val format = when (s.type) {
            UVCCamera.UVC_VS_FRAME_MJPEG -> "MJPEG"
            UVCCamera.UVC_VS_FRAME_UNCOMPRESSED -> "YUYV"
            else -> "type ${s.type}"
        }
        return "${s.width}×${s.height} $format ${s.fps} fps"
    }

    companion object {
        private const val ACTION_USB_PERMISSION = "dev.toniogela.scopecamera.USB_PERMISSION"
        private const val REQUEST_CAMERA = 1
        private const val HINT = "Plug in a USB camera\n\n" +
            "Works with standard USB (UVC) cameras, borescopes and endoscopes, " +
            "and with “supercamera” USB microscopes and endoscopes."
    }
}
