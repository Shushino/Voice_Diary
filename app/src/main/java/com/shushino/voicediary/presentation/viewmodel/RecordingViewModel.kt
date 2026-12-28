package com.shushino.voicediary.presentation.viewmodel

import android.os.SystemClock
import com.shushino.voicediary.data.manager.VoiceGain
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.shushino.voicediary.data.manager.AudioRecorderManager
import com.shushino.voicediary.domain.model.VoiceNote
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject

data class RecordingUiState(
    val gainDb: Int = VoiceGain.DEFAULT_DB,
    val isRecording: Boolean = false,
    val isSaving: Boolean = false,
    val isPaused: Boolean = false,
    val elapsedMs: Long = 0L,
    val amplitudes: List<Float> = emptyList(),
    val showWarning: Boolean = false,
    val interrupted: Boolean = false,
    val retry: Boolean = false,
    val failed: Boolean = false,
    val isFinished: Boolean = false
)

@HiltViewModel
class RecordingViewModel @Inject constructor(
    @dagger.hilt.android.qualifiers.ApplicationContext private val context: android.content.Context,
    private val files: com.shushino.voicediary.data.manager.PrivateFiles,
    private val recorderManager: AudioRecorderManager
) : ViewModel() {

    private val _state = MutableStateFlow(RecordingUiState())
    val state = _state.asStateFlow()

    private var attach: (suspend (VoiceNote) -> Unit)? = null
    private var cleared = false
    internal var now: () -> Long = { SystemClock.elapsedRealtime() }
    internal var io: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO

    private var timerJob: Job? = null
    private var samplerJob: Job? = null
    private var recording: java.io.RandomAccessFile? = null
    private var recordingName: String? = null

    // Real elapsed recording time (excluding pauses), immune to timer drift.
    private var accumulatedMs = 0L
    private var segmentStartRealtime = 0L
    private var autoStopTriggered = false

    private fun currentElapsedMs(): Long =
        accumulatedMs + if (segmentStartRealtime > 0) now() - segmentStartRealtime else 0L

    fun adjustGain(step: Int) {
        val choices = VoiceGain.presets
        val index = choices.indexOf(state.value.gainDb)
        val db = choices[(index + step).coerceIn(choices.indices)]
        recorderManager.setGain(db)
        _state.update { it.copy(gainDb = db) }
    }

    fun start(outputPath: String, save: suspend (VoiceNote) -> Unit) {
        check(recording == null && !_state.value.isSaving)
        val file = File(outputPath)
        recorderManager.setGain(state.value.gainDb)
        recording = recorderManager.startRecording(file)
        recordingName = file.name
        attach = save
        accumulatedMs = 0L
        autoStopTriggered = false
        segmentStartRealtime = now()
        _state.update {
            it.copy(
                isRecording = true,
                isPaused = false,
                elapsedMs = 0L,
                amplitudes = emptyList(),
                showWarning = false,
                isFinished = false
            )
        }
        startTimer()
        startSampler()
    }

    fun pause() {
        if (!_state.value.isRecording || _state.value.isPaused) return
        try { recorderManager.pauseRecording() } catch (_: Exception) { stopAndSave(); return }
        accumulatedMs = currentElapsedMs()
        segmentStartRealtime = 0L
        _state.update { it.copy(isPaused = true, elapsedMs = accumulatedMs) }
        timerJob?.cancel()
        samplerJob?.cancel()
    }

    fun resume() {
        if (!_state.value.isRecording || !_state.value.isPaused) return
        try { recorderManager.resumeRecording() } catch (_: Exception) { stopAndSave(); return }
        segmentStartRealtime = now()
        _state.update { it.copy(isPaused = false) }
        startTimer()
        startSampler()
    }

    fun stopAndSave() {
        val current = state.value
        if (current.isSaving || (!current.isRecording && !current.retry)) return
        stopJobs()
        val source = requireNotNull(recording)
        val name = requireNotNull(recordingName)
        val duration = if (current.retry) current.elapsedMs else currentElapsedMs()
        _state.update { it.copy(isRecording = false, isSaving = true, retry = false, elapsedMs = duration) }
        viewModelScope.launch {
            withContext(kotlinx.coroutines.NonCancellable) {
                val dest = File(context.filesDir, "voicenotes/$name")
                if (!current.retry && !withContext(io) { recorderManager.stopRecording() }) {
                    source.close()
                    recording = null
                    _state.update { it.copy(isSaving = false, failed = true) }
                    return@withContext
                }
                try {
                    withContext(io) {
                        source.seek(0)
                        files.write(dest, java.nio.channels.Channels.newInputStream(source.channel))
                    }
                    requireNotNull(attach).invoke(VoiceNote(
                        entryId = 0, filePath = dest.absolutePath, durationMs = duration,
                        createdAt = System.currentTimeMillis(), label = null, transcript = null, deletedAt = null
                    ))
                } catch (e: Exception) {
                    dest.delete()
                    if (cleared) source.close()
                    _state.update { it.copy(isSaving = false, retry = true) }
                    return@withContext
                }
                source.close()
                recording = null
                _state.update { it.copy(isSaving = false, isFinished = true) }
            }
        }
    }

    fun discard() {
        if (state.value.isSaving) return
        stopJobs()
        val source = recording
        val live = state.value.isRecording
        recording = null
        _state.update { it.copy(isRecording = false, isSaving = true) }
        viewModelScope.launch {
            withContext(io + kotlinx.coroutines.NonCancellable) {
                if (live) recorderManager.stopRecording()
                source?.close()
            }
            reset()
        }
    }

    fun reset() {
        attach = null
        recordingName = null
        stopJobs()
        _state.update { RecordingUiState(gainDb = it.gainDb) }
    }

    private fun startTimer() {
        timerJob?.cancel()
        timerJob = viewModelScope.launch {
            while (true) {
                delay(500)
                val elapsed = currentElapsedMs()
                if (elapsed >= maxDurationMs && !autoStopTriggered) {
                    autoStopTriggered = true
                    stopAndSave()
                    return@launch
                }
                _state.update {
                    it.copy(
                        elapsedMs = elapsed,
                        showWarning = elapsed >= warnThresholdMs && elapsed < maxDurationMs
                    )
                }
            }
        }
    }

    private fun startSampler() {
        samplerJob?.cancel()
        samplerJob = viewModelScope.launch {
            while (true) {
                delay(100)
                if (recorderManager.hasFailed()) {
                    _state.update { it.copy(interrupted = true) }
                    stopAndSave()
                    return@launch
                }
                val amplitude = recorderManager.getAmplitude().toFloat()
                _state.update {
                    val newAmplitudes = (it.amplitudes + amplitude).takeLast(50)
                    it.copy(amplitudes = newAmplitudes)
                }
            }
        }
    }

    private fun stopJobs() {
        timerJob?.cancel()
        samplerJob?.cancel()
    }

    override fun onCleared() {
        stopJobs()
        cleared = true
        if (!state.value.isSaving) {
            val source = recording
            val live = state.value.isRecording
            if (source != null) kotlinx.coroutines.CoroutineScope(io).launch {
                if (live) recorderManager.stopRecording()
                source.close()
            }
        }
        super.onCleared()
    }

    companion object {
        private const val warnThresholdMs = 9 * 60 * 1000L
        private const val maxDurationMs = 10 * 60 * 1000L
    }
}
