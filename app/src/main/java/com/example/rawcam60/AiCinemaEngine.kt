package com.example.rawcam60

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Contrast
import androidx.media3.effect.HslAdjustment
import androidx.media3.effect.RgbAdjustment
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import java.io.File
import java.io.FileInputStream
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.Executors
import kotlin.math.abs

enum class AiSceneType(val label: String) {
    AUTO("AUTO DETECT"),
    VILLAGE("VILLAGE / RURAL"),
    CITY_BUILDING("CITY / BUILDING"),
    JUNGLE_FOREST("JUNGLE / FOREST"),
    FARM_FIELD("FARM / FIELDS"),
    ROAD_HIGHWAY("ROAD / HIGHWAY"),
    NIGHT_CINEMA("NIGHT / LOW-LIGHT"),
    LANDSCAPE_SKY("SKY / LANDSCAPE")
}

data class SceneAnalysisResult(
    val detectedScene: AiSceneType,
    val avgBrightness: Float,     // 0..1
    val contrastSpread: Float,    // 0..1
    val qualityNote: String
)

@OptIn(UnstableApi::class)
object AiCinemaEngine {

    private val analyzerExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeTransformer: Transformer? = null

    fun processRecordedVideo(
        context: Context,
        inputUri: Uri,
        forcedScene: AiSceneType,
        keepOriginal: Boolean,
        onStatus: (String, Int) -> Unit,
        onFinished: (Boolean, String) -> Unit
    ) {
        onStatus("AI Scanning Video Frames...", 5)

        analyzerExecutor.execute {
            val analysis = analyzeVideoScene(context, inputUri, forcedScene)
            mainHandler.post {
                onStatus("AI Detected: ${analysis.detectedScene.label} \vert{}${analysis.qualityNote}", 15)
                startGpuCinemaGrading(
                    context = context,
                    inputUri = inputUri,
                    analysis = analysis,
                    keepOriginal = keepOriginal,
                    onStatus = onStatus,
                    onFinished = onFinished
                )
            }
        }
    }

    private fun analyzeVideoScene(
        context: Context,
        videoUri: Uri,
        forcedScene: AiSceneType
    ): SceneAnalysisResult {
        var totalLuma = 0.0
        var totalLumaSq = 0.0
        var pixelCount = 0

        var greenNaturePx = 0
        var brightYellowGreenPx = 0
        var warmEarthPx = 0
        var blueSkyPx = 0
        var grayAsphaltConcretePx = 0
        var darkPx = 0
        var edgeSum = 0.0

        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, videoUri)
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 2000L
            val samplePoints = listOf(durationMs / 4, durationMs / 2, (durationMs * 3) / 4)

            val hsv = FloatArray(3)
            for (ms in samplePoints) {
                val frame = retriever.getFrameAtTime(ms * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: continue
                val small = Bitmap.createScaledBitmap(frame, 96, 96, true)
                if (small !== frame) frame.recycle()

                var prevLuma = 0f
                for (y in 0 until small.height step 2) {
                    for (x in 0 until small.width step 2) {
                        val c = small.getPixel(x, y)
                        val r = Color.red(c)
                        val g = Color.green(c)
                        val b = Color.blue(c)
                        Color.RGBToHSV(r, g, b, hsv)

                        val h = hsv[0] // 0..360
                        val s = hsv[1] // 0..1
                        val v = hsv[2] // 0..1

                        val luma = (0.299f * r + 0.587f * g + 0.114f * b) / 255f
                        totalLuma += luma
                        totalLumaSq += luma * luma
                        edgeSum += abs(luma - prevLuma)
                        prevLuma = luma
                        pixelCount++

                        if (v < 0.22f) darkPx++
                        when {
                            s < 0.16f && v in 0.18f..0.78f -> grayAsphaltConcretePx++
                            h in 70f..165f && s > 0.22f && v < 0.58f -> greenNaturePx++
                            h in 45f..110f && s > 0.26f && v >= 0.50f -> brightYellowGreenPx++
                            (h in 12f..48f) && s > 0.22f -> warmEarthPx++
                            h in 185f..245f && s > 0.20f && v > 0.35f -> blueSkyPx++
                        }
                    }
                }
                small.recycle()
            }
        } catch (_: Exception) {
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }

        if (pixelCount == 0) {
            val fallback = if (forcedScene == AiSceneType.AUTO) AiSceneType.LANDSCAPE_SKY else forcedScene
            return SceneAnalysisResult(fallback, 0.5f, 0.2f, "Auto Cinema Grade")
        }

        val avgLuma = (totalLuma / pixelCount).toFloat()
        val variance = ((totalLumaSq / pixelCount) - (avgLuma * avgLuma)).coerceAtLeast(0.0)
        val stdDev = kotlin.math.sqrt(variance).toFloat()
        val edgeDensity = (edgeSum / pixelCount).toFloat()

        val greenRatio = greenNaturePx.toFloat() / pixelCount
        val farmRatio = brightYellowGreenPx.toFloat() / pixelCount
        val earthRatio = warmEarthPx.toFloat() / pixelCount
        val skyRatio = blueSkyPx.toFloat() / pixelCount
        val grayRatio = grayAsphaltConcretePx.toFloat() / pixelCount
        val darkRatio = darkPx.toFloat() / pixelCount

        val scene = if (forcedScene != AiSceneType.AUTO) {
            forcedScene
        } else {
            when {
                avgLuma < 0.24f || darkRatio > 0.62f -> AiSceneType.NIGHT_CINEMA
                greenRatio > 0.24f && greenRatio >= farmRatio -> AiSceneType.JUNGLE_FOREST
                farmRatio > 0.20f || (greenRatio + farmRatio > 0.26f && avgLuma > 0.48f) -> AiSceneType.FARM_FIELD
                grayRatio > 0.38f && edgeDensity > 0.085f -> AiSceneType.CITY_BUILDING
                grayRatio > 0.32f && edgeDensity <= 0.085f -> AiSceneType.ROAD_HIGHWAY
                earthRatio > 0.22f -> AiSceneType.VILLAGE
                skyRatio > 0.24f -> AiSceneType.LANDSCAPE_SKY
                else -> AiSceneType.VILLAGE
            }
        }

        val qualityNote = when {
            avgLuma < 0.30f -> "Auto Bright & Shadow Clean"
            stdDev < 0.16f -> "Flat/Log Detected -> Cinema Contrast"
            else -> "Balanced Cinema Color"
        }

        return SceneAnalysisResult(scene, avgLuma, stdDev, qualityNote)
    }

    private fun buildCinemaEffects(analysis: SceneAnalysisResult): List<Effect> {
        // Scene-specific RGB + Contrast + HSL grading recipes
        var redScale = 1.0f
        var greenScale = 1.0f
        var blueScale = 1.0f
        var contrastBoost = 0.16f
        var saturation = 14f
        var lightness = 0f
        var hueShift = 0f

        when (analysis.detectedScene) {
            AiSceneType.VILLAGE -> {
                // Warm golden sunlit village film look
                redScale = 1.09f; greenScale = 1.02f; blueScale = 0.90f
                contrastBoost = 0.18f; saturation = 18f; lightness = 2f
            }
            AiSceneType.CITY_BUILDING -> {
                // Crisp urban teal & steel cinema look
                redScale = 0.95f; greenScale = 1.01f; blueScale = 1.08f
                contrastBoost = 0.24f; saturation = 12f; hueShift = -4f
            }
            AiSceneType.JUNGLE_FOREST -> {
                // Deep moody emerald cinema look
                redScale = 0.92f; greenScale = 1.08f; blueScale = 0.96f
                contrastBoost = 0.22f; saturation = 20f; lightness = -3f
            }
            AiSceneType.FARM_FIELD -> {
                // Vibrant sunlit golden-green harvest look
                redScale = 1.06f; greenScale = 1.07f; blueScale = 0.90f
                contrastBoost = 0.16f; saturation = 24f; lightness = 3f
            }
            AiSceneType.ROAD_HIGHWAY -> {
                // Moody asphalt contrast film look
                redScale = 1.04f; greenScale = 1.00f; blueScale = 0.97f
                contrastBoost = 0.28f; saturation = 8f; lightness = -2f
            }
            AiSceneType.NIGHT_CINEMA -> {
                // Clean shadow + neon cool-amber balance
                redScale = 1.03f; greenScale = 0.99f; blueScale = 1.09f
                contrastBoost = 0.20f; saturation = 14f; lightness = 4f
            }
            AiSceneType.LANDSCAPE_SKY, AiSceneType.AUTO -> {
                // Epic cinema wide dynamic range
                redScale = 1.04f; greenScale = 1.02f; blueScale = 1.05f
                contrastBoost = 0.20f; saturation = 20f
            }
        }

        // Auto-Check Adjustment: if video was recorded in Flat Log (low contrastSpread), add extra cinema punch
        if (analysis.contrastSpread < 0.17f) {
            contrastBoost = (contrastBoost + 0.12f).coerceAtMost(0.42f)
            saturation = (saturation + 8f).coerceAtMost(35f)
        }
        // Auto-Exposure Check: lift dark videos gently, tame overexposed videos
        if (analysis.avgBrightness < 0.28f) {
            lightness = (lightness + 6f).coerceAtMost(14f)
        } else if (analysis.avgBrightness > 0.72f) {
            lightness = (lightness - 6f).coerceAtLeast(-12f)
        }

        return listOf(
            RgbAdjustment.Builder()
                .setRedScale(redScale)
                .setGreenScale(greenScale)
                .setBlueScale(blueScale)
                .build(),
            Contrast(contrastBoost),
            HslAdjustment.Builder()
                .adjustHue(hueShift)
                .adjustSaturation(saturation)
                .adjustLightness(lightness)
                .build()
        )
    }

    private fun startGpuCinemaGrading(
        context: Context,
        inputUri: Uri,
        analysis: SceneAnalysisResult,
        keepOriginal: Boolean,
        onStatus: (String, Int) -> Unit,
        onFinished: (Boolean, String) -> Unit
    ) {
        val tempOutFile = File(context.cacheDir, "ai_cinema_${System.currentTimeMillis()}.mp4")
        if (tempOutFile.exists()) tempOutFile.delete()

        val effects = Effects(emptyList(), buildCinemaEffects(analysis))
        val editedMediaItem = EditedMediaItem.Builder(MediaItem.fromUri(inputUri))
            .setEffects(effects)
            .build()

        val progressHolder = ProgressHolder()
        var isRunning = true

        val transformer = Transformer.Builder(context)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    isRunning = false
                    activeTransformer = null
                    analyzerExecutor.execute {
                        val savedOk = saveGradedFileToGallery(context, tempOutFile, analysis.detectedScene)
                        tempOutFile.delete()
                        if (savedOk && !keepOriginal) {
                            try { context.contentResolver.delete(inputUri, null, null) } catch (_: Exception) {}
                        }
                        mainHandler.post {
                            if (savedOk) {
                                onFinished(true, "AI Cinema Ready (${analysis.detectedScene.label}) -> Saved in Gallery!")
                            } else {
                                onFinished(false, "AI Grade finished but Gallery save failed.")
                            }
                        }
                    }
                }

                override fun onError(
                    composition: Composition,
                    exportResult: ExportResult,
                    exportException: ExportException
                ) {
                    isRunning = false
                    activeTransformer = null
                    tempOutFile.delete()
                    mainHandler.post {
                        onFinished(false, "AI Grade skipped: ${exportException.message}")
                    }
                }
            })
            .build()

        activeTransformer = transformer
        transformer.start(editedMediaItem, tempOutFile.absolutePath)

        val pollRunnable = object : Runnable {
            override fun run() {
                if (!isRunning) return
                val state = transformer.getProgress(progressHolder)
                if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                    val pct = (15 + (progressHolder.progress * 0.85f)).toInt().coerceIn(15, 99)
                    onStatus("AI Cinema Grading (${analysis.detectedScene.label}):$pct%", pct)
                }
                mainHandler.postDelayed(this, 250)
            }
        }
        mainHandler.postDelayed(pollRunnable, 250)
    }

    private fun saveGradedFileToGallery(context: Context, file: File, scene: AiSceneType): Boolean {
        return try {
            val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, "AI_CINEMA_${scene.name}_$ts.mp4")
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/RawCamPro")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return false
            context.contentResolver.openOutputStream(uri)?.use { out ->
                FileInputStream(file).use { input ->
                    input.copyTo(out, 1024 * 64)
                }
            }
            context.contentResolver.update(
                uri,
                ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) },
                null,
                null
            )
            true
        } catch (_: Exception) {
            false
        }
    }
}
