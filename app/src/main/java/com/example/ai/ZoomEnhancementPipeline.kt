package com.example.ai

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Rect
import com.example.domain.CaptureResult
import com.example.domain.EnhancementPreset
import com.example.domain.FreeCloudEngine
import com.example.domain.LensProfile
import com.example.domain.OfflineAiModel
import com.example.domain.PipelineTelemetry
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class CapturedFrameBytes(
  val jpegBytes: ByteArray,
  val rotationDegrees: Int,
)

class ZoomEnhancementPipeline(
  private val superResolutionEngine: SuperResolutionEngine,
) {

  companion object {
    private const val MAX_FINAL_LONG_EDGE = 3200

    /**
     * Local 4x Real-ESRGAN-x4plus runs when:
     * - the cropped sensor ROI is <= 520px, OR
     * - digital crop >= 2.0x with <= 960px, OR
     * - totalZoom >= 2.4x (runs across telephoto & hybrid zoom for maximum free sharpness).
     */
    fun shouldApplyLocalNeuralSr(
      fusedLong: Int,
      digitalCropFactor: Float,
      totalZoom: Float = 1f,
    ): Boolean {
      return fusedLong <= 520 ||
        (digitalCropFactor >= 2.0f && fusedLong <= 960) ||
        totalZoom >= 2.4f
    }

    /**
     * Blends Real-ESRGAN-x4plus output with the scaled native optical crop on mid-res
     * hybrid shots to retain natural filmic micro-grain alongside neural line restoration.
     */
    fun naturalTextureBlendRatio(
      fusedLong: Int,
      digitalCropFactor: Float,
      totalZoom: Float = 1f,
      preset: EnhancementPreset = EnhancementPreset.NATURAL,
    ): Float {
      val base = if (totalZoom >= 6f || digitalCropFactor >= 4.5f || fusedLong <= 360) 0.94f else 0.88f
      return when (preset) {
        EnhancementPreset.NATURAL -> base
        EnhancementPreset.ULTRA_SHARP -> max(base, if (totalZoom >= 8f) 0.98f else 0.96f)
        EnhancementPreset.TEXT_DETAIL -> max(base, 0.98f)
      }
    }

    fun effectiveNeuralBlendRatio(
      preset: EnhancementPreset,
      fusedLong: Int,
      digitalCropFactor: Float,
      totalZoom: Float = 1f,
    ): Float {
      return naturalTextureBlendRatio(
        fusedLong = fusedLong,
        digitalCropFactor = digitalCropFactor,
        totalZoom = totalZoom,
        preset = preset,
      )
    }
  }

  suspend fun warmUp(preferredModel: OfflineAiModel = OfflineAiModel.AUTO): String =
    superResolutionEngine.warmUp(preferredModel)

  /**
   * Decodes only the centered ROI from a high-res JPEG using BitmapRegionDecoder
   * so even 50MP+ sensors at 100x zoom never allocate a full-frame bitmap in memory.
   */
  suspend fun decodeCenterRoi(
    frame: CapturedFrameBytes,
    digitalCropFactor: Float,
    maxWorkingLongEdge: Int = 2048,
  ): Bitmap = withContext(Dispatchers.Default) {
    val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(frame.jpegBytes, 0, frame.jpegBytes.size, boundsOpts)
    val rawW = boundsOpts.outWidth.coerceAtLeast(1)
    val rawH = boundsOpts.outHeight.coerceAtLeast(1)

    val safeFactor = digitalCropFactor.coerceAtLeast(1f)
    val roiW = (rawW / safeFactor).roundToInt().coerceIn(48, rawW)
    val roiH = (rawH / safeFactor).roundToInt().coerceIn(48, rawH)
    val left = ((rawW - roiW) / 2).coerceIn(0, rawW - roiW)
    val top = ((rawH - roiH) / 2).coerceIn(0, rawH - roiH)
    val rect = Rect(left, top, left + roiW, top + roiH)

    val roiLong = max(roiW, roiH)
    var sampleSize = 1
    while (roiLong / (sampleSize * 2) >= maxWorkingLongEdge) {
      sampleSize *= 2
    }

    val decodeOpts = BitmapFactory.Options().apply {
      inSampleSize = sampleSize
      inPreferredConfig = Bitmap.Config.ARGB_8888
    }

    val regionDecoder = BitmapRegionDecoder.newInstance(
      frame.jpegBytes,
      0,
      frame.jpegBytes.size,
      false,
    )
    val cropped = try {
      regionDecoder.decodeRegion(rect, decodeOpts)
    } finally {
      regionDecoder.recycle()
    }

    val rotated = if (frame.rotationDegrees != 0) {
      val matrix = Matrix().apply { postRotate(frame.rotationDegrees.toFloat()) }
      val out = Bitmap.createBitmap(cropped, 0, 0, cropped.width, cropped.height, matrix, true)
      if (out !== cropped) cropped.recycle()
      out
    } else {
      cropped
    }

    val rotatedLong = max(rotated.width, rotated.height)
    if (rotatedLong > maxWorkingLongEdge) {
      val scale = maxWorkingLongEdge.toFloat() / rotatedLong
      val targetW = (rotated.width * scale).roundToInt().coerceAtLeast(1)
      val targetH = (rotated.height * scale).roundToInt().coerceAtLeast(1)
      val scaled = Bitmap.createScaledBitmap(rotated, targetW, targetH, true)
      if (scaled !== rotated) rotated.recycle()
      scaled
    } else {
      rotated
    }
  }

  suspend fun processBurst(
    frames: List<Bitmap>,
    totalZoom: Float,
    hardwareZoom: Float,
    digitalCropFactor: Float,
    preset: EnhancementPreset,
    useCloudAi: Boolean,
    lensProfile: LensProfile = LensProfile.TELEPHOTO,
    offlineAiModel: OfflineAiModel = OfflineAiModel.AUTO,
    freeCloudEngine: FreeCloudEngine = FreeCloudEngine.AUTO,
    hfToken: String = "",
  ): CaptureResult = withContext(Dispatchers.Default) {
    val startNs = System.nanoTime()
    val refFrame = frames.first()
    val inputW = refFrame.width
    val inputH = refFrame.height

    val fused = when {
      frames.size > 1 && useCloudAi -> MultiFrameFusion.fuseFrames(frames)
      frames.size > 1 && totalZoom >= 1.8f -> MultiFrameFusion.fuseSubpixelDrizzle(
        frames = frames,
        drizzleScale = 2,
        maxOutputLongEdge = 1152,
      )
      frames.size > 1 -> MultiFrameFusion.fuseFrames(frames)
      else -> refFrame
    }

    if (useCloudAi && totalZoom >= 1.5f) {
      val fusedLongForCloud = max(fused.width, fused.height)
      // Preserve 100% of real optical/drizzle detail! Only run local 4x pre-SR on tiny crops (< 520px).
      val cloudSource: Bitmap = if (fusedLongForCloud < 520) {
        val (preCleaned, preModelUsed) = runCatching {
          superResolutionEngine.upscale4x(fused, offlineAiModel)
        }.getOrElse { fused to false }
        if (preModelUsed) {
          if (fused !== refFrame) fused.recycle()
          preCleaned
        } else {
          if (preCleaned !== fused && preCleaned !== refFrame) preCleaned.recycle()
          fused
        }
      } else {
        fused
      }

      val cloudOut = CloudSuperEnhancer.enhancePhoto(
        source = cloudSource,
        zoomRatio = totalZoom,
        preset = preset,
        lensProfile = lensProfile,
        engineChoice = freeCloudEngine,
        hfToken = hfToken,
      )
      val rawCloud = cloudOut.bitmap
      val minOutLong = max(fusedLongForCloud, 1536).coerceAtMost(MAX_FINAL_LONG_EDGE)
      val rawCloudLong = max(rawCloud.width, rawCloud.height)
      val sizedCloud = if (rawCloudLong < minOutLong) {
        val scale = minOutLong.toFloat() / rawCloudLong
        val up = Bitmap.createScaledBitmap(
          rawCloud,
          (rawCloud.width * scale).roundToInt().coerceAtLeast(1),
          (rawCloud.height * scale).roundToInt().coerceAtLeast(1),
          true,
        )
        if (up !== rawCloud) rawCloud.recycle()
        up
      } else {
        rawCloud
      }
      val polishedCloud = FlagshipImageEnhancer.gentleCloudColorFinish(
        source = sizedCloud,
        preset = preset,
      )
      if (polishedCloud !== sizedCloud) sizedCloud.recycle()

      val originalCompare = if (
        refFrame.width == polishedCloud.width && refFrame.height == polishedCloud.height
      ) {
        refFrame.copy(Bitmap.Config.ARGB_8888, false)
      } else {
        Bitmap.createScaledBitmap(refFrame, polishedCloud.width, polishedCloud.height, true)
      }
      val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
      return@withContext CaptureResult(
        originalCropBitmap = originalCompare,
        baseSrBitmap = cloudSource,
        enhancedBitmap = polishedCloud,
        savedUri = null,
        telemetry = PipelineTelemetry(
          totalZoom = totalZoom,
          hardwareZoom = hardwareZoom,
          digitalCropFactor = digitalCropFactor,
          framesFused = frames.size,
          neuralSrApplied = true,
          cloudEnhanced = true,
          lensProfile = lensProfile,
          acceleratorLabel = "Nuvem Grátis",
          engineDisplayName = cloudOut.engineName,
          inputWidth = inputW,
          inputHeight = inputH,
          outputWidth = polishedCloud.width,
          outputHeight = polishedCloud.height,
          processingTimeMs = elapsedMs,
        ),
        preset = preset,
      )
    }

    // 100% Free Pro Max Offline Path:
    // 1. 2x Sub-pixel Drizzle burst alignment (recovers micro-tremor detail before SR)
    // 2. High-res tiled FP32 ONNX Transformer (UltraSharpV2 / Swin2SR) or LiteRT Real-ESRGAN+
    // 3. Optional Pass-2 SR on extreme 24x..100x tiny ROIs + sky-safe multi-scale clarity
    val fusedLong = max(fused.width, fused.height)
    val shouldRunLocalSr = shouldApplyLocalNeuralSr(fusedLong, digitalCropFactor, totalZoom)

    var neuralSrApplied = false
    val baseSrBitmap = if (shouldRunLocalSr) {
      val usingOnnx = superResolutionEngine.isUsingOnnxEngine(offlineAiModel)
      val srTargetLong = when {
        usingOnnx -> 576 // 576x432 -> 2304x1728 (~4MP 2K+) in ~20 tiles instead of 48 tiles (2.4x faster)
        totalZoom >= 15f -> 672
        else -> 768
      }
      val srInput = if (fusedLong > srTargetLong) {
        val ratio = srTargetLong.toFloat() / fusedLong
        Bitmap.createScaledBitmap(
          fused,
          (fused.width * ratio).roundToInt().coerceAtLeast(64),
          (fused.height * ratio).roundToInt().coerceAtLeast(64),
          true,
        )
      } else {
        fused
      }
      val (pass1, usedModel1) = superResolutionEngine.upscale4x(srInput, offlineAiModel)
      neuralSrApplied = usedModel1
      if (srInput !== fused && srInput !== refFrame) {
        srInput.recycle()
      }

      // Extreme-zoom Pass 2: only when 24x..100x tiny ROI remained under 1024px after Pass 1
      val pass1Long = max(pass1.width, pass1.height)
      val upscaled = if (usedModel1 && totalZoom >= 24f && pass1Long < 1024) {
        val pass2InLong = 448.coerceAtMost(pass1Long)
        val pass2In = if (pass1Long > pass2InLong) {
          val r = pass2InLong.toFloat() / pass1Long
          Bitmap.createScaledBitmap(
            pass1,
            (pass1.width * r).roundToInt().coerceAtLeast(64),
            (pass1.height * r).roundToInt().coerceAtLeast(64),
            true,
          )
        } else {
          pass1
        }
        val (pass2Out, usedModel2) = superResolutionEngine.upscale4x(pass2In, offlineAiModel)
        if (pass2In !== pass1) pass2In.recycle()
        if (usedModel2) {
          pass1.recycle()
          pass2Out
        } else {
          pass2Out.recycle()
          pass1
        }
      } else {
        pass1
      }

      val cappedUpscaled = capMaxLongEdge(upscaled, MAX_FINAL_LONG_EDGE)
      if (cappedUpscaled !== upscaled) upscaled.recycle()

      if (usedModel1) {
        val srWeight = naturalTextureBlendRatio(fusedLong, digitalCropFactor, totalZoom, preset)
        val nativeUpscaled = Bitmap.createScaledBitmap(fused, cappedUpscaled.width, cappedUpscaled.height, true)
        val blended = blendBitmaps(cappedUpscaled, nativeUpscaled, srWeight)
        cappedUpscaled.recycle()
        nativeUpscaled.recycle()
        blended
      } else {
        cappedUpscaled
      }
    } else {
      fused
    }

    val originalCompare = if (
      refFrame.width == baseSrBitmap.width && refFrame.height == baseSrBitmap.height
    ) {
      refFrame.copy(Bitmap.Config.ARGB_8888, false)
    } else {
      Bitmap.createScaledBitmap(refFrame, baseSrBitmap.width, baseSrBitmap.height, true)
    }

    val enhanced = FlagshipImageEnhancer.enhance(
      source = baseSrBitmap,
      zoomRatio = totalZoom,
      preset = preset,
      neuralSrApplied = neuralSrApplied,
      lensProfile = lensProfile,
    )

    val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
    val telemetry = PipelineTelemetry(
      totalZoom = totalZoom,
      hardwareZoom = hardwareZoom,
      digitalCropFactor = digitalCropFactor,
      framesFused = frames.size,
      neuralSrApplied = neuralSrApplied,
      cloudEnhanced = false,
      lensProfile = lensProfile,
      acceleratorLabel = if (neuralSrApplied) superResolutionEngine.activeAcceleratorLabel else "Óptico Pro",
      engineDisplayName = if (neuralSrApplied) superResolutionEngine.activeEngineLabel else "Óptico Pro",
      inputWidth = inputW,
      inputHeight = inputH,
      outputWidth = enhanced.width,
      outputHeight = enhanced.height,
      processingTimeMs = elapsedMs,
    )

    CaptureResult(
      originalCropBitmap = originalCompare,
      baseSrBitmap = baseSrBitmap,
      enhancedBitmap = enhanced,
      savedUri = null,
      telemetry = telemetry,
      preset = preset,
    )
  }

  private fun capMaxLongEdge(bitmap: Bitmap, maxLong: Int): Bitmap {
    val longEdge = max(bitmap.width, bitmap.height)
    if (longEdge <= maxLong) return bitmap
    val scale = maxLong.toFloat() / longEdge
    return Bitmap.createScaledBitmap(
      bitmap,
      (bitmap.width * scale).roundToInt().coerceAtLeast(1),
      (bitmap.height * scale).roundToInt().coerceAtLeast(1),
      true,
    )
  }

  private fun blendBitmaps(primary: Bitmap, secondary: Bitmap, primaryWeight: Float): Bitmap {
    val w = primary.width
    val h = primary.height
    val count = w * h
    val p1 = IntArray(count)
    val p2 = IntArray(count)
    primary.getPixels(p1, 0, w, 0, 0, w, h)
    secondary.getPixels(p2, 0, w, 0, 0, w, h)

    val w1 = primaryWeight.coerceIn(0f, 1f)
    val w2 = 1f - w1
    val out = IntArray(count)
    for (i in 0 until count) {
      val a = p1[i]
      val b = p2[i]
      val r = (((a ushr 16) and 0xFF) * w1 + ((b ushr 16) and 0xFF) * w2 + 0.5f).toInt().coerceIn(0, 255)
      val g = (((a ushr 8) and 0xFF) * w1 + ((b ushr 8) and 0xFF) * w2 + 0.5f).toInt().coerceIn(0, 255)
      val bl = ((a and 0xFF) * w1 + (b and 0xFF) * w2 + 0.5f).toInt().coerceIn(0, 255)
      out[i] = Color.rgb(r, g, bl)
    }
    return Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
  }

  suspend fun reEnhanceWithPreset(
    current: CaptureResult,
    newPreset: EnhancementPreset,
    useCloudAi: Boolean,
    freeCloudEngine: FreeCloudEngine = FreeCloudEngine.AUTO,
    hfToken: String = "",
  ): CaptureResult = withContext(Dispatchers.Default) {
    val startNs = System.nanoTime()
    if (useCloudAi && current.telemetry.totalZoom >= 1.5f) {
      val cloudOut = CloudSuperEnhancer.enhancePhoto(
        source = current.baseSrBitmap,
        zoomRatio = current.telemetry.totalZoom,
        preset = newPreset,
        lensProfile = current.telemetry.lensProfile,
        engineChoice = freeCloudEngine,
        hfToken = hfToken,
      )
      val rawCloud = cloudOut.bitmap
      val minOutLong = max(max(current.baseSrBitmap.width, current.baseSrBitmap.height), 1536)
        .coerceAtMost(MAX_FINAL_LONG_EDGE)
      val rawCloudLong = max(rawCloud.width, rawCloud.height)
      val sizedCloud = if (rawCloudLong < minOutLong) {
        val scale = minOutLong.toFloat() / rawCloudLong
        val up = Bitmap.createScaledBitmap(
          rawCloud,
          (rawCloud.width * scale).roundToInt().coerceAtLeast(1),
          (rawCloud.height * scale).roundToInt().coerceAtLeast(1),
          true,
        )
        if (up !== rawCloud) rawCloud.recycle()
        up
      } else {
        rawCloud
      }
      val cloudBitmap = FlagshipImageEnhancer.gentleCloudColorFinish(
        source = sizedCloud,
        preset = newPreset,
      )
      if (cloudBitmap !== sizedCloud) sizedCloud.recycle()
      val originalResized = if (
        current.originalCropBitmap.width == cloudBitmap.width &&
          current.originalCropBitmap.height == cloudBitmap.height
      ) {
        current.originalCropBitmap
      } else {
        Bitmap.createScaledBitmap(
          current.originalCropBitmap,
          cloudBitmap.width,
          cloudBitmap.height,
          true,
        )
      }
      val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
      return@withContext current.copy(
        originalCropBitmap = originalResized,
        enhancedBitmap = cloudBitmap,
        preset = newPreset,
        telemetry = current.telemetry.copy(
          cloudEnhanced = true,
          neuralSrApplied = true,
          acceleratorLabel = "Nuvem Grátis",
          engineDisplayName = cloudOut.engineName,
          outputWidth = cloudBitmap.width,
          outputHeight = cloudBitmap.height,
          processingTimeMs = elapsedMs,
        ),
      )
    }

    val enhanced = FlagshipImageEnhancer.enhance(
      source = current.baseSrBitmap,
      zoomRatio = current.telemetry.totalZoom,
      preset = newPreset,
      neuralSrApplied = current.telemetry.neuralSrApplied && !current.telemetry.cloudEnhanced,
      lensProfile = current.telemetry.lensProfile,
    )
    val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
    current.copy(
      enhancedBitmap = enhanced,
      preset = newPreset,
      telemetry = current.telemetry.copy(
        cloudEnhanced = false,
        processingTimeMs = elapsedMs,
      ),
    )
  }
}
