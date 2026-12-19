package com.example.rawcam60

import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.TonemapCurve
import kotlin.math.pow

enum class ColorProfile(val label: String) {
    FLAT_LOG("FLAT LOG"),
    CINE_LOG("CINE LOG"),
    NATURAL("NATURAL"),
    VIVID("VIVID"),
    MONO("MONO B&W")
}

data class GradingState(
    var profile: ColorProfile = ColorProfile.FLAT_LOG,
    var contrast: Float = 0.0f,    // -0.5 to +0.5
    var shadows: Float = 0.0f,     // -0.2 to +0.2 (lift)
    var highlights: Float = 0.0f   // -0.2 to +0.2 (roll-off)
)

object ColorGradingEngine {

    fun applyToRequest(
        builder: CaptureRequest.Builder,
        state: GradingState,
        supportsContrastCurve: Boolean,
        isRawVideoMode: Boolean
    ) {
        // 1. ISP Processing control (RAW Video में sharpening/NR पूरी तरह बंद)
        if (isRawVideoMode) {
            builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
            builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
            builder.set(CaptureRequest.HOT_PIXEL_MODE, CaptureRequest.HOT_PIXEL_MODE_FAST)
        } else {
            builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_FAST)
            builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST)
        }

        // 2. B&W Effect support
        if (state.profile == ColorProfile.MONO) {
            builder.set(CaptureRequest.CONTROL_EFFECT_MODE, CaptureRequest.CONTROL_EFFECT_MODE_MONO)
        } else {
            builder.set(CaptureRequest.CONTROL_EFFECT_MODE, CaptureRequest.CONTROL_EFFECT_MODE_OFF)
        }

        // 3. Live Tonemap Curve (Flat Log, Cine Log, Contrast, Shadows, Highlights)
        if (!supportsContrastCurve) {
            builder.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_FAST)
            return
        }

        val pointsCount = 16
        val curveArray = FloatArray(pointsCount * 2)

        for (i in 0 until pointsCount) {
            val x = i.toFloat() / (pointsCount - 1)
            var y = when (state.profile) {
                ColorProfile.FLAT_LOG -> {
                    // S-Log स्टाइल फ्लैट कर्व: शैडो लिफ्ट और हाईलाइट प्रोटेक्शन
                    0.06f + 0.88f * x.pow(0.68f)
                }
                ColorProfile.CINE_LOG -> {
                    // सिनेमैटिक सॉफ्ट-कॉन्ट्रास्ट लॉग
                    0.04f + 0.91f * x.pow(0.80f)
                }
                ColorProfile.VIVID -> {
                    // पंछी S-Curve
                    val s = x * x * (3f - 2f * x)
                    0.5f * x + 0.5f * s
                }
                ColorProfile.NATURAL, ColorProfile.MONO -> {
                    x.pow(0.92f)
                }
            }

            // यूज़र के लाइव Contrast, Shadows और Highlights स्लाइडर लागू करें
            // Shadows (lower half पर ज़्यादा असर)
            val shadowWeight = (1f - x).pow(2f)
            y += state.shadows * shadowWeight

            // Highlights (upper half पर ज़्यादा असर)
            val highlightWeight = x.pow(2f)
            y += state.highlights * highlightWeight

            // Contrast (0.5 मिडपॉइंट के चारों ओर)
            y = 0.5f + (y - 0.5f) * (1f + state.contrast)

            curveArray[i * 2] = x
            curveArray[i * 2 + 1] = y.coerceIn(0.0f, 1.0f)
        }

        val tonemapCurve = TonemapCurve(curveArray, curveArray, curveArray)
        builder.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE)
        builder.set(CaptureRequest.TONEMAP_CURVE, tonemapCurve)
    }
}
