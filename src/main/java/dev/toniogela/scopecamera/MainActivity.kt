package dev.toniogela.scopecamera

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.provider.MediaStore
import android.text.InputType
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.FrameLayout.LayoutParams
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import com.herohan.uvcapp.CameraHelper
import com.herohan.uvcapp.ICameraHelper
import com.herohan.uvcapp.IImageCapture
import com.herohan.uvcapp.VideoCapture
import com.serenegiant.usb.Size
import com.serenegiant.usb.UVCCamera
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

class MainActivity : Activity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var usb: UsbManager
    private lateinit var mainContent: LinearLayout
    private lateinit var previewContainer: FrameLayout
    private lateinit var controls: LinearLayout
    private lateinit var capturePanel: FrameLayout
    private lateinit var calibrationPanel: LinearLayout

    private lateinit var uvcView: TextureView
    private lateinit var imageView: ImageView
    private lateinit var status: TextView
    private lateinit var sizeSpinner: Spinner
    private lateinit var lockButton: ImageButton
    private lateinit var screenshotButton: ImageButton
    private lateinit var recordButton: ImageButton
    private lateinit var calibrationButton: ImageButton
    private lateinit var captureControls: LinearLayout

    // Calibration screen widgets
    private lateinit var calibrationSummary: TextView
    private lateinit var angleSeekBar: SeekBar
    private lateinit var angleInput: EditText
    private lateinit var flipHorizontalButton: Button
    private lateinit var flipVerticalButton: Button

    @Volatile private var savedCalibration = CameraCalibration.DEFAULT
    @Volatile private var draftCalibration = CameraCalibration.DEFAULT
    @Volatile private var inCalibrationMode = false
    private var updatingSliderFromCode = false
    private var backCallback: OnBackInvokedCallback? = null

    @Volatile private var isRecording = false
    @Volatile private var recordingMode: RecordingMode? = null
    private var uvcRecordingFile: File? = null
    @Volatile private var videoRecorder: JpegVideoRecorder? = null
    private var uvcCaptureWidth = 0
    private var uvcCaptureHeight = 0
    private val mainHandler = Handler(Looper.getMainLooper())
    private val uvcFramePump = object : Runnable {
        override fun run() {
            if (recordingMode != RecordingMode.UVC_CALIBRATED) return
            val recorder = videoRecorder
            if (recorder != null && uvcView.isAvailable && uvcCaptureWidth > 1 && uvcCaptureHeight > 1) {
                val frame = runCatching { uvcView.getBitmap(uvcCaptureWidth, uvcCaptureHeight) }.getOrNull()
                if (frame != null) recorder.offerBitmap(frame)
            }
            mainHandler.postDelayed(this, UVC_FRAME_INTERVAL_MS)
        }
    }

    private enum class RecordingMode { UVC_NATIVE, UVC_CALIBRATED, SUPERCAMERA }

    private var uvc: ICameraHelper? = null
    private var uvcSurface: Surface? = null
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
        prefs = getSharedPreferences(CameraCalibration.PREFS_NAME, MODE_PRIVATE)
        savedCalibration = CameraCalibration.load(prefs)
        draftCalibration = savedCalibration

        uvcView = TextureView(this).apply {
            visibility = View.GONE
            surfaceTextureListener = uvcSurfaceListener
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyUvcPreviewTransform() }
        }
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
            setPadding(dp(13), dp(13), dp(13), dp(13))
            visibility = View.GONE
            setOnClickListener { takeScreenshot() }
        }
        recordButton = ImageButton(this).apply {
            setBackgroundColor(0x99000000.toInt())
            setImageResource(R.drawable.ic_record)
            contentDescription = "Start video recording"
            setPadding(dp(13), dp(13), dp(13), dp(13))
            visibility = View.GONE
            setOnClickListener { toggleVideoRecording() }
        }
        calibrationButton = ImageButton(this).apply {
            setBackgroundColor(0x99000000.toInt())
            setImageResource(R.drawable.ic_calibration)
            contentDescription = "Open camera calibration"
            setPadding(dp(13), dp(13), dp(13), dp(13))
            visibility = View.GONE
            setOnClickListener { openCalibrationScreen() }
        }
        captureControls = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            orientation = LinearLayout.VERTICAL
            addView(screenshotButton, LinearLayout.LayoutParams(dp(54), dp(54)).apply { bottomMargin = dp(16) })
            addView(recordButton, LinearLayout.LayoutParams(dp(54), dp(54)).apply { bottomMargin = dp(16) })
            addView(calibrationButton, LinearLayout.LayoutParams(dp(54), dp(54)))
            visibility = View.GONE
        }
        controls = LinearLayout(this).apply {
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
        previewContainer = FrameLayout(this).apply {
            addView(uvcView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER))
            addView(imageView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            addView(status, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))
            addView(controls, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END))
        }
        capturePanel = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(captureControls, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))
            setOnApplyWindowInsetsListener { v, insets ->
                val i = insets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(0, i.top, i.right, i.bottom)
                insets
            }
        }
        calibrationPanel = buildCalibrationPanel()

        mainContent = LinearLayout(this).apply {
            addView(previewContainer)
            addView(capturePanel)
            addView(calibrationPanel)
        }
        applyLayoutMode()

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

        val filter = IntentFilter(ACTION_USB_PERMISSION)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(permissionReceiver, filter, RECEIVER_NOT_EXPORTED)
        else registerReceiver(permissionReceiver, filter)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyLayoutMode()
        mainHandler.post(::applyUvcPreviewTransform)
    }

    // Re-hide after anything that brings the bars back (permission dialogs, recents, the notification shade).
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) window.insetsController?.hide(WindowInsets.Type.systemBars())
    }

    @Deprecated("Handled for API 30-32; API 33+ uses OnBackInvokedCallback")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (inCalibrationMode) {
            closeCalibrationScreen(save = false)
        } else {
            super.onBackPressed()
        }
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
        unregisterBackCallback()
        if (isRecording) stopVideoRecording()
        mainHandler.removeCallbacks(uvcFramePump)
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
            // Keep native pipeline unrotated/unmirrored; CameraCalibration handles all 0-360° angles and flips uniformly.
            setPreviewConfig(getPreviewConfig().setRotation(0))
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
        if (inCalibrationMode) closeCalibrationScreen(save = false)
        if (isRecording) stopVideoRecording()
        mainHandler.removeCallbacks(uvcFramePump)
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

    // --- Calibration screen ---

    private fun buildCalibrationPanel(): LinearLayout {
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                TextView(this@MainActivity).apply {
                    text = "Calibration"
                    setTextColor(Color.WHITE)
                    textSize = 18f
                    setTypeface(typeface, Typeface.BOLD)
                },
                LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f),
            )
            calibrationSummary = TextView(this@MainActivity).apply {
                text = savedCalibration.summary()
                setTextColor(0xFF7BE0DA.toInt())
                textSize = 13f
                setTypeface(typeface, Typeface.BOLD)
            }
            addView(calibrationSummary)
        }

        val angleHeader = TextView(this).apply {
            text = "Rotation (0° – 360°)"
            setTextColor(0xFFD0D7DE.toInt())
            textSize = 13f
        }

        angleSeekBar = SeekBar(this).apply {
            max = 360
            progress = savedCalibration.rotationDegrees.roundToInt().coerceIn(0, 360)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser || updatingSliderFromCode) return
                    updateDraftCalibration(draftCalibration.withRotation(progress.toFloat()), syncInput = true)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }

        val sliderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(smallHint("0°"))
            addView(angleSeekBar, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = dp(6)
                rightMargin = dp(6)
            })
            addView(smallHint("360°"))
        }

        angleInput = EditText(this).apply {
            hint = "0 - 360"
            setText(CameraCalibration.formatInputValue(savedCalibration.rotationDegrees))
            setTextColor(Color.WHITE)
            setHintTextColor(0x80FFFFFF.toInt())
            textSize = 14f
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            imeOptions = EditorInfo.IME_ACTION_DONE
            isSingleLine = true
            background = roundedBox(0xFF1F262C.toInt(), 0xFF3E4A56.toInt())
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_DONE) {
                    applyAngleInput()
                    true
                } else {
                    false
                }
            }
        }
        val applyAngleButton = styledButton("Apply", COLOR_SURFACE_BTN) { applyAngleInput() }
        val angleInputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(angleInput, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
            addView(applyAngleButton, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, dp(40)))
        }

        val quickRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(styledButton("-90°", COLOR_SURFACE_BTN) {
                updateDraftCalibration(draftCalibration.rotateBy(-90f), syncInput = true)
            }, weightButtonParams(rightMarginDp = 6))
            addView(styledButton("-1°", COLOR_SURFACE_BTN) {
                updateDraftCalibration(draftCalibration.rotateBy(-1f), syncInput = true)
            }, weightButtonParams(rightMarginDp = 6))
            addView(styledButton("+1°", COLOR_SURFACE_BTN) {
                updateDraftCalibration(draftCalibration.rotateBy(1f), syncInput = true)
            }, weightButtonParams(rightMarginDp = 6))
            addView(styledButton("+90°", COLOR_SURFACE_BTN) {
                updateDraftCalibration(draftCalibration.rotateBy(90f), syncInput = true)
            }, weightButtonParams())
        }

        val flipLabel = TextView(this).apply {
            text = "Flip"
            setTextColor(0xFFD0D7DE.toInt())
            textSize = 13f
        }
        flipHorizontalButton = styledButton("Flip H", COLOR_SURFACE_BTN) {
            updateDraftCalibration(draftCalibration.toggleFlipHorizontal(), syncInput = false)
        }
        flipVerticalButton = styledButton("Flip V", COLOR_SURFACE_BTN) {
            updateDraftCalibration(draftCalibration.toggleFlipVertical(), syncInput = false)
        }
        val flipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(flipHorizontalButton, weightButtonParams(rightMarginDp = 8))
            addView(flipVerticalButton, weightButtonParams())
        }

        val resetButton = styledButton("Reset (0°, no flip)", COLOR_SURFACE_BTN) {
            updateDraftCalibration(CameraCalibration.DEFAULT, syncInput = true)
        }

        val controlsColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(angleHeader, verticalParams(bottomMarginDp = 4))
            addView(sliderRow, verticalParams(bottomMarginDp = 8))
            addView(angleInputRow, verticalParams(bottomMarginDp = 8))
            addView(quickRow, verticalParams(bottomMarginDp = 12))
            addView(flipLabel, verticalParams(bottomMarginDp = 6))
            addView(flipRow, verticalParams(bottomMarginDp = 10))
            addView(resetButton, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(40)))
        }

        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(controlsColumn, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }

        val cancelButton = styledButton("Cancel", COLOR_SURFACE_BTN) { closeCalibrationScreen(save = false) }
        val saveButton = styledButton("Save", COLOR_ACCENT) { closeCalibrationScreen(save = true) }
        val footerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(cancelButton, weightButtonParams(rightMarginDp = 8, heightDp = 44))
            addView(saveButton, weightButtonParams(heightDp = 44))
        }

        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF10151A.toInt())
            visibility = View.GONE
            addView(headerRow, verticalParams(bottomMarginDp = 10))
            addView(scroll, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
            addView(footerRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
            })
            setOnApplyWindowInsetsListener { v, insets ->
                val i = insets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
                if (landscape) v.setPadding(dp(14), i.top + dp(12), i.right + dp(14), i.bottom + dp(12))
                else v.setPadding(i.left + dp(14), dp(12), i.right + dp(14), i.bottom + dp(12))
                insets
            }
        }
    }

    private fun openCalibrationScreen() {
        if (isRecording) {
            toast("Stop video recording before calibrating")
            return
        }
        draftCalibration = savedCalibration
        inCalibrationMode = true
        syncCalibrationUi(syncInput = true)
        applyLayoutMode()
        registerBackCallback()
        applyActiveCalibrationToPreview()
    }

    private fun closeCalibrationScreen(save: Boolean) {
        hideKeyboard()
        if (save) {
            savedCalibration = draftCalibration.normalized()
            CameraCalibration.save(prefs, savedCalibration)
            toast("Calibration saved")
        } else {
            draftCalibration = savedCalibration
        }
        inCalibrationMode = false
        unregisterBackCallback()
        applyLayoutMode()
        applyActiveCalibrationToPreview()
        window.insetsController?.hide(WindowInsets.Type.systemBars())
    }

    private fun applyAngleInput() {
        val raw = angleInput.text?.toString()?.trim().orEmpty()
        val parsed = raw.toFloatOrNull()
        if (parsed == null || !parsed.isFinite()) {
            toast("Enter an angle between 0 and 360")
            return
        }
        updateDraftCalibration(draftCalibration.withRotation(parsed), syncInput = true)
        hideKeyboard()
        window.insetsController?.hide(WindowInsets.Type.systemBars())
    }

    private fun updateDraftCalibration(next: CameraCalibration, syncInput: Boolean) {
        draftCalibration = next.normalized()
        syncCalibrationUi(syncInput)
        applyActiveCalibrationToPreview()
    }

    private fun syncCalibrationUi(syncInput: Boolean) {
        val cal = draftCalibration
        calibrationSummary.text = cal.summary()
        updatingSliderFromCode = true
        angleSeekBar.progress = cal.rotationDegrees.roundToInt().coerceIn(0, 360)
        updatingSliderFromCode = false
        if (syncInput) {
            val formatted = CameraCalibration.formatInputValue(cal.rotationDegrees)
            if (angleInput.text?.toString() != formatted) {
                angleInput.setText(formatted)
                angleInput.setSelection(formatted.length)
            }
        }
        flipHorizontalButton.text = if (cal.flipHorizontal) "Flip H: ON" else "Flip H"
        flipHorizontalButton.background = roundedBox(
            if (cal.flipHorizontal) COLOR_ACCENT else COLOR_SURFACE_BTN,
            if (cal.flipHorizontal) 0xFF39A79F.toInt() else 0xFF3E4A56.toInt(),
        )
        flipVerticalButton.text = if (cal.flipVertical) "Flip V: ON" else "Flip V"
        flipVerticalButton.background = roundedBox(
            if (cal.flipVertical) COLOR_ACCENT else COLOR_SURFACE_BTN,
            if (cal.flipVertical) 0xFF39A79F.toInt() else 0xFF3E4A56.toInt(),
        )
    }

    private fun applyLayoutMode() {
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        if (inCalibrationMode) {
            controls.visibility = View.GONE
            capturePanel.visibility = View.GONE
            calibrationPanel.visibility = View.VISIBLE
            if (landscape) {
                mainContent.orientation = LinearLayout.HORIZONTAL
                previewContainer.layoutParams = LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f)
                calibrationPanel.layoutParams = LinearLayout.LayoutParams(dp(290), LayoutParams.MATCH_PARENT)
            } else {
                mainContent.orientation = LinearLayout.VERTICAL
                previewContainer.layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f)
                val panelHeight = minOf(dp(340), (resources.displayMetrics.heightPixels * 0.48f).roundToInt())
                calibrationPanel.layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, panelHeight)
            }
            calibrationPanel.requestApplyInsets()
        } else {
            mainContent.orientation = LinearLayout.HORIZONTAL
            previewContainer.layoutParams = LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f)
            capturePanel.layoutParams = LinearLayout.LayoutParams(dp(92), LayoutParams.MATCH_PARENT)
            controls.visibility = View.VISIBLE
            capturePanel.visibility = View.VISIBLE
            calibrationPanel.visibility = View.GONE
        }
    }

    private fun currentCalibration(): CameraCalibration =
        if (inCalibrationMode) draftCalibration else savedCalibration

    private fun applyActiveCalibrationToPreview() {
        applyUvcPreviewTransform()
        if (superCam != null) {
            lastJpeg?.let { jpeg -> decoder.post { renderSupercameraFrame(jpeg) } }
        }
    }

    private fun registerBackCallback() {
        if (Build.VERSION.SDK_INT >= 33 && backCallback == null) {
            val cb = OnBackInvokedCallback { closeCalibrationScreen(save = false) }
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb)
            backCallback = cb
        }
    }

    private fun unregisterBackCallback() {
        if (Build.VERSION.SDK_INT >= 33) {
            backCallback?.let { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) }
            backCallback = null
        }
    }

    private fun hideKeyboard() {
        val imm = getSystemService(InputMethodManager::class.java)
        imm?.hideSoftInputFromWindow(angleInput.windowToken, 0)
        angleInput.clearFocus()
    }

    private fun smallHint(label: String) = TextView(this).apply {
        text = label
        setTextColor(0xA6FFFFFF.toInt())
        textSize = 11f
    }

    private fun styledButton(label: String, fillColor: Int, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setTextColor(Color.WHITE)
        textSize = 13f
        background = roundedBox(fillColor, if (fillColor == COLOR_ACCENT) 0xFF39A79F.toInt() else 0xFF3E4A56.toInt())
        setPadding(dp(8), dp(4), dp(8), dp(4))
        setOnClickListener { onClick() }
    }

    private fun roundedBox(fillColor: Int, strokeColor: Int) = GradientDrawable().apply {
        cornerRadius = dp(8).toFloat()
        setColor(fillColor)
        setStroke(dp(1), strokeColor)
    }

    private fun weightButtonParams(rightMarginDp: Int = 0, heightDp: Int = 40) =
        LinearLayout.LayoutParams(0, dp(heightDp), 1f).apply {
            rightMargin = dp(rightMarginDp)
        }

    private fun verticalParams(bottomMarginDp: Int) =
        LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(bottomMarginDp)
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
                    if (recordingMode == RecordingMode.SUPERCAMERA) videoRecorder?.offerFrame(jpeg)
                    // Decode off the USB thread so reads never stall; frames arriving mid-decode replace the pending one.
                    if (pendingJpeg.getAndSet(jpeg) == null) decoder.post {
                        val next = pendingJpeg.getAndSet(null) ?: return@post
                        renderSupercameraFrame(next)
                    }
                },
                // The camera's frames are already JPEGs: save with current calibration.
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
        imageView.visibility = View.VISIBLE
        showCaptureControls(true)
        showStatus(null)
    }

    // --- UVC ---

    private val uvcSurfaceListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
            uvcSurface?.release()
            val surface = Surface(surfaceTexture)
            uvcSurface = surface
            uvc?.addSurface(surface, false)
            applyUvcPreviewTransform()
        }

        override fun onSurfaceTextureSizeChanged(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
            applyUvcPreviewTransform()
        }

        override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
            uvcSurface?.let {
                uvc?.removeSurface(it)
                it.release()
            }
            uvcSurface = null
            return true
        }

        override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) {}
    }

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
            h.setPreviewConfig(h.previewConfig.setRotation(0))
            h.startPreview()
            uvcSurface?.takeIf { it.isValid }?.let { h.addSurface(it, false) }
            // UVC still-image button; state 1 = pressed, 0 = released.
            h.setButtonCallback { _, state -> if (state == 1) runOnUiThread(::takeUvcPhoto) }
            uvcView.visibility = View.VISIBLE
            applyUvcPreviewTransform()
            showCaptureControls(true)
            showStatus(null)
            showSizes(sizes)
        }

        override fun onCameraClose(device: UsbDevice) {
            uvcSurface?.let { uvc?.removeSurface(it) }
            if (recordingMode == RecordingMode.UVC_NATIVE || recordingMode == RecordingMode.UVC_CALIBRATED) {
                stopVideoRecording()
            }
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
                applyUvcPreviewTransform()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        sizeSpinner.visibility = View.VISIBLE
    }

    private fun applyUvcPreviewTransform() {
        val size = uvc?.previewSize ?: return
        val vw = uvcView.width.toFloat()
        val vh = uvcView.height.toFloat()
        if (vw <= 0f || vh <= 0f) return
        val matrix = currentCalibration().textureTransformMatrix(vw, vh, size.width.toFloat(), size.height.toFloat())
        uvcView.setTransform(matrix)
    }

    private fun renderSupercameraFrame(jpeg: ByteArray) {
        val cal = currentCalibration()
        // ponytail: new Bitmap per frame; reuse via inBitmap if GC stutters show up
        val decoded = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return
        val display = cal.applyToBitmap(decoded)
        if (display !== decoded) decoded.recycle()
        runOnUiThread { imageView.setImageBitmap(display) }
    }

    // --- On-screen capture, silent video, and calibration controls ---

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
            uvcView.visibility == View.VISIBLE && uvc != null -> {
                if (savedCalibration.isIdentity) startUvcNativeVideoRecording()
                else startUvcCalibratedVideoRecording()
            }
            superCam != null -> startSupercameraVideoRecording()
            else -> toast("Connect a USB camera first")
        }
    }

    private fun startUvcNativeVideoRecording() {
        val helper = uvc ?: return
        val file = newTemporaryVideoFile()
        try {
            val options = VideoCapture.OutputFileOptions.Builder(file).build()
            uvcRecordingFile = file
            recordingMode = RecordingMode.UVC_NATIVE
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
                    publishVideo(savedFile)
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

    private fun startUvcCalibratedVideoRecording() {
        val size = uvc?.previewSize ?: run {
            toast("Camera frame is not ready")
            return
        }
        if (!uvcView.isAvailable) {
            toast("Camera preview is not ready")
            return
        }
        val maxSide = 1280f
        val scale = if (maxOf(size.width, size.height) > maxSide) maxSide / maxOf(size.width, size.height) else 1f
        val capW = (size.width * scale).roundToInt().coerceAtLeast(2) and -2
        val capH = (size.height * scale).roundToInt().coerceAtLeast(2) and -2
        val firstBitmap = runCatching { uvcView.getBitmap(capW, capH) }.getOrNull() ?: run {
            toast("Camera frame is not ready")
            return
        }
        val file = newTemporaryVideoFile()
        try {
            val recorder = JpegVideoRecorder.fromBitmap(file, firstBitmap, savedCalibration) { result ->
                runOnUiThread {
                    mainHandler.removeCallbacks(uvcFramePump)
                    videoRecorder = null
                    recordingMode = null
                    isRecording = false
                    updateRecordingButton()
                    result.fold(
                        onSuccess = ::publishVideo,
                        onFailure = {
                            file.delete()
                            toast("Video recording failed: ${it.message}")
                        },
                    )
                }
            }
            uvcCaptureWidth = capW
            uvcCaptureHeight = capH
            videoRecorder = recorder
            recordingMode = RecordingMode.UVC_CALIBRATED
            isRecording = true
            updateRecordingButton()
            mainHandler.postDelayed(uvcFramePump, UVC_FRAME_INTERVAL_MS)
            toast("Video recording started")
        } catch (error: Exception) {
            if (!firstBitmap.isRecycled) firstBitmap.recycle()
            file.delete()
            videoRecorder = null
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
            val recorder = JpegVideoRecorder.fromJpeg(file, firstFrame, savedCalibration) { result ->
                runOnUiThread {
                    videoRecorder = null
                    recordingMode = null
                    isRecording = false
                    updateRecordingButton()
                    result.fold(
                        onSuccess = ::publishVideo,
                        onFailure = {
                            file.delete()
                            toast("Video recording failed: ${it.message}")
                        },
                    )
                }
            }
            videoRecorder = recorder
            recordingMode = RecordingMode.SUPERCAMERA
            isRecording = true
            updateRecordingButton()
            toast("Video recording started")
        } catch (error: Exception) {
            file.delete()
            videoRecorder = null
            recordingMode = null
            isRecording = false
            updateRecordingButton()
            toast("Cannot start video: ${error.message}")
        }
    }

    private fun stopVideoRecording() {
        when (recordingMode) {
            RecordingMode.UVC_NATIVE -> runCatching { uvc?.stopRecording() }
                .onFailure { toast("Cannot stop video: ${it.message}") }
            RecordingMode.UVC_CALIBRATED -> {
                mainHandler.removeCallbacks(uvcFramePump)
                videoRecorder?.stop()
            }
            RecordingMode.SUPERCAMERA -> videoRecorder?.stop()
            null -> Unit
        }
    }

    private fun newTemporaryVideoFile(): File {
        val directory = File(getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: filesDir, "ScopeCam")
        if (!directory.exists()) directory.mkdirs()
        val name = "ScopeCam_${SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())}.mp4"
        return File(directory, name)
    }

    private fun publishVideo(file: File) {
        Thread {
            var uri: Uri? = null
            try {
                val displayName = file.name
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/ScopeCam")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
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

    private fun showCaptureControls(visible: Boolean) {
        val visibility = if (visible) View.VISIBLE else View.GONE
        captureControls.visibility = visibility
        screenshotButton.visibility = visibility
        recordButton.visibility = visibility
        calibrationButton.visibility = visibility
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
        if (recordingMode == RecordingMode.UVC_NATIVE) {
            toast("Stop video recording before taking a screenshot")
            return
        }
        val h = uvc ?: return
        val cal = savedCalibration
        if (cal.isIdentity) {
            val options = IImageCapture.OutputFileOptions.Builder(contentResolver, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, photoValues()).build()
            h.takePicture(options, object : IImageCapture.OnImageCaptureCallback {
                override fun onImageSaved(outputFileResults: IImageCapture.OutputFileResults) { runOnUiThread { toast("Photo saved") } }
                override fun onError(imageCaptureError: Int, message: String, cause: Throwable?) { runOnUiThread { toast("Photo failed: $message") } }
            })
        } else {
            val tempFile = File(cacheDir, "uvc_photo_${System.currentTimeMillis()}.jpg")
            val options = IImageCapture.OutputFileOptions.Builder(tempFile).build()
            h.takePicture(options, object : IImageCapture.OnImageCaptureCallback {
                override fun onImageSaved(outputFileResults: IImageCapture.OutputFileResults) {
                    decoder.post {
                        try {
                            val bytes = tempFile.readBytes()
                            saveJpegWithCalibration(bytes, cal)
                        } catch (error: Exception) {
                            runOnUiThread { toast("Photo failed: ${error.message}") }
                        } finally {
                            tempFile.delete()
                        }
                    }
                }
                override fun onError(imageCaptureError: Int, message: String, cause: Throwable?) {
                    tempFile.delete()
                    runOnUiThread { toast("Photo failed: $message") }
                }
            })
        }
    }

    private fun saveJpeg(jpeg: ByteArray) = saveJpegWithCalibration(jpeg, savedCalibration)

    private fun saveJpegWithCalibration(jpeg: ByteArray, cal: CameraCalibration) {
        val saved = runCatching {
            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, photoValues())!!
            contentResolver.openOutputStream(uri)!!.use { stream ->
                if (cal.isIdentity) {
                    stream.write(jpeg)
                } else {
                    val decoded = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
                        ?: throw IOException("Could not decode camera frame")
                    val transformed = cal.applyToBitmap(decoded)
                    try {
                        if (!transformed.compress(Bitmap.CompressFormat.JPEG, 95, stream)) {
                            throw IOException("Could not encode calibrated JPEG")
                        }
                    } finally {
                        if (transformed !== decoded) transformed.recycle()
                        decoded.recycle()
                    }
                }
            }
        }
        runOnUiThread { toast(if (saved.isSuccess) "Photo saved" else "Photo failed: ${saved.exceptionOrNull()?.message}") }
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
        private const val UVC_FRAME_INTERVAL_MS = 50L
        private const val COLOR_ACCENT = 0xFF1E6F6B.toInt()
        private const val COLOR_SURFACE_BTN = 0xFF232B33.toInt()
        private const val HINT = "Plug in a USB camera\n\n" +
            "Works with standard USB (UVC) cameras, borescopes and endoscopes, " +
            "and with “supercamera” USB microscopes and endoscopes."
    }
}
