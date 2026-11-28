package com.example.ai

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import com.example.domain.EnhancementPreset
import com.example.domain.FreeCloudEngine
import com.example.domain.LensProfile
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

data class CloudEnhancementOutput(
  val bitmap: Bitmap,
  val engineName: String,
)

enum class SpaceKind {
  QWEN_EDIT,
  SEEDVR2,
  FINEGRAIN,
  FLUX_KONTEXT,
  SUPIR,
  AURASR,
}

data class GradioParameterSpec(
  val name: String,
  val type: String,
  val component: String = "",
  val defaultValue: Any?,
)

data class GradioEndpointSpec(
  val apiName: String,
  val apiPrefix: String,
  val parameters: List<GradioParameterSpec>,
)

data class GenerativeTuningConfig(
  val upscaleFactor: Int,
  val targetResolution: Int,
  val denoiseStrength: Float,
  val creativity: Float,
  val controlnetScale: Float,
  val hdr: Float,
  val guidanceScale: Float,
  val numSteps: Int,
)

/**
 * Pure Kotlin Gradio 4/5 REST + SSE schema parser and VLM-guided photorealistic payload builder
 * (unit-testable on JVM).
 */
object GradioApiParser {

  fun selectEndpointFromInfo(infoJson: String, apiPrefix: String = "/gradio_api"): GradioEndpointSpec? {
    val root = JSONObject(infoJson)
    val named = root.optJSONObject("named_endpoints")
    val preferredOrder = listOf(
      "/infer",
      "/predict",
      "/process",
      "/process_image",
      "/upscale",
      "/enhance",
      "/stage2_process",
      "/gradio_process_image",
    )

    if (named != null && named.length() > 0) {
      val keys = mutableListOf<String>()
      val iter = named.keys()
      while (iter.hasNext()) keys += iter.next()

      val chosenKey = preferredOrder.firstOrNull { it in keys } ?: keys.firstOrNull { key ->
        val ep = named.optJSONObject(key) ?: return@firstOrNull false
        val params = ep.optJSONArray("parameters") ?: return@firstOrNull false
        params.length() > 0
      } ?: keys.first()

      val epObj = named.optJSONObject(chosenKey) ?: return null
      return GradioEndpointSpec(
        apiName = chosenKey.removePrefix("/"),
        apiPrefix = apiPrefix,
        parameters = parseParameters(epObj.optJSONArray("parameters")),
      )
    }

    val unnamed = root.optJSONObject("unnamed_endpoints")
    if (unnamed != null && unnamed.length() > 0) {
      val firstKey = unnamed.keys().next()
      val epObj = unnamed.optJSONObject(firstKey) ?: return null
      return GradioEndpointSpec(
        apiName = firstKey.removePrefix("/"),
        apiPrefix = apiPrefix,
        parameters = parseParameters(epObj.optJSONArray("parameters")),
      )
    }
    return null
  }

  private fun parseParameters(arr: JSONArray?): List<GradioParameterSpec> {
    if (arr == null) return emptyList()
    val list = ArrayList<GradioParameterSpec>(arr.length())
    for (i in 0 until arr.length()) {
      val obj = arr.optJSONObject(i) ?: continue
      val paramName = obj.optString("parameter_name").ifBlank {
        obj.optString("label", "param_$i")
      }
      val component = obj.optString("component").lowercase()
      val typeObj = obj.optJSONObject("python_type")
      val typeStr = typeObj?.optString("type").orEmpty().ifBlank { component }
      val defaultVal = if (obj.optBoolean("parameter_has_default", false)) {
        val raw = obj.opt("parameter_default")
        if (raw == JSONObject.NULL) null else raw
      } else {
        null
      }
      list += GradioParameterSpec(
        name = paramName,
        type = typeStr,
        component = component,
        defaultValue = defaultVal,
      )
    }
    return list
  }

  fun computeGenerativeTuning(
    zoomRatio: Float,
    preset: EnhancementPreset,
    spaceKind: SpaceKind = SpaceKind.QWEN_EDIT,
  ): GenerativeTuningConfig {
    return when (spaceKind) {
      SpaceKind.QWEN_EDIT -> GenerativeTuningConfig(
        upscaleFactor = 2,
        targetResolution = 1280,
        denoiseStrength = 0.45f,
        creativity = 0.45f,
        controlnetScale = 0.80f,
        hdr = 0.20f,
        guidanceScale = 4.0f,
        numSteps = if (zoomRatio >= 20f) 28 else 24,
      )
      SpaceKind.FLUX_KONTEXT -> GenerativeTuningConfig(
        upscaleFactor = 2,
        targetResolution = 1280,
        denoiseStrength = 0.35f,
        creativity = 0.35f,
        controlnetScale = 0.82f,
        hdr = 0.15f,
        guidanceScale = 2.0f,
        numSteps = 20,
      )
      else -> when {
        zoomRatio >= 24f -> when (preset) {
          EnhancementPreset.NATURAL -> GenerativeTuningConfig(
            upscaleFactor = 2,
            targetResolution = 1280,
            denoiseStrength = 0.34f,
            creativity = 0.40f,
            controlnetScale = 0.78f,
            hdr = 0.18f,
            guidanceScale = 4.5f,
            numSteps = 20,
          )
          EnhancementPreset.ULTRA_SHARP -> GenerativeTuningConfig(
            upscaleFactor = 2,
            targetResolution = 1280,
            denoiseStrength = 0.40f,
            creativity = 0.46f,
            controlnetScale = 0.75f,
            hdr = 0.24f,
            guidanceScale = 5.0f,
            numSteps = 22,
          )
          EnhancementPreset.TEXT_DETAIL -> GenerativeTuningConfig(
            upscaleFactor = 2,
            targetResolution = 1280,
            denoiseStrength = 0.35f,
            creativity = 0.40f,
            controlnetScale = 0.80f,
            hdr = 0.22f,
            guidanceScale = 4.5f,
            numSteps = 22,
          )
        }
        else -> when (preset) {
          EnhancementPreset.NATURAL -> GenerativeTuningConfig(
            upscaleFactor = 2,
            targetResolution = 1280,
            denoiseStrength = 0.28f,
            creativity = 0.32f,
            controlnetScale = 0.82f,
            hdr = 0.15f,
            guidanceScale = 4.0f,
            numSteps = 18,
          )
          EnhancementPreset.ULTRA_SHARP -> GenerativeTuningConfig(
            upscaleFactor = 2,
            targetResolution = 1280,
            denoiseStrength = 0.34f,
            creativity = 0.40f,
            controlnetScale = 0.78f,
            hdr = 0.22f,
            guidanceScale = 4.5f,
            numSteps = 20,
          )
          EnhancementPreset.TEXT_DETAIL -> GenerativeTuningConfig(
            upscaleFactor = 2,
            targetResolution = 1280,
            denoiseStrength = 0.30f,
            creativity = 0.35f,
            controlnetScale = 0.82f,
            hdr = 0.18f,
            guidanceScale = 4.5f,
            numSteps = 20,
          )
        }
      }
    }
  }

  fun buildCallDataArray(
    endpoint: GradioEndpointSpec,
    uploadedServerPath: String,
    prompt: String,
    negativePrompt: String,
    tuning: GenerativeTuningConfig,
    spaceKind: SpaceKind = SpaceKind.QWEN_EDIT,
  ): JSONArray {
    val fileData = JSONObject().apply {
      put("path", uploadedServerPath)
      put("orig_name", "zoom_capture.jpg")
      put("meta", JSONObject().put("_type", "gradio.FileData"))
    }

    val data = JSONArray()
    var imageAssigned = false

    for (param in endpoint.parameters) {
      val lowerName = param.name.lowercase()
      val lowerType = param.type.lowercase()
      val lowerComp = param.component.lowercase()
      val isImageParam = !imageAssigned && (
        "image" in lowerName ||
          "img" in lowerName ||
          "media" in lowerName ||
          "gallery" in lowerComp ||
          ("input" in lowerName && ("filepath" in lowerType || "file" in lowerType)) ||
          "filepath" in lowerType ||
          "image" in lowerType
        )

      if (isImageParam) {
        val imagePayload: Any = when {
          "gallery" in lowerComp || ("gallery" in lowerType) -> {
            JSONArray().put(
              JSONObject().apply {
                put("image", fileData)
                put("caption", JSONObject.NULL)
              },
            )
          }
          "list" in lowerType -> JSONArray().put(fileData)
          else -> fileData
        }
        data.put(imagePayload)
        imageAssigned = true
        continue
      }

      if (spaceKind == SpaceKind.SEEDVR2 || spaceKind == SpaceKind.AURASR) {
        when {
          (lowerName == "upscale_factor" || lowerName == "scale") && param.defaultValue == null -> {
            data.put(tuning.upscaleFactor)
          }
          param.defaultValue != null -> data.put(param.defaultValue)
          else -> data.put(JSONObject.NULL)
        }
        continue
      }

      when {
        lowerName == "prompt" || lowerName == "a_prompt" || lowerName == "positive_prompt" -> {
          data.put(prompt)
        }
        lowerName == "negative_prompt" || lowerName == "n_prompt" -> {
          data.put(negativePrompt)
        }
        lowerName == "upscale_factor" || lowerName == "scale" || lowerName == "resampling_factor" -> {
          data.put(tuning.upscaleFactor)
        }
        lowerName == "resolution" || lowerName == "target_resolution" -> {
          data.put(tuning.targetResolution)
        }
        lowerName == "denoise_strength" || lowerName == "denoising_strength" || lowerName == "strength" -> {
          data.put(tuning.denoiseStrength.toDouble())
        }
        lowerName == "creativity" -> {
          data.put(tuning.creativity.toDouble())
        }
        lowerName == "hdr" -> {
          data.put(tuning.hdr.toDouble())
        }
        lowerName == "controlnet_scale" ||
          lowerName == "resemblance" ||
          lowerName == "s_stage2" ||
          lowerName == "conditioning_scale" -> {
          data.put(tuning.controlnetScale.toDouble())
        }
        lowerName == "true_cfg_scale" -> {
          data.put(tuning.guidanceScale.toDouble())
        }
        lowerName == "guidance_scale" || lowerName == "cfg_scale" || lowerName == "s_cfg" -> {
          if (spaceKind == SpaceKind.QWEN_EDIT && param.defaultValue != null) {
            data.put(param.defaultValue)
          } else {
            data.put(tuning.guidanceScale.toDouble())
          }
        }
        lowerName == "num_inference_steps" || lowerName == "steps" || lowerName == "edm_steps" -> {
          data.put(tuning.numSteps)
        }
        lowerName == "randomize_seed" -> {
          data.put(true)
        }
        lowerName == "rewrite_prompt" -> {
          data.put(false)
        }
        lowerName == "color_fix_type" -> {
          data.put(param.defaultValue ?: "Wavelet")
        }
        param.defaultValue != null -> data.put(param.defaultValue)
        else -> data.put(JSONObject.NULL)
      }
    }

    if (!imageAssigned) {
      return JSONArray().put(fileData)
    }
    return data
  }

  fun buildCallDataArray(
    endpoint: GradioEndpointSpec,
    uploadedServerPath: String,
    prompt: String,
    negativePrompt: String,
    upscaleFactor: Int,
    denoiseStrength: Float,
    controlnetScale: Float,
  ): JSONArray {
    return buildCallDataArray(
      endpoint = endpoint,
      uploadedServerPath = uploadedServerPath,
      prompt = prompt,
      negativePrompt = negativePrompt,
      tuning = GenerativeTuningConfig(
        upscaleFactor = upscaleFactor,
        targetResolution = 1280,
        denoiseStrength = denoiseStrength,
        creativity = denoiseStrength,
        controlnetScale = controlnetScale,
        hdr = 0.20f,
        guidanceScale = 4.5f,
        numSteps = 20,
      ),
      spaceKind = SpaceKind.FINEGRAIN,
    )
  }

  fun parseCompleteImageUrl(dataJson: String, spaceBaseUrl: String): String? {
    val trimmed = dataJson.trim()
    val urls = mutableListOf<String>()
    val root: Any = when {
      trimmed.startsWith("[") -> JSONArray(trimmed)
      trimmed.startsWith("{") -> JSONObject(trimmed)
      else -> return null
    }
    collectImageUrls(root, spaceBaseUrl.trimEnd('/'), urls)
    return urls.lastOrNull()
  }

  private fun collectImageUrls(node: Any?, baseUrl: String, out: MutableList<String>) {
    when (node) {
      is JSONArray -> {
        for (i in 0 until node.length()) {
          collectImageUrls(node.opt(i), baseUrl, out)
        }
      }
      is JSONObject -> {
        val url = node.optString("url")
        val path = node.optString("path")
        if (url.isNotBlank() && isLikelyUrlOrPath(url)) {
          out += normalizeSpaceUrl(url, baseUrl)
        } else if (path.isNotBlank() && isLikelyUrlOrPath(path)) {
          val prefix = if (baseUrl.contains("hf.space")) "$baseUrl/gradio_api/file=" else "$baseUrl/file="
          out += if (path.startsWith("http")) path else "$prefix${path.trimStart('/')}"
        }
        val keys = node.keys()
        while (keys.hasNext()) {
          val k = keys.next()
          if (k != "url" && k != "path") {
            collectImageUrls(node.opt(k), baseUrl, out)
          }
        }
      }
    }
  }

  private fun isLikelyUrlOrPath(value: String): Boolean {
    return value.startsWith("http://") ||
      value.startsWith("https://") ||
      value.startsWith("/") ||
      value.endsWith(".png", ignoreCase = true) ||
      value.endsWith(".jpg", ignoreCase = true) ||
      value.endsWith(".jpeg", ignoreCase = true) ||
      value.endsWith(".webp", ignoreCase = true)
  }

  private fun normalizeSpaceUrl(raw: String, baseUrl: String): String {
    return if (raw.startsWith("http://") || raw.startsWith("https://")) {
      raw
    } else if (raw.startsWith("/")) {
      "$baseUrl$raw"
    } else {
      "$baseUrl/$raw"
    }
  }

  fun parseErrorMessage(rawData: String?): String {
    if (rawData.isNullOrBlank()) return "Servidor de IA ocupou ou recusou a tarefa."
    return runCatching {
      val obj = JSONObject(rawData)
      obj.optString("message").ifBlank { obj.optString("error", rawData) }
    }.getOrDefault(rawData)
  }
}

/**
 * 100% Free VLM-Guided & Transformer Cloud Super-Resolution Engine on Hugging Face ZeroGPU:
 * 1. `Qwen/Qwen-Image-Edit-2511` & `Qwen/Qwen-Image-Edit` (VLM-brain semantic redraw like Lovable)
 * 2. `bbqhan/SeedVR2-3B-Image-Upscale` & `ByteDance-Seed/SeedVR2-3B` (straight-geometry blind restorer)
 * 3. `finegrain/finegrain-image-enhancer` (faithful UltraSharp + ControlNet Tile)
 * 4. `black-forest-labs/FLUX.1-Kontext-Dev` (flow-matching secondary editor)
 * 5. `Fabrice-TIERCELIN/SUPIR` & `gokaygokay/AuraSR-v2` (fallbacks)
 */
object FreeGenerativeEnhancer {

  private const val TAG = "FreeGenerativeEnhancer"
  private const val QWEN_EDIT_2511_SPACE = "https://qwen-qwen-image-edit-2511.hf.space"
  private const val QWEN_EDIT_SPACE = "https://qwen-qwen-image-edit.hf.space"
  private const val SEEDVR2_IMAGE_SPACE = "https://bbqhan-seedvr2-3b-image-upscale.hf.space"
  private const val SEEDVR2_OFFICIAL_SPACE = "https://bytedance-seed-seedvr2-3b.hf.space"
  private const val FINEGRAIN_SPACE = "https://finegrain-finegrain-image-enhancer.hf.space"
  private const val FLUX_KONTEXT_SPACE = "https://black-forest-labs-flux-1-kontext-dev.hf.space"
  private const val SUPIR_SPACE = "https://fabrice-tiercelin-supir.hf.space"
  private const val AURASR_SPACE = "https://gokaygokay-aurasr-v2.hf.space"

  private val endpointCache = ConcurrentHashMap<String, GradioEndpointSpec>()

  private val httpClient = OkHttpClient.Builder()
    .connectTimeout(20, TimeUnit.SECONDS)
    .writeTimeout(40, TimeUnit.SECONDS)
    .readTimeout(80, TimeUnit.SECONDS)
    .followRedirects(true)
    .followSslRedirects(true)
    .build()

  suspend fun enhancePhoto(
    source: Bitmap,
    zoomRatio: Float,
    preset: EnhancementPreset,
    lensProfile: LensProfile,
    engineChoice: FreeCloudEngine,
    hfToken: String = "",
  ): CloudEnhancementOutput = withContext(Dispatchers.IO) {
    val spacesToTry = when (engineChoice) {
      FreeCloudEngine.TILE_PRO -> listOf(
        SpaceTarget(QWEN_EDIT_2511_SPACE, "Qwen Edit 2511", maxInputLongEdge = 1024, kind = SpaceKind.QWEN_EDIT),
        SpaceTarget(QWEN_EDIT_SPACE, "Qwen Edit IA", maxInputLongEdge = 1024, kind = SpaceKind.QWEN_EDIT),
        SpaceTarget(SEEDVR2_IMAGE_SPACE, "SeedVR2-3B", maxInputLongEdge = 1024, kind = SpaceKind.SEEDVR2),
      )
      FreeCloudEngine.FINEGRAIN_DIFFUSION -> listOf(
        SpaceTarget(FINEGRAIN_SPACE, "Finegrain Difusão", maxInputLongEdge = 896, kind = SpaceKind.FINEGRAIN),
        SpaceTarget(SEEDVR2_IMAGE_SPACE, "SeedVR2-3B", maxInputLongEdge = 1024, kind = SpaceKind.SEEDVR2),
      )
      FreeCloudEngine.AURASR_V2 -> listOf(
        SpaceTarget(AURASR_SPACE, "AuraSR-v2 Nuvem", maxInputLongEdge = 640, kind = SpaceKind.AURASR),
      )
      FreeCloudEngine.AUTO -> listOf(
        SpaceTarget(QWEN_EDIT_2511_SPACE, "Qwen Edit 2511", maxInputLongEdge = 1024, kind = SpaceKind.QWEN_EDIT),
        SpaceTarget(QWEN_EDIT_SPACE, "Qwen Edit IA", maxInputLongEdge = 1024, kind = SpaceKind.QWEN_EDIT),
        SpaceTarget(SEEDVR2_IMAGE_SPACE, "SeedVR2-3B", maxInputLongEdge = 1024, kind = SpaceKind.SEEDVR2),
        SpaceTarget(SEEDVR2_OFFICIAL_SPACE, "SeedVR2 Oficial", maxInputLongEdge = 1024, kind = SpaceKind.SEEDVR2),
        SpaceTarget(FINEGRAIN_SPACE, "Finegrain Difusão", maxInputLongEdge = 896, kind = SpaceKind.FINEGRAIN),
        SpaceTarget(FLUX_KONTEXT_SPACE, "FLUX.1 Kontext", maxInputLongEdge = 1024, kind = SpaceKind.FLUX_KONTEXT),
        SpaceTarget(SUPIR_SPACE, "SUPIR Restauração", maxInputLongEdge = 768, kind = SpaceKind.SUPIR),
        SpaceTarget(AURASR_SPACE, "AuraSR-v2 Nuvem", maxInputLongEdge = 640, kind = SpaceKind.AURASR),
      )
    }

    val errors = mutableListOf<String>()
    for (target in spacesToTry) {
      try {
        val resultBitmap = callGradioSpace(
          target = target,
          source = source,
          zoomRatio = zoomRatio,
          preset = preset,
          lensProfile = lensProfile,
          hfToken = hfToken.trim(),
        )
        return@withContext CloudEnhancementOutput(
          bitmap = resultBitmap,
          engineName = target.displayName,
        )
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        Log.w(TAG, "Space ${target.displayName} failed: ${e.message}")
        errors += "${target.displayName}: ${e.localizedMessage ?: "indisponível"}"
      }
    }

    val detail = errors.joinToString(" | ")
    val quotaHint = if (detail.contains("quota", ignoreCase = true) || detail.contains("429")) {
      "Cota gratuita diária do servidor GPU atingida no momento. Cole um token grátis do Hugging Face nas Configurações ou toque em IA+ para alternar para UltraSharp/PRO ilimitado."
    } else {
      "IA na nuvem gratuita indisponível no momento ($detail). Toque no ícone IA+ para alternar para o modo Offline PRO ilimitado."
    }
    throw IOException(quotaHint)
  }

  private data class SpaceTarget(
    val baseUrl: String,
    val displayName: String,
    val maxInputLongEdge: Int,
    val kind: SpaceKind,
  )

  private fun callGradioSpace(
    target: SpaceTarget,
    source: Bitmap,
    zoomRatio: Float,
    preset: EnhancementPreset,
    lensProfile: LensProfile,
    hfToken: String,
  ): Bitmap {
    val spaceUrl = target.baseUrl
    val endpoint = resolveEndpointSpec(spaceUrl, hfToken)
    val prepared = resizeToMaxLongEdge(source, target.maxInputLongEdge)
    val jpegBytes = ByteArrayOutputStream().use { baos ->
      prepared.compress(Bitmap.CompressFormat.JPEG, 96, baos)
      baos.toByteArray()
    }
    if (prepared !== source) prepared.recycle()

    val uploadedPath = uploadImage(spaceUrl, endpoint.apiPrefix, jpegBytes, hfToken)
    val prompt = buildRestorationPrompt(target.kind, zoomRatio, preset, lensProfile)
    val negativePrompt =
      "blurry, soft focus, low resolution, jpeg artifacts, halos, over-sharpened edges, crushed blacks, oil painting, watercolor, melted windows, distorted geometry"
    val tuning = GradioApiParser.computeGenerativeTuning(zoomRatio, preset, target.kind)

    val dataArray = GradioApiParser.buildCallDataArray(
      endpoint = endpoint,
      uploadedServerPath = uploadedPath,
      prompt = prompt,
      negativePrompt = negativePrompt,
      tuning = tuning,
      spaceKind = target.kind,
    )
    val payloadJson = JSONObject().put("data", dataArray).toString()

    val callUrl = "$spaceUrl${endpoint.apiPrefix}/call/${endpoint.apiName}"
    val callReq = Request.Builder()
      .url(callUrl)
      .post(payloadJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
      .applyAuth(hfToken)
      .build()

    val eventId = httpClient.newCall(callReq).execute().use { resp ->
      val bodyText = resp.body?.string().orEmpty()
      if (!resp.isSuccessful) {
        throw IOException("HTTP ${resp.code}: ${bodyText.take(180)}")
      }
      JSONObject(bodyText).optString("event_id").ifBlank {
        throw IOException("Resposta inválida sem event_id.")
      }
    }

    val sseUrl = "$callUrl/$eventId"
    val sseReq = Request.Builder()
      .url(sseUrl)
      .header("Accept", "text/event-stream")
      .applyAuth(hfToken)
      .build()

    val outputImageUrl = httpClient.newCall(sseReq).execute().use { resp ->
      if (!resp.isSuccessful) {
        throw IOException("Erro SSE HTTP ${resp.code}")
      }
      val sourceReader = resp.body?.source() ?: throw IOException("Stream SSE vazio.")
      var currentEvent = "message"
      var resolvedUrl: String? = null
      while (!sourceReader.exhausted()) {
        val line = sourceReader.readUtf8Line() ?: break
        when {
          line.startsWith("event:") -> {
            currentEvent = line.removePrefix("event:").trim()
          }
          line.startsWith("data:") -> {
            val dataPayload = line.removePrefix("data:").trim()
            if (currentEvent == "error") {
              throw IOException(GradioApiParser.parseErrorMessage(dataPayload))
            }
            if (currentEvent == "complete") {
              resolvedUrl = GradioApiParser.parseCompleteImageUrl(dataPayload, spaceUrl)
              break
            }
          }
        }
      }
      resolvedUrl ?: throw IOException("Nenhuma imagem retornada pelo servidor gratuito.")
    }

    val imgReq = Request.Builder()
      .url(outputImageUrl)
      .applyAuth(hfToken)
      .build()

    return httpClient.newCall(imgReq).execute().use { resp ->
      if (!resp.isSuccessful) {
        throw IOException("Falha ao baixar imagem restaurada (HTTP ${resp.code}).")
      }
      val bytes = resp.body?.bytes() ?: throw IOException("Imagem restaurada vazia.")
      val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
      BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        ?: throw IOException("Não foi possível decodificar a imagem restaurada.")
    }
  }

  private fun resolveEndpointSpec(spaceUrl: String, hfToken: String): GradioEndpointSpec {
    endpointCache[spaceUrl]?.let { return it }

    for (prefix in listOf("/gradio_api", "")) {
      val infoUrl = "$spaceUrl$prefix/info"
      val req = Request.Builder().url(infoUrl).applyAuth(hfToken).build()
      val parsed = runCatching {
        httpClient.newCall(req).execute().use { resp ->
          if (!resp.isSuccessful) return@use null
          val body = resp.body?.string() ?: return@use null
          GradioApiParser.selectEndpointFromInfo(body, apiPrefix = prefix.ifEmpty { "/gradio_api" })
        }
      }.getOrNull()
      if (parsed != null) {
        endpointCache[spaceUrl] = parsed
        return parsed
      }
    }
    throw IOException("Espaço gratuito está dormindo ou offline.")
  }

  private fun uploadImage(
    spaceUrl: String,
    apiPrefix: String,
    jpegBytes: ByteArray,
    hfToken: String,
  ): String {
    val multipart = MultipartBody.Builder()
      .setType(MultipartBody.FORM)
      .addFormDataPart(
        "files",
        "zoom_capture.jpg",
        jpegBytes.toRequestBody("image/jpeg".toMediaType()),
      )
      .build()

    val req = Request.Builder()
      .url("$spaceUrl$apiPrefix/upload")
      .post(multipart)
      .applyAuth(hfToken)
      .build()

    return httpClient.newCall(req).execute().use { resp ->
      val body = resp.body?.string().orEmpty()
      if (!resp.isSuccessful) {
        throw IOException("Falha no upload (${resp.code}).")
      }
      val arr = JSONArray(body)
      arr.optString(0).ifBlank { throw IOException("Caminho de upload vazio.") }
    }
  }

  private fun Request.Builder.applyAuth(hfToken: String): Request.Builder {
    if (hfToken.isNotBlank()) {
      header("Authorization", "Bearer $hfToken")
    }
    return this
  }

  private fun resizeToMaxLongEdge(source: Bitmap, maxLongEdge: Int): Bitmap {
    val longEdge = max(source.width, source.height)
    if (longEdge <= maxLongEdge) return source
    val scale = maxLongEdge.toFloat() / longEdge
    return Bitmap.createScaledBitmap(
      source,
      (source.width * scale).roundToInt().coerceAtLeast(64),
      (source.height * scale).roundToInt().coerceAtLeast(64),
      true,
    )
  }

  private fun buildRestorationPrompt(
    kind: SpaceKind,
    zoomRatio: Float,
    preset: EnhancementPreset,
    lensProfile: LensProfile,
  ): String {
    if (kind == SpaceKind.QWEN_EDIT || kind == SpaceKind.FLUX_KONTEXT) {
      val focus = if (lensProfile == LensProfile.MACRO_TELE) {
        "Reconstruct razor-sharp macro subject details (insect eyes, leaf veins, fine textures) with smooth optical background bokeh"
      } else {
        "Cleanly redraw and sharpen every building facade, straight window frame, balcony, red brick wall, terracotta roof tile, and green tree foliage with smooth natural lighting and vivid balanced DSLR colors"
      }
      val look = when (preset) {
        EnhancementPreset.NATURAL -> "keeping true-to-life photography lighting and smooth shadows"
        EnhancementPreset.ULTRA_SHARP -> "delivering flagship 50MP telephoto clarity, clean clouds, rich colors, and crisp architectural lines"
        EnhancementPreset.TEXT_DETAIL -> "maximizing crisp straight edges and legible lettering/signs"
      }
      return "Restore and redraw this zoomed photograph into a crystal-clear, realistic flagship camera photo, $look. $focus. Keep the exact same buildings, framing, and proportions with zero blur, zero harsh halos, and zero crushed black shadows."
    }

    val subject = if (lensProfile == LensProfile.MACRO_TELE) {
      "telephoto macro photography, crisp micro-textures, leaf veins, fine fibers, smooth optical bokeh"
    } else {
      "clean telephoto DSLR photograph, crisp straight building windows, smooth stucco walls, brick facades, terracotta roof tiles, realistic green trees"
    }
    val style = when (preset) {
      EnhancementPreset.NATURAL -> "true to life photographic colors, smooth balanced dynamic range"
      EnhancementPreset.ULTRA_SHARP -> "vibrant natural colors, crisp clarity, clean architectural details"
      EnhancementPreset.TEXT_DETAIL -> "ultra sharp edges, high legibility fine lines and signs"
    }
    return if (zoomRatio >= 15f) {
      "photorealistic high resolution restoration, $subject, $style"
    } else {
      "$subject, $style, authentic camera detail"
    }
  }
}
