package com.example.ai

import android.content.Context
import com.example.domain.OfflineAiModel
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

sealed interface ModelDownloadState {
  data object NotDownloaded : ModelDownloadState
  data class Downloading(
    val progress: Float,
    val downloadedMb: Float,
    val totalMb: Float,
  ) : ModelDownloadState
  data class Ready(val sizeMb: Int) : ModelDownloadState
  data class Error(val message: String) : ModelDownloadState
}

/**
 * Manages optional high-precision FP32 ONNX Super-Resolution weights (4x-UltraSharpV2 DAT2 and
 * Swin2SR RealWorld SwinV2) stored inside `noBackupFilesDir/onnx_models/`.
 */
class LocalModelManager(context: Context) {

  companion object {
    private const val MIN_VALID_ONNX_BYTES = 8_000_000L
    val DOWNLOADABLE_MODELS = listOf(
      OfflineAiModel.ULTRASHARP_V2,
      OfflineAiModel.SWIN2SR_REAL,
    )
  }

  private val modelsDir = File(context.applicationContext.noBackupFilesDir, "onnx_models").apply {
    mkdirs()
  }

  private val httpClient = OkHttpClient.Builder()
    .connectTimeout(25, TimeUnit.SECONDS)
    .readTimeout(120, TimeUnit.SECONDS)
    .followRedirects(true)
    .followSslRedirects(true)
    .build()

  private val _states = MutableStateFlow(buildInitialStates())
  val states: StateFlow<Map<OfflineAiModel, ModelDownloadState>> = _states.asStateFlow()

  private fun buildInitialStates(): Map<OfflineAiModel, ModelDownloadState> {
    return DOWNLOADABLE_MODELS.associateWith { model ->
      val file = modelFile(model)
      if (file != null && file.isFile && file.length() >= MIN_VALID_ONNX_BYTES) {
        ModelDownloadState.Ready((file.length() / (1024L * 1024L)).toInt().coerceAtLeast(1))
      } else {
        ModelDownloadState.NotDownloaded
      }
    }
  }

  fun refreshStates() {
    _states.update { current ->
      val next = current.toMutableMap()
      for (model in DOWNLOADABLE_MODELS) {
        if (next[model] is ModelDownloadState.Downloading) continue
        val file = modelFile(model)
        next[model] = if (file != null && file.isFile && file.length() >= MIN_VALID_ONNX_BYTES) {
          ModelDownloadState.Ready((file.length() / (1024L * 1024L)).toInt().coerceAtLeast(1))
        } else {
          ModelDownloadState.NotDownloaded
        }
      }
      next
    }
  }

  fun modelFile(model: OfflineAiModel): File? {
    val fileName = model.fileName ?: return null
    return File(modelsDir, fileName)
  }

  fun isModelReady(model: OfflineAiModel): Boolean {
    if (model == OfflineAiModel.REAL_ESRGAN) return true
    val file = modelFile(model) ?: return false
    return file.isFile && file.length() >= MIN_VALID_ONNX_BYTES
  }

  /**
   * Resolves which local neural model to execute:
   * - If [preferred] is explicitly REAL_ESRGAN -> returns null (uses LiteRT Real-ESRGAN+).
   * - If [preferred] is a downloaded ONNX model -> returns it.
   * - If [preferred] is AUTO -> prefers UltraSharpV2 (DAT2), then Swin2SR RealWorld, else null (Real-ESRGAN+).
   */
  fun resolveActiveOnnxModel(preferred: OfflineAiModel): Pair<OfflineAiModel, File>? {
    return when (preferred) {
      OfflineAiModel.REAL_ESRGAN -> null
      OfflineAiModel.ULTRASHARP_V2, OfflineAiModel.SWIN2SR_REAL -> {
        val file = modelFile(preferred)
        if (file != null && isModelReady(preferred)) preferred to file else resolveAutoOnnx()
      }
      OfflineAiModel.AUTO -> resolveAutoOnnx()
    }
  }

  private fun resolveAutoOnnx(): Pair<OfflineAiModel, File>? {
    for (candidate in listOf(OfflineAiModel.ULTRASHARP_V2, OfflineAiModel.SWIN2SR_REAL)) {
      val file = modelFile(candidate)
      if (file != null && isModelReady(candidate)) {
        return candidate to file
      }
    }
    return null
  }

  suspend fun downloadModel(model: OfflineAiModel): Result<File> = withContext(Dispatchers.IO) {
    val url = model.downloadUrl
      ?: return@withContext Result.failure(IllegalArgumentException("Modelo embutido não requer download."))
    val target = modelFile(model)
      ?: return@withContext Result.failure(IllegalArgumentException("Nome de arquivo inválido."))

    if (isModelReady(model)) {
      val readyMb = (target.length() / (1024L * 1024L)).toInt().coerceAtLeast(1)
      _states.update { it + (model to ModelDownloadState.Ready(readyMb)) }
      return@withContext Result.success(target)
    }

    _states.update {
      it + (model to ModelDownloadState.Downloading(0f, 0f, model.sizeMb.toFloat()))
    }

    val tmp = File("${target.path}.part")
    try {
      val request = Request.Builder()
        .url(url)
        .header("User-Agent", "ZoomIA-Android/1.0")
        .build()

      httpClient.newCall(request).execute().use { response ->
        if (!response.isSuccessful) {
          throw IOException("Erro HTTP ${response.code} ao baixar ${model.shortBadge}")
        }
        val body = response.body ?: throw IOException("Resposta vazia ao baixar modelo.")
        val totalBytes = body.contentLength().takeIf { it > 0L }
          ?: (model.sizeMb.toLong() * 1024L * 1024L)

        var downloaded = 0L
        var lastEmitBytes = 0L
        val buffer = ByteArray(64 * 1024)

        body.byteStream().use { input ->
          tmp.outputStream().use { output ->
            while (true) {
              val read = input.read(buffer)
              if (read == -1) break
              output.write(buffer, 0, read)
              downloaded += read
              if (downloaded - lastEmitBytes >= 256 * 1024 || downloaded >= totalBytes) {
                lastEmitBytes = downloaded
                val progress = (downloaded.toFloat() / totalBytes.toFloat()).coerceIn(0f, 0.99f)
                _states.update {
                  it + (
                    model to ModelDownloadState.Downloading(
                      progress = progress,
                      downloadedMb = downloaded / (1024f * 1024f),
                      totalMb = totalBytes / (1024f * 1024f),
                    )
                    )
                }
              }
            }
          }
        }

        if (downloaded < MIN_VALID_ONNX_BYTES) {
          throw IOException("Arquivo baixado incompleto (${downloaded / 1024} KB).")
        }
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) {
          throw IOException("Falha ao salvar modelo em disco.")
        }

        val readyMb = (target.length() / (1024L * 1024L)).toInt().coerceAtLeast(1)
        _states.update { it + (model to ModelDownloadState.Ready(readyMb)) }
        Result.success(target)
      }
    } catch (e: CancellationException) {
      tmp.delete()
      refreshStates()
      throw e
    } catch (e: Throwable) {
      tmp.delete()
      _states.update {
        it + (model to ModelDownloadState.Error(e.localizedMessage ?: "Falha ao baixar ${model.shortBadge}."))
      }
      Result.failure(e)
    }
  }

  fun deleteModel(model: OfflineAiModel) {
    modelFile(model)?.delete()
    File("${modelFile(model)?.path}.part").delete()
    _states.update { it + (model to ModelDownloadState.NotDownloaded) }
  }
}
