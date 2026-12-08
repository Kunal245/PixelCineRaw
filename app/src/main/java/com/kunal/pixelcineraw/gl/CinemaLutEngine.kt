package com.kunal.pixelcineraw.gl

import java.util.EnumMap
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Cinema-grade 3D LUT presets powered by hardware GL_TEXTURE_3D trilinear filtering.
 */
enum class CinemaLutPreset(
    val shaderId: Int,
    val label: String,
    val shortLabel: String,
    val description: String
) {
    OFF(
        shaderId = 0,
        label = "OFF",
        shortLabel = "OFF",
        description = "Passthrough / Native Sensor Profile"
    ),
    MODERN_CINE(
        shaderId = 1,
        label = "MODERN CINE",
        shortLabel = "MODERN",
        description = "Alexa 35 / Venice 2 inspired lush color density & slate blacks"
    ),
    ARRI_K1S1(
        shaderId = 2,
        label = "ARRI K1S1",
        shortLabel = "K1S1",
        description = "Alexa Classic Rec.709 filmic roll-off & creamy skin tones"
    ),
    KODAK_2383(
        shaderId = 3,
        label = "KODAK 2383",
        shortLabel = "2383",
        description = "35mm theatrical print film with warm highlights & teal shadows"
    ),
    TEAL_ORANGE(
        shaderId = 4,
        label = "TEAL & ORANGE",
        shortLabel = "TEAL",
        description = "Blockbuster cyan-teal shadow separation & warm skin tones"
    ),
    BLEACH_BYPASS(
        shaderId = 5,
        label = "BLEACH BYPASS",
        shortLabel = "BLEACH",
        description = "Gritty silver-retention high contrast with deep charcoal blacks"
    ),
    TOKYO_NOIR(
        shaderId = 6,
        label = "TOKYO NOIR",
        shortLabel = "NOIR",
        description = "Night-cinema midnight-blue shadows & neon highlight roll-off"
    ),
    GOLDEN_HOUR(
        shaderId = 7,
        label = "PORTRA 400",
        shortLabel = "PORTRA",
        description = "Warm indie portrait film with pastel highlights & honey mids"
    );

    companion object {
        fun fromLegacyName(name: String?): CinemaLutPreset? {
            if (name.isNullOrBlank()) return null
            return when (name) {
                "REC709_NATURAL" -> ARRI_K1S1
                "CINEMA_TEAL" -> TEAL_ORANGE
                else -> entries.firstOrNull { it.name == name }
            }
        }
    }
}

/**
 * Procedural 33x33x33 3D LUT generator & GL_RGB10_A2 packer.
 *
 * Generates exact R-fastest, G-middle, B-slowest 3D lattice data (35,937 entries)
 * packed into 10-bit RGB10_A2 ints (140 KB total) for single-fetch hardware
 * trilinear interpolation on Mali-G715 / OpenGL ES 3.0+.
 */
object CinemaLutEngine {

    const val LUT_SIZE = 33
    private const val LUT_STEPS = LUT_SIZE - 1 // 32

    private val lutCache = EnumMap<CinemaLutPreset, IntArray>(CinemaLutPreset::class.java)

    @Synchronized
    fun getOrBuildPackedLut(preset: CinemaLutPreset): IntArray {
        lutCache[preset]?.let { return it }
        val built = buildPackedLut(preset)
        lutCache[preset] = built
        return built
    }

    fun buildPackedLut(preset: CinemaLutPreset): IntArray {
        val total = LUT_SIZE * LUT_SIZE * LUT_SIZE
        val packed = IntArray(total)
        val out = FloatArray(3)
        var idx = 0

        for (bIdx in 0 until LUT_SIZE) {
            val b = bIdx.toFloat() / LUT_STEPS
            for (gIdx in 0 until LUT_SIZE) {
                val g = gIdx.toFloat() / LUT_STEPS
                for (rIdx in 0 until LUT_SIZE) {
                    val r = rIdx.toFloat() / LUT_STEPS
                    evaluatePreset(preset, r, g, b, out)
                    packed[idx++] = packRgb10A2(out[0], out[1], out[2])
                }
            }
        }
        return packed
    }

    /**
     * Converts a parsed .cube LUT into packed GL_RGB10_A2 ints (resampling to 33^3 if needed).
     */
    fun buildPackedLutFromCube(cube: CubeLut): IntArray {
        val srcSize = cube.size
        val src = cube.data
        if (srcSize == LUT_SIZE) {
            val total = LUT_SIZE * LUT_SIZE * LUT_SIZE
            val packed = IntArray(total)
            for (i in 0 until total) {
                val base = i * 3
                packed[i] = packRgb10A2(src[base], src[base + 1], src[base + 2])
            }
            return packed
        }

        // Resample arbitrary cube size -> 33x33x33 via CPU trilinear interpolation
        val total = LUT_SIZE * LUT_SIZE * LUT_SIZE
        val packed = IntArray(total)
        val maxIdx = (srcSize - 1).toFloat()
        var outIdx = 0
        for (bIdx in 0 until LUT_SIZE) {
            val fb = (bIdx.toFloat() / LUT_STEPS) * maxIdx
            val b0 = fb.toInt().coerceIn(0, srcSize - 1)
            val b1 = (b0 + 1).coerceIn(0, srcSize - 1)
            val tb = fb - b0
            for (gIdx in 0 until LUT_SIZE) {
                val fg = (gIdx.toFloat() / LUT_STEPS) * maxIdx
                val g0 = fg.toInt().coerceIn(0, srcSize - 1)
                val g1 = (g0 + 1).coerceIn(0, srcSize - 1)
                val tg = fg - g0
                for (rIdx in 0 until LUT_SIZE) {
                    val fr = (rIdx.toFloat() / LUT_STEPS) * maxIdx
                    val r0 = fr.toInt().coerceIn(0, srcSize - 1)
                    val r1 = (r0 + 1).coerceIn(0, srcSize - 1)
                    val tr = fr - r0

                    val rOut = trilinearSampleChannel(src, srcSize, r0, r1, g0, g1, b0, b1, tr, tg, tb, 0)
                    val gOut = trilinearSampleChannel(src, srcSize, r0, r1, g0, g1, b0, b1, tr, tg, tb, 1)
                    val bOut = trilinearSampleChannel(src, srcSize, r0, r1, g0, g1, b0, b1, tr, tg, tb, 2)
                    packed[outIdx++] = packRgb10A2(rOut, gOut, bOut)
                }
            }
        }
        return packed
    }

    private fun trilinearSampleChannel(
        data: FloatArray,
        size: Int,
        r0: Int, r1: Int,
        g0: Int, g1: Int,
        b0: Int, b1: Int,
        tr: Float, tg: Float, tb: Float,
        c: Int
    ): Float {
        fun at(r: Int, g: Int, b: Int): Float = data[((b * size + g) * size + r) * 3 + c]
        val c000 = at(r0, g0, b0)
        val c100 = at(r1, g0, b0)
        val c010 = at(r0, g1, b0)
        val c110 = at(r1, g1, b0)
        val c001 = at(r0, g0, b1)
        val c101 = at(r1, g0, b1)
        val c011 = at(r0, g1, b1)
        val c111 = at(r1, g1, b1)

        val c00 = c000 + (c100 - c000) * tr
        val c10 = c010 + (c110 - c010) * tr
        val c01 = c001 + (c101 - c001) * tr
        val c11 = c011 + (c111 - c011) * tr

        val c0 = c00 + (c10 - c00) * tg
        val c1 = c01 + (c11 - c01) * tg
        return c0 + (c1 - c0) * tb
    }

    private fun packRgb10A2(r: Float, g: Float, b: Float): Int {
        val r10 = (r.coerceIn(0f, 1f) * 1023f).roundToInt().coerceIn(0, 1023)
        val g10 = (g.coerceIn(0f, 1f) * 1023f).roundToInt().coerceIn(0, 1023)
        val b10 = (b.coerceIn(0f, 1f) * 1023f).roundToInt().coerceIn(0, 1023)
        return (3 shl 30) or (b10 shl 20) or (g10 shl 10) or r10
    }

    private fun evaluatePreset(
        preset: CinemaLutPreset,
        rIn: Float,
        gIn: Float,
        bIn: Float,
        out: FloatArray
    ) {
        if (preset == CinemaLutPreset.OFF) {
            out[0] = rIn
            out[1] = gIn
            out[2] = bIn
            return
        }

        // Convert perceptual Rec.709 input -> linear Rec.709 working space
        var r = srgbToLin(rIn)
        var g = srgbToLin(gIn)
        var b = srgbToLin(bIn)

        val yIn = luma709(r, g, b)
        if (yIn <= 1e-6f) {
            out[0] = 0f
            out[1] = 0f
            out[2] = 0f
            return
        }

        // Common chroma & skin detection helpers in linear Rec.709
        val maxC = max(r, max(g, b))
        val minC = min(r, min(g, b))
        val sat = if (maxC > 1e-5f) (maxC - minC) / maxC else 0f
        val skinMask = computeSkinWeight709(r, g, b, yIn, sat)

        when (preset) {
            CinemaLutPreset.MODERN_CINE -> {
                // Alexa 35 / Sony Venice 2 inspired Modern Theatrical Cinema:
                // 1. Filmic S-curve with anchored 0.000 blacks, velvety lower-mids, crisp highlight shoulder
                val yCurve = filmicCurve(yIn, blackToe = 0.014f, toeStrength = 0.14f, midLift = 0.08f, shoulder = 0.16f)
                val scale = yCurve / yIn
                r *= scale
                g *= scale
                b *= scale

                // 2. Subtractive chromatic density (deepens midtone/shadow richness without neon clipping)
                val chromaMask = smoothstep(0.05f, 0.22f, sat) * (1f - 0.55f * smoothstep(0.65f, 0.95f, sat))
                val densityDarken = 1f - 0.065f * sat * sat * smoothstep(0.03f, 0.25f, yCurve)
                val satBoost = 1f + (0.20f * (1f - skinMask * 0.72f) + 0.05f * skinMask) * chromaMask
                val yDen = luma709(r, g, b) * densityDarken
                r = max(0f, yDen + (r * densityDarken - yDen) * satBoost)
                g = max(0f, yDen + (g * densityDarken - yDen) * satBoost)
                b = max(0f, yDen + (b * densityDarken - yDen) * satBoost)

                // 3. Organic hue polish: deeper foliage emerald + warm crisp highlight kiss + clean slate blacks
                val greenMask = smoothstep(0.03f, 0.12f, g - max(r, b) * 0.88f) * smoothstep(0.03f, 0.20f, yCurve)
                g *= (1f - 0.04f * greenMask)
                r *= (1f - 0.03f * greenMask)

                val hiWarm = smoothstep(0.45f, 0.85f, yCurve) * (1f - smoothstep(0.92f, 1.0f, yCurve))
                r *= (1f + 0.018f * hiWarm)
                b *= (1f - 0.014f * hiWarm)

                // Keep deep shadow tint strictly neutral-slate
                val shadowNeutral = (1f - smoothstep(0.005f, 0.04f, yCurve)) * 0.35f
                val yFinal = luma709(r, g, b)
                r = lerp(r, yFinal, shadowNeutral)
                g = lerp(g, yFinal, shadowNeutral)
                b = lerp(b, yFinal, shadowNeutral)
            }

            CinemaLutPreset.ARRI_K1S1 -> {
                // Alexa Classic Rec.709 K1S1: creamy shoulder roll-off, natural flesh tones, deep foliage
                val yCurve = filmicCurve(yIn, blackToe = 0.012f, toeStrength = 0.08f, midLift = 0.05f, shoulder = 0.28f)
                val scale = yCurve / yIn
                r *= scale
                g *= scale
                b *= scale

                // Creamy skin stabilization + gentle highlight saturation restraint
                val hiDesat = 1f - 0.14f * smoothstep(0.62f, 0.96f, yCurve)
                val satGain = (1f + 0.08f * (1f - skinMask) * smoothstep(0.06f, 0.24f, sat)) * hiDesat
                val yCur = luma709(r, g, b)
                r = max(0f, yCur + (r - yCur) * satGain)
                g = max(0f, yCur + (g - yCur) * satGain)
                b = max(0f, yCur + (b - yCur) * satGain)

                // Organic foliage greens (tame digital lime-green toward natural pine/olive)
                val foliageMask = smoothstep(0.02f, 0.12f, g - b) * smoothstep(0.03f, 0.18f, yCurve) * (1f - skinMask)
                g *= (1f - 0.05f * foliageMask)
                b += 0.012f * g * foliageMask

                // Gentle cool-neutral shadow anchor
                val shBias = smoothstep(0.006f, 0.04f, yCurve) * (1f - smoothstep(0.10f, 0.28f, yCurve))
                r -= 0.003f * shBias
                b += 0.004f * shBias
            }

            CinemaLutPreset.KODAK_2383 -> {
                // 35mm Print Emulation: punchy silver-halide contrast, cyan-teal shadows, warm golden highlights
                val yCurve = filmicCurve(yIn, blackToe = 0.020f, toeStrength = 0.22f, midLift = 0.04f, shoulder = 0.20f)
                val scale = yCurve / yIn
                r *= scale
                g *= scale
                b *= scale

                // Subtractive print-dye density (+16% rich primaries)
                val yCur = luma709(r, g, b)
                val density = 1f - 0.075f * sat * sat * smoothstep(0.03f, 0.30f, yCur)
                val satPrint = 1f + 0.16f * smoothstep(0.04f, 0.20f, sat) * (1f - 0.45f * smoothstep(0.70f, 0.95f, sat))
                r = max(0f, yCur * density + (r * density - yCur * density) * satPrint)
                g = max(0f, yCur * density + (g * density - yCur * density) * satPrint)
                b = max(0f, yCur * density + (b * density - yCur * density) * satPrint)

                // Classic 2383 split tone: teal-slate shadows + warm amber-cream highlights (black 0.000 anchored)
                val shMask = smoothstep(0.006f, 0.045f, yCur) * (1f - smoothstep(0.14f, 0.38f, yCur))
                val hiMask = smoothstep(0.32f, 0.78f, yCur) * (1f - smoothstep(0.94f, 1.0f, yCur))
                r = max(0f, r - 0.014f * shMask + 0.026f * hiMask)
                g = max(0f, g + 0.005f * shMask + 0.010f * hiMask)
                b = max(0f, b + 0.018f * shMask - 0.024f * hiMask)
            }

            CinemaLutPreset.TEAL_ORANGE -> {
                // Hollywood Blockbuster: cyan-teal shadows & lower-mids paired with warm protected skin & amber highlights
                val yCurve = filmicCurve(yIn, blackToe = 0.016f, toeStrength = 0.18f, midLift = 0.06f, shoulder = 0.18f)
                val scale = yCurve / yIn
                r *= scale
                g *= scale
                b *= scale

                val yCur = luma709(r, g, b)
                val shMask = smoothstep(0.006f, 0.045f, yCur) * (1f - smoothstep(0.18f, 0.44f, yCur)) * (1f - skinMask * 0.85f)
                val hiMask = smoothstep(0.28f, 0.72f, yCur) * (1f - smoothstep(0.94f, 1.0f, yCur))
                val warmSkin = max(hiMask, skinMask * smoothstep(0.04f, 0.16f, yCur))

                r = max(0f, r - 0.036f * shMask + 0.034f * warmSkin)
                g = max(0f, g + 0.014f * shMask + 0.012f * warmSkin)
                b = max(0f, b + 0.042f * shMask - 0.036f * warmSkin)

                val yAfter = luma709(r, g, b)
                val satGain = 1f + 0.15f * smoothstep(0.05f, 0.25f, sat) * (1f - 0.50f * skinMask)
                r = max(0f, yAfter + (r - yAfter) * satGain)
                g = max(0f, yAfter + (g - yAfter) * satGain)
                b = max(0f, yAfter + (b - yAfter) * satGain)
            }

            CinemaLutPreset.BLEACH_BYPASS -> {
                // Silver-retention high contrast + muted desaturated midtones + deep charcoal blacks
                val yCurve = filmicCurve(yIn, blackToe = 0.028f, toeStrength = 0.34f, midLift = -0.02f, shoulder = 0.12f)
                val scale = yCurve / yIn
                r *= scale
                g *= scale
                b *= scale

                val yCur = luma709(r, g, b)
                // Keep subtle red/rust retention while strongly desaturating midtones
                val redPreserve = smoothstep(0.02f, 0.15f, r - max(g, b)) * 0.18f
                val bleachKeep = 0.44f + redPreserve
                r = max(0f, yCur + (r - yCur) * bleachKeep)
                g = max(0f, yCur + (g - yCur) * bleachKeep)
                b = max(0f, yCur + (b - yCur) * bleachKeep)

                // Cool steel-silver shadow hint
                val shMask = smoothstep(0.008f, 0.05f, yCur) * (1f - smoothstep(0.18f, 0.45f, yCur))
                b = max(0f, b + 0.008f * shMask)
                r = max(0f, r - 0.004f * shMask)
            }

            CinemaLutPreset.TOKYO_NOIR -> {
                // Night cinema: deep midnight-blue shadows + controlled cyan/magenta neon highlight roll-off
                val yCurve = filmicCurve(yIn, blackToe = 0.018f, toeStrength = 0.20f, midLift = 0.02f, shoulder = 0.26f)
                val scale = yCurve / yIn
                r *= scale
                g *= scale
                b *= scale

                val yCur = luma709(r, g, b)
                // Midnight indigo shadow grade (black 0.000 preserved)
                val shMask = smoothstep(0.005f, 0.045f, yCur) * (1f - smoothstep(0.18f, 0.44f, yCur)) * (1f - skinMask * 0.70f)
                r = max(0f, r - 0.018f * shMask)
                g = max(0f, g - 0.002f * shMask)
                b = max(0f, b + 0.034f * shMask)

                // Cool cyan shift on foliage/greens & neon highlight protection
                val greenShift = smoothstep(0.02f, 0.14f, g - r) * smoothstep(0.04f, 0.20f, yCur)
                g *= (1f - 0.04f * greenShift)
                b += 0.025f * g * greenShift

                // Subtle magenta-cyan neon highlight softening
                val hiNeon = smoothstep(0.55f, 0.92f, yCur)
                val yNeon = luma709(r, g, b)
                val neonSat = 1f - 0.16f * hiNeon
                r = max(0f, yNeon + (r - yNeon) * neonSat)
                g = max(0f, yNeon + (g - yNeon) * neonSat)
                b = max(0f, yNeon + (b - yNeon) * neonSat)
            }

            CinemaLutPreset.GOLDEN_HOUR -> {
                // Portra 400: airy open shadow latitude, soft pastel highlight roll-off, warm honey mids & peach skin
                val yCurve = filmicCurve(yIn, blackToe = 0.008f, toeStrength = 0.04f, midLift = 0.10f, shoulder = 0.30f)
                val scale = yCurve / yIn
                r *= scale
                g *= scale
                b *= scale

                val yCur = luma709(r, g, b)
                val midWarm = smoothstep(0.015f, 0.10f, yCur) * (1f - smoothstep(0.75f, 0.98f, yCur))
                r = max(0f, r + 0.022f * midWarm)
                g = max(0f, g + 0.009f * midWarm)
                b = max(0f, b - 0.016f * midWarm)

                // Pastel highlight roll-off & warm skin glow
                val yAfter = luma709(r, g, b)
                val pastelMask = 1f - 0.14f * smoothstep(0.60f, 0.95f, yAfter)
                val satGain = (1f + 0.10f * smoothstep(0.05f, 0.25f, sat) * (1f - 0.35f * skinMask)) * pastelMask
                r = max(0f, yAfter + (r - yAfter) * satGain)
                g = max(0f, yAfter + (g - yAfter) * satGain)
                b = max(0f, yAfter + (b - yAfter) * satGain)
            }

            else -> {}
        }

        // Soft gamut clamp & encode back to perceptual Rec.709 [0, 1]
        out[0] = linToSrgb(r)
        out[1] = linToSrgb(g)
        out[2] = linToSrgb(b)
    }

    private fun filmicCurve(
        y: Float,
        blackToe: Float,
        toeStrength: Float,
        midLift: Float,
        shoulder: Float
    ): Float {
        if (y <= 1e-6f) return 0f
        // Anchored black toe suppression (keeps 0.000 exact)
        val toeMask = smoothstep(0.002f, blackToe, y) * (1f - smoothstep(blackToe, blackToe * 3.5f, y))
        // Luminous midtone lift/curve
        val midMask = smoothstep(blackToe * 2.2f, 0.22f, y) * (1f - smoothstep(0.45f, 0.80f, y))
        var outY = y * (1f - toeStrength * toeMask + midLift * midMask)
        // Smooth highlight shoulder roll-off above 0.72
        if (outY > 0.72f) {
            val over = outY - 0.72f
            val headroom = 0.28f
            outY = 0.72f + (headroom * over) / (headroom + over * shoulder * 2.4f)
        }
        return outY.coerceIn(0f, 1f)
    }

    private fun computeSkinWeight709(r: Float, g: Float, b: Float, y: Float, sat: Float): Float {
        if (r <= g || y <= 0.015f) return 0f
        val dx = r - g
        val dy = b - g
        val hue = atan2(dy, dx)
        val targetHue = -0.68f
        val hueDist = abs(hue - targetHue)
        val hueMask = 1f - smoothstep(0.18f, 0.56f, hueDist)
        val lumaMask = smoothstep(0.015f, 0.06f, y) * (1f - smoothstep(0.70f, 0.96f, y))
        val satMask = smoothstep(0.08f, 0.24f, sat) * (1f - smoothstep(0.68f, 0.90f, sat))
        return (hueMask * lumaMask * satMask).coerceIn(0f, 1f)
    }

    private fun luma709(r: Float, g: Float, b: Float): Float =
        0.2126f * r + 0.7152f * g + 0.0722f * b

    private fun srgbToLin(c: Float): Float =
        c.coerceIn(0f, 1f).pow(2.2f)

    private fun linToSrgb(c: Float): Float =
        c.coerceIn(0f, 1f).pow(1f / 2.2f)

    private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        if (edge1 <= edge0) return if (x >= edge1) 1f else 0f
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t
}
