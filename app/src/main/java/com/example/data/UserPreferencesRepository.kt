package com.example.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.domain.EnhancementPreset
import com.example.domain.FreeCloudEngine
import com.example.domain.OfflineAiModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.zoomDataStore by preferencesDataStore(name = "zoom_ia_prefs")

data class UserSettings(
  val cloudAiEnabled: Boolean = false,
  val multiFrameEnabled: Boolean = true,
  val autoSaveEnabled: Boolean = true,
  val gridEnabled: Boolean = true,
  val preferredPreset: EnhancementPreset = EnhancementPreset.ULTRA_SHARP,
  val offlineAiModel: OfflineAiModel = OfflineAiModel.AUTO,
  val freeCloudEngine: FreeCloudEngine = FreeCloudEngine.AUTO,
  val hfToken: String = "",
)

class UserPreferencesRepository(private val context: Context) {

  private object Keys {
    val CLOUD_AI = booleanPreferencesKey("cloud_ai_enabled")
    val MULTI_FRAME = booleanPreferencesKey("multi_frame_enabled")
    val AUTO_SAVE = booleanPreferencesKey("auto_save_enabled")
    val GRID = booleanPreferencesKey("grid_enabled")
    val PRESET = stringPreferencesKey("preferred_preset")
    val OFFLINE_MODEL = stringPreferencesKey("offline_ai_model")
    val FREE_CLOUD_ENGINE = stringPreferencesKey("free_cloud_engine")
    val HF_TOKEN = stringPreferencesKey("hf_token")
  }

  val settingsFlow: Flow<UserSettings> = context.zoomDataStore.data.map { prefs ->
    val presetName = prefs[Keys.PRESET] ?: EnhancementPreset.ULTRA_SHARP.name
    val preset = runCatching { EnhancementPreset.valueOf(presetName) }
      .getOrDefault(EnhancementPreset.ULTRA_SHARP)
    val offlineModelName = prefs[Keys.OFFLINE_MODEL] ?: OfflineAiModel.AUTO.name
    val offlineModel = runCatching { OfflineAiModel.valueOf(offlineModelName) }
      .getOrDefault(OfflineAiModel.AUTO)
    val cloudEngineName = prefs[Keys.FREE_CLOUD_ENGINE] ?: FreeCloudEngine.AUTO.name
    val cloudEngine = runCatching { FreeCloudEngine.valueOf(cloudEngineName) }
      .getOrDefault(FreeCloudEngine.AUTO)

    UserSettings(
      cloudAiEnabled = prefs[Keys.CLOUD_AI] ?: false,
      multiFrameEnabled = prefs[Keys.MULTI_FRAME] ?: true,
      autoSaveEnabled = prefs[Keys.AUTO_SAVE] ?: true,
      gridEnabled = prefs[Keys.GRID] ?: true,
      preferredPreset = preset,
      offlineAiModel = offlineModel,
      freeCloudEngine = cloudEngine,
      hfToken = prefs[Keys.HF_TOKEN].orEmpty(),
    )
  }

  suspend fun setCloudAi(enabled: Boolean) {
    context.zoomDataStore.edit { it[Keys.CLOUD_AI] = enabled }
  }

  suspend fun setMultiFrame(enabled: Boolean) {
    context.zoomDataStore.edit { it[Keys.MULTI_FRAME] = enabled }
  }

  suspend fun setAutoSave(enabled: Boolean) {
    context.zoomDataStore.edit { it[Keys.AUTO_SAVE] = enabled }
  }

  suspend fun setGrid(enabled: Boolean) {
    context.zoomDataStore.edit { it[Keys.GRID] = enabled }
  }

  suspend fun setPreferredPreset(preset: EnhancementPreset) {
    context.zoomDataStore.edit { it[Keys.PRESET] = preset.name }
  }

  suspend fun setOfflineAiModel(model: OfflineAiModel) {
    context.zoomDataStore.edit { it[Keys.OFFLINE_MODEL] = model.name }
  }

  suspend fun setFreeCloudEngine(engine: FreeCloudEngine) {
    context.zoomDataStore.edit { it[Keys.FREE_CLOUD_ENGINE] = engine.name }
  }

  suspend fun setHfToken(token: String) {
    context.zoomDataStore.edit { it[Keys.HF_TOKEN] = token.trim() }
  }
}
