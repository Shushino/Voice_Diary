package com.shushino.voicediary.presentation.ui.screens

import com.shushino.voicediary.data.manager.mediaUri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.result.PickVisualMediaRequest
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import coil.compose.AsyncImage
import com.shushino.voicediary.data.manager.AudioImportManager
import com.shushino.voicediary.domain.model.Mood
import com.shushino.voicediary.domain.model.VoiceNote
import com.shushino.voicediary.presentation.ui.components.MoodChip
import com.shushino.voicediary.presentation.ui.components.RecordingBottomSheet
import com.shushino.voicediary.presentation.viewmodel.CreateEditEvent
import com.shushino.voicediary.presentation.viewmodel.CreateEditViewModel
import com.google.accompanist.permissions.ExperimentalPermissionsApi
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class, ExperimentalPermissionsApi::class)
@Composable
fun CreateEditScreen(
    onNavigateBack: () -> Unit,
    locked: Boolean,
    viewModel: CreateEditViewModel = hiltViewModel(),
    audioImportManager: AudioImportManager
) {
    val state by viewModel.state.collectAsState()
    val photos by viewModel.photosForEntry.collectAsState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val recorder = hiltViewModel<com.shushino.voicediary.presentation.viewmodel.RecordingViewModel>()
    val recording by recorder.state.collectAsState()
    var showRecordingSheet by remember { mutableStateOf(false) }
    var confirming by remember { mutableStateOf(false) }
    var pendingPhoto by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<android.net.Uri?>(null) }
    var pendingAudio by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<android.net.Uri?>(null) }
    val imageLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { pendingPhoto = it }
    val audioLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { pendingAudio = it }

    if (locked) return
    val importing = pendingPhoto != null || pendingAudio != null
    LaunchedEffect(pendingPhoto, pendingAudio, state.isLoading) {
        if (state.isLoading) return@LaunchedEffect
        pendingPhoto?.let { uri ->
            val added = viewModel.attachPhoto(context, uri)
            pendingPhoto = null
            if (!added) scope.launch { snackbarHostState.showSnackbar("Couldn't add image.") }
        }
        pendingAudio?.let { uri ->
            val result = audioImportManager.validateAndCopyAudioFile(uri)
            val message = result.fold(
                onSuccess = { (path, duration) ->
                    try {
                        viewModel.attachVoiceNote(VoiceNote(
                            entryId = 0, filePath = path, durationMs = duration, label = null,
                            transcript = null, createdAt = System.currentTimeMillis(), deletedAt = null
                        ))
                        "Audio file added."
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        java.io.File(path).delete()
                        "Could not save audio."
                    }
                },
                onFailure = { it.message ?: "Failed to add audio file." }
            )
            pendingAudio = null
            scope.launch { snackbarHostState.showSnackbar(message) }
        }
    }

    LaunchedEffect(key1 = true) {
        viewModel.eventFlow.collectLatest { event ->
            when (event) {
                is CreateEditEvent.Saved -> {
                    onNavigateBack()
                }
            }
        }
    }

    LaunchedEffect(state.showDraftRestoredBanner) {
        if (state.showDraftRestoredBanner) {
            snackbarHostState.showSnackbar("Draft restored — tap Save to keep or Back to discard")
            viewModel.dismissBanner()
        }
    }

    val back = {
        if (!state.isSaving && !importing) {
            if (viewModel.hasChanges()) confirming = true else onNavigateBack()
        }
    }
    BackHandler { back() }
    if (confirming) AlertDialog(
        onDismissRequest = { confirming = false },
        title = { Text("Discard unsaved changes?") },
        text = { Text("Already saved attachments will remain.") },
        confirmButton = { TextButton(onClick = { confirming = false; viewModel.discardDraft() }) { Text("Discard") } },
        dismissButton = { TextButton(onClick = { confirming = false }) { Text("Keep editing") } }
    )
    state.error?.let { message ->
        AlertDialog(onDismissRequest = viewModel::dismissError, text = { Text(message) },
            confirmButton = { TextButton(onClick = {
                viewModel.dismissError()
                if (state.isLoading) onNavigateBack()
            }) { Text("OK") } })
    }
    if (state.isLoading || state.isSaving || importing) {
        CircularProgressIndicator()
        return
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (state.entryId == null) "New Entry" else "Edit Entry") },
                navigationIcon = {
                    IconButton(onClick = back) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    IconButton(onClick = { viewModel.saveEntry() }, enabled = !state.isSaving) {
                        Icon(Icons.Default.Save, contentDescription = "Save")
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        floatingActionButton = {
            Column(
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                FloatingActionButton(
                    onClick = {
                        showRecordingSheet = true
                    },
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                ) {
                    Icon(Icons.Default.Mic, contentDescription = "Record Audio")
                }
                
                FloatingActionButton(onClick = { audioLauncher.launch(arrayOf("audio/*")) }) {
                    Icon(Icons.Default.AudioFile, contentDescription = "Upload Audio")
                }

                FloatingActionButton(
                    onClick = {
                        imageLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    }
                ) {
                    Icon(Icons.Default.Image, contentDescription = "Add Image")
                }
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .padding(16.dp)
                .verticalScroll(rememberScrollState())
        ) {
            if (showRecordingSheet || recording.isRecording || recording.retry ||
                recording.isSaving || recording.isFinished || recording.failed) {
                RecordingBottomSheet(
                    attach = viewModel::attachVoiceNote,
                    viewModel = recorder,
                    onDismiss = { showRecordingSheet = false },
                    onSaved = { scope.launch { snackbarHostState.showSnackbar("Recording saved.") } }
                )
            }

            OutlinedTextField(
                value = state.title,
                onValueChange = { viewModel.onTitleChange(it) },
                label = { Text("Title") },
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(modifier = Modifier.height(16.dp))

            Text("How are you feeling?", fontWeight = FontWeight.Bold)
            LazyRow(
                modifier = Modifier.padding(vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(Mood.values()) { mood ->
                    MoodChip(
                        mood = mood,
                        isSelected = state.selectedMood == mood,
                        onClick = { viewModel.setMood(mood) }
                    )
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            OutlinedTextField(
                value = state.body,
                onValueChange = { viewModel.onBodyChange(it) },
                label = { Text("Notes") },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 150.dp)
            )

            if (photos.isNotEmpty()) {
                Spacer(modifier = Modifier.height(16.dp))
                Text("Photos", fontWeight = FontWeight.Bold)
                LazyRow(
                    modifier = Modifier.padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(photos) { photo ->
                        Box {
                            AsyncImage(
                                model = mediaUri(context, photo.filePath),
                                contentDescription = null,
                                modifier = Modifier
                                    .size(100.dp)
                                    .clip(RoundedCornerShape(8.dp)),
                                contentScale = ContentScale.Crop
                            )
                            IconButton(
                                onClick = { viewModel.deletePhoto(photo.id) },
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .size(24.dp)
                                    .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.6f), CircleShape)
                            ) {
                                Icon(
                                    Icons.Default.Close,
                                    contentDescription = "Delete photo",
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
