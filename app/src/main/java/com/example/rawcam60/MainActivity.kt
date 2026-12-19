package com.example.rawcam60

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ExifInterface
import android.media.Image
import android.media.ImageReader
import android.media.MediaRecorder
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import android.util.Range
import android.util.Size
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.math.abs

enum class CameraMode {
    RAW_VIDEO, RAW_PHOTO, NORMAL_PHOTO, NORMAL_VIDEO, SLOW_MO
}

enum class VideoResolution(val label: String, val targetW: Int, val targetH: Int, val bitrate: Int) {
    UHD_4K("4K", 3840, 2160, 100_000_000),
    QHD_2K("2K", 2560, 1440, 65_000_000),
    FHD_1080P("1080P", 1920, 1080, 45_000_000)
}

class MainActivity : AppCompatActivity() {

    private lateinit var textureView: TextureView
    private lateinit var gridOverlay: GridOverlayView
    private lateinit var tvHud: TextView
    private lateinit var tvRecTimer: TextView

    private lateinit var btnRes: TextView
    private lateinit var btnFps: TextView
    private lateinit var btnProfile: TextView
    private lateinit var btnStab: TextView
    private lateinit var btnCine: TextView
    private lateinit var btnFlash: TextView
    private lateinit var btnGrid: TextView
    private lateinit var btnProDrawer: TextView
    private lateinit var btnFlip: TextView
    private lateinit var btnShutter: FrameLayout
    private lateinit var shutterInner: View
    private lateinit var lensContainer: LinearLayout

    private lateinit var modeRawVid: TextView
    private lateinit var modeRawPic: TextView
    private lateinit var modePhoto: TextView
    private lateinit var modeVideo: TextView
    private lateinit var modeSloMo: TextView

    private lateinit var panelProControls: LinearLayout
    private lateinit var tabClean: TextView
    private lateinit var tabGrading: TextView
    private lateinit var tabManual: TextView
    private lateinit var boxClean: LinearLayout
    private lateinit var boxGrading: LinearLayout
    private lateinit var boxManual: LinearLayout
    private lateinit var btnAutoManual: TextView
    private lateinit var btnRawDual: TextView

    private lateinit var cameraManager: CameraManager
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var rawImageReader: ImageReader? = null
    private var jpegImageReader: ImageReader? = null

    private var activeCameraId: String = "0"
    private var isFrontCamera = false
    private val backLensIds = mutableListOf<String>()

    // Crash-proof camera lock
    private val cameraOpenCloseLock = Semaphore(1)
    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null

    private var mediaRecorder: MediaRecorder? = null
    private var currentVideoUri: Uri? = null
    private var currentPfd: ParcelFileDescriptor? = null

    private var currentMode = CameraMode.RAW_VIDEO
    private var currentRes = VideoResolution.UHD_4K
    private val fpsOptions = listOf(24, 30, 60, 90, 120)
    private var selectedFpsIndex = 2 // 60 FPS Compulsory default
    private var targetFpsRange = Range(60, 60)

    private var isRecording = false
    private var isTorchOn = false
    private var isGridOn = true
    private var isStabOn = true
    private var isRawDualSave = true // Saves DNG + Crisp JPG for Gallery clarity
    private var supportsContrastCurve = false
    private var recStartTimeMs = 0L

    // Grading, Denoise & Manual State
    private val gradingState = GradingState()
    private var isManualExposure = false
    private var isoRange = Range(100, 3200)
    private var exposureRange = Range(100_000L, 100_000_000L)
    private var minFocusDist = 0f
    private var manualIso = 400
    private var manualShutterNs = 8_333_333L // 1/120s (safe for 60fps)
    private var manualFocusDist = 0f

    // Live FPS Counter
    private var frameCount = 0
    private var lastFpsTime = System.currentTimeMillis()
    private var liveFps = 0.0

    // Still Capture Sync
    private var pendingRawImage: Image? = null
    private var pendingRawResult: TotalCaptureResult? = null
    private val rawLock = Any()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        cameraManager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        bindViews()
        setupListeners()
        updateModeButtonsUI()
        requestNeededPermissions()
    }

    private fun bindViews() {
        textureView = findViewById(R.id.textureView)
        gridOverlay = findViewById(R.id.gridOverlay)
        tvHud = findViewById(R.id.tvHud)
        tvRecTimer = findViewById(R.id.tvRecTimer)

        btnRes = findViewById(R.id.btnRes)
        btnFps = findViewById(R.id.btnFps)
        btnProfile = findViewById(R.id.btnProfile)
        btnStab = findViewById(R.id.btnStab)
        btnCine = findViewById(R.id.btnCine)
        btnFlash = findViewById(R.id.btnFlash)
        btnGrid = findViewById(R.id.btnGrid)
        btnProDrawer = findViewById(R.id.btnProDrawer)
        btnFlip = findViewById(R.id.btnFlip)
        btnShutter = findViewById(R.id.btnShutter)
        shutterInner = findViewById(R.id.shutterInner)
        lensContainer = findViewById(R.id.lensContainer)

        modeRawVid = findViewById(R.id.modeRawVid)
        modeRawPic = findViewById(R.id.modeRawPic)
        modePhoto = findViewById(R.id.modePhoto)
        modeVideo = findViewById(R.id.modeVideo)
        modeSloMo = findViewById(R.id.modeSloMo)

        panelProControls = findViewById(R.id.panelProControls)
        tabClean = findViewById(R.id.tabClean)
        tabGrading = findViewById(R.id.tabGrading)
        tabManual = findViewById(R.id.tabManual)
        boxClean = findViewById(R.id.boxClean)
        boxGrading = findViewById(R.id.boxGrading)
        boxManual = findViewById(R.id.boxManual)
        btnAutoManual = findViewById(R.id.btnAutoManual)
        btnRawDual = findViewById(R.id.btnRawDual)
    }

    private fun discoverLensesSafe() {
        try {
            if (backLensIds.isNotEmpty()) return
            for (id in cameraManager.cameraIdList) {
                val chars = cameraManager.getCameraCharacteristics(id)
                if (chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK) {
                    backLensIds.add(id)
                }
            }
            if (backLensIds.isNotEmpty()) activeCameraId = backLensIds[0]
            runOnUiThread { buildLensButtons() }
        } catch (_: Exception) {}
    }

    private fun buildLensButtons() {
        lensContainer.removeAllViews()
        if (isFrontCamera || backLensIds.size <= 1) {
            lensContainer.visibility = View.GONE
            return
        }
        lensContainer.visibility = View.VISIBLE
        backLensIds.take(4).forEachIndexed { index, id ->
            val label = when (index) {
                0 -> "1x"
                1 -> "0.6x"
                2 -> "3x"
                else -> "L$index"
            }
            val tv = TextView(this).apply {
                text = label
                textSize = 11f
                setTextColor(0xFFFFFFFF.toInt())
                setPadding(24, 10, 24, 10)
                setBackgroundResource(if (id == activeCameraId) R.drawable.bg_glass_pill_active else android.R.color.transparent)
                setOnClickListener {
                    if (isRecording || activeCameraId == id) return@setOnClickListener
                    activeCameraId = id
                    buildLensButtons()
                    reopenCamera()
                }
            }
            lensContainer.addView(tv)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupListeners() {
        // Tap-to-Focus on Preview
        textureView.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_DOWN) {
                gridOverlay.showFocusAt(event.x, event.y)
                triggerTapToFocus(event.x, event.y)
            }
            true
        }

        modeRawVid.setOnClickListener { switchMode(CameraMode.RAW_VIDEO) }
        modeRawPic.setOnClickListener { switchMode(CameraMode.RAW_PHOTO) }
        modePhoto.setOnClickListener { switchMode(CameraMode.NORMAL_PHOTO) }
        modeVideo.setOnClickListener { switchMode(CameraMode.NORMAL_VIDEO) }
        modeSloMo.setOnClickListener { switchMode(CameraMode.SLOW_MO) }

        btnRes.setOnClickListener {
            if (isRecording) return@setOnClickListener
            val vals = VideoResolution.values()
            currentRes = vals[(currentRes.ordinal + 1) % vals.size]
            btnRes.text = currentRes.label
            updateHudUI()
        }

        btnFps.setOnClickListener {
            if (isRecording) return@setOnClickListener
            selectedFpsIndex = (selectedFpsIndex + 1) % fpsOptions.size
            val fps = fpsOptions[selectedFpsIndex]
            btnFps.text = if (fps == 60) "60 FPS LOCK" else "$fps FPS"
            btnFps.setBackgroundResource(if (fps >= 60) R.drawable.bg_glass_pill_active else R.drawable.bg_glass_pill)
            resolveFpsRange()
            updateRepeatingRequest()
            updateHudUI()
        }

        btnProfile.setOnClickListener {
            val profiles = ColorProfile.values()
            gradingState.profile = profiles[(gradingState.profile.ordinal + 1) % profiles.size]
            btnProfile.text = gradingState.profile.label
            updateRepeatingRequest()
            updateHudUI()
        }

        btnStab.setOnClickListener {
            isStabOn = !isStabOn
            btnStab.text = if (isStabOn) "OIS: ON" else "OIS: OFF"
            btnStab.setBackgroundResource(if (isStabOn) R.drawable.bg_glass_pill_active else R.drawable.bg_glass_pill)
            updateRepeatingRequest()
        }

        btnCine.setOnClickListener {
            gridOverlay.cinemaAspectMode = (gridOverlay.cinemaAspectMode + 1) % 3
            btnCine.text = when (gridOverlay.cinemaAspectMode) {
                1 -> "CINE: 2.39"
                2 -> "CINE: 16:9"
                else -> "CINE: OFF"
            }
            btnCine.setBackgroundResource(if (gridOverlay.cinemaAspectMode > 0) R.drawable.bg_glass_pill_active else R.drawable.bg_glass_pill)
        }

        btnFlash.setOnClickListener {
            isTorchOn = !isTorchOn
            btnFlash.text = if (isTorchOn) "TORCH: ON" else "TORCH: OFF"
            btnFlash.setBackgroundResource(if (isTorchOn) R.drawable.bg_glass_pill_active else R.drawable.bg_glass_pill)
            updateRepeatingRequest()
        }

        btnGrid.setOnClickListener {
            isGridOn = !isGridOn
            gridOverlay.showGrid = isGridOn
            btnGrid.text = if (isGridOn) "GRID: ON" else "GRID: OFF"
            btnGrid.setBackgroundResource(if (isGridOn) R.drawable.bg_glass_pill_active else R.drawable.bg_glass_pill)
        }

        btnProDrawer.setOnClickListener {
            panelProControls.visibility = if (panelProControls.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }

        // Pro Drawer 3 Tabs
        tabClean.setOnClickListener { showDrawerTab(0) }
        tabGrading.setOnClickListener { showDrawerTab(1) }
        tabManual.setOnClickListener { showDrawerTab(2) }

        btnRawDual.setOnClickListener {
            isRawDualSave = !isRawDualSave
            btnRawDual.text = if (isRawDualSave) "RAW PIC GALLERY CLARITY (DNG+JPG): ON" else "RAW PIC GALLERY CLARITY (DNG ONLY)"
            btnRawDual.setBackgroundResource(if (isRawDualSave) R.drawable.bg_glass_pill_active else R.drawable.bg_glass_pill)
            if (currentMode == CameraMode.RAW_PHOTO) startPreviewSession()
        }

        btnAutoManual.setOnClickListener {
            isManualExposure = !isManualExposure
            btnAutoManual.text = if (isManualExposure) "EXPOSURE: MANUAL (Active)" else "EXPOSURE: AUTO (Tap for Manual)"
            updateRepeatingRequest()
        }

        btnFlip.setOnClickListener {
            if (isRecording) return@setOnClickListener
            isFrontCamera = !isFrontCamera
            activeCameraId = if (isFrontCamera) findCameraByFacing(CameraCharacteristics.LENS_FACING_FRONT) ?: activeCameraId
            else backLensIds.firstOrNull() ?: "0"
            buildLensButtons()
            reopenCamera()
        }

        btnShutter.setOnClickListener {
            when (currentMode) {
                CameraMode.RAW_VIDEO, CameraMode.NORMAL_VIDEO, CameraMode.SLOW_MO -> {
                    if (isRecording) stopRecording() else startRecording()
                }
                CameraMode.RAW_PHOTO -> captureStillPhoto(isRaw = true)
                CameraMode.NORMAL_PHOTO -> captureStillPhoto(isRaw = false)
            }
        }

        // TAB 1: Particle Removal & Clarity Sliders
        val tvDenoise = findViewById<TextView>(R.id.tvDenoiseVal)
        val tvBlackCrush = findViewById<TextView>(R.id.tvBlackCrushVal)
        val tvClarity = findViewById<TextView>(R.id.tvClarityVal)

        bindSlider(R.id.seekDenoise) { p ->
            gradingState.denoiseLevel = p
            val tag = when {
                p == 0 -> "Pure RAW"
                p <= 30 -> "Light Clean"
                p <= 70 -> "Smooth Clean"
                else -> "Max Low-Light Clean"
            }
            tvDenoise.text = "Particle / Noise Removal: $p% ($tag)"
            updateRepeatingRequest()
        }
        bindSlider(R.id.seekBlackCrush) { p ->
            gradingState.blackCrush = (p / 100f) * 0.15f
            tvBlackCrush.text = "Shadow Noise Clean (Black Point): $p%"
            updateRepeatingRequest()
        }
        bindSlider(R.id.seekClarity) { p ->
            gradingState.clarityLevel = p
            tvClarity.text = "Clarity / Sharpness: $p%"
            updateRepeatingRequest()
        }

        // TAB 2: Advanced Color Grading Sliders
        val tvContrast = findViewById<TextView>(R.id.tvContrastVal)
        val tvShadows = findViewById<TextView>(R.id.tvShadowsVal)
        val tvHighlights = findViewById<TextView>(R.id.tvHighlightsVal)
        val tvTemp = findViewById<TextView>(R.id.tvTempVal)
        val tvTint = findViewById<TextView>(R.id.tvTintVal)

        bindSlider(R.id.seekContrast) { p ->
            gradingState.contrast = (p - 50) / 100f
            tvContrast.text = "Contrast: ${(p - 50) * 2}%"
            updateRepeatingRequest()
        }
        bindSlider(R.id.seekShadows) { p ->
            gradingState.shadows = (p - 50) / 250f
            tvShadows.text = "Shadows (Lift): ${(p - 50) * 2}%"
            updateRepeatingRequest()
        }
        bindSlider(R.id.seekHighlights) { p ->
            gradingState.highlights = (p - 50) / 250f
            tvHighlights.text = "Highlights (Gamma): ${(p - 50) * 2}%"
            updateRepeatingRequest()
        }
        bindSlider(R.id.seekTemp) { p ->
            gradingState.temperature = (p - 50) / 333f // -0.15 to +0.15
            tvTemp.text = "Temperature (Cool / Warm): ${(p - 50) * 2}%"
            updateRepeatingRequest()
        }
        bindSlider(R.id.seekTint) { p ->
            gradingState.tint = (p - 50) / 416f // -0.12 to +0.12
            tvTint.text = "Tint (Green / Magenta): ${(p - 50) * 2}%"
            updateRepeatingRequest()
        }

        // TAB 3: Manual Pro Sliders
        val tvIso = findViewById<TextView>(R.id.tvIsoVal)
        val tvShutter = findViewById<TextView>(R.id.tvShutterVal)
        val tvFocus = findViewById<TextView>(R.id.tvFocusVal)

        bindSlider(R.id.seekIso) { p ->
            isManualExposure = true
            btnAutoManual.text = "EXPOSURE: MANUAL (Active)"
            val span = isoRange.upper - isoRange.lower
            manualIso = isoRange.lower + (span * p / 100)
            tvIso.text = "ISO: $manualIso"
            updateRepeatingRequest()
        }
        bindSlider(R.id.seekShutter) { p ->
            isManualExposure = true
            btnAutoManual.text = "EXPOSURE: MANUAL (Active)"
            val desiredFps = fpsOptions[selectedFpsIndex]
            val minDenom = if (desiredFps >= 60) desiredFps else 30
            val denom = minDenom + (p * 19.4).toInt()
            manualShutterNs = (1_000_000_000L / denom).coerceIn(exposureRange.lower, exposureRange.upper)
            tvShutter.text = "Shutter: 1/${denom}s"
            updateRepeatingRequest()
        }
        bindSlider(R.id.seekFocus) { p ->
            manualFocusDist = if (p == 0) 0f else (minFocusDist * p / 100f)
            tvFocus.text = if (p == 0) "Focus: AUTO" else "Focus: MANUAL ($p%)"
            updateRepeatingRequest()
        }
    }

    private fun showDrawerTab(index: Int) {
        boxClean.visibility = if (index == 0) View.VISIBLE else View.GONE
        boxGrading.visibility = if (index == 1) View.VISIBLE else View.GONE
        boxManual.visibility = if (index == 2) View.VISIBLE else View.GONE

        tabClean.setBackgroundResource(if (index == 0) R.drawable.bg_glass_pill_active else R.drawable.bg_glass_pill)
        tabGrading.setBackgroundResource(if (index == 1) R.drawable.bg_glass_pill_active else R.drawable.bg_glass_pill)
        tabManual.setBackgroundResource(if (index == 2) R.drawable.bg_glass_pill_active else R.drawable.bg_glass_pill)
    }

    private fun bindSlider(id: Int, onChange: (Int) -> Unit) {
        findViewById<SeekBar>(id).setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) onChange(progress)
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
    }

    private fun switchMode(mode: CameraMode) {
        if (isRecording) return
        currentMode = mode
        if (mode == CameraMode.SLOW_MO) {
            selectedFpsIndex = 4 // 120 FPS
            btnFps.text = "120 FPS"
        } else if (mode == CameraMode.RAW_VIDEO || mode == CameraMode.NORMAL_VIDEO) {
            selectedFpsIndex = 2 // 60 FPS Lock
            btnFps.text = "60 FPS LOCK"
        }
        updateModeButtonsUI()
        resolveFpsRange()
        startPreviewSession()
    }

    private fun updateModeButtonsUI() {
        val pairs = listOf(
            modeRawVid to CameraMode.RAW_VIDEO,
            modeRawPic to CameraMode.RAW_PHOTO,
            modePhoto to CameraMode.NORMAL_PHOTO,
            modeVideo to CameraMode.NORMAL_VIDEO,
            modeSloMo to CameraMode.SLOW_MO
        )
        pairs.forEach { (tv, mode) ->
            tv.setBackgroundResource(if (mode == currentMode) R.drawable.bg_glass_pill_active else R.drawable.bg_glass_pill)
        }
        val isPhoto = currentMode == CameraMode.RAW_PHOTO || currentMode == CameraMode.NORMAL_PHOTO
        shutterInner.setBackgroundColor(if (isPhoto) 0xFFFFFFFF.toInt() else 0xFFEF4444.toInt())
        updateHudUI()
    }

    private fun requestNeededPermissions() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.CAMERA)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (needed.isNotEmpty()) ActivityCompat.requestPermissions(this, needed.toTypedArray(), 101)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 101 && hasCameraPermission()) {
            discoverLensesSafe()
            if (textureView.isAvailable) safeOpenCamera()
        }
    }

    private fun hasCameraPermission(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    }

    override fun onResume() {
        super.onResume()
        startBackgroundThread()
        if (hasCameraPermission()) {
            discoverLensesSafe()
        }
        if (textureView.isAvailable) {
            safeOpenCamera()
        } else {
            textureView.surfaceTextureListener = surfaceTextureListener
        }
    }

    override fun onPause() {
        if (isRecording) stopRecording()
        closeCamera()
        stopBackgroundThread()
        super.onPause()
    }

    private val surfaceTextureListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(surface: SurfaceTexture, w: Int, h: Int) {
            safeOpenCamera()
        }
        override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, w: Int, h: Int) {}
        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture) = true
        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
    }

    private fun reopenCamera() {
        closeCamera()
        safeOpenCamera()
    }

    @SuppressLint("MissingPermission")
    private fun safeOpenCamera() {
        if (!hasCameraPermission() || !textureView.isAvailable || isFinishing || isDestroyed) return
        if (cameraDevice != null) return

        val handler = backgroundHandler ?: return
        handler.post {
            try {
                if (!cameraOpenCloseLock.tryAcquire(1500, TimeUnit.MILLISECONDS)) return@post
                if (cameraDevice != null) {
                    cameraOpenCloseLock.release()
                    return@post
                }

                discoverLensesSafe()
                val chars = cameraManager.getCameraCharacteristics(activeCameraId)
                val toneModes = chars.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES) ?: intArrayOf()
                supportsContrastCurve = toneModes.contains(CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE)

                isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: Range(100, 3200)
                exposureRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: Range(100_000L, 100_000_000L)
                minFocusDist = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 10f

                resolveFpsRange()

                cameraManager.openCamera(activeCameraId, object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        cameraOpenCloseLock.release()
                        cameraDevice = camera
                        startPreviewSession()
                    }
                    override fun onDisconnected(camera: CameraDevice) {
                        cameraOpenCloseLock.release()
                        camera.close()
                        cameraDevice = null
                    }
                    override fun onError(camera: CameraDevice, error: Int) {
                        cameraOpenCloseLock.release()
                        camera.close()
                        cameraDevice = null
                        runOnUiThread { tvHud.text = "Camera Recovering ($error)..." }
                    }
                }, handler)
            } catch (e: Exception) {
                cameraOpenCloseLock.release()
                runOnUiThread { tvHud.text = "Init Retry: ${e.message}" }
            }
        }
    }

    private fun findCameraByFacing(facing: Int): String? {
        return try {
            for (id in cameraManager.cameraIdList) {
                if (cameraManager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == facing) return id
            }
            null
        } catch (_: Exception) { null }
    }

    private fun resolveFpsRange() {
        try {
            val chars = cameraManager.getCameraCharacteristics(activeCameraId)
            val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: arrayOf()
            val desired = fpsOptions[selectedFpsIndex]
            // Compulsory lock: strictly prefer [desired, desired] (e.g. [60, 60]) first!
            targetFpsRange = ranges.firstOrNull { it.lower == desired && it.upper == desired }
                ?: ranges.firstOrNull { it.upper == desired && it.lower >= desired / 2 }
                ?: ranges.firstOrNull { it.upper == desired }
                ?: ranges.maxByOrNull { it.upper }
                ?: Range(30, 30)
        } catch (_: Exception) {
            targetFpsRange = Range(60, 60)
        }
    }

    private fun triggerTapToFocus(touchX: Float, touchY: Float) {
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        val texture = textureView.surfaceTexture ?: return
        try {
            val chars = cameraManager.getCameraCharacteristics(activeCameraId)
            val sensorRect: Rect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
            val y = ((touchX / textureView.width) * sensorRect.height()).toInt()
            val x = ((touchY / textureView.height) * sensorRect.width()).toInt()
            val halfSize = 150
            val rect = Rect(
                (x - halfSize).coerceIn(0, sensorRect.width()),
                (y - halfSize).coerceIn(0, sensorRect.height()),
                (x + halfSize).coerceIn(0, sensorRect.width()),
                (y + halfSize).coerceIn(0, sensorRect.height())
            )
            manualFocusDist = 0f // switch back to AF on tap
            val builder = device.createCaptureRequest(if (isRecording) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(Surface(texture))
                if (isRecording && mediaRecorder != null) addTarget(mediaRecorder!!.surface)
                applyAllProControls(this)
                set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(MeteringRectangle(rect, MeteringRectangle.METERING_WEIGHT_MAX)))
                set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(MeteringRectangle(rect, MeteringRectangle.METERING_WEIGHT_MAX)))
                set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
            }
            session.capture(builder.build(), null, backgroundHandler)
        } catch (_: Exception) {}
    }

    private fun applyAllProControls(builder: CaptureRequest.Builder) {
        // 1. Compulsory 60 FPS Lock
        builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, targetFpsRange)
        val desiredFps = targetFpsRange.upper.coerceAtLeast(24)
        val targetFrameDurationNs = 1_000_000_000L / desiredFps

        builder.set(CaptureRequest.FLASH_MODE, if (isTorchOn) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)

        // OIS + Video Stabilization
        builder.set(
            CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
            if (isStabOn) CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON else CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF
        )
        builder.set(
            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
            if (isStabOn) CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON else CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
        )

        if (isManualExposure) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, manualIso)
            // Keep shutter <= frame duration so 60 FPS NEVER drops
            val safeShutter = manualShutterNs.coerceAtMost(targetFrameDurationNs)
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, safeShutter)
            builder.set(CaptureRequest.SENSOR_FRAME_DURATION, targetFrameDurationNs)
        } else {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
        }

        if (manualFocusDist > 0f) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, manualFocusDist)
        } else {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
        }

        ColorGradingEngine.applyToRequest(
            builder = builder,
            state = gradingState,
            supportsContrastCurve = supportsContrastCurve,
            isRawVideoMode = (currentMode == CameraMode.RAW_VIDEO)
        )
    }

    private fun startPreviewSession() {
        val device = cameraDevice ?: return
        val texture = textureView.surfaceTexture ?: return
        val handler = backgroundHandler ?: return

        try {
            texture.setDefaultBufferSize(1920, 1080)
            val previewSurface = Surface(texture)

            captureSession?.close()
            captureSession = null
            rawImageReader?.close()
            rawImageReader = null
            jpegImageReader?.close()
            jpegImageReader = null

            val outputs = mutableListOf(OutputConfiguration(previewSurface))
            val chars = cameraManager.getCameraCharacteristics(activeCameraId)
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)

            if (currentMode == CameraMode.RAW_PHOTO) {
                val rawSizes = map?.getOutputSizes(ImageFormat.RAW_SENSOR)
                if (!rawSizes.isNullOrEmpty()) {
                    val bestRaw = rawSizes.maxByOrNull { it.width * it.height } ?: rawSizes[0]
                    rawImageReader = ImageReader.newInstance(bestRaw.width, bestRaw.height, ImageFormat.RAW_SENSOR, 2).apply {
                        setOnImageAvailableListener(onRawImageAvailable, handler)
                    }
                    outputs.add(OutputConfiguration(rawImageReader!!.surface))
                } else {
                    runOnUiThread { Toast.makeText(this, "RAW (.dng) not supported on this lens — switch to 1x", Toast.LENGTH_SHORT).show() }
                }

                // Dual Save: Also add Crisp JPEG so Gallery shows crystal-clear photo
                if (isRawDualSave) {
                    val jpgSizes = map?.getOutputSizes(ImageFormat.JPEG)
                    if (!jpgSizes.isNullOrEmpty()) {
                        val bestJpg = jpgSizes.maxByOrNull { it.width * it.height } ?: jpgSizes[0]
                        jpegImageReader = ImageReader.newInstance(bestJpg.width, bestJpg.height, ImageFormat.JPEG, 2).apply {
                            setOnImageAvailableListener(onJpegImageAvailable, handler)
                        }
                        outputs.add(OutputConfiguration(jpegImageReader!!.surface))
                    }
                }
            } else if (currentMode == CameraMode.NORMAL_PHOTO) {
                val jpgSizes = map?.getOutputSizes(ImageFormat.JPEG)
                if (!jpgSizes.isNullOrEmpty()) {
                    val bestJpg = jpgSizes.maxByOrNull { it.width * it.height } ?: jpgSizes[0]
                    jpegImageReader = ImageReader.newInstance(bestJpg.width, bestJpg.height, ImageFormat.JPEG, 2).apply {
                        setOnImageAvailableListener(onJpegImageAvailable, handler)
                    }
                    outputs.add(OutputConfiguration(jpegImageReader!!.surface))
                }
            }

            val sessionConfig = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                outputs,
                Executors.newSingleThreadExecutor(),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (cameraDevice == null) {
                            session.close()
                            return
                        }
                        captureSession = session
                        updateRepeatingRequest()
                    }
                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        runOnUiThread { tvHud.text = "Session Config Failed" }
                    }
                }
            )
            device.createCaptureSession(sessionConfig)
        } catch (e: Exception) {
            runOnUiThread { tvHud.text = "Preview Error: ${e.message}" }
        }
    }

    private fun updateRepeatingRequest() {
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        val texture = textureView.surfaceTexture ?: return
        val handler = backgroundHandler ?: return
        try {
            val template = if (isRecording) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW
            val builder = device.createCaptureRequest(template).apply {
                addTarget(Surface(texture))
                if (isRecording && mediaRecorder != null) {
                    addTarget(mediaRecorder!!.surface)
                }
                applyAllProControls(this)
            }
            session.setRepeatingRequest(builder.build(), fpsCaptureCallback, handler)
        } catch (_: Exception) {}
    }

    // ==================== STILL PHOTO (RAW DNG + CLARITY JPG) ====================

    private fun captureStillPhoto(isRaw: Boolean) {
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        val handler = backgroundHandler ?: return

        try {
            synchronized(rawLock) {
                pendingRawImage?.close()
                pendingRawImage = null
                pendingRawResult = null
            }

            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                if (isRaw && rawImageReader != null) addTarget(rawImageReader!!.surface)
                if (jpegImageReader != null) addTarget(jpegImageReader!!.surface)
                applyAllProControls(this)
                // For crisp Gallery JPG clarity
                set(CaptureRequest.JPEG_QUALITY, 100.toByte())
                set(CaptureRequest.JPEG_ORIENTATION, if (isFrontCamera) 270 else 90)
            }

            session.capture(builder.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(s: CameraCaptureSession, req: CaptureRequest, result: TotalCaptureResult) {
                    if (isRaw) {
                        synchronized(rawLock) {
                            pendingRawResult = result
                            trySaveDngLocked()
                        }
                    }
                }
            }, handler)
        } catch (e: Exception) {
            Toast.makeText(this, "Capture Error: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private val onRawImageAvailable = ImageReader.OnImageAvailableListener { reader ->
        val image = reader.acquireLatestImage() ?: return@OnImageAvailableListener
        synchronized(rawLock) {
            pendingRawImage?.close()
            pendingRawImage = image
            trySaveDngLocked()
        }
    }

    private val onJpegImageAvailable = ImageReader.OnImageAvailableListener { reader ->
        val image = reader.acquireLatestImage() ?: return@OnImageAvailableListener
        try {
            saveJpegToGallery(image, isDualCompanion = (currentMode == CameraMode.RAW_PHOTO))
        } finally {
            image.close()
        }
    }

    private fun trySaveDngLocked() {
        val img = pendingRawImage ?: return
        val res = pendingRawResult ?: return
        pendingRawImage = null
        pendingRawResult = null

        try {
            val chars = cameraManager.getCameraCharacteristics(activeCameraId)
            val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "RAW_$ts.dng")
                put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng")
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/RawCamPro")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                contentResolver.openOutputStream(uri)?.use { out ->
                    val dng = DngCreator(chars, res)
                    dng.setOrientation(ExifInterface.ORIENTATION_ROTATE_90)
                    dng.writeImage(out, img)
                    dng.close()
                }
                contentResolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
                runOnUiThread {
                    val msg = if (isRawDualSave) "Saved True RAW (.dng) + Clarity JPG!" else "Saved True RAW (.dng)!"
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                }
            }
        } catch (e: Exception) {
            runOnUiThread { Toast.makeText(this, "DNG Error: ${e.message}", Toast.LENGTH_LONG).show() }
        } finally {
            img.close()
        }
    }

    private fun saveJpegToGallery(image: Image, isDualCompanion: Boolean) {
        try {
            val buffer = image.planes[0].buffer
            val bytes = ByteArray(buffer.remaining())
            buffer.get(bytes)

            val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val prefix = if (isDualCompanion) "RAW_CLARITY_" else "IMG_"
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "${prefix}$ts.jpg")
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/RawCamPro")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                contentResolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
                if (!isDualCompanion) {
                    runOnUiThread { Toast.makeText(this, "Photo Saved to Gallery!", Toast.LENGTH_SHORT).show() }
                }
            }
        } catch (_: Exception) {}
    }

    // ==================== VIDEO RECORDING (COMPULSORY 60 FPS) ====================

    private fun pickClosestVideoSize(): Size {
        val chars = cameraManager.getCameraCharacteristics(activeCameraId)
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val supported = map?.getOutputSizes(MediaRecorder::class.java) ?: return Size(1920, 1080)
        return supported.minByOrNull { abs(it.width - currentRes.targetW) + abs(it.height - currentRes.targetH) }
            ?: Size(1920, 1080)
    }

    private fun startRecording() {
        val device = cameraDevice ?: return
        val texture = textureView.surfaceTexture ?: return

        try {
            val videoSize = pickClosestVideoSize()
            val hasAudio = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val tag = "${currentMode.name}_${gradingState.profile.name}"

            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, "RawCamPro_${tag}_$ts.mp4")
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/RawCamPro")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }

            currentVideoUri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            currentPfd = currentVideoUri?.let { contentResolver.openFileDescriptor(it, "rw") }
            val fd = currentPfd?.fileDescriptor ?: throw IllegalStateException("Gallery file error")

            mediaRecorder = MediaRecorder(this).apply {
                if (hasAudio) setAudioSource(MediaRecorder.AudioSource.MIC)
                setVideoSource(MediaRecorder.VideoSource.SURFACE)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setOutputFile(fd)
                setVideoEncodingBitRate(currentRes.bitrate)
                setVideoFrameRate(targetFpsRange.upper)
                setVideoSize(videoSize.width, videoSize.height)
                setVideoEncoder(MediaRecorder.VideoEncoder.HEVC)
                if (hasAudio) {
                    setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                    setAudioEncodingBitRate(192_000)
                    setAudioSamplingRate(48_000)
                }
                setOrientationHint(if (isFrontCamera) 270 else 90)
                prepare()
            }

            texture.setDefaultBufferSize(1920, 1080)
            val previewSurface = Surface(texture)
            val recorderSurface = mediaRecorder!!.surface

            captureSession?.close()
            captureSession = null

            val sessionConfig = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                listOf(OutputConfiguration(previewSurface), OutputConfiguration(recorderSurface)),
                Executors.newSingleThreadExecutor(),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        captureSession = session
                        isRecording = true
                        recStartTimeMs = System.currentTimeMillis()
                        updateRepeatingRequest()
                        mediaRecorder?.start()
                        runOnUiThread {
                            shutterInner.scaleX = 0.55f
                            shutterInner.scaleY = 0.55f
                            updateHudUI()
                        }
                    }
                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        runOnUiThread { Toast.makeText(this@MainActivity, "Video config failed—try 1080P", Toast.LENGTH_LONG).show() }
                        cleanupRecorder(deleteFile = true)
                        startPreviewSession()
                    }
                }
            )
            device.createCaptureSession(sessionConfig)

        } catch (e: Exception) {
            Toast.makeText(this, "Rec Error: ${e.message}", Toast.LENGTH_LONG).show()
            cleanupRecorder(deleteFile = true)
        }
    }

    private fun stopRecording() {
        if (!isRecording) return
        isRecording = false
        try {
            captureSession?.stopRepeating()
            captureSession?.abortCaptures()
            mediaRecorder?.stop()
        } catch (_: Exception) {}
        cleanupRecorder(deleteFile = false)

        runOnUiThread {
            shutterInner.scaleX = 1.0f
            shutterInner.scaleY = 1.0f
            Toast.makeText(this, "Video Saved to Gallery (Movies/RawCamPro)!", Toast.LENGTH_SHORT).show()
            updateHudUI()
        }
        startPreviewSession()
    }

    private fun cleanupRecorder(deleteFile: Boolean) {
        try { mediaRecorder?.reset(); mediaRecorder?.release() } catch (_: Exception) {}
        mediaRecorder = null
        try { currentPfd?.close() } catch (_: Exception) {}
        currentPfd = null

        currentVideoUri?.let { uri ->
            if (deleteFile) contentResolver.delete(uri, null, null)
            else contentResolver.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
        }
        currentVideoUri = null
    }

    private val fpsCaptureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            frameCount++
            val now = System.currentTimeMillis()
            if (now - lastFpsTime >= 1000) {
                liveFps = frameCount * 1000.0 / (now - lastFpsTime)
                frameCount = 0
                lastFpsTime = now
                updateHudUI()
            }
        }
    }

    private fun updateHudUI() {
        val elapsedSec = if (isRecording) (System.currentTimeMillis() - recStartTimeMs) / 1000 else 0
        val mm = elapsedSec / 60
        val ss = elapsedSec % 60
        runOnUiThread {
            tvHud.text = "${currentMode.name} | ${currentRes.label} | ${"%.0f".format(liveFps)}/${targetFpsRange.upper} FPS | NR:${gradingState.denoiseLevel}%"
            tvRecTimer.text = if (isRecording) "● REC %02d:%02d".format(mm, ss) else "STANDBY"
        }
    }

    private fun startBackgroundThread() {
        if (backgroundThread != null) return
        backgroundThread = HandlerThread("RawCamProBg").also { it.start() }
        backgroundHandler = Handler(backgroundThread!!.looper)
    }

    private fun stopBackgroundThread() {
        backgroundThread?.quitSafely()
        try { backgroundThread?.join(500) } catch (_: Exception) {}
        backgroundThread = null
        backgroundHandler = null
    }

    private fun closeCamera() {
        try {
            cameraOpenCloseLock.acquire()
            captureSession?.close()
            captureSession = null
            cameraDevice?.close()
            cameraDevice = null
            rawImageReader?.close()
            rawImageReader = null
            jpegImageReader?.close()
            jpegImageReader = null
        } catch (_: Exception) {
        } finally {
            cameraOpenCloseLock.release()
        }
    }
}
