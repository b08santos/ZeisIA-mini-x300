package com.example.ai

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.graphics.Bitmap
import android.graphics.Color
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * Full-precision FP32 ONNX super-resolution inference runner supporting Transformer/DAT2 models
 * such as 4x-UltraSharpV2 (`Kim2091/UltraSharpV2`) and Swin2SR RealWorld (`caidas/swin2SR`).
 *
 * Uses tiled 128x128 inference with 16px overlap and smooth linear feathering to avoid tile seams
 * and stay well inside mobile RAM limits even on 100x hybrid/digital zoom crops.
 */
class OnnxSuperResolutionEngine : AutoCloseable {

  companion object {
    const val TILE_IN = 128
    const val OVERLAP_IN = 12
    const val STRIDE_IN = TILE_IN - OVERLAP_IN // 116
    const val EXPECTED_SCALE = 4
  }

  private val env: OrtEnvironment by lazy { OrtEnvironment.getEnvironment() }
  private var loadedPath: String? = null
  private var session: OrtSession? = null
  private var inputName: String = "pixel_values"
  private var outputName: String = "reconstruction"

  private fun ensureSession(modelFile: File): OrtSession {
    val existing = session
    if (existing != null && loadedPath == modelFile.absolutePath) {
      return existing
    }
    session?.close()
    session = null

    val opts = OrtSession.SessionOptions().apply {
      setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
      setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
      setIntraOpNumThreads(Runtime.getRuntime().availableProcessors().coerceIn(4, 8))
      setInterOpNumThreads(1)
      runCatching { addConfigEntry("session.intra_op.allow_spinning", "1") }
    }

    val created = env.createSession(modelFile.absolutePath, opts)
    inputName = created.inputNames.firstOrNull() ?: "pixel_values"
    outputName = created.outputNames.firstOrNull() ?: "reconstruction"
    session = created
    loadedPath = modelFile.absolutePath
    return created
  }

  fun upscale(source: Bitmap, modelFile: File): Bitmap {
    val activeSession = ensureSession(modelFile)
    val srcArgb = if (source.config == Bitmap.Config.ARGB_8888) {
      source
    } else {
      source.copy(Bitmap.Config.ARGB_8888, false)
    }
    val inW = srcArgb.width
    val inH = srcArgb.height
    val srcPixels = IntArray(inW * inH)
    srcArgb.getPixels(srcPixels, 0, inW, 0, 0, inW, inH)
    if (srcArgb !== source) srcArgb.recycle()

    val planeSize = TILE_IN * TILE_IN
    val directInputBuffer: FloatBuffer = ByteBuffer
      .allocateDirect(3 * planeSize * 4)
      .order(ByteOrder.nativeOrder())
      .asFloatBuffer()
    val floatInputArray = FloatArray(3 * planeSize)

    val cols = if (inW <= TILE_IN) 1 else ceil((inW - OVERLAP_IN).toDouble() / STRIDE_IN).toInt()
    val rows = if (inH <= TILE_IN) 1 else ceil((inH - OVERLAP_IN).toDouble() / STRIDE_IN).toInt()

    var detectedScale = EXPECTED_SCALE
    var outW = inW * detectedScale
    var outH = inH * detectedScale
    var accumR: FloatArray? = null
    var accumG: FloatArray? = null
    var accumB: FloatArray? = null
    var accumW: FloatArray? = null
    var feather1D: FloatArray? = null
    var reusableOutData: FloatArray? = null

    val tensorShape = longArrayOf(1L, 3L, TILE_IN.toLong(), TILE_IN.toLong())

    for (row in 0 until rows) {
      val tileY = computeTileStart(row, rows, inH)
      for (col in 0 until cols) {
        val tileX = computeTileStart(col, cols, inW)

        // Fill NCHW [1, 3, TILE_IN, TILE_IN] normalized in [0.0, 1.0]
        for (py in 0 until TILE_IN) {
          val sy = (tileY + py).coerceIn(0, inH - 1)
          val rowOffset = sy * inW
          val dstRowOffset = py * TILE_IN
          for (px in 0 until TILE_IN) {
            val sx = (tileX + px).coerceIn(0, inW - 1)
            val p = srcPixels[rowOffset + sx]
            val idx = dstRowOffset + px
            floatInputArray[idx] = ((p ushr 16) and 0xFF) / 255f
            floatInputArray[planeSize + idx] = ((p ushr 8) and 0xFF) / 255f
            floatInputArray[2 * planeSize + idx] = (p and 0xFF) / 255f
          }
        }

        directInputBuffer.rewind()
        directInputBuffer.put(floatInputArray)
        directInputBuffer.rewind()

        OnnxTensor.createTensor(env, directInputBuffer, tensorShape).use { inputTensor ->
          activeSession.run(mapOf(inputName to inputTensor)).use { results ->
            val outTensor = (results.get(outputName).orElse(null) ?: results.get(0)) as OnnxTensor
            val outShape = outTensor.info.shape
            val tileOutH = if (outShape.size >= 4) outShape[2].toInt() else TILE_IN * EXPECTED_SCALE
            val tileOutW = if (outShape.size >= 4) outShape[3].toInt() else TILE_IN * EXPECTED_SCALE
            val scale = (tileOutW / TILE_IN).coerceIn(1, 4)

            if (accumR == null) {
              detectedScale = scale
              outW = inW * detectedScale
              outH = inH * detectedScale
              val totalOut = outW * outH
              accumR = FloatArray(totalOut)
              accumG = FloatArray(totalOut)
              accumB = FloatArray(totalOut)
              accumW = FloatArray(totalOut)
              feather1D = buildFeatherWeights(tileOutW, OVERLAP_IN * detectedScale)
            }

            val outPlane = tileOutW * tileOutH
            val neededOutSize = 3 * outPlane
            val outData = reusableOutData?.takeIf { it.size == neededOutSize }
              ?: FloatArray(neededOutSize).also { reusableOutData = it }
            outTensor.floatBuffer.apply {
              rewind()
              get(outData)
            }

            val rAcc = accumR!!
            val gAcc = accumG!!
            val bAcc = accumB!!
            val wAcc = accumW!!
            val feather = feather1D!!

            val outStartX = tileX * detectedScale
            val outStartY = tileY * detectedScale
            val overlapOut = OVERLAP_IN * detectedScale
            val copyW = min(tileOutW, outW - outStartX)
            val copyH = min(tileOutH, outH - outStartY)

            for (oy in 0 until copyH) {
              val wy = when {
                rows == 1 -> 1f
                row == 0 && oy < overlapOut -> 1f
                row == rows - 1 && oy >= tileOutH - overlapOut -> 1f
                else -> feather[oy]
              }
              val dstRow = (outStartY + oy) * outW
              val srcRow = oy * tileOutW
              for (ox in 0 until copyW) {
                val wx = when {
                  cols == 1 -> 1f
                  col == 0 && ox < overlapOut -> 1f
                  col == cols - 1 && ox >= tileOutW - overlapOut -> 1f
                  else -> feather[ox]
                }
                val w = wx * wy
                val sIdx = srcRow + ox
                val dIdx = dstRow + outStartX + ox
                rAcc[dIdx] += (outData[sIdx].coerceIn(0f, 1f) * 255f) * w
                gAcc[dIdx] += (outData[outPlane + sIdx].coerceIn(0f, 1f) * 255f) * w
                bAcc[dIdx] += (outData[2 * outPlane + sIdx].coerceIn(0f, 1f) * 255f) * w
                wAcc[dIdx] += w
              }
            }
          }
        }
      }
    }

    val rAcc = accumR ?: error("Falha ao alocar saída ONNX.")
    val gAcc = accumG!!
    val bAcc = accumB!!
    val wAcc = accumW!!
    val outPixels = IntArray(outW * outH)
    for (i in outPixels.indices) {
      val w = wAcc[i].coerceAtLeast(1e-5f)
      val r = (rAcc[i] / w + 0.5f).toInt().coerceIn(0, 255)
      val g = (gAcc[i] / w + 0.5f).toInt().coerceIn(0, 255)
      val b = (bAcc[i] / w + 0.5f).toInt().coerceIn(0, 255)
      outPixels[i] = Color.rgb(r, g, b)
    }

    return Bitmap.createBitmap(outPixels, outW, outH, Bitmap.Config.ARGB_8888)
  }

  private fun computeTileStart(index: Int, total: Int, fullDim: Int): Int {
    if (total <= 1 || fullDim <= TILE_IN) return 0
    val candidate = index * STRIDE_IN
    return min(candidate, max(0, fullDim - TILE_IN))
  }

  private fun buildFeatherWeights(size: Int, overlap: Int): FloatArray {
    val w = FloatArray(size) { 1f }
    val safeOverlap = overlap.coerceIn(1, size / 2)
    for (i in 0 until safeOverlap) {
      val alpha = (i + 1).toFloat() / (safeOverlap + 1).toFloat()
      w[i] = alpha
      w[size - 1 - i] = alpha
    }
    return w
  }

  override fun close() {
    runCatching { session?.close() }
    session = null
    loadedPath = null
  }
}
