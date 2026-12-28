package com.shushino.voicediary.presentation.viewmodel

import android.content.Context
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.shushino.voicediary.data.manager.DraftManager
import com.shushino.voicediary.data.manager.EntryDraft
import com.shushino.voicediary.domain.model.DiaryEntry
import com.shushino.voicediary.domain.model.Mood
import com.shushino.voicediary.domain.model.Photo
import com.shushino.voicediary.domain.model.VoiceNote
import com.shushino.voicediary.domain.repository.DiaryRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class CreateEditViewModel @Inject constructor(
    private val diaryRepository: DiaryRepository,
    private val files: com.shushino.voicediary.data.manager.PrivateFiles,
    private val draftManager: DraftManager,
    private val savedStateHandle: SavedStateHandle,
    private val transaction: com.shushino.voicediary.data.manager.RestoreTransaction
) : ViewModel() {

    private val _state = MutableStateFlow(CreateEditUiState())
    val state: StateFlow<CreateEditUiState> = _state.asStateFlow()

    private val _eventFlow = MutableSharedFlow<CreateEditEvent>()
    val eventFlow = _eventFlow.asSharedFlow()

    val photosForEntry: StateFlow<List<Photo>> = state
        .map { it.entryId }
        .distinctUntilChanged()
        .flatMapLatest { id ->
            if (id != null && id != -1L) {
                diaryRepository.getPhotosForEntry(id)
            } else {
                flowOf(emptyList())
            }
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    private var autoSaveJob: Job? = null
    private val entryId: Long? = savedStateHandle.get<Long>("entryId").takeIf { it != -1L }

    private val saveMutex = Mutex()
    private var baseline = CreateEditUiState().draft()
    private var draftReadable = true
    private fun CreateEditUiState.draft() = EntryDraft(title, body, selectedMood.name, tags)
    fun hasChanges() = state.value.draft() != baseline || !draftReadable
    fun dismissError() = _state.update { it.copy(error = null) }

    init {
        _state.update { it.copy(entryId = entryId, isLoading = true) }
        viewModelScope.launch {
            if (entryId != null) {
                val row = try {
                    diaryRepository.getEntryById(entryId).firstOrNull()
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    null
                }
                if (row == null) {
                    _state.update { it.copy(error = "Cannot load this entry. Go back and try again.") }
                    return@launch
                }
                _state.update { it.copy(title = row.title.orEmpty(), body = row.body,
                    selectedMood = row.mood, tags = row.tags, wordCount = countWords(row.body),
                    originalCreatedAt = row.createdAt) }
                baseline = state.value.draft()
            }
            try {
                draftManager.draftFlow(entryId).firstOrNull()?.let { draft ->
                    _state.update { it.copy(title = draft.title, body = draft.body,
                        selectedMood = Mood.valueOf(draft.mood), tags = draft.tags,
                        wordCount = countWords(draft.body), showDraftRestoredBanner = true) }
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                draftReadable = false
                _state.update { it.copy(error = "Draft unreadable. Autosave paused. Save or discard to replace it.") }
            }
            _state.update { it.copy(isLoading = false) }
            autoSaveJob = viewModelScope.launch {
                var last = state.value.draft()
                while (true) {
                    delay(1500)
                    saveMutex.withLock {
                        val current = state.value
                        if (!draftReadable || current.draft() == last) return@withLock
                        try {
                            if (hasChanges()) draftManager.saveDraft(current.draft(), current.entryId)
                            else draftManager.clearDraft(current.entryId)
                            last = current.draft()
                        } catch (e: Exception) {
                            if (e is kotlinx.coroutines.CancellationException) throw e
                            _state.update { it.copy(error = "Draft not saved. Check free storage.") }
                        }
                    }
                }
            }
        }
    }

    fun onTitleChange(title: String) {
        _state.update { it.copy(title = title) }
    }

    fun onBodyChange(body: String) {
        _state.update { it.copy(body = body, wordCount = countWords(body)) }
    }

    fun setMood(mood: Mood) {
        _state.update { it.copy(selectedMood = mood) }
    }

    fun addTag(name: String) {
        if (name.isNotBlank() && !state.value.tags.contains(name)) {
            _state.update { it.copy(tags = it.tags + name) }
        }
    }

    fun removeTag(name: String) {
        _state.update { it.copy(tags = it.tags - name) }
    }

    fun dismissBanner() {
        _state.update { it.copy(showDraftRestoredBanner = false) }
    }

    fun discardDraft() = finishEditing(discard = true)

    suspend fun attachVoiceNote(note: VoiceNote) = attach { id ->
        diaryRepository.addVoiceNote(note.copy(entryId = id))
    }

    suspend fun attachPhoto(context: Context, uri: Uri): Boolean {
        val path = copyImageToInternal(context, uri) ?: return false
        return try {
            attach { id -> diaryRepository.addPhoto(Photo(entryId = id, filePath = path, createdAt = System.currentTimeMillis())) }
            true
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            File(path).delete()
            false
        }
    }

    fun deletePhoto(id: Long) {
        viewModelScope.launch {
            diaryRepository.deletePhoto(id)
        }
    }

    suspend fun copyImageToInternal(context: Context, uri: Uri): String? {
        return withContext(Dispatchers.IO) {
            try {
                val photosDir = File(context.filesDir, "photos")
                if (!photosDir.exists()) photosDir.mkdirs()

                val fileName = "photo_${System.currentTimeMillis()}.jpg"
                val destinationFile = File(photosDir, fileName)

                context.contentResolver.openInputStream(uri)?.use { files.write(destinationFile, it) }
                    ?: return@withContext null
                destinationFile.absolutePath
            } catch (e: Exception) {
                null
            }
        }
    }



    private suspend fun attach(insert: suspend (Long) -> Unit) = saveMutex.withLock {
        check(!state.value.isLoading && !state.value.isSaving)
        val before = state.value
        val row = before.row()
        var id = before.entryId
        withContext(kotlinx.coroutines.NonCancellable) {
            transaction.run {
                if (id == null) id = diaryRepository.createEntry(row)
                insert(requireNotNull(id))
            }
            if (before.entryId == null) {
                bindEntry(requireNotNull(id), row.createdAt, before)
                if (draftReadable) runCatching { draftManager.clearDraft(null) }
                    .onFailure { _state.update { it.copy(error = "Attachment saved. Old draft could not be cleared.") } }
            }
        }
    }

    private fun bindEntry(id: Long, created: Long, before: CreateEditUiState) {
        savedStateHandle["entryId"] = id
        baseline = before.draft()
        _state.update { it.copy(entryId = id, originalCreatedAt = created) }
    }

    private fun CreateEditUiState.row(): DiaryEntry {
        val currentState = this
        val now = System.currentTimeMillis()
        val createdAt = if (currentState.entryId != null && currentState.entryId != -1L) {
            currentState.originalCreatedAt ?: now
        } else {
            now
        }
        return DiaryEntry(
            id = currentState.entryId ?: 0L,
            title = currentState.title,
            body = currentState.body,
            mood = currentState.selectedMood,
            tags = currentState.tags,
            createdAt = createdAt,
            updatedAt = now,
            deletedAt = null
        )
    }

    fun saveEntry() = finishEditing(discard = false)

    private fun finishEditing(discard: Boolean) {
        if (state.value.isSaving || state.value.isLoading) return
        _state.update { it.copy(isSaving = true) }
        viewModelScope.launch {
            try {
                saveMutex.withLock {
                    val before = state.value
                    if (!discard) {
                        val row = before.row()
                        if (before.entryId == null) {
                            bindEntry(diaryRepository.createEntry(row), row.createdAt, before)
                        } else diaryRepository.updateEntry(row)
                    }
                    draftManager.clearDraft(before.entryId)
                    autoSaveJob?.cancel()
                }
                _eventFlow.emit(CreateEditEvent.Saved)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                _state.update { it.copy(error = "Could not finish. Check storage and retry.") }
            } finally {
                _state.update { it.copy(isSaving = false) }
            }
        }
    }

    private fun countWords(text: String): Int {
        if (text.isBlank()) return 0
        return text.trim().split("\\s+".toRegex()).size
    }

    override fun onCleared() {
        autoSaveJob?.cancel()
        super.onCleared()
    }
}
