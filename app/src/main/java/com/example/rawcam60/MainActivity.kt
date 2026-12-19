package com.example.rawcam60

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.camera2.params.TonemapCurve
import android.media.MediaRecorder
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import android.util.Range
import android.util.Size
import android.view.Surface
import android.view.TextureView
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var textureView: TextureView
    private lateinit var tvStats: TextView
    private lateinit var btnRecord: Button
    private lateinit var btnLogMode: Button
    private lateinit var btnRes: Button

    private lateinit var cameraManager: CameraManager
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var cameraId: String = "0"

    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null

    private var mediaRecorder: MediaRecorder? = null
    private var currentVideoUri: Uri? = null
    private var currentPfd: ParcelFileDescriptor? = null

    private var isRecording = false
    private var isFlatLog = true
    private var is4K = true
    private var supportsContrastCurve = false
    private var targetFpsRange = Range(60, 60)

    private var frameCount = 0
    private var lastFpsTime = System.currentTimeMillis()
    private var liveFps = 0.0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        textureView = findViewById(R.id.textureView)
        tvStats = findViewById(R.id.tvStats)
        btnRecord = findViewById(R.id.btnRecord)
        btnLogMode = findViewById(R.id.btnLogMode)
        btnRes = findViewById(R.id.btnRes)
        cameraManager = getSystemService(Context.CAMERA_SERVICE) as CameraManager

        btnLogMode.setOnClickListener {
            if (isRecording) return@setOnClickListener
            isFlatLog = !isFlatLog
            btnLogMode.text = if (isFlatLog) "PROFILE: FLAT LOG" else "PROFILE: NATURAL"
            btnLogMode.setBackgroundColor(if (isFlatLog) 0xFF2E7D32.toInt() else 0xFF555555.toInt())
            startPreviewSession()
        }

        btnRes.setOnClickListener {
            if (isRecording) return@setOnClickListener
            is4K = !is4K
            btnRes.text = if (is4K) "4K 60FPS" else "1080P 60FPS"
            updateStatsUI()
        }

        btnRecord.setOnClickListener {
            if (isRecording) stopRecording() else startRecording()
        }

        requestNeededPermissions()
    }

    private fun requestNeededPermissions() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.CAMERA)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (needed.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), 101)
        }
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
        if (textureView.isAvailable) {
            openCamera()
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
        override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
            openCamera()
        }
        override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, w: Int, h: Int) {}
        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture) = true
        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
    }

    @SuppressLint("MissingPermission")
    private fun openCamera() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return

        cameraId = findBackCameraId() ?: "0"
        val chars = cameraManager.getCameraCharacteristics(cameraId)

        // चेक करें कि Flat Log TonemapCurve सपोर्टेड है या नहीं
        val toneModes = chars.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES) ?: intArrayOf()
        supportsContrastCurve = toneModes.contains(CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE)

        // सबसे बढ़िया 60fps रेंज चुनें
        val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: arrayOf()
        targetFpsRange = fpsRanges.firstOrNull { it.lower == 60 && it.upper == 60 }
            ?: fpsRanges.firstOrNull { it.upper == 60 }
            ?: Range(30, 30)

        cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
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
                runOnUiThread { tvStats.text = "Camera Error: $error" }
            }
        }, backgroundHandler)
    }

    private fun findBackCameraId(): String? {
        for (id in cameraManager.cameraIdList) {
            val chars = cameraManager.getCameraCharacteristics(id)
            if (chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK) {
                return id
            }
        }
        return null
    }

    private fun applyProSettings(builder: CaptureRequest.Builder) {
        // 1. 60 FPS लॉक
        builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, targetFpsRange)

        // 2. Samsung की Over-sharpening और Plastic Noise Reduction बंद करें
        builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
        builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
        builder.set(CaptureRequest.HOT_PIXEL_MODE, CaptureRequest.HOT_PIXEL_MODE_FAST)

        // 3. Color Grading के लिए Flat / Log-Style Tonemap Curve
        if (isFlatLog && supportsContrastCurve) {
            val flatCurvePoints = floatArrayOf(
                0.00f, 0.06f,
                0.10f, 0.24f,
                0.25f, 0.44f,
                0.50f, 0.64f,
                0.75f, 0.80f,
                1.00f, 0.94f
            )
            val curve = TonemapCurve(flatCurvePoints, flatCurvePoints, flatCurvePoints)
            builder.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE)
            builder.set(CaptureRequest.TONEMAP_CURVE, curve)
        } else {
            builder.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_FAST)
        }
    }

    private fun startPreviewSession() {
        val device = cameraDevice ?: return
        val texture = textureView.surfaceTexture ?: return
        texture.setDefaultBufferSize(1920, 1080)
        val previewSurface = Surface(texture)

        captureSession?.close()
        captureSession = null

        val sessionConfig = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            listOf(OutputConfiguration(previewSurface)),
            Executors.newSingleThreadExecutor(),
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    captureSession = session
                    val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                        addTarget(previewSurface)
                        applyProSettings(this)
                    }
                    session.setRepeatingRequest(builder.build(), fpsCaptureCallback, backgroundHandler)
                }
                override fun onConfigureFailed(session: CameraCaptureSession) {
                    runOnUiThread { tvStats.text = "Preview Config Failed" }
                }
            }
        )
        device.createCaptureSession(sessionConfig)
    }

    private fun startRecording() {
        val device = cameraDevice ?: return
        val texture = textureView.surfaceTexture ?: return

        try {
            val videoSize = if (is4K) Size(3840, 2160) else Size(1920, 1080)
            val bitrate = if (is4K) 80_000_000 else 40_000_000 // 80 Mbps 4K / 40 Mbps 1080p
            val hasAudio = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

            // MediaStore में सीधा Gallery के लिए MP4 फाइल बनाएँ (Movies/RawCam60)
            val timeStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val profileTag = if (isFlatLog) "FLATLOG" else "NATURAL"
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, "RawCam60_${profileTag}_$timeStamp.mp4")
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/RawCam60")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }

            currentVideoUri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            currentPfd = currentVideoUri?.let { contentResolver.openFileDescriptor(it, "rw") }
            val fd = currentPfd?.fileDescriptor ?: throw IllegalStateException("Cannot open Gallery file")

            mediaRecorder = MediaRecorder(this).apply {
                if (hasAudio) setAudioSource(MediaRecorder.AudioSource.MIC)
                setVideoSource(MediaRecorder.VideoSource.SURFACE)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setOutputFile(fd)
                setVideoEncodingBitRate(bitrate)
                setVideoFrameRate(targetFpsRange.upper)
                setVideoSize(videoSize.width, videoSize.height)
                setVideoEncoder(MediaRecorder.VideoEncoder.HEVC)
                if (hasAudio) {
                    setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                    setAudioEncodingBitRate(192_000)
                    setAudioSamplingRate(48_000)
                }
                setOrientationHint(90)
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
                        val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                            addTarget(previewSurface)
                            addTarget(recorderSurface)
                            applyProSettings(this)
                        }
                        session.setRepeatingRequest(builder.build(), fpsCaptureCallback, backgroundHandler)
                        mediaRecorder?.start()
                        isRecording = true
                        runOnUiThread {
                            btnRecord.text = "STOP REC"
                            btnLogMode.isEnabled = false
                            btnRes.isEnabled = false
                            updateStatsUI()
                        }
                    }
                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        runOnUiThread {
                            Toast.makeText(this@MainActivity, "4K 60fps session failed, try 1080P", Toast.LENGTH_LONG).show()
                        }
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
        } catch (_: Exception) {
        }
        cleanupRecorder(deleteFile = false)

        runOnUiThread {
            btnRecord.text = "START REC"
            btnLogMode.isEnabled = true
            btnRes.isEnabled = true
            Toast.makeText(this, "Video Saved to Gallery (Movies/RawCam60)!", Toast.LENGTH_LONG).show()
            updateStatsUI()
        }
        startPreviewSession()
    }

    private fun cleanupRecorder(deleteFile: Boolean) {
        try {
            mediaRecorder?.reset()
            mediaRecorder?.release()
        } catch (_: Exception) {}
        mediaRecorder = null

        try {
            currentPfd?.close()
        } catch (_: Exception) {}
        currentPfd = null

        currentVideoUri?.let { uri ->
            if (deleteFile) {
                contentResolver.delete(uri, null, null)
            } else {
                val values = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                contentResolver.update(uri, values, null, null)
            }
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
                updateStatsUI()
            }
        }
    }

    private fun updateStatsUI() {
        val resText = if (is4K) "4K (80 Mbps HEVC)" else "1080p (40 Mbps HEVC)"
        val modeText = if (isFlatLog) "FLAT LOG (Color Grading)" else "NATURAL (No Sharpen)"
        val recText = if (isRecording) "● RECORDING TO GALLERY" else "STANDBY"
        val info = """
            $resText | $modeText
            LIVE FPS: ${"%.1f".format(liveFps)} (Target: ${targetFpsRange.upper})
            ISP Sharpen: OFF | Noise Red: OFF
            Status: $recText
        """.trimIndent()
        runOnUiThread { tvStats.text = info }
    }

    private fun startBackgroundThread() {
        backgroundThread = HandlerThread("ProCamBg").also { it.start() }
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
        cameraDevice?.close()
        cameraDevice = null
    }
}
