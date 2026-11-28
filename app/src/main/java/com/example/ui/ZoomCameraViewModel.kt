package com.example.ui

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.camera.core.CameraSelector
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.ai.CapturedFrameBytes
import com.example.ai.ModelDownloadState
import com.example.ai.SuperResolutionEngine
import com.example.ai.ZoomEnhancementPipeline
import com.example.data.MediaGalleryRepository
import com.example.data.UserPreferencesRepository
import com.example.data.UserSettings
import androidx.camera.video.MediaStoreOutputOptions
import com.example.domain.CaptureMode
import com.example.domain.CaptureResult
import com.example.domain.EnhancementPreset
import com.example.domain.FlashModeOption
import com.example.domain.FreeCloudEngine
import com.example.domain.LensProfile
import com.example.domain.OfflineAiModel
import com.example.domain.SavedPhotoItem
import com.example.domain.ZoomMath
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class ActiveScreen {
  CAMERA,
  RESULT,
  GALLERY,
}

enum class ProcessingPhase {
  IDLE,
  CAPTURING_BURST,
  ENHANCING_AI,
  SAVING,
}

data class CameraUiState(
  val activeScreen: ActiveScreen = ActiveScreen.CAMERA,
  val captureMode: CaptureMode = CaptureMode.PHOTO,
  val lensProfile: LensProfile = LensProfile.TELEPHOTO,
  val targetZoom: Float = 1f,
  val hardwareMinZoom: Float = 1f,
  val hardwareMaxZoom: Float = 8f,
  val hardwareZoom: Float = 1f,
  val digitalCropFactor: Float = 1f,
  val lensFacing: Int = CameraSelector.LENS_FACING_BACK,
  val flashMode: FlashModeOption = FlashModeOption.AUTO,
  val aiAcceleratorLabel: String = "IA…",
  val aiReady: Boolean = false,
  val samsungExtensionActive: Boolean = false,
  val videoQualityLabel: String = "FHD • OIS+EIS",
  val isRecordingVideo: Boolean = false,
  val recordingDurationMs: Long = 0L,
  val processingPhase: ProcessingPhase = ProcessingPhase.IDLE,
  val captureResult: CaptureResult? = null,
  val savedPhotos: List<SavedPhotoItem> = emptyList(),
  val settings: UserSettings = UserSettings(),
  val modelDownloadStates: Map<OfflineAiModel, ModelDownloadState> = emptyMap(),
  val showSettingsSheet: Boolean = false,
  val errorMessage: String? = null,
  val statusBanner: String? = null,
) {
  val maxZoomForCurrentMode: Float
    get() = if (captureMode == CaptureMode.VIDEO) {
      hardwareMaxZoom.coerceAtLeast(1f)
    } else {
      ZoomMath.MAX_TOTAL_ZOOM
    }
}

class ZoomCameraViewModel(application: Application) : AndroidViewModel(application) {

  private val srEngine = SuperResolutionEngine(application)
  private val pipeline = ZoomEnhancementPipeline(srEngine)
  private val galleryRepository = MediaGalleryRepository(application)
  private val prefsRepository = UserPreferencesRepository(application)

  private val _uiState = MutableStateFlow(CameraUiState())
  val uiState: StateFlow<CameraUiState> = _uiState.asStateFlow()

  init {
    viewModelScope.launch {
      val accel = pipeline.warmUp()
      _uiState.update {
        it.copy(
          aiAcceleratorLabel = "${srEngine.activeEngineLabel} ($accel)",
          aiReady = true,
        )
      }
    }
    viewModelScope.launch {
      prefsRepository.settingsFlow.collect { settings ->
        _uiState.update { it.copy(settings = settings) }
        val accel = pipeline.warmUp(settings.offlineAiModel)
        _uiState.update {
          it.copy(aiAcceleratorLabel = "${srEngine.activeEngineLabel} ($accel)")
        }
      }
    }
    viewModelScope.launch {
      srEngine.localModelManager.states.collect { states ->
        _uiState.update { it.copy(modelDownloadStates = states) }
      }
    }
    refreshGallery()
  }

  fun updateHardwareZoomBounds(minZoom: Float, maxZoom: Float) {
    val safeMin = minZoom.coerceAtLeast(0.5f)
    val safeMax = maxZoom.coerceAtLeast(safeMin)
    _uiState.update { state ->
      val modeMax = if (state.captureMode == CaptureMode.VIDEO) safeMax else ZoomMath.MAX_TOTAL_ZOOM
      val clampedTarget = state.targetZoom.coerceIn(safeMin, modeMax)
      val (hw, digital) = ZoomMath.splitZoom(clampedTarget, safeMin, safeMax)
      state.copy(
        hardwareMinZoom = safeMin,
        hardwareMaxZoom = safeMax,
        targetZoom = clampedTarget,
        hardwareZoom = hw,
        digitalCropFactor = digital,
      )
    }
  }

  fun setCaptureMode(mode: CaptureMode) {
    _uiState.update { state ->
      if (state.isRecordingVideo || state.captureMode == mode) return@update state
      val modeMax = if (mode == CaptureMode.VIDEO) state.hardwareMaxZoom.coerceAtLeast(1f) else ZoomMath.MAX_TOTAL_ZOOM
      val clampedTarget = state.targetZoom.coerceIn(state.hardwareMinZoom, modeMax)
      val (hw, digital) = ZoomMath.splitZoom(clampedTarget, state.hardwareMinZoom, state.hardwareMaxZoom)
      state.copy(
        captureMode = mode,
        targetZoom = clampedTarget,
        hardwareZoom = hw,
        digitalCropFactor = digital,
        statusBanner = null,
      )
    }
  }

  fun toggleLensProfile() {
    _uiState.update { state ->
      if (state.isRecordingVideo) return@update state
      val nextProfile = if (state.lensProfile == LensProfile.TELEPHOTO) {
        LensProfile.MACRO_TELE
      } else {
        LensProfile.TELEPHOTO
      }
      val nextZoom = if (nextProfile == LensProfile.MACRO_TELE && state.targetZoom < 2.5f) {
        3.7f.coerceIn(state.hardwareMinZoom, state.maxZoomForCurrentMode)
      } else {
        state.targetZoom
      }
      val (hw, digital) = ZoomMath.splitZoom(nextZoom, state.hardwareMinZoom, state.hardwareMaxZoom)
      state.copy(
        lensProfile = nextProfile,
        targetZoom = nextZoom,
        hardwareZoom = hw,
        digitalCropFactor = digital,
        statusBanner = if (nextProfile == LensProfile.MACRO_TELE) {
          "Lente Macro Telefoto ativada (ideal para insetos e detalhes)"
        } else {
          "Lente Telefoto ativada"
        },
      )
    }
  }

  fun toggleCloudAiQuick() {
    val nextEnabled = !_uiState.value.settings.cloudAiEnabled
    viewModelScope.launch {
      prefsRepository.setCloudAi(nextEnabled)
      _uiState.update {
        it.copy(
          statusBanner = if (nextEnabled) {
            "IA Generativa Grátis ativada (Qwen Edit + SeedVR2)"
          } else {
            "Motor Offline ${srEngine.activeEngineLabel} ativado (ilimitado)"
          },
        )
      }
    }
  }

  fun onSamsungExtensionStatus(active: Boolean) {
    _uiState.update { it.copy(samsungExtensionActive = active) }
  }

  fun onVideoQualityDetected(label: String) {
    _uiState.update { it.copy(videoQualityLabel = label) }
  }

  fun createVideoOutputOptions(): MediaStoreOutputOptions {
    return galleryRepository.createVideoOutputOptions(_uiState.value.targetZoom)
  }

  fun onVideoRecordingStarted() {
    _uiState.update {
      it.copy(
        isRecordingVideo = true,
        recordingDurationMs = 0L,
        errorMessage = null,
        statusBanner = null,
      )
    }
  }

  fun onVideoRecordingProgress(durationNanos: Long) {
    _uiState.update {
      it.copy(recordingDurationMs = (durationNanos / 1_000_000L).coerceAtLeast(0L))
    }
  }

  fun onVideoRecordingFinalized(savedUri: Uri?, errorMsg: String?) {
    _uiState.update {
      it.copy(
        isRecordingVideo = false,
        recordingDurationMs = 0L,
        errorMessage = errorMsg,
        statusBanner = if (savedUri != null && errorMsg == null) {
          "Vídeo salvo em Movies/ZoomIA"
        } else {
          null
        },
      )
    }
    if (savedUri != null && errorMsg == null) {
      refreshGallery()
    }
  }

  fun setTargetZoom(zoom: Float) {
    _uiState.update { state ->
      val modeMax = state.maxZoomForCurrentMode
      val clamped = zoom.coerceIn(state.hardwareMinZoom, modeMax)
      val (hw, digital) = ZoomMath.splitZoom(
        clamped,
        state.hardwareMinZoom,
        state.hardwareMaxZoom,
      )
      state.copy(
        targetZoom = clamped,
        hardwareZoom = hw,
        digitalCropFactor = digital,
      )
    }
  }

  fun multiplyZoom(scaleFactor: Float) {
    val current = _uiState.value.targetZoom
    setTargetZoom(current * scaleFactor)
  }

  fun toggleLensFacing() {
    _uiState.update { state ->
      val nextFacing = if (state.lensFacing == CameraSelector.LENS_FACING_BACK) {
        CameraSelector.LENS_FACING_FRONT
      } else {
        CameraSelector.LENS_FACING_BACK
      }
      state.copy(
        lensFacing = nextFacing,
        targetZoom = 1f,
        hardwareZoom = 1f,
        digitalCropFactor = 1f,
      )
    }
  }

  fun cycleFlashMode() {
    _uiState.update { state ->
      val next = when (state.flashMode) {
        FlashModeOption.AUTO -> FlashModeOption.ON
        FlashModeOption.ON -> FlashModeOption.OFF
        FlashModeOption.OFF -> FlashModeOption.AUTO
      }
      state.copy(flashMode = next)
    }
  }

  fun setCloudAiEnabled(enabled: Boolean) {
    viewModelScope.launch { prefsRepository.setCloudAi(enabled) }
  }

  fun setGridEnabled(enabled: Boolean) {
    viewModelScope.launch { prefsRepository.setGrid(enabled) }
  }

  fun setMultiFrameEnabled(enabled: Boolean) {
    viewModelScope.launch { prefsRepository.setMultiFrame(enabled) }
  }

  fun setAutoSaveEnabled(enabled: Boolean) {
    viewModelScope.launch { prefsRepository.setAutoSave(enabled) }
  }

  fun setPreferredPreset(preset: EnhancementPreset) {
    viewModelScope.launch { prefsRepository.setPreferredPreset(preset) }
  }

  fun setOfflineAiModel(model: OfflineAiModel) {
    viewModelScope.launch {
      prefsRepository.setOfflineAiModel(model)
      val accel = pipeline.warmUp(model)
      _uiState.update {
        it.copy(aiAcceleratorLabel = "${srEngine.activeEngineLabel} ($accel)")
      }
    }
  }

  fun setFreeCloudEngine(engine: FreeCloudEngine) {
    viewModelScope.launch { prefsRepository.setFreeCloudEngine(engine) }
  }

  fun setHfToken(token: String) {
    val clean = token.trim().trim('"', '\'')
    viewModelScope.launch {
      if (clean.isNotBlank() && !clean.startsWith("hf_")) {
        _uiState.update {
          it.copy(
            errorMessage = "Token inválido: use um token grátis do Hugging Face (começa com hf_...). Chaves AIza do Google não funcionam nos servidores grátis.",
          )
        }
        return@launch
      }
      prefsRepository.setHfToken(clean)
      _uiState.update {
        it.copy(
          errorMessage = null,
          statusBanner = if (clean.isBlank()) "Token Hugging Face removido" else "Token Hugging Face salvo",
        )
      }
    }
  }

  fun downloadOfflineModel(model: OfflineAiModel) {
    viewModelScope.launch {
      val result = srEngine.localModelManager.downloadModel(model)
      result.onSuccess {
        prefsRepository.setOfflineAiModel(model)
        val accel = pipeline.warmUp(model)
        _uiState.update {
          it.copy(
            aiAcceleratorLabel = "${srEngine.activeEngineLabel} ($accel)",
            statusBanner = "${model.shortBadge} instalado e ativo offline!",
          )
        }
      }.onFailure { err ->
        _uiState.update {
          it.copy(errorMessage = err.localizedMessage ?: "Falha ao baixar ${model.shortBadge}.")
        }
      }
    }
  }

  fun deleteOfflineModel(model: OfflineAiModel) {
    viewModelScope.launch {
      srEngine.localModelManager.deleteModel(model)
      if (_uiState.value.settings.offlineAiModel == model) {
        prefsRepository.setOfflineAiModel(OfflineAiModel.AUTO)
      }
      val accel = pipeline.warmUp(OfflineAiModel.AUTO)
      _uiState.update {
        it.copy(
          aiAcceleratorLabel = "${srEngine.activeEngineLabel} ($accel)",
          statusBanner = "${model.shortBadge} removido do aparelho",
        )
      }
    }
  }

  fun setShowSettingsSheet(show: Boolean) {
    _uiState.update { it.copy(showSettingsSheet = show) }
  }

  fun onBurstCaptureStarted() {
    _uiState.update {
      it.copy(
        processingPhase = ProcessingPhase.CAPTURING_BURST,
        errorMessage = null,
        statusBanner = null,
      )
    }
  }

  fun onCaptureFailed(message: String) {
    _uiState.update {
      it.copy(
        processingPhase = ProcessingPhase.IDLE,
        errorMessage = message,
      )
    }
  }

  fun processCapturedBurst(rawFrames: List<CapturedFrameBytes>) {
    if (rawFrames.isEmpty()) {
      onCaptureFailed("Nenhum quadro capturado.")
      return
    }
    val snapshot = _uiState.value
    viewModelScope.launch {
      _uiState.update { it.copy(processingPhase = ProcessingPhase.ENHANCING_AI) }
      try {
        val croppedBitmaps = mutableListOf<Bitmap>()
        for (raw in rawFrames) {
          croppedBitmaps += pipeline.decodeCenterRoi(
            frame = raw,
            digitalCropFactor = snapshot.digitalCropFactor,
          )
        }

        var result = pipeline.processBurst(
          frames = croppedBitmaps,
          totalZoom = snapshot.targetZoom,
          hardwareZoom = snapshot.hardwareZoom,
          digitalCropFactor = snapshot.digitalCropFactor,
          preset = snapshot.settings.preferredPreset,
          useCloudAi = snapshot.settings.cloudAiEnabled,
          lensProfile = snapshot.lensProfile,
          offlineAiModel = snapshot.settings.offlineAiModel,
          freeCloudEngine = snapshot.settings.freeCloudEngine,
          hfToken = snapshot.settings.hfToken,
        )

        // Recycle intermediate burst crops not retained by CaptureResult
        for (i in 1 until croppedBitmaps.size) {
          val bmp = croppedBitmaps[i]
          if (bmp !== result.baseSrBitmap && bmp !== result.enhancedBitmap) {
            bmp.recycle()
          }
        }

        if (snapshot.settings.autoSaveEnabled) {
          _uiState.update { it.copy(processingPhase = ProcessingPhase.SAVING) }
          val saved = galleryRepository.saveBitmapToGallery(
            bitmap = result.enhancedBitmap,
            zoomRatio = snapshot.targetZoom,
          )
          if (saved != null) {
            result = result.copy(savedUri = saved.uri)
            _uiState.update { state ->
              state.copy(savedPhotos = listOf(saved) + state.savedPhotos)
            }
          }
        }

        _uiState.update {
          it.copy(
            processingPhase = ProcessingPhase.IDLE,
            captureResult = result,
            activeScreen = ActiveScreen.RESULT,
          )
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: TimeoutCancellationException) {
        _uiState.update {
          it.copy(
            processingPhase = ProcessingPhase.IDLE,
            errorMessage = "Tempo esgotado na IA gratuita. Toque em IA+ para alternar para o modo Offline Pro.",
          )
        }
      } catch (e: Throwable) {
        _uiState.update {
          it.copy(
            processingPhase = ProcessingPhase.IDLE,
            errorMessage = e.localizedMessage ?: "Erro ao processar foto com IA.",
          )
        }
      }
    }
  }

  fun switchResultPreset(preset: EnhancementPreset) {
    val current = _uiState.value.captureResult ?: return
    if (current.preset == preset) return
    val settings = _uiState.value.settings
    val useCloudAi = settings.cloudAiEnabled
    viewModelScope.launch {
      if (useCloudAi && current.telemetry.totalZoom >= 1.5f) {
        _uiState.update { it.copy(processingPhase = ProcessingPhase.ENHANCING_AI) }
      }
      try {
        prefsRepository.setPreferredPreset(preset)
        val updated = pipeline.reEnhanceWithPreset(
          current = current,
          newPreset = preset,
          useCloudAi = useCloudAi,
          freeCloudEngine = settings.freeCloudEngine,
          hfToken = settings.hfToken,
        )
        _uiState.update {
          it.copy(
            processingPhase = ProcessingPhase.IDLE,
            captureResult = updated.copy(savedUri = null),
            statusBanner = null,
          )
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: TimeoutCancellationException) {
        _uiState.update {
          it.copy(
            processingPhase = ProcessingPhase.IDLE,
            errorMessage = "Tempo esgotado ao aplicar estilo na nuvem gratuita.",
          )
        }
      } catch (e: Throwable) {
        _uiState.update {
          it.copy(
            processingPhase = ProcessingPhase.IDLE,
            errorMessage = e.localizedMessage ?: "Erro ao reprocessar foto.",
          )
        }
      }
    }
  }

  fun saveCurrentResultToGallery() {
    val current = _uiState.value.captureResult ?: return
    if (current.savedUri != null) return
    viewModelScope.launch {
      _uiState.update { it.copy(processingPhase = ProcessingPhase.SAVING) }
      val saved = galleryRepository.saveBitmapToGallery(
        bitmap = current.enhancedBitmap,
        zoomRatio = current.telemetry.totalZoom,
      )
      if (saved != null) {
        _uiState.update { state ->
          state.copy(
            processingPhase = ProcessingPhase.IDLE,
            captureResult = current.copy(savedUri = saved.uri),
            savedPhotos = listOf(saved) + state.savedPhotos,
            statusBanner = "Salvo em Pictures/ZoomIA",
          )
        }
      } else {
        _uiState.update {
          it.copy(
            processingPhase = ProcessingPhase.IDLE,
            errorMessage = "Não foi possível salvar na galeria.",
          )
        }
      }
    }
  }

  fun refreshGallery() {
    viewModelScope.launch {
      val photos = galleryRepository.loadAppPhotos()
      _uiState.update { it.copy(savedPhotos = photos) }
    }
  }

  fun deleteGalleryPhoto(uri: Uri) {
    viewModelScope.launch {
      if (galleryRepository.deletePhoto(uri)) {
        _uiState.update { state ->
          state.copy(savedPhotos = state.savedPhotos.filterNot { it.uri == uri })
        }
      }
    }
  }

  fun openGallery() {
    refreshGallery()
    _uiState.update { it.copy(activeScreen = ActiveScreen.GALLERY) }
  }

  fun returnToCamera() {
    _uiState.update {
      it.copy(
        activeScreen = ActiveScreen.CAMERA,
        errorMessage = null,
        statusBanner = null,
      )
    }
  }

  fun dismissError() {
    _uiState.update { it.copy(errorMessage = null) }
  }

  fun dismissBanner() {
    _uiState.update { it.copy(statusBanner = null) }
  }

  override fun onCleared() {
    super.onCleared()
    srEngine.close()
  }
}
