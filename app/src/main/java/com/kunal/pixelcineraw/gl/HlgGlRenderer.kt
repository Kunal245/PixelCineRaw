package com.kunal.pixelcineraw.gl

import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.DataSpace
import android.hardware.camera2.params.DynamicRangeProfiles
import android.opengl.*
import android.os.Handler
import android.os.HandlerThread
import android.os.PerformanceHintManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.kunal.pixelcineraw.camera.ColorProfile
import com.kunal.pixelcineraw.camera.HistogramData
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.IntBuffer

/**
 * High-performance OpenGL ES Cinema Render Pipeline (mcpro24fps architecture).
 *
 * Keeps Camera2 streaming continuously into a single offscreen SurfaceTexture (OES) at 60fps.
 * Toggling between REC.709, PIXEL-LOG, and HLG happens instantly inside the GLSL fragment
 * shader (uColorMode uniform) with ZERO CameraCaptureSession restart and ZERO SurfaceView recreation!
 *
 * Guarantees that:
 * 1. SurfaceTexture buffer size is configured before creating input Surface and CaptureSession.
 * 2. EGL14.eglMakeCurrent() is ALWAYS active BEFORE calling SurfaceTexture.updateTexImage().
 * 3. Standard GLES OES external texture shaders and full SurfaceView viewports are used without distortion.
 */
/**
 * Thread-safe 32-entry circular buffer matching Camera2 SENSOR_TIMESTAMP (nanoseconds)
 * to actual hardware SENSOR_SENSITIVITY applied by the camera sensor.
 */
class TimestampIsoMap(private val capacity: Int = 32) {
    private val timestamps = LongArray(capacity)
    private val isos = IntArray(capacity)
    private var writeIndex = 0

    @Synchronized
    fun put(timestampNs: Long, iso: Int) {
        timestamps[writeIndex] = timestampNs
        isos[writeIndex] = iso
        writeIndex = (writeIndex + 1) % capacity
    }

    @Synchronized
    fun get(targetTimestampNs: Long): Int? {
        var closestDiff = Long.MAX_VALUE
        var matchedIso: Int? = null
        for (i in 0 until capacity) {
            val ts = timestamps[i]
            if (ts == 0L) continue
            val diff = Math.abs(ts - targetTimestampNs)
            if (diff < closestDiff) {
                closestDiff = diff
                matchedIso = isos[i]
            }
        }
        return if (closestDiff <= 65_000_000L) matchedIso else null
    }
}

class TimestampFloatMap(private val capacity: Int = 32) {
    private val timestamps = LongArray(capacity)
    private val values = FloatArray(capacity)
    private var writeIndex = 0

    @Synchronized
    fun put(timestampNs: Long, value: Float) {
        timestamps[writeIndex] = timestampNs
        values[writeIndex] = value
        writeIndex = (writeIndex + 1) % capacity
    }

    @Synchronized
    fun get(targetTimestampNs: Long): Float? {
        var closestDiff = Long.MAX_VALUE
        var matchedValue: Float? = null
        for (i in 0 until capacity) {
            val ts = timestamps[i]
            if (ts == 0L) continue
            val diff = Math.abs(ts - targetTimestampNs)
            if (diff < closestDiff) {
                closestDiff = diff
                matchedValue = values[i]
            }
        }
        return if (closestDiff <= 65_000_000L) matchedValue else null
    }

    @Synchronized
    fun clear() {
        timestamps.fill(0L)
        values.fill(1.0f)
        writeIndex = 0
    }
}

class HlgGlRenderer(private val context: Context? = null) {

    companion object {
        private const val TAG = "HlgGlRenderer"
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        private const val EGL_GL_COLORSPACE_KHR = 0x309D
        private const val EGL_GL_COLORSPACE_BT2020_HLG_EXT = 0x3540
        private const val EGL_GL_COLORSPACE_BT2020_PQ_EXT = 0x3340

        // Full-screen Quad geometry (clip-space bounds)
        private val VERTICES = floatArrayOf(
            -1.0f, -1.0f,
             1.0f, -1.0f,
            -1.0f,  1.0f,
             1.0f,  1.0f,
        )

        // Texture coordinates matching clip-space quad
        private val TEX_COORDS = floatArrayOf(
            0.0f, 0.0f,
            1.0f, 0.0f,
            0.0f, 1.0f,
            1.0f, 1.0f,
        )

        private const val VERTEX_SHADER_CODE = """#version 300 es
uniform mat4 uSTMatrix;
uniform mat4 uAspectMatrix;
in vec4 aPosition;
in vec4 aTextureCoord;
out vec2 vTextureCoord;

void main() {
    gl_Position = aPosition;
    vTextureCoord = (uSTMatrix * uAspectMatrix * aTextureCoord).xy;
}
"""

        private const val BLIT_VERTEX_SHADER_CODE = """
uniform mat4 uTexMatrix;
attribute vec4 aPosition;
attribute vec4 aTextureCoord;
varying vec2 vTextureCoord;

void main() {
    gl_Position = aPosition;
    vTextureCoord = (uTexMatrix * aTextureCoord).xy;
}
"""

        private const val BLIT_FRAGMENT_SHADER_CODE = """
precision highp float;
uniform sampler2D sFboTexture;
varying vec2 vTextureCoord;

void main() {
    gl_FragColor = texture2D(sFboTexture, vTextureCoord);
}
"""

        private const val FRAGMENT_SHADER_CODE = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;

uniform samplerExternalOES sTexture;
uniform highp sampler3D uLut3D;
uniform int uColorMode; // 0 = REC.709, 1 = PIXEL-LOG, 2 = HLG / BT.2020, 3 = HDR10+ PQ
uniform int uInputRangeMode; // 0 = STANDARD Rec.709, 1 = BT.2020 HLG10, 2 = BT.2020 PQ
uniform int uFalseColor; // 0 = off, 1 = on
uniform int uLutPreset;  // 0 = off, 1..7 = Cinema 33x33x33 3D LUT
uniform float uLutIntensity; // 0.0 .. 1.0 (0.50 / 0.75 / 1.00)
uniform int uDeband;     // 0 = off (pure single-pass), 1 = on (2-tap diagonal jittered sky smoothing)
uniform int uCinemaIsp;  // 0 = off, 1 = on (lightweight single-tap ISP + color science + sub-0.028 neutralizer)
uniform int uIso;        // Live hardware SENSOR_SENSITIVITY for smooth ISO-scaled ISP behavior
uniform int uMaxIso;     // Active physical sensor SENSOR_MAX_ANALOG_SENSITIVITY for per-lens normalization
uniform float uFrameSeed; // Temporal phase seed in [0, 1)
uniform vec2 uTexelSize;
uniform float uExposureTrim;
uniform float uExposureSmoothGain; // Optical AE low-pass transition damper (0.65..1.55)
uniform int uHardwareFlatTonemap; // 0 = off, 1 = 32-pt hardware log TonemapCurve active
in vec2 vTextureCoord;
out vec4 fragColor;

// Rec.709 to Rec.2020 3x3 color conversion matrix (column-major in GLSL)
const mat3 REC709_TO_REC2020 = mat3(
    0.6274040, 0.0690970, 0.0163916,
    0.3292820, 0.9195400, 0.0880132,
    0.0433136, 0.0113616, 0.8955952
);
// Rec.2020 to Rec.709 3x3 color conversion matrix (column-major in GLSL)
const mat3 REC2020_TO_REC709 = mat3(
     1.6604910, -0.1245505, -0.0181508,
    -0.5876411,  1.1328999, -0.1005789,
    -0.0728499, -0.0083494,  1.1187297
);
const vec3 LUMA_2020 = vec3(0.2627, 0.6780, 0.0593);

// ITU-R BT.2100 / ARIB STD-B67 HLG OETF transfer parameters
const float a = 0.17883277;
const float b = 0.28466892; // 1.0 - 4.0 * a
const float c = 0.55991073; // 0.5 - a * ln(4.0 * a)

float hlgOetf(float E) {
    E = max(0.0, E);
    if (E <= 1.0 / 12.0) {
        return sqrt(3.0 * E);
    } else {
        return a * log(max(1e-6, 12.0 * E - b)) + c;
    }
}

float hlgInvOetfScalar(float E_p) {
    E_p = clamp(E_p, 0.0, 1.0);
    if (E_p <= 0.5) {
        return (E_p * E_p) / 3.0;
    } else {
        return (exp((E_p - c) / a) + b) / 12.0;
    }
}

vec3 encodeHlg(vec3 rgb) {
    return vec3(hlgOetf(rgb.r), hlgOetf(rgb.g), hlgOetf(rgb.b));
}

// SMPTE ST 2084 PQ (Perceptual Quantizer) transfer function constants
const float m1 = 0.1593017578125;
const float m2 = 78.84375;
const float c1 = 0.8359375;
const float c2 = 18.8515625;
const float c3 = 18.6875;

// Maps linear BT.2020 directly and proportionally to 1,000-nit SMPTE ST.2084 PQ (true 0.000 black floor)
vec3 encodePq(vec3 linearBt2020) {
    vec3 nits = clamp(linearBt2020 * 1000.0, 0.0, 1000.0);
    vec3 L = nits / 10000.0;
    vec3 safeL = max(L, vec3(1e-10));
    vec3 Lm1 = pow(safeL, vec3(m1));
    vec3 num = vec3(c1) + vec3(c2) * Lm1;
    vec3 den = vec3(1.0) + vec3(c3) * Lm1;
    vec3 pq = pow(num / den, vec3(m2));
    return mix(vec3(0.0), pq, step(vec3(1e-8), L));
}

// Inverse BT.2100 HLG OETF -> linear Rec.2020 (with 1000-nit OOTF gamma=1.2 when targeting PQ)
vec3 decodeHlgToLinear2020(vec3 hlgRgb, int targetIsPq) {
    vec3 scene = vec3(
        hlgInvOetfScalar(hlgRgb.r),
        hlgInvOetfScalar(hlgRgb.g),
        hlgInvOetfScalar(hlgRgb.b)
    );
    if (targetIsPq == 1) {
        float ys = max(dot(scene, LUMA_2020), 1e-6);
        scene *= pow(ys, 0.2);
    }
    return max(vec3(0.0), scene);
}

// Inverse ST.2084 PQ EOTF -> linear Rec.2020 scaled so 1.0 = 1,000 nits
vec3 decodePqToLinear2020(vec3 pqRgb) {
    vec3 V = clamp(pqRgb, 0.0, 1.0);
    vec3 Vm = pow(max(V, vec3(1e-10)), vec3(1.0 / m2));
    vec3 num = max(Vm - vec3(c1), vec3(0.0));
    vec3 den = max(vec3(c2) - vec3(c3) * Vm, vec3(1e-6));
    vec3 L = pow(num / den, vec3(1.0 / m1));
    return mix(vec3(0.0), L * 10.0, step(vec3(1e-6), V));
}

// Photographic Soft-Knee Highlight Shoulder in linear Rec.2020 space (800 -> 1000 nits)
// C1-continuous compression above 0.80 (800 nits) toward 1.00 (1000 nits) with gentle specular desaturation
vec3 applyHdrPhotographicHighlightRollOff(vec3 rec2020) {
    float y = dot(rec2020, LUMA_2020);
    float peak = max(y, max(rec2020.r, max(rec2020.g, rec2020.b)));
    if (peak <= 0.80) {
        return rec2020;
    }
    float knee = 0.80;
    float headroom = 0.20;
    float over = peak - knee;
    float rolledPeak = knee + (headroom * over) / (headroom + over);
    vec3 rolled = rec2020 * (rolledPeak / max(peak, 1e-5));
    float yRolled = dot(rolled, LUMA_2020);
    float desat = smoothstep(0.80, 1.35, peak) * 0.28;
    return clamp(mix(rolled, vec3(yRolled), desat), 0.0, 1.0);
}


// Hardware 33x33x33 GL_TEXTURE_3D Trilinear Cinema LUT in perceptual Rec.709 space.
// Preserves > 1.0 HDR specular headroom cleanly in HDR10+ / HLG10 so 1000-nit highlights never clip.
vec3 applyCinema3DLutLinear709(vec3 lin709, float intensity) {
    vec3 safeLin = max(lin709, vec3(0.0));
    float peak = max(safeLin.r, max(safeLin.g, safeLin.b));
    if (peak <= 1e-6) {
        return vec3(0.0);
    }
    float hdrScale = max(1.0, peak);
    vec3 baseLin = safeLin / hdrScale;
    vec3 percIn = pow(clamp(baseLin, 0.0, 1.0), vec3(1.0 / 2.2));
    vec3 lutCoord = percIn * (32.0 / 33.0) + (0.5 / 33.0);
    vec3 lutOutPerc = texture(uLut3D, lutCoord).rgb;
    vec3 gradedLin = pow(max(lutOutPerc, vec3(0.0)), vec3(2.2)) * hdrScale;
    return max(vec3(0.0), mix(safeLin, gradedLin, intensity));
}

// Arri-Style False Color Luminance Mapping
vec3 applyFalseColor(vec3 color, int inputMode) {
    vec3 lumaW = (inputMode > 0) ? LUMA_2020 : vec3(0.2126, 0.7152, 0.0722);
    float luma = dot(color, lumaW);
    float ire = luma * 100.0;
    if (ire >= 98.0) return vec3(1.0, 0.0, 0.0); // Red: 98%+ clipping
    if (ire >= 80.0) return vec3(1.0, 0.85, 0.0); // Yellow: 80-97% highlights
    if (ire >= 52.0 && ire <= 58.0) return vec3(1.0, 0.4, 0.75); // Pink: 52-58% skin reference
    if (ire >= 38.0 && ire <= 44.0) return vec3(0.0, 0.85, 0.2); // Green: 38-44% 18% gray card
    if (ire >= 4.0 && ire < 12.0) return vec3(0.0, 0.4, 0.95); // Blue: 4-12% shadows
    if (ire < 4.0) return vec3(0.5, 0.0, 0.8); // Purple: <4% crushed blacks
    return vec3(luma * 0.45); // Neutral reference gray
}

// Static 10-bit Triangular Interleaved Gradient Noise (IGN) anti-banding spatial dither
// Stationary spatial dither (zero temporal seed variation) eliminates 8-to-10-bit contour bands
// while preventing temporal noise grain that stresses the HEVC encoder.
float ign(vec2 p) {
    return fract(52.9829189 * fract(dot(p, vec2(0.06711056, 0.00583715))));
}

// Fast 2-tap diagonal jittered deband filter (smooths sky bands on demand with only 2 extra samples)
vec3 applyDebandFast(samplerExternalOES tex, vec2 uv, vec2 texelSize, vec3 center, vec2 fragCoord) {
    if (texelSize.x <= 0.0 || texelSize.y <= 0.0) {
        return center;
    }
    float rot = ign(fragCoord) * 6.2831853;
    vec2 dir = vec2(cos(rot), sin(rot));
    vec2 offset = dir * (6.0 * texelSize);

    vec3 s1 = texture(tex, uv + offset).rgb;
    vec3 s2 = texture(tex, uv - offset).rgb;

    vec3 diff1 = abs(center - s1);
    vec3 diff2 = abs(center - s2);
    float maxDiff1 = max(max(diff1.r, diff1.g), diff1.b);
    float maxDiff2 = max(max(diff2.r, diff2.g), diff2.b);

    vec3 accum = center;
    float totalWeight = 1.0;

    if (maxDiff1 < 0.015) {
        float w1 = 1.0 - (maxDiff1 / 0.015);
        accum += s1 * w1;
        totalWeight += w1;
    }
    if (maxDiff2 < 0.015) {
        float w2 = 1.0 - (maxDiff2 / 0.015);
        accum += s2 * w2;
        totalWeight += w2;
    }

    return accum / totalWeight;
}

// Static triangular spatial dither in code space, faded cleanly to zero at black (0.0)
vec3 applyTriangularIgnDither(vec3 color, vec2 fragCoord, float amp) {
    float peak = max(color.r, max(color.g, color.b));
    float blackFade = smoothstep(0.0, 0.004, peak);
    float n1 = ign(fragCoord);
    float n2 = ign(fragCoord + vec2(1.7, 3.1));
    float tri = (n1 + n2 - 1.0); // Triangular PDF centered at 0.0 in [-1.0, 1.0]
    float dither = tri * amp * blackFade;
    return max(vec3(0.0), color + vec3(dither));
}

const vec3 LUMA_709 = vec3(0.2126, 0.7152, 0.0722);

// Lightweight Single-Tap Cinema ISP pass (0 extra texture fetches, zero ping-pong FBOs):
// Preserves 100% optical sharpness & natural shadow colors (> 0.028, or > 0.055 under hardware log curve) while neutralizing pitch-black dark current.
vec3 applyCinemaIspPass(
    vec3 center,
    int iso,
    int maxIso,
    int inputMode,
    int hwFlatTonemap,
    out float yLocalOut
) {
    vec3 lumaW = (inputMode > 0) ? LUMA_2020 : LUMA_709;
    float yCenter = dot(center, lumaW);
    yLocalOut = yCenter;

    float fIso = float(iso);
    float isoNorm = fIso / max(float(maxIso), 800.0);
    float isoFactor = smoothstep(0.30, 0.75, isoNorm);
    float floorLow = (hwFlatTonemap == 1) ? 0.015 : 0.008;
    float floorHigh = (hwFlatTonemap == 1) ? 0.055 : 0.028;
    float subFloorNeutral = (1.0 - smoothstep(floorLow, floorHigh, yCenter)) * isoFactor;
    return mix(center, vec3(yCenter), subFloorNeutral);
}

// C1-continuous filmic highlight shoulder roll-off above 0.78 luminance (for SDR / Log modes)
vec3 applyFilmicHighlightRollOff(vec3 color) {
    float luma = dot(color, vec3(0.2126, 0.7152, 0.0722));
    if (luma > 0.78) {
        float knee = 0.78;
        float headroom = 0.22;
        float d = luma - knee;
        float rolledLuma = knee + (headroom * d) / (headroom + d * 0.20);
        float scale = rolledLuma / max(1e-5, luma);
        return clamp(color * scale, 0.0, 1.0);
    }
    return color;
}

// Inverse & Forward 32-point Hardware Log TonemapCurve (ln(1.0 + 3.8 * x^0.68) / ln(4.8))
vec3 invertHardwareLogTonemap(vec3 logRgb) {
    vec3 c = clamp(logRgb, 0.0, 1.0);
    vec3 linPow = max(vec3(0.0), (exp(c * 1.5686159) - 1.0) / 3.8);
    return pow(linPow, vec3(1.4705882));
}

float invertHardwareLogTonemapScalar(float logY) {
    float c = clamp(logY, 0.0, 1.0);
    float linPow = max(0.0, (exp(c * 1.5686159) - 1.0) / 3.8);
    return pow(linPow, 1.4705882);
}

vec3 encodeHardwareLogTonemap(vec3 linRgb) {
    vec3 c = clamp(linRgb, 0.0, 1.0);
    return log(1.0 + 3.8 * pow(c, vec3(0.68))) / 1.5686159;
}

// Filmic HDR S-Curve mapping ~4.0x wide-latitude linear Rec.2020 light cleanly into 1000-nit HDR:
// 1. Strengthened true 0.000 black toe anchor (smoothstep 0.0..0.08 + deeper floor subtraction) removing haze
// 2. Richer lower-midtone filmic power/S-curve (pow(x, 1.18) in 0.01..0.42 linear) & +8% filmic saturation
// 3. Preserves the 4.0 -> ~1.09 logarithmic highlight shoulder intact before PQ/HLG soft-knee
vec3 applyTonemapFilmicHdrSCurve(vec3 rec2020) {
    float y = dot(rec2020, LUMA_2020);
    if (y <= 1e-6) {
        return vec3(0.0);
    }
    float floorSub = 0.010 * smoothstep(0.003, 0.032, y);
    float ySub = max(0.0, y - floorSub);
    float toeMask = smoothstep(0.0, 0.08, ySub);
    float yToe = ySub * mix(0.18, 1.0, toeMask);
    float lowMidMask = smoothstep(0.01, 0.08, yToe) * (1.0 - smoothstep(0.42, 0.95, yToe));
    float yPow = pow(max(yToe, 1e-6), 1.18);
    float yClean = mix(yToe, yPow, lowMidMask);
    float yS = (yClean * (0.20 + 0.64 * yClean)) / (0.86 + 0.32 * yClean + 0.50 * yClean * yClean);
    vec3 scaled = max(vec3(0.0), rec2020 * (yS / y));
    float satMask = smoothstep(0.015, 0.06, yS) * (1.0 - smoothstep(0.55, 1.25, yS));
    return max(vec3(0.0), mix(vec3(yS), scaled, 1.0 + 0.08 * satMask));
}

float applyTonemapFilmicHdrSCurveScalar(float y) {
    if (y <= 1e-6) {
        return 0.0;
    }
    float floorSub = 0.010 * smoothstep(0.003, 0.032, y);
    float ySub = max(0.0, y - floorSub);
    float toeMask = smoothstep(0.0, 0.08, ySub);
    float yToe = ySub * mix(0.18, 1.0, toeMask);
    float lowMidMask = smoothstep(0.01, 0.08, yToe) * (1.0 - smoothstep(0.42, 0.95, yToe));
    float yPow = pow(max(yToe, 1e-6), 1.18);
    float yClean = mix(yToe, yPow, lowMidMask);
    return (yClean * (0.20 + 0.64 * yClean)) / (0.86 + 0.32 * yClean + 0.50 * yClean * yClean);
}

vec3 decodeInputToLinearBt2020(vec3 color, int inputMode, int targetIsPq, int iso, int maxIso, float expTrim, int hwFlatTonemap) {
    if (inputMode == 1) {
        // Native 10-bit Camera2 BT.2020 HLG10 input (no pow(2.2), no REC709_TO_REC2020, no +1 EV SDR hack)
        return decodeHlgToLinear2020(color, targetIsPq) * expTrim;
    } else if (inputMode == 2) {
        // Native 10-bit Camera2 BT.2020 PQ input (no pow(2.2), no REC709_TO_REC2020, no +1 EV SDR hack)
        return decodePqToLinear2020(color) * expTrim;
    } else if (hwFlatTonemap == 1) {
        // 32-point Hardware Log TonemapCurve active: invert log curve -> ~4.0x wide-latitude linear Rec.2020 -> Filmic HDR S-Curve
        vec3 linearRgb = invertHardwareLogTonemap(color);
        float isoNormLin = float(iso) / max(float(maxIso), 800.0);
        float isoFactorLin = smoothstep(0.30, 0.75, isoNormLin);
        linearRgb = max(vec3(0.0), linearRgb - vec3(0.00012 * isoFactorLin));
        linearRgb *= expTrim * 4.0;
        vec3 rec2020 = max(vec3(0.0), REC709_TO_REC2020 * linearRgb);
        return applyTonemapFilmicHdrSCurve(rec2020);
    } else {
        // Standard 8-bit Rec.709 input: linearize -> high-ISO black pedestal settle -> +1.0 EV recovery -> Rec.2020
        vec3 linearRgb = pow(max(vec3(0.0), color), vec3(2.2));
        float isoNormLin = float(iso) / max(float(maxIso), 800.0);
        float isoFactorLin = smoothstep(0.30, 0.75, isoNormLin);
        linearRgb = max(vec3(0.0), linearRgb - vec3(0.00016 * isoFactorLin));

        linearRgb *= expTrim * 2.0;
        float luma = max(dot(linearRgb, vec3(0.2126, 0.7152, 0.0722)), 1e-5);
        float compressedLuma = (luma / (1.0 + luma * 0.35)) * 1.35;
        linearRgb *= (compressedLuma / luma);
        return max(vec3(0.0), REC709_TO_REC2020 * linearRgb);
    }
}

// Converts scalar local luma into linear Rec.2020 luminance (0 extra fetches)
float decodeScalarLumaToLinearBt2020(float yIn, int inputMode, int targetIsPq, float expTrim, int hwFlatTonemap) {
    if (inputMode == 1) {
        float scene = hlgInvOetfScalar(yIn);
        if (targetIsPq == 1) {
            scene *= pow(max(scene, 1e-6), 0.2);
        }
        return max(0.0, scene) * expTrim;
    } else if (inputMode == 2) {
        float V = clamp(yIn, 0.0, 1.0);
        float Vm = pow(max(V, 1e-10), 1.0 / m2);
        float num = max(Vm - c1, 0.0);
        float den = max(c2 - c3 * Vm, 1e-6);
        float L = pow(num / den, 1.0 / m1);
        return mix(0.0, L * 10.0, step(1e-6, V)) * expTrim;
    } else if (hwFlatTonemap == 1) {
        float yLin = invertHardwareLogTonemapScalar(yIn) * expTrim * 4.0;
        return applyTonemapFilmicHdrSCurveScalar(yLin);
    } else {
        float yLin = pow(max(0.0, yIn), 2.2) * expTrim * 2.0;
        float safeY = max(yLin, 1e-5);
        return (safeY / (1.0 + safeY * 0.35)) * 1.35;
    }
}

// Filmic HDR Micro-Contrast S-Curve & Adaptive Latitude in linear Rec.2020 space (0 extra texture fetches):
// 1. Anchors deep shadows (0.004 -> 0.075) for rich inky blacks with zero milky haze (0.000 untouched)
// 2. Luminous midtone lift (+10% across 0.12 -> 0.50) for 3D HDR depth
// 3. Smooth highlight shoulder (> 0.65) + backlit latitude compression (yLocal > 0.50) before 800->1000 nit knee
vec3 applyAdaptiveShadowHighlightLatitude(vec3 rec2020, float yLocal) {
    float yLin = dot(rec2020, LUMA_2020);
    if (yLin <= 1e-6) {
        return rec2020;
    }

    float yOut = yLin;

    if (yLin <= 0.65) {
        // Deep shadow anchor (0.004 -> 0.075): suppresses milky shadow haze while keeping 0.000 untouched
        float shadowAnchor = smoothstep(0.004, 0.022, yLin) * (1.0 - smoothstep(0.032, 0.075, yLin));
        // Luminous midtone lift (0.12 -> 0.50, +10% peak)
        float midLift = smoothstep(0.075, 0.20, yLin) * (1.0 - smoothstep(0.42, 0.65, yLin));
        yOut = yLin * (1.0 - 0.10 * shadowAnchor + 0.10 * midLift);
    } else {
        // C1-continuous smooth highlight roll-off above 0.65
        float overHi = yLin - 0.65;
        yOut = 0.65 + overHi / (1.0 + overHi * 0.35);
    }

    // Gentle backlit highlight compression for bright backgrounds (yLocal > 0.50)
    if (yLocal > 0.50 && yOut > 0.50) {
        float backlitMask = smoothstep(0.50, 0.80, yLocal);
        float over = yOut - 0.50;
        float compressedY = 0.50 + over / (1.0 + over * 0.35);
        yOut = mix(yOut, compressedY, backlitMask);
    }

    return max(vec3(0.0), rec2020 * (yOut / yLin));
}

// Zero-texture-fetch Hardware Derivative Micro-Clarity (dFdx / dFdy) in linear Rec.2020 space:
// Computes perceptual sqrt(yLin) derivatives unconditionally across 2x2 pixel quads,
// soft-clamps against halos, and gates below the shadow noise floor & smooth gradient ramps.
vec3 applyDerivativeMicroClarity(vec3 rec2020, vec2 fragCoord, int iso, int maxIso) {
    float yLin = dot(rec2020, LUMA_2020);
    float yPerc = sqrt(max(yLin, 0.0));
    float dx = dFdx(yPerc);
    float dy = dFdy(yPerc);
    if (yLin <= 0.018) {
        return rec2020;
    }

    float grad = length(vec2(dx, dy));
    // Gate out smooth sky/wall ramps (grad < 0.008) and extreme high-contrast silhouettes (grad > 0.42)
    float edgeGate = smoothstep(0.008, 0.035, grad) * (1.0 - smoothstep(0.18, 0.42, grad));
    float lumaGate = smoothstep(0.018, 0.065, yLin);
    float isoNorm = float(iso) / max(float(maxIso), 800.0);
    float isoClarityScale = 1.0 - 0.55 * smoothstep(0.25, 0.85, isoNorm);

    float qx = (mod(floor(fragCoord.x), 2.0) < 0.5) ? -1.0 : 1.0;
    float qy = (mod(floor(fragCoord.y), 2.0) < 0.5) ? -1.0 : 1.0;
    float rawDetail = 0.16 * (qx * dx + qy * dy);
    // Soft-clamp against overshoot halos
    float clampedDetail = rawDetail / (1.0 + abs(rawDetail) * 20.0);
    float ySharpPerc = max(0.0, yPerc + clampedDetail * edgeGate * lumaGate * isoClarityScale);
    float ySharpLin = ySharpPerc * ySharpPerc;
    return max(vec3(0.0), rec2020 * (ySharpLin / max(yLin, 1e-6)));
}

// Cinema Color Science in linear Rec.2020 space (prior to PQ / HLG / PIXEL-LOG OETF encoding):
// 1. Hue-Selective Skin-Tone Protection (natural flesh vector via atan(b - g, r - g))
// 2. Selective Color Vibrance (+12% on low/mid-sat skies/foliage/warm tones, skin & extreme sat untouched)
// 3. Deep-Color Gamut Soft-Compression on extreme Rec.2020 primaries (neon, tail-lights, blue LEDs)
vec3 applyCinemaColorScience(vec3 rec2020) {
    float y = dot(rec2020, LUMA_2020);
    if (y <= 0.015) {
        return rec2020;
    }

    vec3 outRgb = rec2020;
    float skinWeight = 0.0;

    // 1. Hue-Selective Skin-Tone Protection
    float dx = outRgb.r - outRgb.g;
    float dy = outRgb.b - outRgb.g;
    float chromaSpan = abs(dx) + abs(dy);
    if (chromaSpan > 1e-4 && outRgb.r > outRgb.g) {
        float maxC = max(outRgb.r, max(outRgb.g, outRgb.b));
        float minC = min(outRgb.r, min(outRgb.g, outRgb.b));
        float relSat = (maxC - minC) / max(y, 1e-4);

        float hue = atan(dy, dx);
        float targetSkinHue = -0.62; // Natural human flesh vector in linear Rec.2020 (~-35.5 deg)
        float hueDist = abs(hue - targetSkinHue);
        float hueMask = 1.0 - smoothstep(0.18, 0.58, hueDist);
        float lumaMask = smoothstep(0.015, 0.055, y) * (1.0 - smoothstep(0.75, 1.15, y));
        float satMask = smoothstep(0.08, 0.25, relSat) * (1.0 - smoothstep(1.25, 1.85, relSat));
        skinWeight = hueMask * lumaMask * satMask;

        if (skinWeight > 1e-4) {
            float rad = length(vec2(dx, dy));
            float stabilizedHue = mix(hue, targetSkinHue, skinWeight * 0.22);
            vec3 shifted = vec3(
                outRgb.g + rad * cos(stabilizedHue),
                outRgb.g,
                outRgb.g + rad * sin(stabilizedHue)
            );
            float yShifted = dot(shifted, LUMA_2020);
            shifted = max(vec3(0.0), shifted + vec3(y - yShifted));

            // Creamy chroma saturation stabilization under harsh LED/fluorescent shifts
            float satRoll = 1.0 - skinWeight * 0.14 * smoothstep(0.45, 1.20, relSat);
            outRgb = max(vec3(0.0), mix(vec3(y), shifted, satRoll));
        }
    }

    // 2. Selective Color Vibrance (+12% on low/mid-saturation blues, greens, warm tones; skin & high-sat untouched)
    float maxV = max(outRgb.r, max(outRgb.g, outRgb.b));
    float minV = min(outRgb.r, min(outRgb.g, outRgb.b));
    if (maxV > 1e-4) {
        float satV = (maxV - minV) / maxV;
        float vibranceMask = smoothstep(0.05, 0.20, satV) * (1.0 - smoothstep(0.45, 0.78, satV));
        float yClean = smoothstep(0.025, 0.08, y);
        float vibranceBoost = 1.0 + 0.12 * vibranceMask * (1.0 - skinWeight) * yClean;
        float yCurrV = dot(outRgb, LUMA_2020);
        outRgb = max(vec3(0.0), mix(vec3(yCurrV), outRgb, vibranceBoost));
    }

    // 3. Deep-Color Gamut Soft-Compression (smooth Rec.2020 gamut knee on extreme primaries)
    float maxP = max(outRgb.r, max(outRgb.g, outRgb.b));
    float minP = min(outRgb.r, min(outRgb.g, outRgb.b));
    if (maxP > 1e-4) {
        float purity = (maxP - minP) / maxP;
        if (purity > 0.78) {
            float pOver = purity - 0.78;
            float pKnee = 0.22;
            float pCompressed = 0.78 + (pKnee * pOver) / (pKnee + pOver * 1.15);
            float chromaScale = pCompressed / purity;
            float yCurr = dot(outRgb, LUMA_2020);
            outRgb = max(vec3(0.0), mix(vec3(yCurr), outRgb, chromaScale));
        }
    }

    return outRgb;
}

void main() {
    vec4 src = texture(sTexture, vTextureCoord);
    vec3 color = src.rgb;

    if (uDeband == 1) {
        color = applyDebandFast(sTexture, vTextureCoord, uTexelSize, color, gl_FragCoord.xy);
    }

    float yLocalInput = 0.0;
    int hasLocalLuma = 0;
    if (uCinemaIsp == 1 && uIso > 200) {
        color = applyCinemaIspPass(
            color,
            uIso,
            uMaxIso,
            uInputRangeMode,
            uHardwareFlatTonemap,
            yLocalInput
        );
        hasLocalLuma = 1;
    }

    if (uFalseColor == 1) {
        fragColor = vec4(applyFalseColor(color, uInputRangeMode), 1.0);
        return;
    }

    if (uCinemaIsp == 1 && uInputRangeMode == 0 && uHardwareFlatTonemap == 0 && (uColorMode == 0 || uColorMode == 1)) {
        float lumaCheck = dot(color, vec3(0.2126, 0.7152, 0.0722));
        if (lumaCheck > 0.78) {
            color = applyFilmicHighlightRollOff(color);
        }
    }

    float totalExpTrim = uExposureTrim * uExposureSmoothGain;

    if (uColorMode == 2) {
        // HLG / BT.2020 Mode: decode -> Filmic HDR Latitude -> Derivative Micro-Clarity -> Cinema Color Science -> 3D LUT (HDR-safe) -> Soft-Knee -> HLG OETF -> 10-bit dither
        vec3 rec2020 = decodeInputToLinearBt2020(color, uInputRangeMode, 0, uIso, uMaxIso, totalExpTrim, uHardwareFlatTonemap);
        if (uCinemaIsp == 1) {
            float yLocal = (hasLocalLuma == 1)
                ? decodeScalarLumaToLinearBt2020(yLocalInput, uInputRangeMode, 0, totalExpTrim, uHardwareFlatTonemap)
                : dot(rec2020, LUMA_2020);
            rec2020 = applyAdaptiveShadowHighlightLatitude(rec2020, yLocal);
            rec2020 = applyDerivativeMicroClarity(rec2020, gl_FragCoord.xy, uIso, uMaxIso);
            rec2020 = applyCinemaColorScience(rec2020);
        }
        if (uLutPreset > 0 && uLutIntensity > 0.001) {
            vec3 lin709 = max(vec3(0.0), REC2020_TO_REC709 * rec2020);
            lin709 = applyCinema3DLutLinear709(lin709, uLutIntensity);
            rec2020 = max(vec3(0.0), REC709_TO_REC2020 * lin709);
        }
        rec2020 = applyHdrPhotographicHighlightRollOff(rec2020);
        vec3 hlgRgb = clamp(encodeHlg(rec2020), 0.0, 1.0);
        hlgRgb = clamp(applyTriangularIgnDither(hlgRgb, gl_FragCoord.xy, 0.5 / 1023.0), 0.0, 1.0);
        fragColor = vec4(hlgRgb, 1.0);
    } else if (uColorMode == 3) {
        // HDR10+ (SMPTE ST.2084 PQ): decode -> Filmic HDR Latitude -> Derivative Micro-Clarity -> Cinema Color Science -> 3D LUT (HDR-safe) -> 800->1000 nit Soft-Knee -> PQ OETF -> 10-bit dither
        vec3 rec2020 = decodeInputToLinearBt2020(color, uInputRangeMode, 1, uIso, uMaxIso, totalExpTrim, uHardwareFlatTonemap);
        if (uCinemaIsp == 1) {
            float yLocal = (hasLocalLuma == 1)
                ? decodeScalarLumaToLinearBt2020(yLocalInput, uInputRangeMode, 1, totalExpTrim, uHardwareFlatTonemap)
                : dot(rec2020, LUMA_2020);
            rec2020 = applyAdaptiveShadowHighlightLatitude(rec2020, yLocal);
            rec2020 = applyDerivativeMicroClarity(rec2020, gl_FragCoord.xy, uIso, uMaxIso);
            rec2020 = applyCinemaColorScience(rec2020);
        }
        if (uLutPreset > 0 && uLutIntensity > 0.001) {
            vec3 lin709 = max(vec3(0.0), REC2020_TO_REC709 * rec2020);
            lin709 = applyCinema3DLutLinear709(lin709, uLutIntensity);
            rec2020 = max(vec3(0.0), REC709_TO_REC2020 * lin709);
        }
        rec2020 = applyHdrPhotographicHighlightRollOff(rec2020);
        vec3 pqRgb = clamp(encodePq(rec2020), 0.0, 1.0);
        pqRgb = clamp(applyTriangularIgnDither(pqRgb, gl_FragCoord.xy, 0.5 / 1023.0), 0.0, 1.0);
        fragColor = vec4(pqRgb, 1.0);
    } else if (uColorMode == 1) {
        // PIXEL-LOG (uColorMode == 1)
        if (uInputRangeMode == 0 && uHardwareFlatTonemap == 1) {
            vec3 lin709 = invertHardwareLogTonemap(color) * totalExpTrim;
            if (uCinemaIsp == 1) {
                vec3 lin2020 = max(vec3(0.0), REC709_TO_REC2020 * lin709);
                lin2020 = applyDerivativeMicroClarity(lin2020, gl_FragCoord.xy, uIso, uMaxIso);
                lin2020 = applyCinemaColorScience(lin2020);
                lin709 = max(vec3(0.0), REC2020_TO_REC709 * lin2020);
            }
            if (uLutPreset > 0 && uLutIntensity > 0.001) {
                lin709 = applyCinema3DLutLinear709(lin709, uLutIntensity);
                float peakL = max(lin709.r, max(lin709.g, lin709.b));
                if (peakL > 0.85) {
                    float over = peakL - 0.85;
                    float rolled = 0.85 + (0.15 * over) / (0.15 + over * 0.65);
                    lin709 *= (rolled / peakL);
                }
                vec3 mon = pow(clamp(lin709, 0.0, 1.0), vec3(1.0 / 2.2));
                vec3 dithered = clamp(applyTriangularIgnDither(mon, gl_FragCoord.xy, 0.25 / 255.0), 0.0, 1.0);
                fragColor = vec4(dithered, 1.0);
            } else {
                vec3 flatLog = clamp(encodeHardwareLogTonemap(lin709), 0.0, 1.0);
                vec3 dithered = clamp(applyTriangularIgnDither(flatLog, gl_FragCoord.xy, 0.25 / 255.0), 0.0, 1.0);
                fragColor = vec4(dithered, 1.0);
            }
        } else {
            vec3 logIn = color;
            vec3 cachedLin709 = vec3(0.0);
            int hasCachedLin709 = 0;
            if (uInputRangeMode > 0) {
                vec3 lin2020 = decodeInputToLinearBt2020(color, uInputRangeMode, 0, uIso, uMaxIso, uExposureSmoothGain, 0);
                if (uCinemaIsp == 1) {
                    float yLocal = (hasLocalLuma == 1)
                        ? decodeScalarLumaToLinearBt2020(yLocalInput, uInputRangeMode, 0, uExposureSmoothGain, 0)
                        : dot(lin2020, LUMA_2020);
                    lin2020 = applyAdaptiveShadowHighlightLatitude(lin2020, yLocal);
                    lin2020 = applyDerivativeMicroClarity(lin2020, gl_FragCoord.xy, uIso, uMaxIso);
                    lin2020 = applyCinemaColorScience(lin2020);
                }
                cachedLin709 = max(vec3(0.0), REC2020_TO_REC709 * lin2020);
                hasCachedLin709 = 1;
                logIn = pow(clamp(cachedLin709, 0.0, 1.0), vec3(1.0 / 2.2));
            } else if (uCinemaIsp == 1) {
                vec3 lin709 = pow(max(vec3(0.0), color), vec3(2.2));
                vec3 lin2020 = max(vec3(0.0), REC709_TO_REC2020 * lin709);
                lin2020 = applyDerivativeMicroClarity(lin2020, gl_FragCoord.xy, uIso, uMaxIso);
                lin2020 = applyCinemaColorScience(lin2020);
                cachedLin709 = max(vec3(0.0), REC2020_TO_REC709 * lin2020);
                hasCachedLin709 = 1;
                logIn = pow(clamp(cachedLin709, 0.0, 1.0), vec3(1.0 / 2.2));
            }
            if (uLutPreset > 0 && uLutIntensity > 0.001) {
                vec3 lin709 = (hasCachedLin709 == 1)
                    ? cachedLin709 * ((uInputRangeMode > 0) ? uExposureTrim : totalExpTrim)
                    : pow(max(vec3(0.0), logIn), vec3(2.2)) * totalExpTrim;
                lin709 = applyCinema3DLutLinear709(lin709, uLutIntensity);
                float peakL = max(lin709.r, max(lin709.g, lin709.b));
                if (peakL > 0.85) {
                    float over = peakL - 0.85;
                    float rolled = 0.85 + (0.15 * over) / (0.15 + over * 0.65);
                    lin709 *= (rolled / peakL);
                }
                vec3 mon = pow(clamp(lin709, 0.0, 1.0), vec3(1.0 / 2.2));
                vec3 dithered = clamp(applyTriangularIgnDither(mon, gl_FragCoord.xy, 0.25 / 255.0), 0.0, 1.0);
                fragColor = vec4(dithered, 1.0);
            } else {
                vec3 linearRgb = logIn * totalExpTrim * 2.0;
                float luma = max(dot(linearRgb, vec3(0.2126, 0.7152, 0.0722)), 1e-5);
                float compressedLuma = (luma / (1.0 + luma * 0.35)) * 1.35;
                linearRgb *= (compressedLuma / luma);
                vec3 dithered = clamp(applyTriangularIgnDither(linearRgb, gl_FragCoord.xy, 0.25 / 255.0), 0.0, 1.0);
                fragColor = vec4(dithered, 1.0);
            }
        }
    } else {
        // REC.709 (uColorMode == 0)
        vec3 trimmed = color * uExposureTrim;
        if (uInputRangeMode > 0 || uHardwareFlatTonemap == 1) {
            vec3 lin2020 = decodeInputToLinearBt2020(color, uInputRangeMode, 0, uIso, uMaxIso, totalExpTrim, uHardwareFlatTonemap);
            if (uCinemaIsp == 1) {
                lin2020 = applyDerivativeMicroClarity(lin2020, gl_FragCoord.xy, uIso, uMaxIso);
                lin2020 = applyCinemaColorScience(lin2020);
            }
            vec3 lin709 = max(vec3(0.0), REC2020_TO_REC709 * lin2020);
            float l709 = max(dot(lin709, vec3(0.2126, 0.7152, 0.0722)), 1e-5);
            float shoulder = (uHardwareFlatTonemap == 1) ? 0.35 : 1.0;
            vec3 tm709 = lin709 * ((l709 / (1.0 + l709 * shoulder)) / l709);
            if (uLutPreset > 0 && uLutIntensity > 0.001) {
                tm709 = applyCinema3DLutLinear709(tm709, uLutIntensity);
            }
            trimmed = pow(clamp(tm709, 0.0, 1.0), vec3(1.0 / 2.2));
        } else if (uCinemaIsp == 1) {
            vec3 lin709 = pow(max(vec3(0.0), trimmed), vec3(2.2)) * uExposureSmoothGain;
            vec3 lin2020 = max(vec3(0.0), REC709_TO_REC2020 * lin709);
            lin2020 = applyDerivativeMicroClarity(lin2020, gl_FragCoord.xy, uIso, uMaxIso);
            lin2020 = applyCinemaColorScience(lin2020);
            lin709 = max(vec3(0.0), REC2020_TO_REC709 * lin2020);
            if (uLutPreset > 0 && uLutIntensity > 0.001) {
                lin709 = applyCinema3DLutLinear709(lin709, uLutIntensity);
            }
            trimmed = pow(clamp(lin709, 0.0, 1.0), vec3(1.0 / 2.2));
        } else if ((uLutPreset > 0 && uLutIntensity > 0.001) || abs(uExposureSmoothGain - 1.0) > 0.001) {
            vec3 lin709 = pow(max(vec3(0.0), trimmed), vec3(2.2)) * uExposureSmoothGain;
            if (uLutPreset > 0 && uLutIntensity > 0.001) {
                lin709 = applyCinema3DLutLinear709(lin709, uLutIntensity);
            }
            trimmed = pow(clamp(lin709, 0.0, 1.0), vec3(1.0 / 2.2));
        }
        vec3 dithered = clamp(applyTriangularIgnDither(trimmed, gl_FragCoord.xy, 0.25 / 255.0), 0.0, 1.0);
        fragColor = vec4(dithered, 1.0);
    }
}
"""
    }

    // GL Threading & ADPF PerformanceHintManager
    private var glThread: HandlerThread? = null
    private var glHandler: Handler? = null
    private var performanceHintSession: PerformanceHintManager.Session? = null
    @Volatile
    private var adpfTargetWorkDurationNs: Long = 16_666_666L

    // EGL State
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var eglConfig8Bit: EGLConfig? = null
    private var eglConfig10Bit: EGLConfig? = null
    private var supportsColorspace: Boolean = false
    private var supportsHlgColorspace: Boolean = false
    private var supportsPqColorspace: Boolean = false
    private var activeColorProfile: ColorProfile = ColorProfile.REC709
    private var isCurrentPreviewHdr: Boolean = false
    private var lastPreviewProfile: ColorProfile = ColorProfile.REC709
    private var currentEglColorspace: Int = -1
    private var dummyPbufferSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    // Window Surfaces
    private var previewEglSurface: EGLSurface? = null
    private var encoderEglSurface: EGLSurface? = null
    private var currentSurface: Surface? = null

    // Camera2 OES Input SurfaceTexture & Surface
    private var oesTextureId: Int = 0
    var surfaceTexture: SurfaceTexture? = null
        private set
    var inputSurface: Surface? = null
        private set

    // Shaders & Geometry Buffers
    private var isGles3: Boolean = false
    private var programId: Int = 0
    private var aPositionLoc: Int = -1
    private var aTextureCoordLoc: Int = -1
    private var uSTMatrixLoc: Int = -1
    private var uAspectMatrixLoc: Int = -1
    private var sTextureLoc: Int = -1
    private var uLut3DLoc: Int = -1
    private var uTexelSizeLoc: Int = -1
    private var uColorModeLoc: Int = -1
    private var uInputRangeModeLoc: Int = -1
    private var uFalseColorLoc: Int = -1
    private var uLutPresetLoc: Int = -1
    private var uLutIntensityLoc: Int = -1
    private var uDebandLoc: Int = -1
    private var uCinemaIspLoc: Int = -1
    private var uIsoLoc: Int = -1
    private var uMaxIsoLoc: Int = -1
    private var uFrameSeedLoc: Int = -1
    private var uExposureTrimLoc: Int = -1
    private var uExposureSmoothGainLoc: Int = -1
    private var uHardwareFlatTonemapLoc: Int = -1
    private var frameNoiseCounter: Int = 0
    private var currentFrameSeed: Float = 0.0f

    // 33x33x33 Hardware GL_TEXTURE_3D LUT State
    private var lut3DTextureId: Int = 0
    private var uploadedLutPreset: CinemaLutPreset = CinemaLutPreset.OFF
    private var uploadedCustomCubeVersion: Int = 0
    private val lutUploadBuffer: IntBuffer = ByteBuffer.allocateDirect(
        CinemaLutEngine.LUT_SIZE * CinemaLutEngine.LUT_SIZE * CinemaLutEngine.LUT_SIZE * 4
    ).order(ByteOrder.nativeOrder()).asIntBuffer()

    // Single-Pass 10-bit GL_RGB10_A2 FBO & Pass-Through Blit Shader
    private var blitProgramId: Int = 0
    private var blitAPositionLoc: Int = -1
    private var blitATextureCoordLoc: Int = -1
    private var blitUTexMatrixLoc: Int = -1
    private var blitSFboTextureLoc: Int = -1
    private var fboId: Int = 0
    private var fboTexId: Int = 0
    private var fboWidth: Int = 0
    private var fboHeight: Int = 0

    private val texMatrix = FloatArray(16)
    private val vertexBuffer: FloatBuffer
    private val texCoordBuffer: FloatBuffer

    // Stream and Surface Dimensions (always landscape width >= height)
    @Volatile
    var streamWidth: Int = 3840
        private set

    @Volatile
    var streamHeight: Int = 2160
        private set

    private var previewWidth = 1920
    private var previewHeight = 1080

    private var encoderWidth = 3840
    private var encoderHeight = 2160

    private var hasLoggedFirstFrame = false

    // Zero-allocation reusable query & invalidate buffers
    private val queryWidth = IntArray(1)
    private val queryHeight = IntArray(1)
    private val invalidateFboAttachments = intArrayOf(GLES30.GL_COLOR_ATTACHMENT0)
    private val invalidateDefaultAttachments = intArrayOf(GLES30.GL_DEPTH, GLES30.GL_STENCIL)

    // Quantized MP4 presentation timestamps & frame pacing for video encoder
    @Volatile
    var targetFps: Int = 60
        private set
    @Volatile private var recordingStartNs: Long = -1L
    @Volatile private var recordedFrameIndex: Long = 0L
    @Volatile private var lastInputFrameTimeNs: Long = -1L
    var onFirstEncoderFrame: ((Long) -> Unit)? = null

    @Volatile
    var isReady: Boolean = false
        private set

    @Volatile
    var currentColorMode: Int = 0
        private set

    @Volatile
    private var configuredInputRangeMode: Int = 0 // 0 = STANDARD Rec.709, 1 = BT.2020 HLG10, 2 = BT.2020 PQ
    @Volatile
    private var effectiveInputRangeMode: Int = 0
    private var lastLoggedDataSpace: Int = -1
    private var lastLoggedEffectiveInputMode: Int = -1

    fun setInputDynamicRangeProfile(profile: Long) {
        val mode = when (profile) {
            DynamicRangeProfiles.HLG10 -> 1
            DynamicRangeProfiles.HDR10, DynamicRangeProfiles.HDR10_PLUS -> 2
            else -> 0
        }
        if (configuredInputRangeMode != mode) {
            configuredInputRangeMode = mode
            effectiveInputRangeMode = mode
            hasLoggedFirstFrame = false
        }
    }

    @Volatile
    var displayRotation: Int = Surface.ROTATION_90
        private set

    @Volatile
    var isFrontCamera: Boolean = false
        private set

    @Volatile
    var sensorOrientation: Int = 90
        private set

    @Volatile
    var isFalseColorEnabled: Boolean = false
        private set

    @Volatile
    var currentLutPresetEnum: CinemaLutPreset = CinemaLutPreset.OFF
        private set

    @Volatile
    var currentLutPreset: Int = 0 // 0 = OFF, 1..7 = CinemaLutPreset.shaderId
        private set

    @Volatile
    var isLutPreviewVisible: Boolean = false
        private set

    @Volatile
    var lutIntensity: Float = 1.0f
        private set

    @Volatile
    var isLutBakeEnabled: Boolean = false
        private set

    @Volatile
    private var customCubeLutPacked: IntArray? = null

    @Volatile
    private var customCubeVersion: Int = 0

    @Volatile
    var anamorphicScale: Float = 1.0f
        private set

    fun setDisplayRotation(rotation: Int) {
        displayRotation = rotation
    }

    fun setFrontCamera(isFront: Boolean) {
        isFrontCamera = isFront
        hasLoggedFirstFrame = false
    }

    fun setCameraOrientation(isFront: Boolean, sensorOrientation: Int) {
        this.isFrontCamera = isFront
        this.sensorOrientation = sensorOrientation
        this.hasLoggedFirstFrame = false
    }

    fun resetTemporalHistory() {
        // No-op in single-tap zero-FBO mode
    }

    fun setFalseColor(enabled: Boolean) {
        isFalseColorEnabled = enabled
    }

    fun setCinemaLut(preset: CinemaLutPreset, showPreview: Boolean = preset != CinemaLutPreset.OFF) {
        if (preset != CinemaLutPreset.OFF) {
            customCubeLutPacked = null
        }
        currentLutPresetEnum = preset
        currentLutPreset = preset.shaderId
        isLutPreviewVisible = showPreview
    }

    fun setLutPreset(preset: Int) {
        val resolved = CinemaLutPreset.entries.firstOrNull { it.shaderId == preset } ?: CinemaLutPreset.OFF
        setCinemaLut(resolved, showPreview = resolved != CinemaLutPreset.OFF)
    }

    fun setLutPreviewEnabled(enabled: Boolean) {
        isLutPreviewVisible = enabled
    }

    fun setLutIntensity(intensity: Float) {
        lutIntensity = intensity.coerceIn(0.0f, 1.0f)
    }

    fun setCustomCubeLut(cube: CubeLut?) {
        if (cube == null) {
            customCubeLutPacked = null
            return
        }
        customCubeLutPacked = CinemaLutEngine.buildPackedLutFromCube(cube)
        customCubeVersion++
        currentLutPresetEnum = CinemaLutPreset.MODERN_CINE
        currentLutPreset = 8
        isLutPreviewVisible = true
    }

    fun setLutBakeEnabled(enabled: Boolean) {
        isLutBakeEnabled = enabled
    }

    fun setAnamorphicScale(scale: Float) {
        anamorphicScale = scale
    }

    @Volatile
    var isDebandEnabled: Boolean = false
        private set

    fun setDeband(enabled: Boolean) {
        isDebandEnabled = enabled
    }

    @Volatile
    var isCinemaIspEnabled: Boolean = true
        private set

    fun setCinemaIspEnabled(enabled: Boolean) {
        isCinemaIspEnabled = enabled
    }

    @Volatile
    var isHardwareFlatTonemapEnabled: Boolean = false
        private set

    fun setHardwareFlatTonemap(enabled: Boolean) {
        isHardwareFlatTonemapEnabled = enabled
    }

    val timestampIsoMap = TimestampIsoMap()
    val timestampExposureGainMap = TimestampFloatMap()

    @Volatile
    var currentExposureSmoothGain: Float = 1.0f

    private var exposureSmoothGain: Float = 1.0f

    fun setExposureSmoothGain(gain: Float) {
        val clamped = gain.coerceIn(0.65f, 1.55f)
        currentExposureSmoothGain = clamped
        exposureSmoothGain = clamped
    }

    @Volatile
    var isAutoIsoEnabled: Boolean = false

    @Volatile
    var minSensorIso: Float = 50f

    @Volatile
    var maxSensorIso: Float = 3200f

    @Volatile
    var desiredContinuousIso: Float = 100f
        private set

    @Volatile
    private var isAutoIsoGliding: Boolean = false
    @Volatile
    private var autoIsoGlideStartNs: Long = 0L
    @Volatile
    private var autoIsoStartIso: Float = 100f
    @Volatile
    private var autoIsoTargetIso: Float = 100f
    private val AUTO_ISO_GLIDE_DURATION_NS: Long = 1_500_000_000L // 1.5 seconds

    @Volatile
    var currentSensorIso: Int = 100

    private var lastKnownHardwareIso: Int = 100

    @Volatile
    private var sensorMaxIso: Int = 3200

    fun setSensorMaxIso(maxIso: Int) {
        sensorMaxIso = maxOf(800, maxIso)
    }

    @Volatile
    var exposureTrim: Float = 1.0f
        private set

    fun setExposureTrim(trim: Float) {
        exposureTrim = trim.coerceIn(0.70f, 1.45f)
    }

    fun setManualIso(iso: Float) {
        isAutoIsoGliding = false
        desiredContinuousIso = iso
        val roundedIso = Math.round(iso)
        currentSensorIso = roundedIso
        lastKnownHardwareIso = roundedIso
        exposureTrim = 1.0f
    }

    fun startAutoIsoGlide(targetIso: Float, minIso: Float, maxIso: Float) {
        minSensorIso = minIso
        maxSensorIso = maxIso
        val clampedTarget = targetIso.coerceIn(minIso, maxIso)
        if (Math.abs(clampedTarget - desiredContinuousIso) >= 2.0f) {
            autoIsoStartIso = desiredContinuousIso
            autoIsoTargetIso = clampedTarget
            autoIsoGlideStartNs = System.nanoTime()
            isAutoIsoGliding = true
        }
    }

    // Real-time downsampled histogram & luma telemetry extraction (10 fps, 16x16 thumbnail ~0.02ms)
    // Paused automatically while recording to prevent GPU glReadPixels pipeline stalls
    @Volatile
    var isRecordingActive: Boolean = false
        private set

    fun setRecordingActive(active: Boolean) {
        isRecordingActive = active
    }

    private var lastHistogramSampleTimeMs: Long = 0L
    private val histogramPixelBuffer = ByteBuffer.allocateDirect(16 * 16 * 4).order(ByteOrder.nativeOrder())
    var onHistogramExtracted: ((HistogramData) -> Unit)? = null

    private val previewMatrix = FloatArray(16)
    private val encoderMatrix = FloatArray(16)
    private val previewAspectMatrix = FloatArray(16)
    private val encoderAspectMatrix = FloatArray(16)
    private val fboAspectMatrix = FloatArray(16)
    private val blitRotMatrix = FloatArray(16)
    private val blitFinalMatrix = FloatArray(16)
    private val identityMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }

    private fun resolveEffectivePreviewRotation(outW: Int, outH: Int, requestedRotation: Int): Int {
        if (outW <= 0 || outH <= 0 || outW == outH) return requestedRotation
        return if (outW < outH) {
            if (requestedRotation == Surface.ROTATION_180) Surface.ROTATION_180 else Surface.ROTATION_0
        } else {
            if (requestedRotation == Surface.ROTATION_270) Surface.ROTATION_270 else Surface.ROTATION_90
        }
    }

    private fun displayRotationDegrees(rotation: Int): Int = when (rotation) {
        Surface.ROTATION_90 -> 90
        Surface.ROTATION_180 -> 180
        Surface.ROTATION_270 -> 270
        else -> 0
    }

    /**
     * Computes relative GL texture-coordinate rotation from ROTATION_0 portrait (already aligned by stMatrix)
     * across all 4 display rotations using:
     * - Rear camera: (sensorOrientation - displayDegrees + 360) % 360
     * - Front camera: (sensorOrientation + displayDegrees) % 360
     */
    private fun computeRelativePreviewRotationDeg(rotation: Int, isFront: Boolean, sensorOri: Int): Float {
        val displayDeg = displayRotationDegrees(rotation)
        val baseDeg = ((sensorOri % 360) + 360) % 360
        val targetDeg = if (isFront) {
            (sensorOri + displayDeg) % 360
        } else {
            (sensorOri - displayDeg + 360) % 360
        }
        return when ((targetDeg - baseDeg + 360) % 360) {
            90 -> 90f
            180 -> 180f
            270 -> -90f
            else -> 0f
        }
    }

    private fun computeBlitPreviewMatrix(
        fboW: Int,
        fboH: Int,
        outW: Int,
        outH: Int,
        rotation: Int,
        isFront: Boolean,
        sensorOri: Int,
        anamorphic: Float
    ): FloatArray {
        val aspect = computeAspectMatrix(previewAspectMatrix, fboW, fboH, outW, outH, rotation, anamorphic)
        val previewDeg = computeRelativePreviewRotationDeg(rotation, isFront, sensorOri)
        val encoderDeg = computeRelativePreviewRotationDeg(Surface.ROTATION_90, isFront, sensorOri)
        val rawRel = (((previewDeg - encoderDeg).toInt() % 360) + 360) % 360
        val relRotDeg = if (rawRel == 270) -90f else rawRel.toFloat()

        Matrix.setIdentityM(blitRotMatrix, 0)
        if (relRotDeg != 0f) {
            Matrix.translateM(blitRotMatrix, 0, 0.5f, 0.5f, 0.0f)
            Matrix.rotateM(blitRotMatrix, 0, relRotDeg, 0.0f, 0.0f, 1.0f)
            Matrix.translateM(blitRotMatrix, 0, -0.5f, -0.5f, 0.0f)
        }
        if (isFront) {
            Matrix.translateM(blitRotMatrix, 0, 0.5f, 0.5f, 0.0f)
            Matrix.scaleM(blitRotMatrix, 0, -1.0f, 1.0f, 1.0f)
            Matrix.translateM(blitRotMatrix, 0, -0.5f, -0.5f, 0.0f)
        }
        Matrix.multiplyMM(blitFinalMatrix, 0, blitRotMatrix, 0, aspect, 0)
        return blitFinalMatrix
    }

    private fun computePreviewMatrix(
        stMatrix: FloatArray,
        rotation: Int,
        isFront: Boolean,
        sensorOri: Int,
        outMatrix: FloatArray = previewMatrix
    ): FloatArray {
        System.arraycopy(stMatrix, 0, outMatrix, 0, 16)
        val rotationDeg = computeRelativePreviewRotationDeg(rotation, isFront, sensorOri)
        if (rotationDeg != 0f) {
            Matrix.translateM(outMatrix, 0, 0.5f, 0.5f, 0.0f)
            Matrix.rotateM(outMatrix, 0, rotationDeg, 0.0f, 0.0f, 1.0f)
            Matrix.translateM(outMatrix, 0, -0.5f, -0.5f, 0.0f)
        }

        if (isFront) {
            // Horizontal mirror preview in screen space (X -> 1.0 - X after rotation) for natural selfie viewfinder
            Matrix.translateM(outMatrix, 0, 0.5f, 0.5f, 0.0f)
            Matrix.scaleM(outMatrix, 0, -1.0f, 1.0f, 1.0f)
            Matrix.translateM(outMatrix, 0, -0.5f, -0.5f, 0.0f)
        }

        return outMatrix
    }

    private fun computeLandscapeEncoderMatrix(
        stMatrix: FloatArray,
        isFront: Boolean,
        sensorOri: Int,
        outMatrix: FloatArray = encoderMatrix
    ): FloatArray {
        System.arraycopy(stMatrix, 0, outMatrix, 0, 16)
        // Native ROTATION_90 landscape coordinates (un-mirrored) so MediaCodec always encodes
        // hardware-aligned upright, true-to-life landscape frames for both Rear and Front cameras.
        val rotationDeg = computeRelativePreviewRotationDeg(Surface.ROTATION_90, isFront, sensorOri)
        if (rotationDeg != 0f) {
            Matrix.translateM(outMatrix, 0, 0.5f, 0.5f, 0.0f)
            Matrix.rotateM(outMatrix, 0, rotationDeg, 0.0f, 0.0f, 1.0f)
            Matrix.translateM(outMatrix, 0, -0.5f, -0.5f, 0.0f)
        }
        return outMatrix
    }

    /**
     * Computes the 1:1 square-pixel aspect ratio center-crop matrix (uAspectMatrix).
     * Compares incomingBufferAspect against targetOutputAspect without stretching horizontally or squeezing vertically.
     * Optionally applies anamorphic de-squeeze factor to expand compressed widescreen visuals.
     * Accounts for display/device rotation so vertical 9:16 and 3:4 portrait viewports receive 1:1 square pixels.
     */
    private fun computeAspectMatrix(
        result: FloatArray,
        streamW: Int,
        streamH: Int,
        outW: Int,
        outH: Int,
        rotation: Int = Surface.ROTATION_90,
        anamorphic: Float = 1.0f
    ): FloatArray {
        Matrix.setIdentityM(result, 0)
        if (streamW <= 0 || streamH <= 0 || outW <= 0 || outH <= 0) {
            return result
        }

        val isRotated = rotation == Surface.ROTATION_0 || rotation == Surface.ROTATION_180
        val incomingBufferAspect = if (isRotated) {
            streamH.toFloat() / streamW.toFloat()
        } else {
            streamW.toFloat() / streamH.toFloat()
        }
        val targetOutputAspect = outW.toFloat() / outH.toFloat()

        var scaleU = 1.0f
        var scaleV = 1.0f

        if (incomingBufferAspect > targetOutputAspect) {
            scaleU = targetOutputAspect / incomingBufferAspect
        } else if (incomingBufferAspect < targetOutputAspect) {
            scaleV = incomingBufferAspect / targetOutputAspect
        }

        if (anamorphic > 1.01f) {
            scaleU *= (1.0f / anamorphic)
        }

        Matrix.translateM(result, 0, 0.5f, 0.5f, 0.0f)
        Matrix.scaleM(result, 0, scaleU, scaleV, 1.0f)
        Matrix.translateM(result, 0, -0.5f, -0.5f, 0.0f)

        return result
    }

    init {
        vertexBuffer = ByteBuffer.allocateDirect(VERTICES.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(VERTICES)
                position(0)
            }

        texCoordBuffer = ByteBuffer.allocateDirect(TEX_COORDS.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(TEX_COORDS)
                position(0)
            }
    }

    private fun ensureGlThreadStarted() {
        if (glThread == null) {
            glThread = HandlerThread("PixelCineHlgGl", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply {
                start()
                glHandler = Handler(looper)
            }
            glHandler?.post {
                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to set THREAD_PRIORITY_URGENT_DISPLAY on GL thread", e)
                }
                try {
                    val targetNs = (1_000_000_000L / maxOf(1, targetFps)).coerceAtLeast(1_000_000L)
                    adpfTargetWorkDurationNs = targetNs
                    val mgr = context?.getSystemService(PerformanceHintManager::class.java)
                    if (mgr != null && performanceHintSession == null) {
                        performanceHintSession = mgr.createHintSession(intArrayOf(Process.myTid()), targetNs)
                        Log.i(TAG, "ADPF PerformanceHintManager session created on PixelCineHlgGl (targetWorkDuration=${targetNs / 1_000_000.0}ms)")
                    }
                } catch (e: Throwable) {
                    Log.w(TAG, "ADPF PerformanceHintManager unavailable on device", e)
                }
            }
        }
    }

    fun setTargetFps(fps: Int) {
        val clampedFps = maxOf(1, fps)
        this.targetFps = clampedFps
        val targetNs = (1_000_000_000L / clampedFps).coerceAtLeast(1_000_000L)
        adpfTargetWorkDurationNs = targetNs
        glHandler?.post {
            try {
                performanceHintSession?.updateTargetWorkDuration(targetNs)
            } catch (e: Throwable) {
                Log.w(TAG, "Failed to update ADPF targetWorkDuration", e)
            }
        }
    }

    /**
     * Lazily initializes standard 8-bit RGBA_8888 EGL context, binds active preview surface,
     * and creates the Camera2 OES input surface.
     */
    fun initialize(
        previewSurface: Surface? = null,
        viewWidth: Int,
        viewHeight: Int,
        streamWidth: Int,
        streamHeight: Int,
        onReady: () -> Unit = {}
    ) {
        val sW = maxOf(streamWidth, streamHeight)
        val sH = minOf(streamWidth, streamHeight)
        val vW = viewWidth.coerceAtLeast(1)
        val vH = viewHeight.coerceAtLeast(1)
        this.streamWidth = sW
        this.streamHeight = sH
        this.previewWidth = vW
        this.previewHeight = vH
        ensureGlThreadStarted()
        val handler = glHandler ?: return

        handler.post {
            try {
                if (!isReady || (eglContext == EGL14.EGL_NO_CONTEXT)) {
                    initEGL()
                    initShaders()
                    initOesTexture(sW, sH)
                    initLut3DTexture()
                    isReady = true
                    Log.i(TAG, "HlgGlRenderer initialized successfully (${sW}x$sH, standard 8-bit RGBA8888)")
                }

                if (previewSurface != null && previewSurface.isValid) {
                    destroyPreviewSurface()
                    currentSurface = previewSurface
                    val eglSurf = createPreviewWindowSurface(previewSurface, activeColorProfile)
                    if (eglSurf != EGL14.EGL_NO_SURFACE) {
                        previewEglSurface = eglSurf
                        EGL14.eglMakeCurrent(eglDisplay, eglSurf, eglSurf, eglContext)
                        Log.i(TAG, "Preview surface initialized (${vW}x$vH, stream=${sW}x$sH, HDR=$isCurrentPreviewHdr)")
                    }
                }

                onReady()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to initialize HlgGlRenderer", e)
                isReady = false
            }
        }
    }

    fun getCameraInputSurface(): Surface? = inputSurface

    private fun targetColorspaceForProfile(profile: ColorProfile): Int {
        return when (profile) {
            ColorProfile.HLG_10BIT -> if (supportsColorspace && supportsHlgColorspace) EGL_GL_COLORSPACE_BT2020_HLG_EXT else 0
            ColorProfile.HDR10_PLUS -> if (supportsColorspace && supportsPqColorspace) EGL_GL_COLORSPACE_BT2020_PQ_EXT else 0
            else -> 0 // Standard default EGL attributes (EGL_NONE) for 1:1 WYSIWYG SDR (REC.709 & PIXEL-LOG)
        }
    }

    /**
     * Updates the active color mode (0 = REC.709, 1 = PIXEL-LOG, 2 = HLG, 3 = HDR10+) instantly
     * in the fragment shader and seamlessly transitions EGL window surface colorspaces!
     */
    fun setColorMode(profile: ColorProfile) {
        activeColorProfile = profile
        val mode = when (profile) {
            ColorProfile.REC709 -> 0
            ColorProfile.FLAT_LOG -> 1
            ColorProfile.HLG_10BIT -> 2
            ColorProfile.HDR10_PLUS -> 3
        }
        currentColorMode = mode
        val handler = glHandler ?: return
        handler.post {
            val targetIsHdr = profile == ColorProfile.HLG_10BIT || profile == ColorProfile.HDR10_PLUS
            val targetColorspace = targetColorspaceForProfile(profile)

            // Recreate preview EGL surface whenever crossing SDR <-> HDR OR when EGL_GL_COLORSPACE_KHR
            // changes (e.g., HLG10 <-> HDR10+ BT2020_HLG <-> BT2020_PQ).
            // Toggling REC.709 <-> PIXEL-LOG keeps EGL_NONE (0) and switches instantaneously with zero teardown.
            if (previewEglSurface == null ||
                previewEglSurface == EGL14.EGL_NO_SURFACE ||
                isCurrentPreviewHdr != targetIsHdr ||
                currentEglColorspace != targetColorspace
            ) {
                val surf = currentSurface
                if (surf != null && surf.isValid) {
                    destroyPreviewSurface()
                    val eglSurf = createPreviewWindowSurface(surf, profile)
                    if (eglSurf != EGL14.EGL_NO_SURFACE) {
                        previewEglSurface = eglSurf
                        EGL14.eglMakeCurrent(eglDisplay, eglSurf, eglSurf, eglContext)
                        Log.i(TAG, "Recreated preview EGL surface for colorspace transition -> $profile (colorspace=0x${Integer.toHexString(currentEglColorspace)}, HDR=$isCurrentPreviewHdr)")
                    }
                }
            } else {
                lastPreviewProfile = profile
                Log.i(TAG, "Instant zero-flash color profile switch -> $profile (uColorMode=$mode)")
            }

            if (isReady && programId != 0) {
                val currentDrawSurf = previewEglSurface ?: dummyPbufferSurface
                if (currentDrawSurf != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglMakeCurrent(eglDisplay, currentDrawSurf, currentDrawSurf, eglContext)
                }
                GLES20.glUseProgram(programId)
                GLES20.glUniform1i(uColorModeLoc, mode)
            }
        }
    }

    private fun initEGL() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
            throw RuntimeException("Unable to get EGL14 display")
        }

        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            throw RuntimeException("Unable to initialize EGL14")
        }

        val extensions = EGL14.eglQueryString(eglDisplay, EGL14.EGL_EXTENSIONS) ?: ""
        supportsColorspace = extensions.contains("EGL_KHR_gl_colorspace")
        supportsHlgColorspace = supportsColorspace && (extensions.contains("EGL_EXT_gl_colorspace_bt2020_hlg") || extensions.contains("EGL_EXT_gl_colorspace_bt2020_linear"))
        supportsPqColorspace = supportsColorspace && extensions.contains("EGL_EXT_gl_colorspace_bt2020_pq")
        Log.i(TAG, "EGL colorspace support: KHR=$supportsColorspace, HLG=$supportsHlgColorspace, PQ=$supportsPqColorspace")

        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)

        // 1. Try 10-bit RGBA_1010102 config (preferring EGL_RECORDABLE_ANDROID for MediaCodec fast-path)
        val configAttribs10Recordable = intArrayOf(
            EGL14.EGL_RED_SIZE, 10,
            EGL14.EGL_GREEN_SIZE, 10,
            EGL14.EGL_BLUE_SIZE, 10,
            EGL14.EGL_ALPHA_SIZE, 2,
            EGL14.EGL_DEPTH_SIZE, 0,
            EGL14.EGL_STENCIL_SIZE, 0,
            EGL14.EGL_SAMPLE_BUFFERS, 0,
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )

        var found10 = EGL14.eglChooseConfig(
            eglDisplay, configAttribs10Recordable, 0, configs, 0, 1, numConfigs, 0
        ) && numConfigs[0] > 0 && configs[0] != null

        if (found10) {
            Log.i(TAG, "10-bit EGLConfig supports EGL_RECORDABLE_ANDROID=1")
        } else {
            val configAttribs10 = intArrayOf(
                EGL14.EGL_RED_SIZE, 10,
                EGL14.EGL_GREEN_SIZE, 10,
                EGL14.EGL_BLUE_SIZE, 10,
                EGL14.EGL_ALPHA_SIZE, 2,
                EGL14.EGL_DEPTH_SIZE, 0,
                EGL14.EGL_STENCIL_SIZE, 0,
                EGL14.EGL_SAMPLE_BUFFERS, 0,
                EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_NONE
            )
            found10 = EGL14.eglChooseConfig(
                eglDisplay, configAttribs10, 0, configs, 0, 1, numConfigs, 0
            ) && numConfigs[0] > 0 && configs[0] != null
        }

        if (!found10) {
            val configAttribs10WindowOnly = intArrayOf(
                EGL14.EGL_RED_SIZE, 10,
                EGL14.EGL_GREEN_SIZE, 10,
                EGL14.EGL_BLUE_SIZE, 10,
                EGL14.EGL_ALPHA_SIZE, 2,
                EGL14.EGL_DEPTH_SIZE, 0,
                EGL14.EGL_STENCIL_SIZE, 0,
                EGL14.EGL_SAMPLE_BUFFERS, 0,
                EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                EGL14.EGL_NONE
            )
            found10 = EGL14.eglChooseConfig(
                eglDisplay, configAttribs10WindowOnly, 0, configs, 0, 1, numConfigs, 0
            ) && numConfigs[0] > 0 && configs[0] != null
        }

        if (found10) {
            eglConfig10Bit = configs[0]
            Log.i(TAG, "Selected 10-bit RGBA_1010102 EGLConfig")
        }

        // 2. Standard 8-bit RGBA_8888 config
        val configAttribs8 = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_DEPTH_SIZE, 0,
            EGL14.EGL_STENCIL_SIZE, 0,
            EGL14.EGL_SAMPLE_BUFFERS, 0,
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR or EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )

        val found8 = EGL14.eglChooseConfig(
            eglDisplay, configAttribs8, 0, configs, 0, 1, numConfigs, 0
        ) && numConfigs[0] > 0 && configs[0] != null

        if (found8) {
            eglConfig8Bit = configs[0]
        }

        eglConfig = eglConfig10Bit ?: eglConfig8Bit ?: run {
            val fallbackAttribs = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR or EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_NONE
            )
            if (EGL14.eglChooseConfig(eglDisplay, fallbackAttribs, 0, configs, 0, 1, numConfigs, 0) && numConfigs[0] > 0) {
                configs[0]
            } else {
                throw RuntimeException("Failed to find suitable EGLConfig")
            }
        }

        // Create GLES 3.0 context with fallback to GLES 2.0
        var context = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, intArrayOf(
            EGL14.EGL_CONTEXT_CLIENT_VERSION, 3,
            EGL14.EGL_NONE
        ), 0)
        if (context != EGL14.EGL_NO_CONTEXT) {
            isGles3 = true
        } else {
            isGles3 = false
            context = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, intArrayOf(
                EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
                EGL14.EGL_NONE
            ), 0)
        }
        if (context == EGL14.EGL_NO_CONTEXT) {
            throw RuntimeException("Failed to create GLES EGLContext")
        }
        eglContext = context

        // Create 1x1 dummy pbuffer surface so EGLContext is ALWAYS current immediately!
        val pbufferAttribs = intArrayOf(
            EGL14.EGL_WIDTH, 1,
            EGL14.EGL_HEIGHT, 1,
            EGL14.EGL_NONE
        )
        dummyPbufferSurface = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig, pbufferAttribs, 0)
        if (dummyPbufferSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(eglDisplay, dummyPbufferSurface, dummyPbufferSurface, eglContext)
        }
    }

    private fun initShaders() {
        val vertexShader = loadShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER_CODE)
        val fragmentShader = loadShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER_CODE)

        programId = GLES20.glCreateProgram()
        GLES20.glAttachShader(programId, vertexShader)
        GLES20.glAttachShader(programId, fragmentShader)
        GLES20.glLinkProgram(programId)

        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(programId, GLES20.GL_LINK_STATUS, linkStatus, 0)
        if (linkStatus[0] != GLES20.GL_TRUE) {
            val error = GLES20.glGetProgramInfoLog(programId)
            GLES20.glDeleteProgram(programId)
            throw RuntimeException("Error linking HLG shader program: $error")
        }

        aPositionLoc = GLES20.glGetAttribLocation(programId, "aPosition")
        aTextureCoordLoc = GLES20.glGetAttribLocation(programId, "aTextureCoord")
        uSTMatrixLoc = GLES20.glGetUniformLocation(programId, "uSTMatrix")
        uAspectMatrixLoc = GLES20.glGetUniformLocation(programId, "uAspectMatrix")
        sTextureLoc = GLES20.glGetUniformLocation(programId, "sTexture")
        uLut3DLoc = GLES20.glGetUniformLocation(programId, "uLut3D")
        uColorModeLoc = GLES20.glGetUniformLocation(programId, "uColorMode")
        uInputRangeModeLoc = GLES20.glGetUniformLocation(programId, "uInputRangeMode")
        uTexelSizeLoc = GLES20.glGetUniformLocation(programId, "uTexelSize")
        uFalseColorLoc = GLES20.glGetUniformLocation(programId, "uFalseColor")
        uLutPresetLoc = GLES20.glGetUniformLocation(programId, "uLutPreset")
        uLutIntensityLoc = GLES20.glGetUniformLocation(programId, "uLutIntensity")
        uDebandLoc = GLES20.glGetUniformLocation(programId, "uDeband")
        uCinemaIspLoc = GLES20.glGetUniformLocation(programId, "uCinemaIsp")
        uIsoLoc = GLES20.glGetUniformLocation(programId, "uIso")
        uMaxIsoLoc = GLES20.glGetUniformLocation(programId, "uMaxIso")
        uFrameSeedLoc = GLES20.glGetUniformLocation(programId, "uFrameSeed")
        uExposureTrimLoc = GLES20.glGetUniformLocation(programId, "uExposureTrim")
        uExposureSmoothGainLoc = GLES20.glGetUniformLocation(programId, "uExposureSmoothGain")
        uHardwareFlatTonemapLoc = GLES20.glGetUniformLocation(programId, "uHardwareFlatTonemap")

        // Pre-bind dedicated sampler units (sTexture -> GL_TEXTURE0, uLut3D -> GL_TEXTURE2)
        // so samplerExternalOES and sampler3D never collide on texture unit 0.
        GLES20.glUseProgram(programId)
        if (sTextureLoc != -1) {
            GLES20.glUniform1i(sTextureLoc, 0)
        }
        if (uLut3DLoc != -1) {
            GLES20.glUniform1i(uLut3DLoc, 2)
        }
        if (uLutPresetLoc != -1) {
            val activeLut = if (isLutPreviewVisible && currentLutPreset > 0) currentLutPreset else 0
            GLES20.glUniform1i(uLutPresetLoc, activeLut)
        }
        if (uLutIntensityLoc != -1) {
            GLES20.glUniform1f(uLutIntensityLoc, lutIntensity)
        }
        GLES20.glUseProgram(0)

        // Compile ultra-fast pass-through blit shader for single-pass FBO distribution
        val blitVert = loadShader(GLES20.GL_VERTEX_SHADER, BLIT_VERTEX_SHADER_CODE)
        val blitFrag = loadShader(GLES20.GL_FRAGMENT_SHADER, BLIT_FRAGMENT_SHADER_CODE)
        blitProgramId = GLES20.glCreateProgram()
        GLES20.glAttachShader(blitProgramId, blitVert)
        GLES20.glAttachShader(blitProgramId, blitFrag)
        GLES20.glLinkProgram(blitProgramId)

        val blitLinkStatus = IntArray(1)
        GLES20.glGetProgramiv(blitProgramId, GLES20.GL_LINK_STATUS, blitLinkStatus, 0)
        if (blitLinkStatus[0] != GLES20.GL_TRUE) {
            val error = GLES20.glGetProgramInfoLog(blitProgramId)
            GLES20.glDeleteProgram(blitProgramId)
            blitProgramId = 0
            Log.w(TAG, "Failed to link FBO blit program, will fall back to dual-pass: $error")
        } else {
            blitAPositionLoc = GLES20.glGetAttribLocation(blitProgramId, "aPosition")
            blitATextureCoordLoc = GLES20.glGetAttribLocation(blitProgramId, "aTextureCoord")
            blitUTexMatrixLoc = GLES20.glGetUniformLocation(blitProgramId, "uTexMatrix")
            blitSFboTextureLoc = GLES20.glGetUniformLocation(blitProgramId, "sFboTexture")
        }

        checkGlError()
    }

    private fun loadShader(type: Int, shaderCode: String): Int {
        val shader = GLES20.glCreateShader(type)
        if (shader == 0) {
            val err = GLES20.glGetError()
            throw RuntimeException("glCreateShader failed for type $type (glError=0x${Integer.toHexString(err)})")
        }
        GLES20.glShaderSource(shader, shaderCode)
        GLES20.glCompileShader(shader)

        val compiled = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] == 0) {
            val error = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            throw RuntimeException("Error compiling shader $type: $error\nCode:\n$shaderCode")
        }
        return shader
    }

    private fun initOesTexture(width: Int, height: Int) {
        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        oesTextureId = textures[0]

        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        // Buffer size configured BEFORE creating Surface(surfaceTexture)
        // Direct 1:1 onFrameAvailable callback on dedicated PixelCineHlgGl thread (zero frame-pacing beat jitter)
        surfaceTexture = SurfaceTexture(oesTextureId).apply {
            setDefaultBufferSize(width, height)
            setOnFrameAvailableListener({
                renderFrame()
            }, glHandler)
        }

        inputSurface = Surface(surfaceTexture)
        Log.i(TAG, "Created SurfaceTexture with buffer size ${width}x$height, inputSurface.isValid=${inputSurface?.isValid}")
    }

    private fun initLut3DTexture() {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        val textures = IntArray(1)
        GLES30.glGenTextures(1, textures, 0)
        lut3DTextureId = textures[0]
        if (lut3DTextureId == 0) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            Log.w(TAG, "Failed to allocate GL_TEXTURE_3D handle")
            return
        }

        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lut3DTextureId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)

        val initialPreset = currentLutPresetEnum
        val packed = CinemaLutEngine.getOrBuildPackedLut(initialPreset)
        lutUploadBuffer.clear()
        lutUploadBuffer.put(packed)
        lutUploadBuffer.position(0)

        val n = CinemaLutEngine.LUT_SIZE
        GLES30.glTexImage3D(
            GLES30.GL_TEXTURE_3D,
            0,
            GLES30.GL_RGB10_A2,
            n,
            n,
            n,
            0,
            GLES30.GL_RGBA,
            GLES30.GL_UNSIGNED_INT_2_10_10_10_REV,
            lutUploadBuffer
        )

        // Keep lut3DTextureId permanently bound on dedicated GL_TEXTURE2 and sync uLut3D = 2
        syncLutBindingsOnActiveContext()
        val err = GLES20.glGetError()
        uploadedLutPreset = initialPreset
        Log.i(TAG, "Initialized 33x33x33 GL_TEXTURE_3D on GL_TEXTURE2 (texId=$lut3DTextureId, preset=${initialPreset.label}, glError=0x${Integer.toHexString(err)})")
    }

    private fun syncLutBindingsOnActiveContext() {
        if (lut3DTextureId != 0) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lut3DTextureId)
        }
        if (programId != 0) {
            GLES20.glUseProgram(programId)
            if (uLut3DLoc != -1) {
                GLES20.glUniform1i(uLut3DLoc, 2)
            }
            if (uLutPresetLoc != -1) {
                val activeLut = if (isLutPreviewVisible && currentLutPreset > 0) currentLutPreset else 0
                GLES20.glUniform1i(uLutPresetLoc, activeLut)
            }
            if (uLutIntensityLoc != -1) {
                GLES20.glUniform1f(uLutIntensityLoc, lutIntensity)
            }
            GLES20.glUseProgram(0)
        }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    }

    private fun ensureLut3DUploaded() {
        if (lut3DTextureId == 0) return
        val customPacked = customCubeLutPacked
        val targetPreset = currentLutPresetEnum
        if (customPacked != null) {
            if (uploadedCustomCubeVersion == customCubeVersion) return
            lutUploadBuffer.clear()
            lutUploadBuffer.put(customPacked)
            lutUploadBuffer.position(0)
            val n = CinemaLutEngine.LUT_SIZE
            GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lut3DTextureId)
            GLES30.glTexSubImage3D(
                GLES30.GL_TEXTURE_3D,
                0,
                0, 0, 0,
                n, n, n,
                GLES30.GL_RGBA,
                GLES30.GL_UNSIGNED_INT_2_10_10_10_REV,
                lutUploadBuffer
            )
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            val err = GLES20.glGetError()
            uploadedCustomCubeVersion = customCubeVersion
            Log.i(TAG, "Uploaded custom 33x33x33 GL_TEXTURE_3D LUT on GL_TEXTURE2 (v$customCubeVersion, glError=0x${Integer.toHexString(err)})")
            return
        }

        if (targetPreset == CinemaLutPreset.OFF || targetPreset == uploadedLutPreset) return
        val packed = CinemaLutEngine.getOrBuildPackedLut(targetPreset)
        lutUploadBuffer.clear()
        lutUploadBuffer.put(packed)
        lutUploadBuffer.position(0)

        val n = CinemaLutEngine.LUT_SIZE
        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lut3DTextureId)
        GLES30.glTexSubImage3D(
            GLES30.GL_TEXTURE_3D,
            0,
            0, 0, 0,
            n, n, n,
            GLES30.GL_RGBA,
            GLES30.GL_UNSIGNED_INT_2_10_10_10_REV,
            lutUploadBuffer
        )
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        val err = GLES20.glGetError()
        uploadedLutPreset = targetPreset
        Log.i(TAG, "Uploaded 33x33x33 GL_TEXTURE_3D LUT on GL_TEXTURE2: ${targetPreset.label} (glError=0x${Integer.toHexString(err)})")
    }

    /**
     * Attaches or updates the viewfinder Surface safely.
     */
    fun setPreviewSurface(
        surface: Surface?,
        viewWidth: Int,
        viewHeight: Int,
        streamWidth: Int,
        streamHeight: Int
    ) {
        val sW = maxOf(streamWidth, streamHeight)
        val sH = minOf(streamWidth, streamHeight)
        val vW = viewWidth.coerceAtLeast(1)
        val vH = viewHeight.coerceAtLeast(1)
        this.streamWidth = sW
        this.streamHeight = sH
        this.previewWidth = vW
        this.previewHeight = vH
        surfaceTexture?.setDefaultBufferSize(sW, sH)

        val handler = glHandler ?: return
        handler.post {
            try {
                val targetIsHdr = activeColorProfile == ColorProfile.HLG_10BIT || activeColorProfile == ColorProfile.HDR10_PLUS
                val targetColorspace = targetColorspaceForProfile(activeColorProfile)
                if (currentSurface == surface &&
                    previewEglSurface != null &&
                    previewEglSurface != EGL14.EGL_NO_SURFACE &&
                    isCurrentPreviewHdr == targetIsHdr &&
                    currentEglColorspace == targetColorspace
                ) {
                    return@post
                }
                destroyPreviewSurface()
                currentSurface = surface
                if (surface != null && surface.isValid && isReady) {
                    val eglSurf = createPreviewWindowSurface(surface, activeColorProfile)
                    if (eglSurf != EGL14.EGL_NO_SURFACE) {
                        previewEglSurface = eglSurf
                        EGL14.eglMakeCurrent(eglDisplay, eglSurf, eglSurf, eglContext)
                        syncLutBindingsOnActiveContext()
                        Log.i(TAG, "Preview EGL surface set successfully (${vW}x$vH, stream=${sW}x$sH, HDR=$isCurrentPreviewHdr)")
                    }
                }
            } catch (e: Throwable) {
                Log.w(TAG, "Error setting preview surface", e)
            }
        }
    }

    fun updatePreviewSize(viewWidth: Int, viewHeight: Int, rotation: Int? = null) {
        if (viewWidth > 0 && viewHeight > 0) {
            this.previewWidth = viewWidth
            this.previewHeight = viewHeight
        }
        if (rotation != null) {
            this.displayRotation = rotation
        }
    }

    /**
     * Attaches or detaches the HEVC MediaCodec recording input surface safely.
     */
    fun setEncoderSurface(surface: Surface?, width: Int, height: Int, fps: Int = 60) {
        val clampedFps = maxOf(1, fps)
        this.targetFps = clampedFps
        val targetNs = (1_000_000_000L / clampedFps).coerceAtLeast(1_000_000L)
        adpfTargetWorkDurationNs = targetNs
        val handler = glHandler ?: return
        handler.post {
            try {
                try {
                    performanceHintSession?.updateTargetWorkDuration(targetNs)
                } catch (_: Throwable) {}
                destroyEncoderSurface()
                if (surface != null && surface.isValid && isReady) {
                    // Always enforce native landscape dimensions for encoder & single-pass FBO
                    encoderWidth = maxOf(width, height)
                    encoderHeight = minOf(width, height)
                    val eglSurf = createWindowSurface(surface)
                    if (eglSurf != EGL14.EGL_NO_SURFACE) {
                        encoderEglSurface = eglSurf
                        recordingStartNs = -1L
                        recordedFrameIndex = 0L
                        lastInputFrameTimeNs = -1L
                        val currentSurf = previewEglSurface ?: dummyPbufferSurface
                        if (currentSurf != EGL14.EGL_NO_SURFACE &&
                            EGL14.eglMakeCurrent(eglDisplay, currentSurf, currentSurf, eglContext)
                        ) {
                            ensureFbo(encoderWidth, encoderHeight)
                        }
                        Log.i(TAG, "Encoder EGL surface attached (${encoderWidth}x${encoderHeight}, ${targetFps}fps, fboId=$fboId)")
                    }
                } else {
                    destroyFbo()
                }
            } catch (e: Throwable) {
                Log.w(TAG, "Error setting encoder surface", e)
            }
        }
    }

    private fun createPreviewWindowSurface(surface: Surface, profile: ColorProfile): EGLSurface {
        val config = eglConfig ?: run {
            Log.w(TAG, "Cannot create preview window surface: EGLConfig is null")
            return EGL14.EGL_NO_SURFACE
        }
        if (!surface.isValid) {
            Log.w(TAG, "Cannot create preview window surface: Surface is invalid")
            return EGL14.EGL_NO_SURFACE
        }

        val isHdr = profile == ColorProfile.HLG_10BIT || profile == ColorProfile.HDR10_PLUS
        val targetColorspace = targetColorspaceForProfile(profile)

        val targetConfig = if (isHdr) (eglConfig10Bit ?: config) else (eglConfig8Bit ?: config)

        if (targetColorspace != 0) {
            val attribs = intArrayOf(
                EGL_GL_COLORSPACE_KHR, targetColorspace,
                EGL14.EGL_NONE
            )
            try {
                val eglSurf = EGL14.eglCreateWindowSurface(eglDisplay, targetConfig, surface, attribs, 0)
                if (eglSurf != null && eglSurf != EGL14.EGL_NO_SURFACE) {
                    currentEglColorspace = targetColorspace
                    isCurrentPreviewHdr = isHdr
                    lastPreviewProfile = profile
                    Log.i(TAG, "Created HDR EGL window surface (colorspace=0x${Integer.toHexString(targetColorspace)}, HDR=$isHdr, config=${if (targetConfig == eglConfig10Bit) "10-bit" else "8-bit"})")
                    return eglSurf
                }
                val err = EGL14.eglGetError()
                Log.w(TAG, "eglCreateWindowSurface with colorspace 0x${Integer.toHexString(targetColorspace)} returned NO_SURFACE: 0x${Integer.toHexString(err)}")
            } catch (e: Throwable) {
                Log.w(TAG, "Exception creating HDR EGL window surface with colorspace 0x${Integer.toHexString(targetColorspace)}", e)
            }
        }

        // Standard default EGL attributes (EGL14.EGL_NONE) for 1:1 WYSIWYG SDR (REC.709 & PIXEL-LOG) and fallback
        val defaultAttribs = intArrayOf(EGL14.EGL_NONE)
        try {
            val fallbackConfig = if (isHdr) (eglConfig10Bit ?: config) else (eglConfig8Bit ?: config)
            val eglSurf = EGL14.eglCreateWindowSurface(eglDisplay, fallbackConfig, surface, defaultAttribs, 0)
            if (eglSurf != null && eglSurf != EGL14.EGL_NO_SURFACE) {
                currentEglColorspace = 0
                isCurrentPreviewHdr = isHdr
                lastPreviewProfile = profile
                Log.i(TAG, "Created standard 1:1 WYSIWYG EGL window surface (EGL_NONE, HDR=$isHdr, config=${if (fallbackConfig == eglConfig10Bit) "10-bit" else "8-bit"})")
                return eglSurf
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Exception creating standard EGL window surface", e)
        }

        // Fallback to 8-bit config if 10-bit was used and failed
        if (config != eglConfig8Bit && eglConfig8Bit != null) {
            try {
                val eglSurf = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig8Bit, surface, defaultAttribs, 0)
                if (eglSurf != null && eglSurf != EGL14.EGL_NO_SURFACE) {
                    currentEglColorspace = 0
                    isCurrentPreviewHdr = false
                    lastPreviewProfile = profile
                    Log.i(TAG, "Created 8-bit fallback EGL window surface")
                    return eglSurf
                }
            } catch (e: Throwable) {
                Log.w(TAG, "Exception creating 8-bit fallback EGL window surface", e)
            }
        }

        currentEglColorspace = -1
        return EGL14.EGL_NO_SURFACE
    }

    private fun createWindowSurface(surface: Surface): EGLSurface {
        val isHdrOr10Bit = activeColorProfile != ColorProfile.REC709
        val config = if (isHdrOr10Bit) {
            (eglConfig10Bit ?: eglConfig8Bit ?: eglConfig)
        } else {
            (eglConfig8Bit ?: eglConfig)
        } ?: run {
            Log.w(TAG, "Cannot create window surface: EGLConfig is null")
            return EGL14.EGL_NO_SURFACE
        }
        if (!surface.isValid) {
            Log.w(TAG, "Cannot create window surface: Surface is invalid")
            return EGL14.EGL_NO_SURFACE
        }

        try {
            val defaultAttribs = intArrayOf(EGL14.EGL_NONE)
            val eglSurf = EGL14.eglCreateWindowSurface(eglDisplay, config, surface, defaultAttribs, 0)
            if (eglSurf != null && eglSurf != EGL14.EGL_NO_SURFACE) {
                Log.i(TAG, "Created encoder EGL window surface (config=${if (config == eglConfig10Bit) "10-bit" else "8-bit"})")
                return eglSurf
            }
            Log.w(TAG, "Failed to create EGL window surface: 0x${Integer.toHexString(EGL14.eglGetError())}")
        } catch (e: Throwable) {
            Log.w(TAG, "Exception creating EGL window surface", e)
        }

        return EGL14.EGL_NO_SURFACE
    }

    @android.annotation.SuppressLint("WrongConstant")
    private fun resolveInputModeFromDataSpace(ds: Int): Int {
        if (ds == DataSpace.DATASPACE_UNKNOWN) {
            return configuredInputRangeMode
        }
        val std = DataSpace.getStandard(ds)
        val xfer = DataSpace.getTransfer(ds)
        return when {
            xfer == DataSpace.TRANSFER_ST2084 -> 2
            xfer == DataSpace.TRANSFER_HLG -> 1
            std == DataSpace.STANDARD_BT2020 && configuredInputRangeMode > 0 -> configuredInputRangeMode
            else -> 0
        }
    }

    @android.annotation.SuppressLint("WrongConstant")
    private fun logDataSpaceChange(ds: Int, resolvedInputMode: Int) {
        val std = DataSpace.getStandard(ds)
        val xfer = DataSpace.getTransfer(ds)
        val range = DataSpace.getRange(ds)
        Log.i(TAG, "SurfaceTexture dataSpace=0x${Integer.toHexString(ds)} (std=$std, xfer=$xfer, range=$range) -> uInputRangeMode=$resolvedInputMode")
    }

    /**
     * Executes the shader render pass when a new Camera2 frame arrives.
     * ALWAYS calls eglMakeCurrent BEFORE surfaceTexture.updateTexImage()!
     */
    private fun renderFrame() {
        val st = surfaceTexture ?: return
        val pSurf = previewEglSurface
        val eSurf = encoderEglSurface

        if (pSurf == null || pSurf == EGL14.EGL_NO_SURFACE) {
            return
        }

        val frameStartNs = System.nanoTime()
        try {
            // 1. MUST make EGL context current BEFORE calling updateTexImage()
            if (!EGL14.eglMakeCurrent(eglDisplay, pSurf, pSurf, eglContext)) {
                Log.w(TAG, "eglMakeCurrent failed in renderFrame: 0x${Integer.toHexString(EGL14.eglGetError())}")
                return
            }

            // 2. Update hardware buffer onto GL_TEXTURE_EXTERNAL_OES texture
            st.updateTexImage()
            st.getTransformMatrix(texMatrix)
            val frameTs = st.timestamp
            frameNoiseCounter = (frameNoiseCounter + 1) and 0x3FF
            currentFrameSeed = (frameNoiseCounter * 0.61803398875f) % 1.0f

            // Inspect hardware SurfaceTexture DataSpace (API 33+) to prevent double gamma / double Rec.2020 matrix
            val ds = st.dataSpace
            val resolvedInputMode = resolveInputModeFromDataSpace(ds)
            if (effectiveInputRangeMode != resolvedInputMode) {
                effectiveInputRangeMode = resolvedInputMode
            }
            if (ds != lastLoggedDataSpace || resolvedInputMode != lastLoggedEffectiveInputMode) {
                lastLoggedDataSpace = ds
                lastLoggedEffectiveInputMode = resolvedInputMode
                logDataSpaceChange(ds, resolvedInputMode)
            }

            // 2b. Frame-Locked Hardware ISO & AE Damper Lookup + Continuous S-Curve Auto-ISO Gain Matching
            val matchedIso = timestampIsoMap.get(frameTs)
            if (matchedIso != null && matchedIso > 0) {
                lastKnownHardwareIso = matchedIso
            } else if (currentSensorIso > 0) {
                lastKnownHardwareIso = currentSensorIso
            }
            exposureSmoothGain = (timestampExposureGainMap.get(frameTs) ?: currentExposureSmoothGain)
                .coerceIn(0.65f, 1.55f)

            if (isAutoIsoEnabled) {
                if (isAutoIsoGliding) {
                    val elapsedNs = System.nanoTime() - autoIsoGlideStartNs
                    val progress = (elapsedNs.toDouble() / AUTO_ISO_GLIDE_DURATION_NS.toDouble()).coerceIn(0.0, 1.0).toFloat()
                    val easedT = progress * progress * (3.0f - 2.0f * progress) // 1.5s cubic S-curve
                    val stopRatio = (autoIsoTargetIso / maxOf(1.0f, autoIsoStartIso)).toDouble()
                    desiredContinuousIso = (autoIsoStartIso * Math.pow(stopRatio, easedT.toDouble()).toFloat())
                        .coerceIn(minSensorIso, maxSensorIso)

                    if (progress >= 1.0f) {
                        desiredContinuousIso = autoIsoTargetIso
                        isAutoIsoGliding = false
                    }
                }

                val actualIso = lastKnownHardwareIso
                if (actualIso > 0) {
                    exposureTrim = (desiredContinuousIso / actualIso.toFloat()).coerceIn(0.70f, 1.45f)
                } else {
                    exposureTrim = 1.0f
                }
            } else {
                isAutoIsoGliding = false
                exposureTrim = 1.0f
            }

            if (!hasLoggedFirstFrame) {
                hasLoggedFirstFrame = true
                Log.d("PixelCineHDR", "GL frame rendered (mode=$currentColorMode, front=$isFrontCamera, sensorOri=$sensorOrientation, rot=$displayRotation, hwFlatTonemap=$isHardwareFlatTonemapEnabled, stMatrix=${texMatrix.joinToString(",") { "%.2f".format(it) }})")
            }

            // 3. Render pipeline: Single-pass 10-bit GL_RGB10_A2 FBO when recording & shaders match,
            // cutting fragment shading load by ~50% at 4K/2.5K 60fps with zero RGBA16F ping-pong FBO overhead.
            EGL14.eglQuerySurface(eglDisplay, pSurf, EGL14.EGL_WIDTH, queryWidth, 0)
            EGL14.eglQuerySurface(eglDisplay, pSurf, EGL14.EGL_HEIGHT, queryHeight, 0)
            val w = if (queryWidth[0] > 0) queryWidth[0] else previewWidth
            val h = if (queryHeight[0] > 0) queryHeight[0] else previewHeight
            val effectiveRotation = resolveEffectivePreviewRotation(w, h, displayRotation)

            val activeLutId = if (isLutPreviewVisible && currentLutPreset > 0) {
                currentLutPreset
            } else {
                0
            }
            if (activeLutId > 0) {
                ensureLut3DUploaded()
            }
            val effectivePreviewLut = activeLutId
            val effectiveEncoderLut = if (isLutBakeEnabled) activeLutId else 0
            val canUseSinglePassFbo = eSurf != null &&
                eSurf != EGL14.EGL_NO_SURFACE &&
                !isFalseColorEnabled &&
                (effectivePreviewLut == effectiveEncoderLut) &&
                blitProgramId != 0 &&
                ensureFbo(encoderWidth, encoderHeight)

            if (canUseSinglePassFbo) {
                // Pass 1: Color science shader ONCE into 10-bit GL_RGB10_A2 landscape FBO
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboId)
                GLES20.glViewport(0, 0, fboWidth, fboHeight)
                if (isGles3) {
                    GLES30.glInvalidateFramebuffer(GLES30.GL_FRAMEBUFFER, 1, invalidateFboAttachments, 0)
                }
                val fboMatrix = computeLandscapeEncoderMatrix(texMatrix, isFrontCamera, sensorOrientation)
                val fboAspect = computeAspectMatrix(
                    fboAspectMatrix, streamWidth, streamHeight, fboWidth, fboHeight, Surface.ROTATION_90, 1.0f
                )
                drawQuad(
                    matrix = fboMatrix,
                    aspectMatrix = fboAspect,
                    falseColor = 0,
                    lutPreset = effectiveEncoderLut
                )
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)

                // Pass 2a: Blit FBO to Viewfinder (pSurf is already current)
                GLES20.glViewport(0, 0, w, h)
                GLES20.glClearColor(0.0f, 0.0f, 0.0f, 1.0f)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                val pBlitMatrix = computeBlitPreviewMatrix(
                    fboWidth, fboHeight, w, h, effectiveRotation, isFrontCamera, sensorOrientation, anamorphicScale
                )
                drawBlitQuad(fboTexId, pBlitMatrix)
                invalidateDefaultDepthStencil()
                EGL14.eglSwapBuffers(eglDisplay, pSurf)

                // Pass 2b: Blit FBO 1:1 to landscape MediaCodec Encoder Surface (zero rotation & zero eglQuerySurface IPC!)
                if (EGL14.eglMakeCurrent(eglDisplay, eSurf, eSurf, eglContext)) {
                    GLES20.glViewport(0, 0, encoderWidth, encoderHeight)
                    GLES20.glClearColor(0.0f, 0.0f, 0.0f, 1.0f)
                    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                    drawBlitQuad(fboTexId, identityMatrix)
                    invalidateDefaultDepthStencil()
                    submitEncoderFrame(eSurf)
                }
            } else {
                // Direct Viewfinder Pass (idle preview, False Color, or unbaked LUT preview)
                GLES20.glViewport(0, 0, w, h)
                GLES20.glClearColor(0.0f, 0.0f, 0.0f, 1.0f)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

                val pMatrix = computePreviewMatrix(texMatrix, effectiveRotation, isFrontCamera, sensorOrientation)
                val pAspect = computeAspectMatrix(
                    previewAspectMatrix, streamWidth, streamHeight, w, h, effectiveRotation, anamorphicScale
                )
                drawQuad(
                    matrix = pMatrix,
                    aspectMatrix = pAspect,
                    falseColor = if (isFalseColorEnabled) 1 else 0,
                    lutPreset = effectivePreviewLut
                )

                // Zero glReadPixels stalls while recording; idle histogram throttled to <= 5Hz
                val isRecordingNow = isRecordingActive || (eSurf != null && eSurf != EGL14.EGL_NO_SURFACE)
                if (!isRecordingNow) {
                    extractHistogram(w, h)
                }

                invalidateDefaultDepthStencil()
                EGL14.eglSwapBuffers(eglDisplay, pSurf)

                // Render to MediaCodec HEVC Encoder in native landscape (ROTATION_90) when recording
                if (eSurf != null && eSurf != EGL14.EGL_NO_SURFACE) {
                    if (EGL14.eglMakeCurrent(eglDisplay, eSurf, eSurf, eglContext)) {
                        GLES20.glViewport(0, 0, encoderWidth, encoderHeight)
                        GLES20.glClearColor(0.0f, 0.0f, 0.0f, 1.0f)
                        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

                        val eMatrix = computeLandscapeEncoderMatrix(texMatrix, isFrontCamera, sensorOrientation)
                        val eAspect = computeAspectMatrix(
                            encoderAspectMatrix, streamWidth, streamHeight, encoderWidth, encoderHeight, Surface.ROTATION_90, 1.0f
                        )
                        drawQuad(
                            matrix = eMatrix,
                            aspectMatrix = eAspect,
                            falseColor = 0,
                            lutPreset = effectiveEncoderLut
                        )

                        invalidateDefaultDepthStencil()
                        submitEncoderFrame(eSurf)
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error rendering GL frame", e)
        } finally {
            val actualWorkNs = (System.nanoTime() - frameStartNs).coerceAtLeast(1L)
            try {
                performanceHintSession?.reportActualWorkDuration(actualWorkNs)
            } catch (_: Throwable) {}
        }
    }

    private fun extractHistogram(w: Int, h: Int) {
        if (isRecordingActive || (encoderEglSurface != null && encoderEglSurface != EGL14.EGL_NO_SURFACE)) {
            return
        }
        val nowMs = SystemClock.uptimeMillis()
        if (nowMs - lastHistogramSampleTimeMs < 200L || onHistogramExtracted == null || w < 16 || h < 16) {
            return
        }
        lastHistogramSampleTimeMs = nowMs
        try {
            histogramPixelBuffer.rewind()
            GLES20.glReadPixels(w / 2 - 8, h / 2 - 8, 16, 16, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, histogramPixelBuffer)
            histogramPixelBuffer.rewind()

            val rCounts = IntArray(32)
            val gCounts = IntArray(32)
            val bCounts = IntArray(32)
            val lCounts = IntArray(32)
            var maxCount = 1

            for (i in 0 until 256) {
                val r = histogramPixelBuffer.get().toInt() and 0xFF
                val g = histogramPixelBuffer.get().toInt() and 0xFF
                val b = histogramPixelBuffer.get().toInt() and 0xFF
                histogramPixelBuffer.get() // skip alpha
                val luma = (0.2126f * r + 0.7152f * g + 0.0722f * b).toInt().coerceIn(0, 255)

                val rBin = r shr 3
                val gBin = g shr 3
                val bBin = b shr 3
                val lBin = luma shr 3

                rCounts[rBin]++
                gCounts[gBin]++
                bCounts[bBin]++
                lCounts[lBin]++

                if (rCounts[rBin] > maxCount) maxCount = rCounts[rBin]
                if (gCounts[gBin] > maxCount) maxCount = gCounts[gBin]
                if (bCounts[bBin] > maxCount) maxCount = bCounts[bBin]
                if (lCounts[lBin] > maxCount) maxCount = lCounts[lBin]
            }

            val redBins = FloatArray(32) { rCounts[it].toFloat() / maxCount }
            val greenBins = FloatArray(32) { gCounts[it].toFloat() / maxCount }
            val blueBins = FloatArray(32) { bCounts[it].toFloat() / maxCount }
            val lumaBins = FloatArray(32) { lCounts[it].toFloat() / maxCount }

            val data = HistogramData(redBins, greenBins, blueBins, lumaBins)
            onHistogramExtracted?.invoke(data)
        } catch (_: Exception) {
            // Ignore transient buffer access issues
        }
    }

    private fun drawQuad(
        matrix: FloatArray,
        aspectMatrix: FloatArray,
        falseColor: Int = 0,
        lutPreset: Int = 0
    ) {
        GLES20.glUseProgram(programId)

        GLES20.glUniformMatrix4fv(uSTMatrixLoc, 1, false, matrix, 0)
        GLES20.glUniformMatrix4fv(uAspectMatrixLoc, 1, false, aspectMatrix, 0)
        GLES20.glUniform1i(uColorModeLoc, currentColorMode)
        if (uInputRangeModeLoc != -1) {
            GLES20.glUniform1i(uInputRangeModeLoc, effectiveInputRangeMode)
        }
        if (uFalseColorLoc != -1) {
            GLES20.glUniform1i(uFalseColorLoc, falseColor)
        }
        if (uLutPresetLoc != -1) {
            GLES20.glUniform1i(uLutPresetLoc, lutPreset)
        }
        if (uLutIntensityLoc != -1) {
            GLES20.glUniform1f(uLutIntensityLoc, lutIntensity)
        }
        if (uDebandLoc != -1) {
            GLES20.glUniform1i(uDebandLoc, if (isDebandEnabled) 1 else 0)
        }
        if (uCinemaIspLoc != -1) {
            GLES20.glUniform1i(uCinemaIspLoc, if (isCinemaIspEnabled) 1 else 0)
        }
        if (uIsoLoc != -1) {
            GLES20.glUniform1i(uIsoLoc, lastKnownHardwareIso)
        }
        if (uMaxIsoLoc != -1) {
            GLES20.glUniform1i(uMaxIsoLoc, sensorMaxIso)
        }
        if (uFrameSeedLoc != -1) {
            GLES20.glUniform1f(uFrameSeedLoc, currentFrameSeed)
        }
        if (uTexelSizeLoc != -1) {
            val tw = maxOf(1, streamWidth).toFloat()
            val th = maxOf(1, streamHeight).toFloat()
            GLES20.glUniform2f(uTexelSizeLoc, 1.0f / tw, 1.0f / th)
        }
        if (uExposureTrimLoc != -1) {
            GLES20.glUniform1f(uExposureTrimLoc, exposureTrim)
        }
        if (uExposureSmoothGainLoc != -1) {
            GLES20.glUniform1f(uExposureSmoothGainLoc, exposureSmoothGain)
        }
        if (uHardwareFlatTonemapLoc != -1) {
            GLES20.glUniform1i(
                uHardwareFlatTonemapLoc,
                if (isHardwareFlatTonemapEnabled && effectiveInputRangeMode == 0) 1 else 0
            )
        }

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        if (sTextureLoc != -1) {
            GLES20.glUniform1i(sTextureLoc, 0)
        }

        // Unconditionally bind GL_TEXTURE_3D on dedicated unit GL_TEXTURE2 (even when LUT == OFF)
        // so Mali-G715 GLES 3.0 never sees sampler3D uLut3D colliding with samplerExternalOES on unit 0.
        if (lut3DTextureId != 0) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lut3DTextureId)
            if (uLut3DLoc != -1) {
                GLES20.glUniform1i(uLut3DLoc, 2)
            }
        }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)

        GLES20.glEnableVertexAttribArray(aPositionLoc)
        GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)

        GLES20.glEnableVertexAttribArray(aTextureCoordLoc)
        GLES20.glVertexAttribPointer(aTextureCoordLoc, 2, GLES20.GL_FLOAT, false, 0, texCoordBuffer)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(aPositionLoc)
        GLES20.glDisableVertexAttribArray(aTextureCoordLoc)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    }

    private fun drawBlitQuad(texId: Int, texMatrix: FloatArray) {
        GLES20.glUseProgram(blitProgramId)
        GLES20.glUniformMatrix4fv(blitUTexMatrixLoc, 1, false, texMatrix, 0)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
        GLES20.glUniform1i(blitSFboTextureLoc, 0)

        GLES20.glEnableVertexAttribArray(blitAPositionLoc)
        GLES20.glVertexAttribPointer(blitAPositionLoc, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)

        GLES20.glEnableVertexAttribArray(blitATextureCoordLoc)
        GLES20.glVertexAttribPointer(blitATextureCoordLoc, 2, GLES20.GL_FLOAT, false, 0, texCoordBuffer)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(blitAPositionLoc)
        GLES20.glDisableVertexAttribArray(blitATextureCoordLoc)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
    }

    private fun submitEncoderFrame(eSurf: EGLSurface) {
        val nowNs = System.nanoTime()
        val frameDurationNs = 1_000_000_000L / maxOf(1, targetFps)

        if (recordingStartNs < 0L) {
            recordingStartNs = nowNs
            recordedFrameIndex = 0L
            lastInputFrameTimeNs = nowNs
            onFirstEncoderFrame?.invoke(recordingStartNs)
        } else {
            val deltaNs = nowNs - lastInputFrameTimeNs
            lastInputFrameTimeNs = nowNs
            if (deltaNs > 1.7 * frameDurationNs) {
                val droppedSteps = Math.round(deltaNs.toDouble() / frameDurationNs.toDouble()).toLong().coerceAtLeast(2L)
                recordedFrameIndex += droppedSteps
            } else {
                recordedFrameIndex += 1L
            }
        }

        val ptsNs = recordedFrameIndex * frameDurationNs
        EGLExt.eglPresentationTimeANDROID(eglDisplay, eSurf, ptsNs)
        EGL14.eglSwapBuffers(eglDisplay, eSurf)
    }

    private fun invalidateDefaultDepthStencil() {
        if (isGles3) {
            GLES30.glInvalidateFramebuffer(GLES30.GL_FRAMEBUFFER, 2, invalidateDefaultAttachments, 0)
        }
    }

    private fun ensureFbo(width: Int, height: Int): Boolean {
        if (!isGles3 || width <= 0 || height <= 0) return false
        if (fboId != 0 && fboTexId != 0 && fboWidth == width && fboHeight == height) {
            return true
        }
        destroyFbo()

        val texIds = IntArray(1)
        GLES20.glGenTextures(1, texIds, 0)
        val tex = texIds[0]
        if (tex == 0) return false

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES30.glTexImage2D(
            GLES20.GL_TEXTURE_2D,
            0,
            GLES30.GL_RGB10_A2,
            width,
            height,
            0,
            GLES20.GL_RGBA,
            GLES30.GL_UNSIGNED_INT_2_10_10_10_REV,
            null
        )

        val fboIds = IntArray(1)
        GLES20.glGenFramebuffers(1, fboIds, 0)
        val fbo = fboIds[0]
        if (fbo == 0) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
            GLES20.glDeleteTextures(1, texIds, 0)
            return false
        }

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER,
            GLES20.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D,
            tex,
            0
        )

        val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)

        if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
            Log.w(TAG, "GL_RGB10_A2 FBO incomplete: status=0x${Integer.toHexString(status)}")
            GLES20.glDeleteFramebuffers(1, fboIds, 0)
            GLES20.glDeleteTextures(1, texIds, 0)
            return false
        }

        fboId = fbo
        fboTexId = tex
        fboWidth = width
        fboHeight = height
        Log.i(TAG, "Created 10-bit GL_RGB10_A2 FBO (${width}x${height})")
        return true
    }

    private fun destroyFbo() {
        if (fboId != 0) {
            GLES20.glDeleteFramebuffers(1, intArrayOf(fboId), 0)
            fboId = 0
        }
        if (fboTexId != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(fboTexId), 0)
            fboTexId = 0
        }
        fboWidth = 0
        fboHeight = 0
    }

    private fun checkGlError() {
        val error = GLES20.glGetError()
        if (error != GLES20.GL_NO_ERROR) {
            Log.e(TAG, "initShaders: glError 0x${Integer.toHexString(error)}")
        }
    }

    private fun destroyPreviewSurface() {
        previewEglSurface?.let {
            if (it != EGL14.EGL_NO_SURFACE) {
                try {
                    if (dummyPbufferSurface != EGL14.EGL_NO_SURFACE) {
                        EGL14.eglMakeCurrent(eglDisplay, dummyPbufferSurface, dummyPbufferSurface, eglContext)
                    } else {
                        EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    }
                    EGL14.eglDestroySurface(eglDisplay, it)
                } catch (e: Throwable) {
                    Log.w(TAG, "Error destroying preview EGLSurface", e)
                }
            }
            previewEglSurface = null
        }
        currentEglColorspace = -1
    }

    private fun destroyEncoderSurface() {
        encoderEglSurface?.let {
            if (it != EGL14.EGL_NO_SURFACE) {
                try {
                    if (dummyPbufferSurface != EGL14.EGL_NO_SURFACE) {
                        EGL14.eglMakeCurrent(eglDisplay, dummyPbufferSurface, dummyPbufferSurface, eglContext)
                    } else {
                        EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    }
                    EGL14.eglDestroySurface(eglDisplay, it)
                } catch (e: Throwable) {
                    Log.w(TAG, "Error destroying encoder EGLSurface", e)
                }
            }
            encoderEglSurface = null
        }
        recordingStartNs = -1L
        recordedFrameIndex = 0L
        lastInputFrameTimeNs = -1L
    }

    fun release() {
        hasLoggedFirstFrame = false
        val handler = glHandler
        if (handler != null) {
            handler.post {
                try {
                    performanceHintSession?.close()
                } catch (_: Throwable) {}
                performanceHintSession = null
                destroyPreviewSurface()
                destroyEncoderSurface()
                destroyFbo()

                if (dummyPbufferSurface != EGL14.EGL_NO_SURFACE) {
                    try {
                        EGL14.eglDestroySurface(eglDisplay, dummyPbufferSurface)
                    } catch (_: Throwable) {}
                    dummyPbufferSurface = EGL14.EGL_NO_SURFACE
                }

                if (programId != 0) {
                    GLES20.glDeleteProgram(programId)
                    programId = 0
                }

                if (blitProgramId != 0) {
                    GLES20.glDeleteProgram(blitProgramId)
                    blitProgramId = 0
                }

                if (oesTextureId != 0) {
                    GLES20.glDeleteTextures(1, intArrayOf(oesTextureId), 0)
                    oesTextureId = 0
                }

                if (lut3DTextureId != 0) {
                    GLES20.glDeleteTextures(1, intArrayOf(lut3DTextureId), 0)
                    lut3DTextureId = 0
                }

                surfaceTexture?.release()
                surfaceTexture = null

                inputSurface?.release()
                inputSurface = null

                if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    if (eglContext != EGL14.EGL_NO_CONTEXT) {
                        EGL14.eglDestroyContext(eglDisplay, eglContext)
                        eglContext = EGL14.EGL_NO_CONTEXT
                    }
                    EGL14.eglTerminate(eglDisplay)
                    eglDisplay = EGL14.EGL_NO_DISPLAY
                }

                isReady = false
            }
        }
    }
}
