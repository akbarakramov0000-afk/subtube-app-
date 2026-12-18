package com.example.ui

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.ai.AiSubtitleService
import com.example.ai.BatchAiMode
import com.example.data.ExportFormat
import com.example.data.LanguageFilter
import com.example.data.SubtitleCueEntity
import com.example.data.SubtitleDatabase
import com.example.data.SubtitleFormatter
import com.example.data.SubtitleRepository
import com.example.data.VideoProjectEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private const val TAG = "SubTubeViewModel"

sealed interface AiOperationState {
    data object Ready : AiOperationState
    data class Running(val label: String) : AiOperationState
    data class Error(val message: String) : AiOperationState
}

data class SubTubeUiState(
    val projects: List<VideoProjectEntity> = emptyList(),
    val activeProject: VideoProjectEntity? = null,
    val urlInput: String = "https://www.youtube.com/watch?v=aqz-KE-bpKQ",
    val isLoadingVideo: Boolean = false,
    val cues: List<SubtitleCueEntity> = emptyList(),
    val exportFormat: ExportFormat = ExportFormat.SRT,
    val languageFilter: LanguageFilter = LanguageFilter.BOTH,
    val exportPreview: String = "",
    val aiState: AiOperationState = AiOperationState.Ready,
    val translatingCueId: Long? = null,
    val editingTimestampCue: SubtitleCueEntity? = null,
    val showAiSheet: Boolean = false,
    val showProjectsSheet: Boolean = false,
)

sealed interface UiFeedback {
    data class Message(val text: String) : UiFeedback
    data class UndoDelete(val text: String, val deletedCue: SubtitleCueEntity) : UiFeedback
}

class SubTubeViewModel(application: Application) : AndroidViewModel(application) {

    private val database = SubtitleDatabase.getInstance(application)
    private val repository = SubtitleRepository(database.subtitleDao())
    private val aiService = AiSubtitleService()

    private val _uiState = MutableStateFlow(SubTubeUiState())
    val uiState: StateFlow<SubTubeUiState> = _uiState.asStateFlow()

    private val _feedback = MutableSharedFlow<UiFeedback>(extraBufferCapacity = 8)
    val feedback: SharedFlow<UiFeedback> = _feedback.asSharedFlow()

    private var cuesCollectJob: Job? = null
    private val pendingSaveJobs = mutableMapOf<Long, Job>()

    init {
        viewModelScope.launch {
            repository.projects.collect { list ->
                _uiState.update { state -> state.copy(projects = list) }
            }
        }
        viewModelScope.launch {
            val initial = repository.getOrCreateInitialProject()
            selectProject(initial)
        }
    }

    fun selectProject(project: VideoProjectEntity) {
        flushPendingSaves()
        _uiState.update {
            it.copy(
                activeProject = project,
                urlInput = project.url,
                showProjectsSheet = false,
            )
        }
        cuesCollectJob?.cancel()
        cuesCollectJob = viewModelScope.launch {
            repository.observeCues(project.id).collect { cueList ->
                _uiState.update { state ->
                    val merged = cueList.map { dbCue ->
                        // Keep in-flight local edits while debounce is active
                        if (pendingSaveJobs[dbCue.id]?.isActive == true) {
                            state.cues.firstOrNull { it.id == dbCue.id } ?: dbCue
                        } else {
                            dbCue
                        }
                    }
                    state.copy(
                        cues = merged,
                        exportPreview = SubtitleFormatter.buildExportContent(
                            cues = merged,
                            format = state.exportFormat,
                            filter = state.languageFilter,
                        ),
                    )
                }
            }
        }
    }

    fun onUrlInputChanged(value: String) {
        _uiState.update { it.copy(urlInput = value) }
    }

    fun loadYouTubeLink() {
        val rawUrl = _uiState.value.urlInput.trim()
        val id = repository.extractYouTubeId(rawUrl)
        if (id == null) {
            emitMessage("To'g'ri YouTube havolasini kiriting")
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isLoadingVideo = true) }
            try {
                val project = repository.loadOrCreateYouTubeProject(rawUrl)
                if (project != null) {
                    val existingCues = repository.getCuesOnce(project.id)
                    selectProject(project)
                    if (existingCues.isEmpty()) {
                        emitMessage("Video yuklandi! AI orqali subtitr yaratishingiz yoki qator qo'shishingiz mumkin.")
                    } else {
                        emitMessage("Video havolasi yuklandi")
                    }
                } else {
                    emitMessage("YouTube havolasini o'qib bo'lmadi")
                }
            } finally {
                _uiState.update { it.copy(isLoadingVideo = false) }
            }
        }
    }

    fun selectFormat(format: ExportFormat) {
        _uiState.update { state ->
            state.copy(
                exportFormat = format,
                exportPreview = SubtitleFormatter.buildExportContent(
                    cues = state.cues,
                    format = format,
                    filter = state.languageFilter,
                ),
            )
        }
    }

    fun selectLanguageFilter(filter: LanguageFilter) {
        _uiState.update { state ->
            state.copy(
                languageFilter = filter,
                exportPreview = SubtitleFormatter.buildExportContent(
                    cues = state.cues,
                    format = state.exportFormat,
                    filter = filter,
                ),
            )
        }
    }

    fun updateCueText(cueId: Long, uzText: String? = null, arText: String? = null) {
        var updatedCue: SubtitleCueEntity? = null
        _uiState.update { state ->
            val newCues = state.cues.map { cue ->
                if (cue.id == cueId) {
                    val modified = cue.copy(
                        uzText = uzText ?: cue.uzText,
                        arText = arText ?: cue.arText,
                    )
                    updatedCue = modified
                    modified
                } else {
                    cue
                }
            }
            state.copy(
                cues = newCues,
                exportPreview = SubtitleFormatter.buildExportContent(
                    cues = newCues,
                    format = state.exportFormat,
                    filter = state.languageFilter,
                ),
            )
        }

        val cueToSave = updatedCue ?: return
        pendingSaveJobs[cueId]?.cancel()
        pendingSaveJobs[cueId] = viewModelScope.launch {
            delay(300L)
            repository.updateCue(cueToSave)
        }
    }

    fun addCue() {
        val project = _uiState.value.activeProject ?: return
        viewModelScope.launch {
            repository.addCue(
                projectId = project.id,
                uzText = "Yangi subtitr matnini bu yerga yozing...",
                arText = "اكتب نص الترجمة الجديد هنا...",
            )
            emitMessage("Yangi qator qo'shildi")
        }
    }

    fun deleteCue(cue: SubtitleCueEntity) {
        val project = _uiState.value.activeProject ?: return
        pendingSaveJobs.remove(cue.id)?.cancel()
        viewModelScope.launch {
            repository.deleteCue(project.id, cue.id)
            _feedback.tryEmit(
                UiFeedback.UndoDelete(
                    text = "Qator o'chirildi",
                    deletedCue = cue,
                )
            )
        }
    }

    fun undoDeleteCue(cue: SubtitleCueEntity) {
        viewModelScope.launch {
            repository.restoreCue(cue)
            emitMessage("Qator qayta tiklandi")
        }
    }

    fun openTimestampEditor(cue: SubtitleCueEntity) {
        _uiState.update { it.copy(editingTimestampCue = cue) }
    }

    fun dismissTimestampEditor() {
        _uiState.update { it.copy(editingTimestampCue = null) }
    }

    fun saveTimestamps(cue: SubtitleCueEntity, startMs: Long, endMs: Long) {
        if (startMs < 0L || endMs <= startMs) {
            emitMessage("Tugash vaqti boshlanish vaqtidan katta bo'lishi kerak")
            return
        }
        val updated = cue.copy(startMs = startMs, endMs = endMs)
        _uiState.update { it.copy(editingTimestampCue = null) }
        viewModelScope.launch {
            repository.updateCue(updated)
            emitMessage("Vaqt belgisi yangilandi")
        }
    }

    fun copyExportToClipboard(context: Context) {
        val state = _uiState.value
        val content = state.exportPreview
        if (content.isBlank()) {
            emitMessage("Nusxalash uchun subtitr qatorlari yo'q")
            return
        }
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("SubTube ${state.exportFormat.badge}", content))
        emitMessage("${state.exportFormat.badge} matni nusxalandi!")
    }

    fun suggestedExportFileName(): String {
        val state = _uiState.value
        val title = state.activeProject?.title ?: "subtube_subtitles"
        return SubtitleFormatter.sanitizeFileName(title, state.exportFormat)
    }

    fun saveExportToUri(context: Context, uri: Uri) {
        val content = _uiState.value.exportPreview
        val formatBadge = _uiState.value.exportFormat.badge
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openOutputStream(uri)?.use { stream ->
                        stream.write(content.toByteArray(Charsets.UTF_8))
                        stream.flush()
                    } ?: error("Faylni ochib bo'lmadi")
                }
            }
            if (result.isSuccess) {
                emitMessage("$formatBadge fayli saqlandi!")
            } else {
                Log.e(TAG, "Failed to write export file", result.exceptionOrNull())
                emitMessage("Faylni saqlashda xatolik yuz berdi")
            }
        }
    }

    fun shareExportFile(context: Context) {
        val state = _uiState.value
        val content = state.exportPreview
        if (content.isBlank()) {
            emitMessage("Ulashish uchun subtitr qatorlari yo'q")
            return
        }
        viewModelScope.launch {
            val fileResult = withContext(Dispatchers.IO) {
                runCatching {
                    val dir = File(context.cacheDir, "exports").apply { mkdirs() }
                    val fileName = suggestedExportFileName()
                    val file = File(dir, fileName)
                    file.writeText(content, Charsets.UTF_8)
                    FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                }
            }
            fileResult.onSuccess { uri ->
                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                    type = state.exportFormat.mimeType
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_SUBJECT, state.activeProject?.title ?: "SubTube")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                val chooser = Intent.createChooser(shareIntent, "Subtitr faylini ulashish")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(chooser)
            }.onFailure { e ->
                Log.e(TAG, "Failed to share export file", e)
                emitMessage("Ulashishda xatolik yuz berdi")
            }
        }
    }

    fun importSubtitleFromUri(context: Context, uri: Uri) {
        val project = _uiState.value.activeProject ?: return
        viewModelScope.launch {
            val rawResult = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use {
                        it.readText()
                    } ?: error("Faylni o'qib bo'lmadi")
                }
            }
            rawResult.onSuccess { text ->
                val parsed = SubtitleFormatter.parseImportedText(text)
                if (parsed.isEmpty()) {
                    emitMessage("Faylda subtitr qatorlari topilmadi")
                    return@onSuccess
                }
                val entities = parsed.mapIndexed { idx, cue ->
                    SubtitleCueEntity(
                        projectId = project.id,
                        orderIndex = idx,
                        startMs = cue.startMs,
                        endMs = cue.endMs,
                        uzText = cue.uzText,
                        arText = cue.arText,
                    )
                }
                repository.replaceCues(project.id, entities)
                emitMessage("${entities.size} ta subtitr qatori yuklandi!")
            }.onFailure { e ->
                Log.e(TAG, "Failed to import subtitle file", e)
                emitMessage("Faylni import qilishda xatolik")
            }
        }
    }

    fun deleteProject(project: VideoProjectEntity) {
        viewModelScope.launch {
            val remaining = _uiState.value.projects.filter { it.id != project.id }
            repository.deleteProject(project)
            if (_uiState.value.activeProject?.id == project.id) {
                val next = remaining.firstOrNull() ?: repository.getOrCreateInitialProject()
                selectProject(next)
            }
            emitMessage("Loyiha o'chirildi")
        }
    }

    fun setShowAiSheet(visible: Boolean) {
        _uiState.update {
            it.copy(
                showAiSheet = visible,
                aiState = if (!visible && it.aiState is AiOperationState.Error) AiOperationState.Ready else it.aiState,
            )
        }
    }

    fun setShowProjectsSheet(visible: Boolean) {
        _uiState.update { it.copy(showProjectsSheet = visible) }
    }

    fun clearAiError() {
        _uiState.update { it.copy(aiState = AiOperationState.Ready) }
    }

    fun translateSingleCue(cue: SubtitleCueEntity, uzToArabic: Boolean) {
        if (_uiState.value.translatingCueId != null) return
        val sourceText = if (uzToArabic) cue.uzText else cue.arText
        if (sourceText.isBlank()) {
            emitMessage(if (uzToArabic) "Avval O'zbekcha matn kiriting" else "Avval Arabcha matn kiriting")
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(translatingCueId = cue.id, aiState = AiOperationState.Ready) }
            try {
                val (uz, ar) = aiService.translateSingleCue(cue, uzToArabic)
                val updated = if (uzToArabic) {
                    cue.copy(arText = ar)
                } else {
                    cue.copy(uzText = uz)
                }
                repository.updateCue(updated)
                emitMessage("Qator AI bilan tarjima qilindi!")
            } catch (e: TimeoutCancellationException) {
                Log.e(TAG, "Single cue translation timed out", e)
                val msg = "So'rov vaqti tugadi. Qayta urinib ko'ring."
                _uiState.update { it.copy(aiState = AiOperationState.Error(msg)) }
                emitMessage(msg)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Single cue translation failed", e)
                val msg = friendlyAiError(e)
                _uiState.update { it.copy(aiState = AiOperationState.Error(msg)) }
                emitMessage(msg)
            } finally {
                _uiState.update { it.copy(translatingCueId = null) }
            }
        }
    }

    fun runBatchAi(mode: BatchAiMode) {
        val project = _uiState.value.activeProject ?: return
        val cues = _uiState.value.cues
        if (cues.isEmpty()) {
            emitMessage("Avval subtitr qatorlarini qo'shing")
            return
        }
        val label = when (mode) {
            BatchAiMode.TRANSLATE_UZ_TO_AR -> "O'zbekchadan Arabchaga tarjima qilinmoqda..."
            BatchAiMode.TRANSLATE_AR_TO_UZ -> "Arabchadan O'zbekchaga tarjima qilinmoqda..."
            BatchAiMode.POLISH_BOTH -> "Subtitrlar AI bilan yaxshilanmoqda..."
        }
        viewModelScope.launch {
            flushPendingSaves()
            _uiState.update { it.copy(aiState = AiOperationState.Running(label)) }
            try {
                val updatedCues = aiService.processBatchCues(cues, mode)
                repository.replaceCues(project.id, updatedCues)
                _uiState.update { it.copy(aiState = AiOperationState.Ready, showAiSheet = false) }
                emitMessage("Barcha qatorlar AI bilan yangilandi!")
            } catch (e: TimeoutCancellationException) {
                Log.e(TAG, "Batch AI timed out", e)
                _uiState.update {
                    it.copy(aiState = AiOperationState.Error("AI javob vaqti tugadi. Qayta urinib ko'ring."))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Batch AI failed", e)
                _uiState.update {
                    it.copy(aiState = AiOperationState.Error(friendlyAiError(e)))
                }
            }
        }
    }

    fun generateCuesWithAi(topicOrTranscript: String, cueCount: Int) {
        val project = _uiState.value.activeProject ?: return
        viewModelScope.launch {
            _uiState.update {
                it.copy(aiState = AiOperationState.Running("Ikki tilli subtitrlar yaratilmoqda..."))
            }
            try {
                val drafts = aiService.generateDraftCues(
                    videoTitle = project.title,
                    topicOrTranscript = topicOrTranscript,
                    desiredCueCount = cueCount,
                )
                if (drafts.isEmpty()) {
                    _uiState.update {
                        it.copy(aiState = AiOperationState.Error("AI subtitr qatorlarini yaratmadi. Qayta urinib ko'ring."))
                    }
                    return@launch
                }
                val entities = drafts.mapIndexed { idx, draft ->
                    SubtitleCueEntity(
                        projectId = project.id,
                        orderIndex = idx,
                        startMs = draft.startSeconds * 1_000L,
                        endMs = draft.endSeconds * 1_000L,
                        uzText = draft.uzText,
                        arText = draft.arText,
                    )
                }
                repository.replaceCues(project.id, entities)
                _uiState.update { it.copy(aiState = AiOperationState.Ready, showAiSheet = false) }
                emitMessage("${entities.size} ta yangi AI subtitr qatori yaratildi!")
            } catch (e: TimeoutCancellationException) {
                Log.e(TAG, "Draft generation timed out", e)
                _uiState.update {
                    it.copy(aiState = AiOperationState.Error("AI javob vaqti tugadi. Qayta urinib ko'ring."))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Draft generation failed", e)
                _uiState.update {
                    it.copy(aiState = AiOperationState.Error(friendlyAiError(e)))
                }
            }
        }
    }

    private fun friendlyAiError(e: Exception): String {
        val raw = e.localizedMessage ?: "AI xatoligi yuz berdi."
        return when {
            raw.contains("App Check", ignoreCase = true) || raw.contains("403") ->
                "AI ulanishini tekshirishda xatolik (App Check / 403): $raw"
            raw.contains("quota", ignoreCase = true) || raw.contains("429") ->
                "AI so'rovlar limiti vaqtincha tugadi. Birozdan so'ng urinib ko'ring."
            raw.contains("network", ignoreCase = true) || raw.contains("Unable to resolve", ignoreCase = true) ->
                "Internet aloqasini tekshiring va qayta urinib ko'ring."
            else -> "AI xatoligi: $raw"
        }
    }

    private fun flushPendingSaves() {
        val jobs = pendingSaveJobs.values.toList()
        pendingSaveJobs.clear()
        jobs.forEach { it.cancel() }
        val currentCues = _uiState.value.cues
        if (currentCues.isNotEmpty()) {
            viewModelScope.launch {
                currentCues.forEach { repository.updateCue(it) }
            }
        }
    }

    private fun emitMessage(text: String) {
        _feedback.tryEmit(UiFeedback.Message(text))
    }

    override fun onCleared() {
        flushPendingSaves()
        super.onCleared()
    }
}
