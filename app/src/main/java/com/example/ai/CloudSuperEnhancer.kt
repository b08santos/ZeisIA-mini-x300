package com.example.ai

import android.graphics.Bitmap
import com.example.domain.EnhancementPreset
import com.example.domain.FreeCloudEngine
import com.example.domain.LensProfile
import com.example.domain.ZoomMath

/**
 * 100% Free Generative Cloud Restoration façade backed by public Hugging Face ZeroGPU
 * endpoints (`Tile-Upscaler PRO`, `Finegrain Image Enhancer`, `SUPIR`, and `AuraSR-v2`).
 * Requires zero credit card or Google Cloud billing.
 */
object CloudSuperEnhancer {

  suspend fun enhancePhoto(
    source: Bitmap,
    zoomRatio: Float,
    preset: EnhancementPreset,
    lensProfile: LensProfile = LensProfile.TELEPHOTO,
    engineChoice: FreeCloudEngine = FreeCloudEngine.AUTO,
    hfToken: String = "",
  ): CloudEnhancementOutput {
    return FreeGenerativeEnhancer.enhancePhoto(
      source = source,
      zoomRatio = zoomRatio,
      preset = preset,
      lensProfile = lensProfile,
      engineChoice = engineChoice,
      hfToken = hfToken,
    )
  }

  internal fun buildRestorationPrompt(
    zoomRatio: Float,
    preset: EnhancementPreset,
    lensProfile: LensProfile,
  ): String {
    val zoomLabel = ZoomMath.formatZoomLabel(zoomRatio)
    val lensContext = when (lensProfile) {
      LensProfile.MACRO_TELE ->
        "This is a Vivo X300-style Telephoto Macro close-up shot at $zoomLabel magnification. Reconstruct ultra-fine macro textures (such as insect compound eyes, wing veins, tiny hairs, pollen, water droplets, leaf veins, or fabric weave) on the focal subject while keeping natural shallow-depth optical background bokeh."
      LensProfile.TELEPHOTO ->
        "This is a $zoomLabel telephoto zoomed smartphone photograph. Reconstruct crisp distant details (architectural lines, windows, foliage, signs, and natural textures)."
    }
    val presetFocus = when (preset) {
      EnhancementPreset.NATURAL ->
        "Keep true-to-life photographic realism, natural colors, balanced shadows, and subtle authentic textures."
      EnhancementPreset.ULTRA_SHARP ->
        "Deliver flagship Zeiss lens clarity: crisp micro-edges, rich micro-contrast, and clean natural textures."
      EnhancementPreset.TEXT_DETAIL ->
        "Maximize edge definition and legibility of fine structures, signs, numbers, text, and intricate micro-lines while keeping photorealism."
    }
    return """
      Enhance and restore the sharpness and fine details of this photograph.
      $lensContext
      Strict rules:
      1. Keep 100% of the exact original framing, objects, perspective, colors, lighting, and exposure. Do NOT add, remove, or invent objects.
      2. Remove optical/motion blur, JPEG compression artifacts, and grain, reconstructing photorealistic fine textures and crisp edges.
      3. Never make the photo brighter, washed-out, milky, or painted/cartoonish. Keep real photographic grain-free textures.
      $presetFocus
    """.trimIndent()
  }
}
