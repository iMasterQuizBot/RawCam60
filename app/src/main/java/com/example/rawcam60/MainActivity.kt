package com.example.rawcam60

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.*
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
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    private lateinit var textureView: TextureView
    private lateinit var tvStats: TextView
    private lateinit var btnRecord: Button

    private lateinit var cameraManager: CameraManager
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var rawImageReader: ImageReader? = null

    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null

    private var rawSize: Size = Size(4000, 3000)
    private var previewSize: Size = Size(1280, 720)
    private var halReportedMaxFps: Double = 0.0

    private var frameCount = 0
    private var lastFpsTime = System.currentTimeMillis()
    private var currentFps = 0.0

    private val isRecording = AtomicBoolean(false)
    private val droppedFrames = AtomicInteger(0)
    private val savedFrames = AtomicInteger(0)
    private val frameQueue = ArrayBlockingQueue<ByteArray>(10)
    private val writerExecutor = Executors.newSingleThreadExecutor()
    private var outputStream: BufferedOutputStream? = null
    private var currentRawFile: File? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        textureView = findViewById(R.id.textureView)
        tvStats = findViewById(R.id.tvStats)
        btnRecord = findViewById(R.id.btnRecord)
        cameraManager = getSystemService(Context.CAMERA_SERVICE) as CameraManager

        btnRecord.setOnClickListener {
            if (isRecording.get()) stopRecording() else startRecording()
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), 101)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 101 && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            if (textureView.isAvailable) openRawCamera()
        } else {
            tvStats.text = "Camera permission denied!"
        }
    }

    override fun onResume() {
        super.onResume()
        startBackgroundThread()
        if (textureView.isAvailable) {
            openRawCamera()
        } else {
            textureView.surfaceTextureListener = surfaceTextureListener
        }
    }

    override fun onPause() {
        stopRecording()
        closeCamera()
        stopBackgroundThread()
        super.onPause()
    }

    private val surfaceTextureListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
            openRawCamera()
        }
        override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, w: Int, h: Int) {}
        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture) = true
        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
    }

    @SuppressLint("MissingPermission")
    private fun openRawCamera() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) return

        val cameraId = findMainRawCameraId() ?: run {
            tvStats.text = "ERROR: No RAW_SENSOR capable back camera found."
            return
        }

        val characteristics = cameraManager.getCameraCharacteristics(cameraId)
        val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return

        val rawSizes = map.getOutputSizes(ImageFormat.RAW_SENSOR)
        if (rawSizes.isNullOrEmpty()) {
            tvStats.text = "ERROR: RAW_SENSOR sizes not exposed by HAL."
            return
        }

        rawSize = rawSizes.maxByOrNull { it.width * it.height } ?: rawSizes[0]

        val minDurationNs = map.getOutputMinFrameDuration(ImageFormat.RAW_SENSOR, rawSize)
        halReportedMaxFps = if (minDurationNs > 0) 1_000_000_000.0 / minDurationNs else 0.0

        val previewSizes = map.getOutputSizes(SurfaceTexture::class.java)
        previewSize = previewSizes.firstOrNull { it.width == 1280 && it.height == 720 }
            ?: previewSizes.minByOrNull { abs(it.width - 1280) }
            ?: Size(1280, 720)

        rawImageReader = ImageReader.newInstance(
            rawSize.width, rawSize.height, ImageFormat.RAW_SENSOR, 6
        ).apply {
            setOnImageAvailableListener(onRawImageAvailable, backgroundHandler)
        }

        cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                cameraDevice = camera
                createRawCaptureSession()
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

    private fun findMainRawCameraId(): String? {
        for (id in cameraManager.cameraIdList) {
            val chars = cameraManager.getCameraCharacteristics(id)
            val facing = chars.get(CameraCharacteristics.LENS_FACING)
            val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
            if (facing == CameraCharacteristics.LENS_FACING_BACK &&
                caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)
            ) {
                return id
            }
        }
        return null
    }

    private fun createRawCaptureSession() {
        val device = cameraDevice ?: return
        val texture = textureView.surfaceTexture ?: return
        texture.setDefaultBufferSize(previewSize.width, previewSize.height)

        val previewSurface = Surface(texture)
        val rawSurface = rawImageReader!!.surface

        val outputs = listOf(
            OutputConfiguration(previewSurface),
            OutputConfiguration(rawSurface)
        )

        val sessionConfig = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            outputs,
            Executors.newSingleThreadExecutor(),
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    captureSession = session
                    startRawStream(previewSurface, rawSurface)
                }
                override fun onConfigureFailed(session: CameraCaptureSession) {
                    runOnUiThread { tvStats.text = "Session Config Failed!" }
                }
            }
        )
        device.createCaptureSession(sessionConfig)
    }

    private fun startRawStream(previewSurface: Surface, rawSurface: Surface) {
        val device = cameraDevice ?: return
        val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_MANUAL).apply {
            addTarget(previewSurface)
            addTarget(rawSurface)

            set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_OFF)
            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
            set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
            set(CaptureRequest.HOT_PIXEL_MODE, CaptureRequest.HOT_PIXEL_MODE_OFF)
            set(CaptureRequest.SHADING_MODE, CaptureRequest.SHADING_MODE_OFF)

            set(CaptureRequest.SENSOR_FRAME_DURATION, 16_666_666L)
            set(CaptureRequest.SENSOR_EXPOSURE_TIME, 10_000_000L)
            set(CaptureRequest.SENSOR_SENSITIVITY, 800)
            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(60, 60))
        }

        captureSession?.setRepeatingRequest(builder.build(), null, backgroundHandler)
    }

    private val onRawImageAvailable = ImageReader.OnImageAvailableListener { reader ->
        val image = reader.acquireNextImage() ?: return@OnImageAvailableListener
        try {
            frameCount++
            val now = System.currentTimeMillis()
            if (now - lastFpsTime >= 1000) {
                currentFps = frameCount * 1000.0 / (now - lastFpsTime)
                frameCount = 0
                lastFpsTime = now
                updateStatsUI()
            }

            if (isRecording.get()) {
                val buffer = image.planes[0].buffer
                val bytes = ByteArray(buffer.remaining())
                buffer.get(bytes)
                if (!frameQueue.offer(bytes)) {
                    droppedFrames.incrementAndGet()
                }
            }
        } finally {
            image.close()
        }
    }

    private fun startRecording() {
        val dir = getExternalFilesDir(null) ?: return
        val timestamp = System.currentTimeMillis()
        currentRawFile = File(dir, "RAW_${rawSize.width}x${rawSize.height}_$timestamp.raw")
        val metaFile = File(dir, "RAW_${rawSize.width}x${rawSize.height}_$timestamp.txt")

        metaFile.writeText(
            "Width: ${rawSize.width}\nHeight: ${rawSize.height}\nFormat: RAW_SENSOR (16-bit unpacked Bayer)\n"
        )

        outputStream = BufferedOutputStream(FileOutputStream(currentRawFile), 4 * 1024 * 1024)
        droppedFrames.set(0)
        savedFrames.set(0)
        frameQueue.clear()
        isRecording.set(true)

        btnRecord.text = "STOP REC"

        writerExecutor.execute {
            while (isRecording.get() || frameQueue.isNotEmpty()) {
                val frame = frameQueue.poll()
                if (frame != null) {
                    outputStream?.write(frame)
                    savedFrames.incrementAndGet()
                }
            }
            outputStream?.flush()
            outputStream?.close()
            outputStream = null
        }
    }

    private fun stopRecording() {
        if (!isRecording.get()) return
        isRecording.set(false)
        runOnUiThread {
            btnRecord.text = "START RAW REC"
            Toast.makeText(
                this,
                "Saved ${savedFrames.get()} frames to:\n${currentRawFile?.absolutePath}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun updateStatsUI() {
        val recStatus = if (isRecording.get()) {
            "REC ON | Saved: ${savedFrames.get()} | Dropped: ${droppedFrames.get()}"
        } else {
            "STANDBY"
        }
        val text = """
            RAW Size: ${rawSize.width} x ${rawSize.height}
            HAL Reported Max: ${"%.1f".format(halReportedMaxFps)} FPS
            LIVE ACTUAL RAW: ${"%.1f".format(currentFps)} FPS
            Status: $recStatus
        """.trimIndent()
        runOnUiThread { tvStats.text = text }
    }

    private fun startBackgroundThread() {
        backgroundThread = HandlerThread("RawCamBg").also { it.start() }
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
        rawImageReader?.close()
        rawImageReader = null
    }
}
