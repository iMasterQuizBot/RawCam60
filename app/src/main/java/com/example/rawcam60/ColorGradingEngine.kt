package com.example.rawcam60

import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.TonemapCurve
import kotlin.math.pow

enum class ColorProfile(val label: String) {
    FLAT_LOG("FLAT LOG"),
    CINE_LOG("CINE LOG"),
    TEAL_ORANGE("TEAL & ORANGE"),
    WARM_FILM("WARM FILM"),
    NATURAL("NATURAL"),
    VIVID("VIVID"),
    MONO("MONO B&W")
}

data class GradingState(
    var profile: ColorProfile = ColorProfile.FLAT_LOG,
    var contrast: Float = 0.0f,     // -0.5 to +0.5
    var shadows: Float = 0.0f,      // -0.2 to +0.2
    var highlights: Float = 0.0f,   // -0.2 to +0.2
    var temperature: Float = 0.0f,  // -0.15 (Cool) to +0.15 (Warm)
    var tint: Float = 0.0f,         // -0.12 (Green) to +0.12 (Magenta)
    var blackCrush: Float = 0.0f,   // 0.0 to 0.15 (cleans low-light shadow particles)
    var denoiseLevel: Int = 0,      // 0..100 (0 = Pure RAW OFF, 100 = Max Clean)
    var clarityLevel: Int = 0       // 0..100 (0 = Soft RAW, 100 = High Clarity)
)

object ColorGradingEngine {

    fun applyToRequest(
        builder: CaptureRequest.Builder,
        state: GradingState,
        supportsContrastCurve: Boolean,
        isRawVideoMode: Boolean
    ) {
        // 1. Particle / Noise Removal Control (0% = Pure RAW, 1-35% = Minimal, 36-70% = Fast, 71-100% = HQ)
        val nrMode = when {
            state.denoiseLevel == 0 && isRawVideoMode -> CaptureRequest.NOISE_REDUCTION_MODE_OFF
            state.denoiseLevel <= 30 -> CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL
            state.denoiseLevel <= 70 -> CaptureRequest.NOISE_REDUCTION_MODE_FAST
            else -> CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY
        }
        builder.set(CaptureRequest.NOISE_REDUCTION_MODE, nrMode)

        // Hot pixel removal (dotted specks in low light)
        val hotPixelMode = if (state.denoiseLevel > 0) {
            CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY
        } else {
            CaptureRequest.HOT_PIXEL_MODE_FAST
        }
        builder.set(CaptureRequest.HOT_PIXEL_MODE, hotPixelMode)

        // 2. Clarity / Edge Sharpness Control
        val edgeMode = when {
            state.clarityLevel == 0 && isRawVideoMode -> CaptureRequest.EDGE_MODE_OFF
            state.clarityLevel <= 55 -> CaptureRequest.EDGE_MODE_FAST
            else -> CaptureRequest.EDGE_MODE_HIGH_QUALITY
        }
        builder.set(CaptureRequest.EDGE_MODE, edgeMode)

        // 3. B&W Effect
        if (state.profile == ColorProfile.MONO) {
            builder.set(CaptureRequest.CONTROL_EFFECT_MODE, CaptureRequest.CONTROL_EFFECT_MODE_MONO)
        } else {
            builder.set(CaptureRequest.CONTROL_EFFECT_MODE, CaptureRequest.CONTROL_EFFECT_MODE_OFF)
        }

        // 4. Advanced 3-Channel (R, G, B) Tonemap Curve for Cinema Color Grading & Shadow Denoise
        if (!supportsContrastCurve) {
            builder.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_FAST)
            return
        }

        val pointsCount = 16
        val rCurve = FloatArray(pointsCount * 2)
        val gCurve = FloatArray(pointsCount * 2)
        val bCurve = FloatArray(pointsCount * 2)

        // Slight auto-shadow-clamp when denoise slider is pushed high in low light
        val autoShadowClean = (state.denoiseLevel / 100f) * 0.05f
        val effectiveBlackCrush = (state.blackCrush + autoShadowClean).coerceIn(0f, 0.22f)
        // Micro-contrast boost from Clarity slider
        val clarityContrast = (state.clarityLevel / 100f) * 0.18f

        for (i in 0 until pointsCount) {
            val x = i.toFloat() / (pointsCount - 1)

            // Base luma curve by profile
            var base = when (state.profile) {
                ColorProfile.FLAT_LOG -> 0.05f + 0.90f * x.pow(0.70f)
                ColorProfile.CINE_LOG -> 0.03f + 0.93f * x.pow(0.80f)
                ColorProfile.TEAL_ORANGE -> {
                    val s = x * x * (3f - 2f * x)
                    0.55f * x + 0.45f * s
                }
                ColorProfile.WARM_FILM -> 0.03f + 0.92f * x.pow(0.86f)
                ColorProfile.VIVID -> {
                    val s = x * x * (3f - 2f * x)
                    0.45f * x + 0.55f * s
                }
                ColorProfile.NATURAL, ColorProfile.MONO -> x.pow(0.92f)
            }

            // Apply Black Crush (eliminates muddy shadow particles in dark areas)
            if (effectiveBlackCrush > 0f) {
                val crushedX = ((x - effectiveBlackCrush) / (1f - effectiveBlackCrush)).coerceIn(0f, 1f)
                base *= (0.4f + 0.6f * crushedX.pow(0.85f))
                if (x < effectiveBlackCrush) base *= 0.35f
            }

            // Shadows & Highlights
            base += state.shadows * (1f - x).pow(2f)
            base += state.highlights * x.pow(2f)

            // Contrast + Clarity micro-contrast
            base = 0.5f + (base - 0.5f) * (1f + state.contrast + clarityContrast)

            // Separate R, G, B channel grading for Cinema Looks + Temp/Tint
            var r = base
            var g = base
            var b = base

            when (state.profile) {
                ColorProfile.TEAL_ORANGE -> {
                    // Teal in shadows, warm orange in midtones/highlights
                    val shadowMask = (1f - x).pow(1.8f)
                    val highlightMask = x * (1f - x) * 4f
                    r += 0.06f * highlightMask - 0.04f * shadowMask
                    g += 0.02f * shadowMask
                    b += 0.06f * shadowMask - 0.05f * highlightMask
                }
                ColorProfile.WARM_FILM -> {
                    r += 0.05f * x
                    g += 0.015f * x
                    b -= 0.04f * x
                }
                else -> {}
            }

            // User Temperature (Warm = +R -B, Cool = -R +B)
            val midWeight = (1f - kotlin.math.abs(x - 0.5f) * 1.4f).coerceIn(0.2f, 1f)
            r += state.temperature * midWeight
            b -= state.temperature * midWeight

            // User Tint (Magenta = +R +B -G, Green = +G)
            g -= state.tint * midWeight
            r += (state.tint * 0.5f) * midWeight
            b += (state.tint * 0.5f) * midWeight

            rCurve[i * 2] = x
            rCurve[i * 2 + 1] = r.coerceIn(0f, 1f)

            gCurve[i * 2] = x
            gCurve[i * 2 + 1] = g.coerceIn(0f, 1f)

            bCurve[i * 2] = x
            bCurve[i * 2 + 1] = b.coerceIn(0f, 1f)
        }

        val tonemapCurve = TonemapCurve(rCurve, gCurve, bCurve)
        builder.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE)
        builder.set(CaptureRequest.TONEMAP_CURVE, tonemapCurve)
    }
}
