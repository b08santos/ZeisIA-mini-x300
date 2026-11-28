package com.example.ai

import android.graphics.Bitmap
import android.graphics.Color
import com.example.domain.EnhancementPreset
import com.example.domain.LensProfile
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Flagship-grade multi-scale computational ISP refinement stage tuned for maximum crispness
 * on architecture, foliage, signs, and macro subjects while protecting flat skies:
 * 1. Edge-activity mask separating flat skies/clouds from high-structure regions
 * 2. LUT-accelerated edge-preserving luma denoise + gentle chroma smoothing
 * 3. Ringing-free Richardson-Lucy optical deconvolution (reverses lens/crop PSF blur)
 * 4. Multi-scale DoG + directional micro-contrast & haze-cutting local contrast (grid CLAHE)
 * 5. Contrast Adaptive Sharpening (CAS) gated by sky-safe structure mask
 * 6. Filmic black-point & highlight-safe S-curve LUT + balanced color vibrance
 */
object FlagshipImageEnhancer {

  fun enhance(
    source: Bitmap,
    zoomRatio: Float,
    preset: EnhancementPreset,
    neuralSrApplied: Boolean = false,
    lensProfile: LensProfile = LensProfile.TELEPHOTO,
  ): Bitmap {
    val width = source.width
    val height = source.height
    val count = width * height
    if (width < 8 || height < 8) return source

    val pixels = IntArray(count)
    source.getPixels(pixels, 0, width, 0, 0, width, height)

    val yPlane = FloatArray(count)
    val cbPlane = FloatArray(count)
    val crPlane = FloatArray(count)

    for (i in 0 until count) {
      val p = pixels[i]
      val r = ((p ushr 16) and 0xFF).toFloat()
      val g = ((p ushr 8) and 0xFF).toFloat()
      val b = (p and 0xFF).toFloat()
      yPlane[i] = 0.299f * r + 0.587f * g + 0.114f * b
      cbPlane[i] = -0.168736f * r - 0.331264f * g + 0.5f * b
      crPlane[i] = 0.5f * r - 0.418688f * g - 0.081312f * b
    }

    val zoomFactor = ((zoomRatio - 1f) / 20f).coerceIn(0f, 1f)

    // Compute flat-region / sky-protection mask so buildings/foliage/text pop hard while skies stay 100% clean
    val structureMask = buildStructureActivityMask(yPlane, width, height)

    // 1. Edge-preserving denoise on raw shots; preserve full Real-ESRGAN+ neural lines when SR ran
    val cleanY = if (neuralSrApplied) {
      yPlane
    } else {
      val denoiseStrength = when (preset) {
        EnhancementPreset.NATURAL -> 0.24f + 0.15f * zoomFactor
        EnhancementPreset.ULTRA_SHARP -> 0.30f + 0.18f * zoomFactor
        EnhancementPreset.TEXT_DETAIL -> 0.34f + 0.20f * zoomFactor
      }
      bilateralLuma3x3Fast(yPlane, width, height, sigmaRange = 8.5f + 6.5f * denoiseStrength)
    }

    val cleanCb = boxBlur3x3(cbPlane, width, height)
    val cleanCr = boxBlur3x3(crPlane, width, height)

    // 2. Telephoto haze-cutting local contrast (8x8 tile-interpolated CLAHE-style depth)
    val localContrastAmount = when (preset) {
      EnhancementPreset.NATURAL -> 0.16f + 0.08f * zoomFactor
      EnhancementPreset.ULTRA_SHARP -> 0.30f + 0.14f * zoomFactor
      EnhancementPreset.TEXT_DETAIL -> 0.36f + 0.14f * zoomFactor
    }
    val hazeClearedY = applyLocalTileContrast(
      src = cleanY,
      structureMask = structureMask,
      width = width,
      height = height,
      strength = localContrastAmount,
    )

    // 3. Multi-iteration Richardson-Lucy Optical Deconvolution (masked by sky protection)
    val rlIterations = if (neuralSrApplied) {
      when (preset) {
        EnhancementPreset.NATURAL -> 1
        EnhancementPreset.ULTRA_SHARP -> 2
        EnhancementPreset.TEXT_DETAIL -> 3
      }
    } else {
      when (preset) {
        EnhancementPreset.NATURAL -> 2
        EnhancementPreset.ULTRA_SHARP -> 3
        EnhancementPreset.TEXT_DETAIL -> 4
      }
    }
    val rlBlend = if (neuralSrApplied) {
      when (preset) {
        EnhancementPreset.NATURAL -> 0.44f
        EnhancementPreset.ULTRA_SHARP -> 0.72f
        EnhancementPreset.TEXT_DETAIL -> 0.86f
      }
    } else {
      when (preset) {
        EnhancementPreset.NATURAL -> 0.60f + 0.14f * zoomFactor
        EnhancementPreset.ULTRA_SHARP -> 0.82f + 0.13f * zoomFactor
        EnhancementPreset.TEXT_DETAIL -> 0.94f
      }
    }.coerceIn(0f, 0.96f)

    val deconvolvedY = deconvolveLumaRL(
      src = hazeClearedY,
      width = width,
      height = height,
      iterations = rlIterations,
      blendStrength = rlBlend,
    )

    // 4. Multi-scale DoG micro-contrast (fine 3x3 + medium 5x5 structural clarity)
    val macroBoost = if (lensProfile == LensProfile.MACRO_TELE) 0.14f else 0f
    val microContrastStrength = (when (preset) {
      EnhancementPreset.NATURAL -> 0.24f
      EnhancementPreset.ULTRA_SHARP -> 0.46f + 0.10f * zoomFactor
      EnhancementPreset.TEXT_DETAIL -> 0.58f
    } + macroBoost).coerceAtMost(0.72f)
    val texturedY = microContrastDetail(
      src = deconvolvedY,
      structureMask = structureMask,
      width = width,
      height = height,
      strength = microContrastStrength,
    )

    // 5. Contrast Adaptive Sharpening (CAS) with strict overshoot clamping + sky gate
    val casMacroBoost = if (lensProfile == LensProfile.MACRO_TELE) 0.08f else 0f
    val casStrength = (when (preset) {
      EnhancementPreset.NATURAL -> if (neuralSrApplied) 0.42f else 0.48f
      EnhancementPreset.ULTRA_SHARP -> if (neuralSrApplied) 0.74f else 0.82f
      EnhancementPreset.TEXT_DETAIL -> if (neuralSrApplied) 0.90f else 0.95f
    } + casMacroBoost).coerceAtMost(0.98f)
    val sharpY = contrastAdaptiveSharpen(
      src = texturedY,
      structureMask = structureMask,
      width = width,
      height = height,
      strength = casStrength,
    )

    // 6. Filmic black-point & highlight-safe S-curve LUT + balanced vibrance
    val contrastPower = when (preset) {
      EnhancementPreset.NATURAL -> 1.07f
      EnhancementPreset.ULTRA_SHARP -> 1.16f
      EnhancementPreset.TEXT_DETAIL -> 1.24f
    }
    val shadowDepth = when (preset) {
      EnhancementPreset.NATURAL -> 0.02f
      EnhancementPreset.ULTRA_SHARP -> 0.045f
      EnhancementPreset.TEXT_DETAIL -> 0.06f
    }
    val highlightCompress = when (preset) {
      EnhancementPreset.NATURAL -> 0.02f
      EnhancementPreset.ULTRA_SHARP -> 0.038f
      EnhancementPreset.TEXT_DETAIL -> 0.032f
    }
    val toneLut = buildFilmicToneLut(contrastPower, shadowDepth, highlightCompress)

    val vibranceBoost = when (preset) {
      EnhancementPreset.NATURAL -> 1.05f
      EnhancementPreset.ULTRA_SHARP -> 1.14f
      EnhancementPreset.TEXT_DETAIL -> 1.04f
    }

    val outPixels = IntArray(count)
    for (i in 0 until count) {
      val lumaInt = sharpY[i].toInt().coerceIn(0, 255)
      val frac = (sharpY[i] - lumaInt).coerceIn(0f, 1f)
      val nextIdx = min(255, lumaInt + 1)
      val curvedY = toneLut[lumaInt] * (1f - frac) + toneLut[nextIdx] * frac

      val normY = curvedY / 255f
      val chromaDamp = 0.86f + 0.14f * (1f - abs(normY - 0.5f) * 2f)
      val cb = cleanCb[i] * vibranceBoost * chromaDamp
      val cr = cleanCr[i] * vibranceBoost * chromaDamp

      val r = (curvedY + 1.402f * cr + 0.5f).toInt().coerceIn(0, 255)
      val g = (curvedY - 0.344136f * cb - 0.714136f * cr + 0.5f).toInt().coerceIn(0, 255)
      val b = (curvedY + 1.772f * cb + 0.5f).toInt().coerceIn(0, 255)
      outPixels[i] = Color.rgb(r, g, b)
    }

    return Bitmap.createBitmap(outPixels, width, height, Bitmap.Config.ARGB_8888)
  }

  /**
   * Non-destructive flagship color, haze-clearing contrast, and crisp micro-edge finish
   * applied on top of generative cloud outputs so colors pop with DSLR vibrancy (rich foliage,
   * terracotta roofs, crisp whites) without introducing painterly artifacts or sky noise.
   */
  fun polishCloudResult(
    source: Bitmap,
    preset: EnhancementPreset,
    zoomRatio: Float = 10f,
  ): Bitmap {
    val width = source.width
    val height = source.height
    val count = width * height
    if (width < 8 || height < 8) return source

    val pixels = IntArray(count)
    source.getPixels(pixels, 0, width, 0, 0, width, height)

    val yPlane = FloatArray(count)
    val cbPlane = FloatArray(count)
    val crPlane = FloatArray(count)

    for (i in 0 until count) {
      val p = pixels[i]
      val r = ((p ushr 16) and 0xFF).toFloat()
      val g = ((p ushr 8) and 0xFF).toFloat()
      val b = (p and 0xFF).toFloat()
      yPlane[i] = 0.299f * r + 0.587f * g + 0.114f * b
      cbPlane[i] = -0.168736f * r - 0.331264f * g + 0.5f * b
      crPlane[i] = 0.5f * r - 0.418688f * g - 0.081312f * b
    }

    val structureMask = buildStructureActivityMask(yPlane, width, height)
    val zoomFactor = ((zoomRatio - 1f) / 25f).coerceIn(0f, 1f)

    val hazeClearedY = applyLocalTileContrast(
      src = yPlane,
      structureMask = structureMask,
      width = width,
      height = height,
      strength = when (preset) {
        EnhancementPreset.NATURAL -> 0.14f + 0.04f * zoomFactor
        EnhancementPreset.ULTRA_SHARP -> 0.22f + 0.06f * zoomFactor
        EnhancementPreset.TEXT_DETAIL -> 0.26f + 0.06f * zoomFactor
      },
    )

    val sharpY = contrastAdaptiveSharpen(
      src = hazeClearedY,
      structureMask = structureMask,
      width = width,
      height = height,
      strength = when (preset) {
        EnhancementPreset.NATURAL -> 0.24f
        EnhancementPreset.ULTRA_SHARP -> 0.40f
        EnhancementPreset.TEXT_DETAIL -> 0.52f
      },
    )

    val toneLut = buildFilmicToneLut(
      contrastPower = when (preset) {
        EnhancementPreset.NATURAL -> 1.07f
        EnhancementPreset.ULTRA_SHARP -> 1.13f
        EnhancementPreset.TEXT_DETAIL -> 1.16f
      },
      shadowDepth = when (preset) {
        EnhancementPreset.NATURAL -> 0.02f
        EnhancementPreset.ULTRA_SHARP -> 0.038f
        EnhancementPreset.TEXT_DETAIL -> 0.042f
      },
      highlightCompress = 0.028f,
    )

    val vibranceBoost = when (preset) {
      EnhancementPreset.NATURAL -> 1.12f
      EnhancementPreset.ULTRA_SHARP -> 1.18f
      EnhancementPreset.TEXT_DETAIL -> 1.10f
    }

    val outPixels = IntArray(count)
    for (i in 0 until count) {
      val lumaInt = sharpY[i].toInt().coerceIn(0, 255)
      val frac = (sharpY[i] - lumaInt).coerceIn(0f, 1f)
      val nextIdx = min(255, lumaInt + 1)
      val curvedY = toneLut[lumaInt] * (1f - frac) + toneLut[nextIdx] * frac

      val normY = curvedY / 255f
      val chromaDamp = 0.88f + 0.12f * (1f - abs(normY - 0.5f) * 2f)
      val cb = cbPlane[i] * vibranceBoost * chromaDamp
      val cr = crPlane[i] * vibranceBoost * chromaDamp

      val r = (curvedY + 1.402f * cr + 0.5f).toInt().coerceIn(0, 255)
      val g = (curvedY - 0.344136f * cb - 0.714136f * cr + 0.5f).toInt().coerceIn(0, 255)
      val b = (curvedY + 1.772f * cb + 0.5f).toInt().coerceIn(0, 255)
      outPixels[i] = Color.rgb(r, g, b)
    }

    return Bitmap.createBitmap(outPixels, width, height, Bitmap.Config.ARGB_8888)
  }

  /**
   * Halo-free, sharpening-free color & clean white/tone lift for generative AI cloud outputs.
   * Never applies CAS or local contrast clamping (preventing fried edges and crushed dark balconies),
   * gently lifting natural foliage/terracotta vibrancy so results look clean and lively.
   */
  fun gentleCloudColorFinish(
    source: Bitmap,
    preset: EnhancementPreset,
  ): Bitmap {
    val width = source.width
    val height = source.height
    val count = width * height
    if (width < 8 || height < 8) return source

    val vibranceBoost = when (preset) {
      EnhancementPreset.NATURAL -> 1.07f
      EnhancementPreset.ULTRA_SHARP -> 1.13f
      EnhancementPreset.TEXT_DETAIL -> 1.09f
    }
    val gammaLift = when (preset) {
      EnhancementPreset.NATURAL -> 1.02f
      EnhancementPreset.ULTRA_SHARP -> 1.05f
      EnhancementPreset.TEXT_DETAIL -> 1.04f
    }

    val pixels = IntArray(count)
    source.getPixels(pixels, 0, width, 0, 0, width, height)
    val outPixels = IntArray(count)

    for (i in 0 until count) {
      val p = pixels[i]
      val r = ((p ushr 16) and 0xFF).toFloat()
      val g = ((p ushr 8) and 0xFF).toFloat()
      val b = (p and 0xFF).toFloat()

      val y = 0.299f * r + 0.587f * g + 0.114f * b
      val cb = -0.168736f * r - 0.331264f * g + 0.5f * b
      val cr = 0.5f * r - 0.418688f * g - 0.081312f * b

      // Gentle midtone contrast without crushing shadows or clipping sky
      val normY = (y / 255f).coerceIn(0f, 1f)
      val smoothY = ((normY + (gammaLift - 1f) * normY * (1f - normY) * (normY - 0.38f) * 2.2f) * 255f)
        .coerceIn(0f, 255f)

      val chromaDamp = 0.88f + 0.12f * (1f - abs(normY - 0.5f) * 2f)
      val cbs = cb * vibranceBoost * chromaDamp
      val crs = cr * vibranceBoost * chromaDamp

      val nr = (smoothY + 1.402f * crs + 0.5f).toInt().coerceIn(0, 255)
      val ng = (smoothY - 0.344136f * cbs - 0.714136f * crs + 0.5f).toInt().coerceIn(0, 255)
      val nb = (smoothY + 1.772f * cbs + 0.5f).toInt().coerceIn(0, 255)
      outPixels[i] = Color.rgb(nr, ng, nb)
    }

    return Bitmap.createBitmap(outPixels, width, height, Bitmap.Config.ARGB_8888)
  }

  /**
   * Computes a smooth [0.05..1.0] structure activity mask so flat overcast skies & smooth walls
   * stay completely free of grain/halos while roofs, windows, signs, and foliage receive full punch.
   */
  private fun buildStructureActivityMask(
    yPlane: FloatArray,
    width: Int,
    height: Int,
  ): FloatArray {
    val rawGrad = FloatArray(yPlane.size)
    for (y in 1 until height - 1) {
      val rPrev = (y - 1) * width
      val rCurr = y * width
      val rNext = (y + 1) * width
      for (x in 1 until width - 1) {
        val gx = abs(yPlane[rCurr + x + 1] - yPlane[rCurr + x - 1])
        val gy = abs(yPlane[rNext + x] - yPlane[rPrev + x])
        val g = max(gx, gy)
        // Maps [3..20] luma gradient smoothly into [0.06..1.0]
        rawGrad[rCurr + x] = ((g - 3f) / 16f).coerceIn(0.06f, 1.0f)
      }
    }
    return boxBlur3x3(rawGrad, width, height)
  }

  /**
   * Fast 8x8 tile-interpolated local contrast enhancement: cuts telephoto atmospheric haze on
   * distant cityscapes while strictly honoring the flat-sky protection mask.
   */
  private fun applyLocalTileContrast(
    src: FloatArray,
    structureMask: FloatArray,
    width: Int,
    height: Int,
    strength: Float,
  ): FloatArray {
    if (width < 32 || height < 32 || strength <= 0.01f) return src
    val grid = 8
    val tileMeans = FloatArray(grid * grid)
    val tileStd = FloatArray(grid * grid)

    for (gy in 0 until grid) {
      val y0 = (gy * height) / grid
      val y1 = ((gy + 1) * height) / grid
      for (gx in 0 until grid) {
        val x0 = (gx * width) / grid
        val x1 = ((gx + 1) * width) / grid
        var sum = 0.0
        var sumSq = 0.0
        var n = 0
        for (y in y0 until y1 step 2) {
          val row = y * width
          for (x in x0 until x1 step 2) {
            val v = src[row + x].toDouble()
            sum += v
            sumSq += v * v
            n++
          }
        }
        val mean = if (n > 0) (sum / n).toFloat() else 128f
        val variance = if (n > 0) (sumSq / n - mean * mean).toFloat().coerceAtLeast(1f) else 100f
        tileMeans[gy * grid + gx] = mean
        tileStd[gy * grid + gx] = sqrt(variance).coerceIn(10f, 65f)
      }
    }

    val dst = src.copyOf()
    val cellW = width.toFloat() / grid
    val cellH = height.toFloat() / grid

    for (y in 0 until height) {
      val fy = (y / cellH - 0.5f).coerceIn(0f, (grid - 1).toFloat())
      val gy0 = fy.toInt().coerceIn(0, grid - 1)
      val gy1 = min(grid - 1, gy0 + 1)
      val ty = fy - gy0
      val row = y * width
      for (x in 0 until width) {
        val fx = (x / cellW - 0.5f).coerceIn(0f, (grid - 1).toFloat())
        val gx0 = fx.toInt().coerceIn(0, grid - 1)
        val gx1 = min(grid - 1, gx0 + 1)
        val tx = fx - gx0

        val w00 = (1f - tx) * (1f - ty)
        val w10 = tx * (1f - ty)
        val w01 = (1f - tx) * ty
        val w11 = tx * ty

        val i00 = gy0 * grid + gx0
        val i10 = gy0 * grid + gx1
        val i01 = gy1 * grid + gx0
        val i11 = gy1 * grid + gx1

        val localMean = tileMeans[i00] * w00 + tileMeans[i10] * w10 + tileMeans[i01] * w01 + tileMeans[i11] * w11
        val localStd = tileStd[i00] * w00 + tileStd[i10] * w10 + tileStd[i01] * w01 + tileStd[i11] * w11

        val idx = row + x
        val orig = src[idx]
        // Lift contrast gently more when local region is hazy/low-contrast (small std)
        val hazeGain = (34f / localStd).coerceIn(0.85f, 1.55f)
        val delta = ((orig - localMean) * strength * 0.34f * hazeGain * structureMask[idx]).coerceIn(-22f, 22f)
        dst[idx] = (orig + delta).coerceIn(0f, 255f)
      }
    }
    return dst
  }

  /**
   * Fast separable Richardson-Lucy optical deconvolution with anti-ringing clamping:
   * mathematically reverses camera PSF blur while protecting flat skies from noise amplification.
   */
  internal fun deconvolveLumaRL(
    src: FloatArray,
    width: Int,
    height: Int,
    iterations: Int = 2,
    blendStrength: Float = 0.75f,
  ): FloatArray {
    if (width < 5 || height < 5 || iterations <= 0 || blendStrength <= 0.01f) return src
    val count = src.size
    var estimate = src.copyOf()
    val reblurred = FloatArray(count)
    val ratio = FloatArray(count)
    val correction = FloatArray(count)
    val scratch = FloatArray(count)

    repeat(iterations) {
      convolveGaussian3x3(estimate, reblurred, scratch, width, height)
      for (i in 0 until count) {
        val obs = src[i].coerceAtLeast(1f)
        val estBlur = reblurred[i].coerceAtLeast(1f)
        ratio[i] = (obs / estBlur).coerceIn(0.60f, 1.58f)
      }
      convolveGaussian3x3(ratio, correction, scratch, width, height)
      for (i in 0 until count) {
        estimate[i] = (estimate[i] * correction[i]).coerceIn(0f, 255f)
      }
    }

    val out = src.copyOf()
    for (y in 1 until height - 1) {
      val rPrev = (y - 1) * width
      val rCurr = y * width
      val rNext = (y + 1) * width
      for (x in 1 until width - 1) {
        val idx = rCurr + x
        val orig = src[idx]
        val n0 = src[rPrev + x]
        val n1 = src[rCurr + x - 1]
        val n2 = src[rCurr + x + 1]
        val n3 = src[rNext + x]
        val localMin = min(orig, min(min(n0, n1), min(n2, n3)))
        val localMax = max(orig, max(max(n0, n1), max(n2, n3)))
        val localRange = localMax - localMin

        if (localRange < 3.5f) continue

        val margin = (localRange * 0.24f).coerceIn(1.5f, 12f)
        val clampedEst = estimate[idx].coerceIn(
          (localMin - margin).coerceAtLeast(0f),
          (localMax + margin).coerceAtMost(255f),
        )
        out[idx] = orig * (1f - blendStrength) + clampedEst * blendStrength
      }
    }
    return out
  }

  private fun convolveGaussian3x3(
    src: FloatArray,
    dst: FloatArray,
    scratch: FloatArray,
    width: Int,
    height: Int,
  ) {
    for (y in 0 until height) {
      val row = y * width
      scratch[row] = src[row]
      for (x in 1 until width - 1) {
        scratch[row + x] = 0.25f * src[row + x - 1] + 0.5f * src[row + x] + 0.25f * src[row + x + 1]
      }
      scratch[row + width - 1] = src[row + width - 1]
    }
    for (x in 0 until width) {
      dst[x] = scratch[x]
      dst[(height - 1) * width + x] = scratch[(height - 1) * width + x]
    }
    for (y in 1 until height - 1) {
      val rPrev = (y - 1) * width
      val rCurr = y * width
      val rNext = (y + 1) * width
      for (x in 0 until width) {
        dst[rCurr + x] = 0.25f * scratch[rPrev + x] + 0.5f * scratch[rCurr + x] + 0.25f * scratch[rNext + x]
      }
    }
  }

  internal fun buildFilmicToneLut(
    contrastPower: Float,
    shadowDepth: Float,
    highlightCompress: Float,
  ): FloatArray {
    return FloatArray(256) { i ->
      val x = i / 255f
      val xp = x.pow(contrastPower)
      val omp = (1f - x).pow(contrastPower)
      val sCurve = if (xp + omp > 0f) xp / (xp + omp) else x

      val shaped = if (x > 0.5f) {
        val highS = x * 0.85f + sCurve * 0.15f
        val rolloff = highlightCompress * (x - 0.5f) * (1f - x) * 4f
        highS - rolloff
      } else {
        val shadowPull = shadowDepth * (1f - x) * x * 4f
        sCurve - shadowPull
      }
      (shaped.coerceIn(0f, 1f)) * 255f
    }
  }

  private fun bilateralLuma3x3Fast(
    src: FloatArray,
    width: Int,
    height: Int,
    sigmaRange: Float,
  ): FloatArray {
    val invTwoSigmaSq = 1f / (2f * sigmaRange * sigmaRange)
    val rangeLut = FloatArray(256) { d -> exp(-(d * d) * invTwoSigmaSq) }
    val dst = src.copyOf()

    for (y in 1 until height - 1) {
      val rPrev = (y - 1) * width
      val rCurr = y * width
      val rNext = (y + 1) * width
      for (x in 1 until width - 1) {
        val centerIdx = rCurr + x
        val center = src[centerIdx]
        var sum = center * 2.0f
        var weightSum = 2.0f

        val nTop = src[rPrev + x]
        val wTop = rangeLut[abs(nTop - center).toInt().coerceIn(0, 255)]
        sum += nTop * wTop; weightSum += wTop

        val nLeft = src[rCurr + x - 1]
        val wLeft = rangeLut[abs(nLeft - center).toInt().coerceIn(0, 255)]
        sum += nLeft * wLeft; weightSum += wLeft

        val nRight = src[rCurr + x + 1]
        val wRight = rangeLut[abs(nRight - center).toInt().coerceIn(0, 255)]
        sum += nRight * wRight; weightSum += wRight

        val nBot = src[rNext + x]
        val wBot = rangeLut[abs(nBot - center).toInt().coerceIn(0, 255)]
        sum += nBot * wBot; weightSum += wBot

        val nTL = src[rPrev + x - 1]
        val wTL = 0.7f * rangeLut[abs(nTL - center).toInt().coerceIn(0, 255)]
        sum += nTL * wTL; weightSum += wTL

        val nTR = src[rPrev + x + 1]
        val wTR = 0.7f * rangeLut[abs(nTR - center).toInt().coerceIn(0, 255)]
        sum += nTR * wTR; weightSum += wTR

        val nBL = src[rNext + x - 1]
        val wBL = 0.7f * rangeLut[abs(nBL - center).toInt().coerceIn(0, 255)]
        sum += nBL * wBL; weightSum += wBL

        val nBR = src[rNext + x + 1]
        val wBR = 0.7f * rangeLut[abs(nBR - center).toInt().coerceIn(0, 255)]
        sum += nBR * wBR; weightSum += wBR

        dst[centerIdx] = sum / weightSum
      }
    }
    return dst
  }

  private fun boxBlur3x3(src: FloatArray, width: Int, height: Int): FloatArray {
    val dst = src.copyOf()
    for (y in 1 until height - 1) {
      val rPrev = (y - 1) * width
      val rCurr = y * width
      val rNext = (y + 1) * width
      for (x in 1 until width - 1) {
        val sum =
          src[rPrev + x - 1] + src[rPrev + x] + src[rPrev + x + 1] +
            src[rCurr + x - 1] + src[rCurr + x] * 2f + src[rCurr + x + 1] +
            src[rNext + x - 1] + src[rNext + x] + src[rNext + x + 1]
        dst[rCurr + x] = sum * 0.1f
      }
    }
    return dst
  }

  private fun microContrastDetail(
    src: FloatArray,
    structureMask: FloatArray,
    width: Int,
    height: Int,
    strength: Float,
  ): FloatArray {
    if (width < 5 || height < 5 || strength <= 0.01f) return src
    val temp = FloatArray(src.size)
    for (y in 0 until height) {
      val row = y * width
      temp[row] = src[row]
      temp[row + 1] = src[row + 1]
      for (x in 2 until width - 2) {
        temp[row + x] = (
          src[row + x - 2] +
            4f * src[row + x - 1] +
            6f * src[row + x] +
            4f * src[row + x + 1] +
            src[row + x + 2]
          ) * 0.0625f
      }
      temp[row + width - 2] = src[row + width - 2]
      temp[row + width - 1] = src[row + width - 1]
    }

    val dst = src.copyOf()
    for (y in 2 until height - 2) {
      val rM2 = (y - 2) * width
      val rM1 = (y - 1) * width
      val r0 = y * width
      val rP1 = (y + 1) * width
      val rP2 = (y + 2) * width
      for (x in 2 until width - 2) {
        val idx = r0 + x
        val blurred = (
          temp[rM2 + x] +
            4f * temp[rM1 + x] +
            6f * temp[r0 + x] +
            4f * temp[rP1 + x] +
            temp[rP2 + x]
          ) * 0.0625f
        val orig = src[idx]
        val detail = orig - blurred
        if (abs(detail) < 1.8f) continue
        val normY = orig / 255f
        val positiveWeight = if (detail > 0f) (1f - normY * 0.42f) else 1.08f
        val gate = (0.25f + 0.75f * structureMask[idx])
        val delta = (detail * strength * positiveWeight * gate).coerceIn(-22f, 16f)
        dst[idx] = (orig + delta).coerceIn(0f, 255f)
      }
    }
    return dst
  }

  private fun contrastAdaptiveSharpen(
    src: FloatArray,
    structureMask: FloatArray,
    width: Int,
    height: Int,
    strength: Float,
  ): FloatArray {
    val dst = src.copyOf()
    val maxPeak = -0.135f - 0.090f * strength.coerceIn(0f, 1f)

    for (y in 1 until height - 1) {
      val rPrev = (y - 1) * width
      val rCurr = y * width
      val rNext = (y + 1) * width

      for (x in 1 until width - 1) {
        val idx = rCurr + x
        val e = src[idx] / 255f
        val b = src[rPrev + x] / 255f
        val d = src[rCurr + x - 1] / 255f
        val f = src[rCurr + x + 1] / 255f
        val h = src[rNext + x] / 255f

        val minL = min(e, min(min(b, d), min(f, h)))
        val maxL = max(e, max(max(b, d), max(f, h)))
        val localRange = maxL - minL

        if (localRange < 0.020f) {
          dst[idx] = src[idx]
          continue
        }

        val softMin = minL.coerceAtLeast(0.0001f)
        val softMax = (1f - maxL).coerceAtLeast(0.0001f)
        val amp = min(softMin, softMax) / maxL.coerceAtLeast(0.001f)
        val sqrtAmp = sqrt(amp.coerceIn(0f, 1f))
        val gate = (0.30f + 0.70f * structureMask[idx])
        val w = sqrtAmp * maxPeak * gate

        val sharpened = ((b + d + f + h) * w + e) / (1f + 4f * w)
        val safeLow = (minL - 0.028f * strength * gate).coerceIn(0f, 1f)
        val safeHigh = (maxL + 0.018f * strength * gate).coerceIn(0f, 1f)
        dst[idx] = sharpened.coerceIn(safeLow, safeHigh) * 255f
      }
    }
    return dst
  }
}
