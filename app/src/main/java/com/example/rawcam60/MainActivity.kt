package com.example.rawcam60

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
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
    private lateinit var tabGrading: TextView
    private lateinit var tabManual: TextView
    private lateinit var boxGrading: LinearLayout
    private lateinit var boxManual: LinearLayout
    private lateinit var btnAutoManual: TextView

    private lateinit var cameraManager: CameraManager
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var stillImageReader: ImageReader? = null
    private var activeCameraId: String = "0"
    private var isFrontCamera = false
    private val backLensIds = mutableListOf<String>()

    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null

    private var mediaRecorder: MediaRecorder? = null
    private var currentVideoUri: Uri? = null
    private var currentPfd: ParcelFileDescriptor? = null

    private var currentMode = CameraMode.RAW_VIDEO
    private var currentRes = VideoResolution.UHD_4K
    private val fpsOptions = listOf(24, 30, 60, 90, 120)
    private var selectedFpsIndex = 2 // default 60 FPS
    private var targetFpsRange = Range(60, 60)

    private var isRecording = false
    private var isTorchOn = false
    private var isGridOn = true
    private var supportsContrastCurve = false
    private var recStartTimeMs = 0L

    // Grading & Manual State
    private val gradingState = GradingState()
    private var isManualExposure = false
    private var isoRange = Range(100, 3200)
    private var exposureRange = Range(100_000L, 100_000_000L)
    private var minFocusDist = 0f
    private var manualIso = 400
    private var manualShutterNs = 8_333_333L // 1/120s
    private var manualFocusDist = 0f // 0 = auto

    // Live FPS Counter
    private var frameCount = 0
    private var lastFpsTime = System.currentTimeMillis()
    private var liveFps = 0.0

    // Still Capture Sync (for True DNG RAW)
    private var pendingRawImage: Image? = null
    private var pendingRawResult: TotalCaptureResult? = null
    private val rawLock = Any()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        cameraManager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        bindViews()
        discoverLenses()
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
        tabGrading = findViewById(R.id.tabGrading)
        tabManual = findViewById(R.id.tabManual)
        boxGrading = findViewById(R.id.boxGrading)
        boxManual = findViewById(R.id.boxManual)
        btnAutoManual = findViewById(R.id.btnAutoManual)
    }

    private fun discoverLenses() {
        backLensIds.clear()
        for (id in cameraManager.cameraIdList) {
            val chars = cameraManager.getCameraCharacteristics(id)
            if (chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK) {
                backLensIds.add(id)
            }
        }
        if (backLensIds.isNotEmpty()) activeCameraId = backLensIds[0]
        buildLensButtons()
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

    private fun setupListeners() {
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
            btnFps.text = "${fpsOptions[selectedFpsIndex]} FPS"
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

        btnFlash.setOnClickListener {
            isTorchOn = !isTorchOn
            btnFlash.text = if (isTorchOn) "TORCH: ON" else "TORCH: OFF"
            btnFlash.setBackgroundResource(if (isTorchOn) R.drawable.bg_glass_pill_active else R.drawable.bg_glass_pill)
            updateRepeatingRequest()
        }

        btnGrid.setOnClickListener {
            isGridOn = !isGridOn
            gridOverlay.visibility = if (isGridOn) View.VISIBLE else View.GONE
            btnGrid.text = if (isGridOn) "GRID: ON" else "GRID: OFF"
            btnGrid.setBackgroundResource(if (isGridOn) R.drawable.bg_glass_pill_active else R.drawable.bg_glass_pill)
        }

        btnProDrawer.setOnClickListener {
            panelProControls.visibility = if (panelProControls.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }

        tabGrading.setOnClickListener {
            boxGrading.visibility = View.VISIBLE
            boxManual.visibility = View.GONE
            tabGrading.setBackgroundResource(R.drawable.bg_glass_pill_active)
            tabManual.setBackgroundResource(R.drawable.bg_glass_pill)
        }

        tabManual.setOnClickListener {
            boxGrading.visibility = View.GONE
            boxManual.visibility = View.VISIBLE
            tabManual.setBackgroundResource(R.drawable.bg_glass_pill_active)
            tabGrading.setBackgroundResource(R.drawable.bg_glass_pill)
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

        // Grading Sliders
        val tvContrast = findViewById<TextView>(R.id.tvContrastVal)
        val tvShadows = findViewById<TextView>(R.id.tvShadowsVal)
        val tvHighlights = findViewById<TextView>(R.id.tvHighlightsVal)

        bindSlider(R.id.seekContrast) { p ->
            gradingState.contrast = (p - 50) / 100f // -0.5 to +0.5
            tvContrast.text = "Contrast: ${(p - 50) * 2}%"
            updateRepeatingRequest()
        }
        bindSlider(R.id.seekShadows) { p ->
            gradingState.shadows = (p - 50) / 250f // -0.2 to +0.2
            tvShadows.text = "Shadows (Lift): ${(p - 50) * 2}%"
            updateRepeatingRequest()
        }
        bindSlider(R.id.seekHighlights) { p ->
            gradingState.highlights = (p - 50) / 250f
            tvHighlights.text = "Highlights (Gamma): ${(p - 50) * 2}%"
            updateRepeatingRequest()
        }

        // Manual Pro Sliders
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
            val denom = 30 + (p * 19.7).toInt() // 1/30s to 1/2000s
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
            selectedFpsIndex = 4 // 120 FPS target
            btnFps.text = "120 FPS"
        } else if (mode == CameraMode.RAW_VIDEO || mode == CameraMode.NORMAL_VIDEO) {
            if (fpsOptions[selectedFpsIndex] > 60) {
                selectedFpsIndex = 2 // 60 FPS
                btnFps.text = "60 FPS"
            }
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
        if (requestCode == 101 && ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            if (textureView.isAvailable) openCamera()
        }
    }

    override fun onResume() {
        super.onResume()
        startBackgroundThread()
        if (textureView.isAvailable) openCamera()
        else textureView.surfaceTextureListener = surfaceTextureListener
    }

    override fun onPause() {
        if (isRecording) stopRecording()
        closeCamera()
        stopBackgroundThread()
        super.onPause()
    }

    private val surfaceTextureListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(surface: SurfaceTexture, w: Int, h: Int) { openCamera() }
        override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, w: Int, h: Int) {}
        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture) = true
        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
    }

    private fun reopenCamera() {
        closeCamera()
        openCamera()
    }

    @SuppressLint("MissingPermission")
    private fun openCamera() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return

        val chars = cameraManager.getCameraCharacteristics(activeCameraId)
        val toneModes = chars.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES) ?: intArrayOf()
        supportsContrastCurve = toneModes.contains(CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE)

        isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: Range(100, 3200)
        exposureRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: Range(100_000L, 100_000_000L)
        minFocusDist = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 10f

        resolveFpsRange()

        cameraManager.openCamera(activeCameraId, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                cameraDevice = camera
                startPreviewSession()
            }
            override fun onDisconnected(camera: CameraDevice) {
                camera.close()
                cameraDevice = null
            }
            override fun onError(camera: CameraDevice, error: Int) {
                camera.close()
                cameraDevice = null
                runOnUiThread { tvHud.text = "Camera Error: $error" }
            }
        }, backgroundHandler)
    }

    private fun findCameraByFacing(facing: Int): String? {
        for (id in cameraManager.cameraIdList) {
            if (cameraManager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == facing) return id
        }
        return null
    }

    private fun resolveFpsRange() {
        try {
            val chars = cameraManager.getCameraCharacteristics(activeCameraId)
            val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: arrayOf()
            val desired = fpsOptions[selectedFpsIndex]
            targetFpsRange = ranges.firstOrNull { it.lower == desired && it.upper == desired }
                ?: ranges.firstOrNull { it.upper == desired }
                ?: ranges.maxByOrNull { it.upper }
                ?: Range(30, 30)
        } catch (_: Exception) {
            targetFpsRange = Range(30, 30)
        }
    }

    private fun applyAllProControls(builder: CaptureRequest.Builder) {
        builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, targetFpsRange)
        builder.set(CaptureRequest.FLASH_MODE, if (isTorchOn) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)

        if (isManualExposure) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, manualIso)
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, manualShutterNs)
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
        texture.setDefaultBufferSize(1920, 1080)
        val previewSurface = Surface(texture)

        captureSession?.close()
        captureSession = null
        stillImageReader?.close()
        stillImageReader = null

        val outputs = mutableListOf(OutputConfiguration(previewSurface))

        if (currentMode == CameraMode.RAW_PHOTO || currentMode == CameraMode.NORMAL_PHOTO) {
            val chars = cameraManager.getCameraCharacteristics(activeCameraId)
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val format = if (currentMode == CameraMode.RAW_PHOTO) ImageFormat.RAW_SENSOR else ImageFormat.JPEG
            val sizes = map?.getOutputSizes(format)

            if (sizes.isNullOrEmpty()) {
                runOnUiThread {
                    Toast.makeText(this, "True RAW (.dng) not supported on this lens — switch to 1x", Toast.LENGTH_LONG).show()
                }
            } else {
                val bestSize = sizes.maxByOrNull { it.width * it.height } ?: sizes[0]
                stillImageReader = ImageReader.newInstance(bestSize.width, bestSize.height, format, 2).apply {
                    setOnImageAvailableListener(onStillImageAvailable, backgroundHandler)
                }
                outputs.add(OutputConfiguration(stillImageReader!!.surface))
            }
        }

        val sessionConfig = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            outputs,
            Executors.newSingleThreadExecutor(),
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    captureSession = session
                    updateRepeatingRequest()
                }
                override fun onConfigureFailed(session: CameraCaptureSession) {
                    runOnUiThread { tvHud.text = "Session Config Failed" }
                }
            }
        )
        device.createCaptureSession(sessionConfig)
    }

    private fun updateRepeatingRequest() {
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        val texture = textureView.surfaceTexture ?: return
        try {
            val template = if (isRecording) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW
            val builder = device.createCaptureRequest(template).apply {
                addTarget(Surface(texture))
                if (isRecording && mediaRecorder != null) {
                    addTarget(mediaRecorder!!.surface)
                }
                applyAllProControls(this)
            }
            session.setRepeatingRequest(builder.build(), fpsCaptureCallback, backgroundHandler)
        } catch (_: Exception) {}
    }

    // ==================== STILL PHOTO (RAW DNG & JPEG) ====================

    private fun captureStillPhoto(isRaw: Boolean) {
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        val reader = stillImageReader ?: run {
            Toast.makeText(this, "Capture surface not ready on this lens", Toast.LENGTH_SHORT).show()
            return
        }

        synchronized(rawLock) {
            pendingRawImage?.close()
            pendingRawImage = null
            pendingRawResult = null
        }

        val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
            addTarget(reader.surface)
            applyAllProControls(this)
            set(CaptureRequest.JPEG_QUALITY, 98.toByte())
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
        }, backgroundHandler)
    }

    private val onStillImageAvailable = ImageReader.OnImageAvailableListener { reader ->
        val image = reader.acquireLatestImage() ?: return@OnImageAvailableListener
        if (image.format == ImageFormat.RAW_SENSOR) {
            synchronized(rawLock) {
                pendingRawImage?.close()
                pendingRawImage = image
                trySaveDngLocked()
            }
        } else {
            saveJpegToGallery(image)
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
                runOnUiThread { Toast.makeText(this, "True RAW (.dng) Saved to Gallery!", Toast.LENGTH_SHORT).show() }
            }
        } catch (e: Exception) {
            runOnUiThread { Toast.makeText(this, "DNG Error: ${e.message}", Toast.LENGTH_LONG).show() }
        } finally {
            img.close()
        }
    }

    private fun saveJpegToGallery(image: Image) {
        try {
            val buffer = image.planes[0].buffer
            val bytes = ByteArray(buffer.remaining())
            buffer.get(bytes)

            val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "IMG_$ts.jpg")
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/RawCamPro")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                contentResolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
                runOnUiThread { Toast.makeText(this, "Photo Saved to Gallery!", Toast.LENGTH_SHORT).show() }
            }
        } catch (e: Exception) {
            runOnUiThread { Toast.makeText(this, "Photo Error: ${e.message}", Toast.LENGTH_LONG).show() }
        }
    }

    // ==================== VIDEO RECORDING (4K / 2K / 1080P) ====================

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
                        runOnUiThread { Toast.makeText(this@MainActivity, "Video config failed—try 1080P or 60 FPS", Toast.LENGTH_LONG).show() }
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
            tvHud.text = "${currentMode.name} | ${currentRes.label} | LIVE ${"%.0f".format(liveFps)}/${targetFpsRange.upper} FPS | ${gradingState.profile.label}"
            tvRecTimer.text = if (isRecording) "● REC %02d:%02d".format(mm, ss) else "STANDBY"
        }
    }

    private fun startBackgroundThread() {
        backgroundThread = HandlerThread("RawCamProBg").also { it.start() }
        backgroundHandler = Handler(backgroundThread!!.looper)
    }

    private fun stopBackgroundThread() {
        backgroundThread?.quitSafely()
        backgroundThread?.join()
        backgroundThread = null
        backgroundHandler = null
    }

    private fun closeCamera() {
        captureSession?.close()
        captureSession = null
        stillImageReader?.close()
        stillImageReader = null
        cameraDevice?.close()
        cameraDevice = null
    }
}
