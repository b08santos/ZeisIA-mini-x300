package com.example.ai

import android.graphics.Bitmap
import android.graphics.Color
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Multi-frame burst registration & Sub-Pixel Super-Resolution (Drizzle) engine:
 * 1. Picks the sharpest handheld frame in the burst as the geometric reference.
 * 2. Performs coarse-to-fine global translation alignment (+/- 64px) followed by
 *    local patch refinement with 0.5-pixel sub-pixel accuracy so slight hand tilt
 *    and micro-tremor align accurately across buildings, trees, and signs.
 * 3. Fuses static structures onto a 2x sub-pixel Drizzle canvas while rejecting
 *    moving objects/wind-blown branches via a strict Huber/Gaussian LUT.
 */
object MultiFrameFusion {

  private const val ROBUSTNESS_SIGMA_SQ = 10f * 10f * 2f

  // 256-entry lookup table eliminates millions of per-pixel exp() calls on CPU
  private val weightLut = FloatArray(256) { diff ->
    exp(-(diff * diff) / ROBUSTNESS_SIGMA_SQ)
  }

  /**
   * 1x native-resolution burst fusion (noise reduction + outlier ghost rejection).
   */
  fun fuseFrames(frames: List<Bitmap>): Bitmap {
    if (frames.isEmpty()) error("Pelo menos 1 quadro é necessário para fusão.")
    val refIdx = pickSharpestReferenceIndex(frames)
    val ref = frames[refIdx]
    if (frames.size == 1) return ref

    val width = ref.width
    val height = ref.height
    val totalPixels = width * height

    val refPixels = IntArray(totalPixels)
    ref.getPixels(refPixels, 0, width, 0, 0, width, height)
    val refLuma = extractLumaInt(refPixels)

    val accumR = FloatArray(totalPixels)
    val accumG = FloatArray(totalPixels)
    val accumB = FloatArray(totalPixels)
    val accumW = FloatArray(totalPixels)

    for (i in 0 until totalPixels) {
      val p = refPixels[i]
      accumR[i] = ((p ushr 16) and 0xFF).toFloat()
      accumG[i] = ((p ushr 8) and 0xFF).toFloat()
      accumB[i] = (p and 0xFF).toFloat()
      accumW[i] = 1f
    }

    val maxShift = (min(width, height) * 0.10f).toInt().coerceIn(8, 64)
    val candPixels = IntArray(totalPixels)
    val candLuma = IntArray(totalPixels)

    for (frameIdx in frames.indices) {
      if (frameIdx == refIdx) continue
      val candidate = frames[frameIdx]
      if (candidate.width != width || candidate.height != height) continue

      candidate.getPixels(candPixels, 0, width, 0, 0, width, height)
      fillLumaInt(candPixels, candLuma)

      val (bestDx, bestDy, meanSad) = findBestTranslation(
        refLuma = refLuma,
        candLuma = candLuma,
        width = width,
        height = height,
        maxShift = maxShift,
      )
      if (meanSad > 14L) continue

      for (y in 0 until height) {
        val sy = y + bestDy
        if (sy < 0 || sy >= height) continue
        val refRow = y * width
        val candRow = sy * width
        for (x in 0 until width) {
          val sx = x + bestDx
          if (sx < 0 || sx >= width) continue
          val refIdxPx = refRow + x
          val candIdxPx = candRow + sx
          val diff = abs(refLuma[refIdxPx] - candLuma[candIdxPx]).coerceIn(0, 255)
          val weight = weightLut[diff]
          if (weight > 0.28f) {
            val cp = candPixels[candIdxPx]
            accumR[refIdxPx] += ((cp ushr 16) and 0xFF) * weight
            accumG[refIdxPx] += ((cp ushr 8) and 0xFF) * weight
            accumB[refIdxPx] += (cp and 0xFF) * weight
            accumW[refIdxPx] += weight
          }
        }
      }
    }

    val fused = IntArray(totalPixels)
    for (i in 0 until totalPixels) {
      val w = accumW[i].coerceAtLeast(1f)
      val r = (accumR[i] / w + 0.5f).toInt().coerceIn(0, 255)
      val g = (accumG[i] / w + 0.5f).toInt().coerceIn(0, 255)
      val b = (accumB[i] / w + 0.5f).toInt().coerceIn(0, 255)
      fused[i] = Color.rgb(r, g, b)
    }

    return Bitmap.createBitmap(fused, width, height, Bitmap.Config.ARGB_8888)
  }

  /**
   * 2x Sub-Pixel Super-Resolution (Drizzle) burst fusion:
   * Combines natural handheld micro-tremor across 4..8 burst frames using local 3x3
   * patch alignment + 0.5px sub-pixel refinement onto a 2x super-sampled grid so genuine
   * high-frequency edges appear BEFORE Real-ESRGAN-x4plus executes.
   */
  fun fuseSubpixelDrizzle(
    frames: List<Bitmap>,
    drizzleScale: Int = 2,
    maxOutputLongEdge: Int = 1152,
  ): Bitmap {
    if (frames.isEmpty()) error("Pelo menos 1 quadro é necessário para Drizzle.")
    val refIdx = pickSharpestReferenceIndex(frames)
    val ref = frames[refIdx]
    if (frames.size == 1 || drizzleScale <= 1) {
      return fuseFrames(frames)
    }

    val width = ref.width
    val height = ref.height
    val maxInLong = max(width, height)
    if (maxInLong * drizzleScale > maxOutputLongEdge) {
      // Already high-res enough; fuse cleanly at 1x then let neural SR upscale
      return fuseFrames(frames)
    }

    val outW = width * drizzleScale
    val outH = height * drizzleScale
    val outTotal = outW * outH

    val refPixels = IntArray(width * height)
    ref.getPixels(refPixels, 0, width, 0, 0, width, height)
    val refLuma = extractLumaInt(refPixels)

    val accumR = FloatArray(outTotal)
    val accumG = FloatArray(outTotal)
    val accumB = FloatArray(outTotal)
    val accumW = FloatArray(outTotal)

    // Seed the 2x grid cleanly with Catmull-Rom-like gentle reference samples (moderate weight)
    for (oy in 0 until outH) {
      val fy = (oy + 0.5f) / drizzleScale - 0.5f
      val y0 = fy.toInt().coerceIn(0, height - 1)
      val y1 = min(height - 1, y0 + 1)
      val ty = (fy - y0).coerceIn(0f, 1f)
      val row0 = y0 * width
      val row1 = y1 * width
      val outRow = oy * outW
      for (ox in 0 until outW) {
        val fx = (ox + 0.5f) / drizzleScale - 0.5f
        val x0 = fx.toInt().coerceIn(0, width - 1)
        val x1 = min(width - 1, x0 + 1)
        val tx = (fx - x0).coerceIn(0f, 1f)

        val p00 = refPixels[row0 + x0]
        val p10 = refPixels[row0 + x1]
        val p01 = refPixels[row1 + x0]
        val p11 = refPixels[row1 + x1]

        val w00 = (1f - tx) * (1f - ty)
        val w10 = tx * (1f - ty)
        val w01 = (1f - tx) * ty
        val w11 = tx * ty

        val r = ((p00 ushr 16) and 0xFF) * w00 + ((p10 ushr 16) and 0xFF) * w10 +
          ((p01 ushr 16) and 0xFF) * w01 + ((p11 ushr 16) and 0xFF) * w11
        val g = ((p00 ushr 8) and 0xFF) * w00 + ((p10 ushr 8) and 0xFF) * w10 +
          ((p01 ushr 8) and 0xFF) * w01 + ((p11 ushr 8) and 0xFF) * w11
        val b = (p00 and 0xFF) * w00 + (p10 and 0xFF) * w10 +
          (p01 and 0xFF) * w01 + (p11 and 0xFF) * w11

        val oIdx = outRow + ox
        val baseW = 0.65f
        accumR[oIdx] = r * baseW
        accumG[oIdx] = g * baseW
        accumB[oIdx] = b * baseW
        accumW[oIdx] = baseW
      }
    }

    // Also stamp exact reference pixels on their native sub-grid with sharp weight
    splatAlignedFrameToDrizzleGrid(
      srcPixels = refPixels,
      refLuma = refLuma,
      candLuma = refLuma,
      width = width,
      height = height,
      outW = outW,
      outH = outH,
      drizzleScale = drizzleScale,
      dxF = 0f,
      dyF = 0f,
      gridCols = 1,
      gridRows = 1,
      patchShifts = arrayOf(FloatArray(2) { 0f }),
      accumR = accumR,
      accumG = accumG,
      accumB = accumB,
      accumW = accumW,
      isReference = true,
    )

    val maxShift = (min(width, height) * 0.10f).toInt().coerceIn(8, 64)
    val candPixels = IntArray(width * height)
    val candLuma = IntArray(width * height)

    val useLocalGrid = min(width, height) >= 96
    val gridCols = if (useLocalGrid) 3 else 1
    val gridRows = if (useLocalGrid) 3 else 1

    for (frameIdx in frames.indices) {
      if (frameIdx == refIdx) continue
      val candidate = frames[frameIdx]
      if (candidate.width != width || candidate.height != height) continue

      candidate.getPixels(candPixels, 0, width, 0, 0, width, height)
      fillLumaInt(candPixels, candLuma)

      val (globalDx, globalDy, globalSad) = findBestTranslation(
        refLuma = refLuma,
        candLuma = candLuma,
        width = width,
        height = height,
        maxShift = maxShift,
      )
      if (globalSad > 18L) continue

      val patchShifts = Array(gridRows * gridCols) { FloatArray(3) }
      val cellW = width / gridCols
      val cellH = height / gridRows

      for (gy in 0 until gridRows) {
        for (gx in 0 until gridCols) {
          val pStartX = (gx * cellW + 4).coerceAtMost(width - 12)
          val pEndX = ((gx + 1) * cellW - 4).coerceAtLeast(pStartX + 8).coerceAtMost(width)
          val pStartY = (gy * cellH + 4).coerceAtMost(height - 12)
          val pEndY = ((gy + 1) * cellH - 4).coerceAtLeast(pStartY + 8).coerceAtMost(height)

          val (subDx, subDy, patchSad) = refinePatchSubpixel(
            refLuma = refLuma,
            candLuma = candLuma,
            width = width,
            height = height,
            startX = pStartX,
            endX = pEndX,
            startY = pStartY,
            endY = pEndY,
            initDx = globalDx,
            initDy = globalDy,
          )
          val idx = gy * gridCols + gx
          patchShifts[idx][0] = subDx
          patchShifts[idx][1] = subDy
          patchShifts[idx][2] = if (patchSad <= 15f) 1f else 0f
        }
      }

      splatAlignedFrameToDrizzleGrid(
        srcPixels = candPixels,
        refLuma = refLuma,
        candLuma = candLuma,
        width = width,
        height = height,
        outW = outW,
        outH = outH,
        drizzleScale = drizzleScale,
        dxF = globalDx.toFloat(),
        dyF = globalDy.toFloat(),
        gridCols = gridCols,
        gridRows = gridRows,
        patchShifts = patchShifts,
        accumR = accumR,
        accumG = accumG,
        accumB = accumB,
        accumW = accumW,
        isReference = false,
      )
    }

    val outPixels = IntArray(outTotal)
    for (i in 0 until outTotal) {
      val w = accumW[i].coerceAtLeast(1e-4f)
      val r = (accumR[i] / w + 0.5f).toInt().coerceIn(0, 255)
      val g = (accumG[i] / w + 0.5f).toInt().coerceIn(0, 255)
      val b = (accumB[i] / w + 0.5f).toInt().coerceIn(0, 255)
      outPixels[i] = Color.rgb(r, g, b)
    }

    return Bitmap.createBitmap(outPixels, outW, outH, Bitmap.Config.ARGB_8888)
  }

  private fun splatAlignedFrameToDrizzleGrid(
    srcPixels: IntArray,
    refLuma: IntArray,
    candLuma: IntArray,
    width: Int,
    height: Int,
    outW: Int,
    outH: Int,
    drizzleScale: Int,
    dxF: Float,
    dyF: Float,
    gridCols: Int,
    gridRows: Int,
    patchShifts: Array<FloatArray>,
    accumR: FloatArray,
    accumG: FloatArray,
    accumB: FloatArray,
    accumW: FloatArray,
    isReference: Boolean,
  ) {
    val cellW = (width.toFloat() / gridCols).coerceAtLeast(1f)
    val cellH = (height.toFloat() / gridRows).coerceAtLeast(1f)

    for (y in 0 until height) {
      val gy = (y / cellH).toInt().coerceIn(0, gridRows - 1)
      val rowShiftOffset = gy * gridCols
      for (x in 0 until width) {
        val gx = (x / cellW).toInt().coerceIn(0, gridCols - 1)
        val pInfo = patchShifts[rowShiftOffset + gx]
        if (!isReference && gridCols > 1 && pInfo[2] < 0.5f) continue

        val sxF = if (isReference) x.toFloat() else x + pInfo[0]
        val syF = if (isReference) y.toFloat() else y + pInfo[1]
        val sxNearest = sxF.roundToInt()
        val syNearest = syF.roundToInt()
        if (sxNearest < 0 || sxNearest >= width || syNearest < 0 || syNearest >= height) continue

        val refIdx = y * width + x
        val candIdx = syNearest * width + sxNearest
        val diff = if (isReference) 0 else abs(refLuma[refIdx] - candLuma[candIdx]).coerceIn(0, 255)
        val robustness = if (isReference) 1.25f else weightLut[diff]
        if (robustness <= 0.25f) continue

        val cp = srcPixels[candIdx]
        val cr = ((cp ushr 16) and 0xFF).toFloat()
        val cg = ((cp ushr 8) and 0xFF).toFloat()
        val cb = (cp and 0xFF).toFloat()

        // Fractional residual after subpixel shift lands onto exact 2x Drizzle cell(s)
        val fracX = if (isReference) 0f else sxF - (x + dxF)
        val fracY = if (isReference) 0f else syF - (y + dyF)
        val targetOutX = (x + 0.5f) * drizzleScale - 0.5f - fracX * drizzleScale * 0.5f
        val targetOutY = (y + 0.5f) * drizzleScale - 0.5f - fracY * drizzleScale * 0.5f

        val ox0 = targetOutX.toInt().coerceIn(0, outW - 1)
        val oy0 = targetOutY.toInt().coerceIn(0, outH - 1)
        val tx = (targetOutX - ox0).coerceIn(0f, 1f)
        val ty = (targetOutY - oy0).coerceIn(0f, 1f)

        val ox1 = min(outW - 1, ox0 + 1)
        val oy1 = min(outH - 1, oy0 + 1)

        val k00 = (1f - tx) * (1f - ty) * robustness
        val k10 = tx * (1f - ty) * robustness
        val k01 = (1f - tx) * ty * robustness
        val k11 = tx * ty * robustness

        val i00 = oy0 * outW + ox0
        accumR[i00] += cr * k00; accumG[i00] += cg * k00; accumB[i00] += cb * k00; accumW[i00] += k00

        val i10 = oy0 * outW + ox1
        accumR[i10] += cr * k10; accumG[i10] += cg * k10; accumB[i10] += cb * k10; accumW[i10] += k10

        val i01 = oy1 * outW + ox0
        accumR[i01] += cr * k01; accumG[i01] += cg * k01; accumB[i01] += cb * k01; accumW[i01] += k01

        val i11 = oy1 * outW + ox1
        accumR[i11] += cr * k11; accumG[i11] += cg * k11; accumB[i11] += cb * k11; accumW[i11] += k11
      }
    }
  }

  private fun refinePatchSubpixel(
    refLuma: IntArray,
    candLuma: IntArray,
    width: Int,
    height: Int,
    startX: Int,
    endX: Int,
    startY: Int,
    endY: Int,
    initDx: Int,
    initDy: Int,
  ): Triple<Float, Float, Float> {
    var bestDx = initDx
    var bestDy = initDy
    var bestSad = Long.MAX_VALUE
    val step = max(2, min(endX - startX, endY - startY) / 14)

    for (dy in (initDy - 4)..(initDy + 4)) {
      for (dx in (initDx - 4)..(initDx + 4)) {
        val cost = boundedSadCost(refLuma, candLuma, width, height, startX, endX, startY, endY, dx, dy, step)
        if (cost < bestSad) {
          bestSad = cost
          bestDx = dx
          bestDy = dy
        }
      }
    }

    // 0.5px subpixel search around integer optimum
    var subDx = bestDx.toFloat()
    var subDy = bestDy.toFloat()
    var bestSubCost = Float.MAX_VALUE
    val offsets = floatArrayOf(-0.5f, 0f, 0.5f)
    for (oy in offsets) {
      for (ox in offsets) {
        val testDx = bestDx + ox
        val testDy = bestDy + oy
        val cost = subpixelSadCost(refLuma, candLuma, width, height, startX, endX, startY, endY, testDx, testDy, step)
        if (cost < bestSubCost) {
          bestSubCost = cost
          subDx = testDx
          subDy = testDy
        }
      }
    }

    return Triple(subDx, subDy, bestSubCost)
  }

  private fun pickSharpestReferenceIndex(frames: List<Bitmap>): Int {
    if (frames.size <= 1) return 0
    var bestIdx = 0
    var bestScore = -1.0
    for (i in frames.indices) {
      val bmp = frames[i]
      val w = bmp.width
      val h = bmp.height
      if (w < 16 || h < 16) continue
      val x0 = w / 4
      val y0 = h / 4
      val rw = (w / 2).coerceAtLeast(8)
      val rh = (h / 2).coerceAtLeast(8)
      val patch = IntArray(rw * rh)
      bmp.getPixels(patch, 0, rw, x0, y0, rw, rh)
      var edgeSum = 0.0
      for (y in 1 until rh - 1 step 2) {
        val row = y * rw
        for (x in 1 until rw - 1 step 2) {
          val c = lumaOf(patch[row + x])
          val l = lumaOf(patch[row + x - 1])
          val r = lumaOf(patch[row + x + 1])
          val u = lumaOf(patch[row - rw + x])
          val d = lumaOf(patch[row + rw + x])
          val lap = abs(4 * c - l - r - u - d)
          edgeSum += lap
        }
      }
      if (edgeSum > bestScore) {
        bestScore = edgeSum
        bestIdx = i
      }
    }
    return bestIdx
  }

  private fun lumaOf(p: Int): Int {
    val r = (p ushr 16) and 0xFF
    val g = (p ushr 8) and 0xFF
    val b = p and 0xFF
    return (77 * r + 150 * g + 29 * b) ushr 8
  }

  private fun extractLumaInt(pixels: IntArray): IntArray {
    val out = IntArray(pixels.size)
    fillLumaInt(pixels, out)
    return out
  }

  private fun fillLumaInt(pixels: IntArray, out: IntArray) {
    for (i in pixels.indices) {
      val p = pixels[i]
      val r = (p ushr 16) and 0xFF
      val g = (p ushr 8) and 0xFF
      val b = p and 0xFF
      out[i] = (77 * r + 150 * g + 29 * b) ushr 8
    }
  }

  private fun findBestTranslation(
    refLuma: IntArray,
    candLuma: IntArray,
    width: Int,
    height: Int,
    maxShift: Int,
  ): Triple<Int, Int, Long> {
    val marginX = maxShift + max(4, width / 10)
    val marginY = maxShift + max(4, height / 10)
    val startX = marginX.coerceAtMost(width / 3)
    val endX = (width - marginX).coerceAtLeast(startX + 1)
    val startY = marginY.coerceAtMost(height / 3)
    val endY = (height - marginY).coerceAtLeast(startY + 1)

    val coarseSampleStep = max(5, min(endX - startX, endY - startY) / 24)
    var bestDx = 0
    var bestDy = 0
    var bestCost = Long.MAX_VALUE

    for (dy in -maxShift..maxShift step 4) {
      for (dx in -maxShift..maxShift step 4) {
        val cost = sadCost(refLuma, candLuma, width, startX, endX, startY, endY, dx, dy, coarseSampleStep)
        if (cost < bestCost) {
          bestCost = cost
          bestDx = dx
          bestDy = dy
        }
      }
    }

    val refineCenterX = bestDx
    val refineCenterY = bestDy
    val fineSampleStep = max(2, coarseSampleStep / 2)
    bestCost = Long.MAX_VALUE
    for (dy in (refineCenterY - 3)..(refineCenterY + 3)) {
      if (dy < -maxShift || dy > maxShift) continue
      for (dx in (refineCenterX - 3)..(refineCenterX + 3)) {
        if (dx < -maxShift || dx > maxShift) continue
        val cost = sadCost(refLuma, candLuma, width, startX, endX, startY, endY, dx, dy, fineSampleStep)
        if (cost < bestCost) {
          bestCost = cost
          bestDx = dx
          bestDy = dy
        }
      }
    }

    return Triple(bestDx, bestDy, bestCost / 1024L)
  }

  private fun sadCost(
    refLuma: IntArray,
    candLuma: IntArray,
    width: Int,
    startX: Int,
    endX: Int,
    startY: Int,
    endY: Int,
    dx: Int,
    dy: Int,
    sampleStep: Int,
  ): Long {
    var sum = 0L
    var count = 0L
    var y = startY
    while (y < endY) {
      val refRow = y * width
      val candRow = (y + dy) * width
      var x = startX
      while (x < endX) {
        sum += abs(refLuma[refRow + x] - candLuma[candRow + x + dx])
        count++
        x += sampleStep
      }
      y += sampleStep
    }
    return if (count > 0) (sum * 1024L) / count else Long.MAX_VALUE
  }

  private fun boundedSadCost(
    refLuma: IntArray,
    candLuma: IntArray,
    width: Int,
    height: Int,
    startX: Int,
    endX: Int,
    startY: Int,
    endY: Int,
    dx: Int,
    dy: Int,
    sampleStep: Int,
  ): Long {
    var sum = 0L
    var count = 0L
    var y = startY
    while (y < endY) {
      val cy = y + dy
      if (cy in 0 until height) {
        val refRow = y * width
        val candRow = cy * width
        var x = startX
        while (x < endX) {
          val cx = x + dx
          if (cx in 0 until width) {
            sum += abs(refLuma[refRow + x] - candLuma[candRow + cx])
            count++
          }
          x += sampleStep
        }
      }
      y += sampleStep
    }
    return if (count > 0) (sum * 1024L) / count else Long.MAX_VALUE
  }

  private fun subpixelSadCost(
    refLuma: IntArray,
    candLuma: IntArray,
    width: Int,
    height: Int,
    startX: Int,
    endX: Int,
    startY: Int,
    endY: Int,
    dxF: Float,
    dyF: Float,
    sampleStep: Int,
  ): Float {
    var sum = 0f
    var count = 0
    var y = startY
    while (y < endY) {
      val cyF = y + dyF
      val y0 = cyF.toInt()
      if (y0 in 0 until height - 1) {
        val ty = cyF - y0
        val refRow = y * width
        val r0 = y0 * width
        val r1 = (y0 + 1) * width
        var x = startX
        while (x < endX) {
          val cxF = x + dxF
          val x0 = cxF.toInt()
          if (x0 in 0 until width - 1) {
            val tx = cxF - x0
            val c00 = candLuma[r0 + x0]
            val c10 = candLuma[r0 + x0 + 1]
            val c01 = candLuma[r1 + x0]
            val c11 = candLuma[r1 + x0 + 1]
            val top = c00 + (c10 - c00) * tx
            val bot = c01 + (c11 - c01) * tx
            val candVal = top + (bot - top) * ty
            sum += abs(refLuma[refRow + x] - candVal)
            count++
          }
          x += sampleStep
        }
      }
      y += sampleStep
    }
    return if (count > 0) sum / count else Float.MAX_VALUE
  }
}
