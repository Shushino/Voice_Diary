package com.shushino.voicediary.presentation.viewmodel

import androidx.lifecycle.SavedStateHandle
import com.shushino.voicediary.data.manager.*
import com.shushino.voicediary.domain.repository.DiaryRepository
import io.mockk.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.*
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class DiaryFlowTest {
    @get:Rule val folder = TemporaryFolder()
    private val dispatcher = StandardTestDispatcher()
    @Before fun before() = Dispatchers.setMain(dispatcher)
    @After fun after() = Dispatchers.resetMain()

    @Test fun firstPinCanBeChosenAndConfirmed() = runTest {
        val lock = mockk<LockManager>(relaxed = true)
        coEvery { lock.isPinSet() } returns false
        val vm = SetupPinViewModel(lock, SavedStateHandle())
        runCurrent()
        assertEquals(SetupPinViewModel.SetupPinStep.CHOOSE_PIN, vm.state.value.currentStep)
        repeat(2) {
            "4826".forEach(vm::onDigitEntered)
            vm.onDelete()
            advanceUntilIdle()
        }
        assertTrue(vm.state.value.finished)
        coVerify(exactly = 1) { lock.setPin("4826") }
        coVerify(exactly = 0) { lock.verifyPin(any()) }
    }

    @Test fun existingPinRequiresVerification() = runTest {
        val lock = mockk<LockManager>(relaxed = true)
        coEvery { lock.isPinSet() } returns true
        coEvery { lock.verifyPin(any()) } returns false
        val vm = SetupPinViewModel(lock, SavedStateHandle())
        runCurrent()
        "9705".forEach(vm::onDigitEntered)
        advanceUntilIdle()
        assertEquals(SetupPinViewModel.SetupPinStep.VERIFY_CURRENT, vm.state.value.currentStep)
        assertNotNull(vm.state.value.errorMessage)
        coVerify(exactly = 0) { lock.setPin(any()) }
    }

    @Test fun discardAllowsReopeningRecorder() = runTest {
        val recorder = mockk<AudioRecorderManager>(relaxed = true)
        val handle = mockk<java.io.RandomAccessFile>(relaxed = true)
        every { recorder.startRecording(any()) } returns handle
        val vm = RecordingViewModel(mockk(), mockk(), recorder, mockk())
        repeat(2) {
            val file = folder.newFile()
            vm.start(file.absolutePath)
            assertTrue(vm.state.value.isRecording)
            vm.discard()
            assertEquals(RecordingUiState(), vm.state.value)
            verify(atLeast = 1) { handle.close() }
        }
        verify(exactly = 2) { recorder.stopRecording() }
    }

    @Test fun firstPhotoUsesNewEntryAndNextAttachmentReusesIt() = runBlocking {
        val repo = mockk<DiaryRepository>(relaxed = true)
        coEvery { repo.createEntry(any()) } returns 55L
        val drafts = mockk<DraftManager>(relaxed = true)
        every { drafts.draftFlow } returns flowOf(null)
        val storage = PrivateFiles { ByteArray(32) { 7 } }
        val vm = CreateEditViewModel(repo, storage, drafts, SavedStateHandle())
        val ctx = mockk<android.content.Context>()
        val uri = mockk<android.net.Uri>()
        every { ctx.filesDir } returns folder.root
        val resolver = mockk<android.content.ContentResolver>()
        every { ctx.contentResolver } returns resolver
        every { resolver.openInputStream(uri) } returns "image".byteInputStream()
        assertTrue(vm.attachPhoto(ctx, uri))
        val photo = folder.root.resolve("photos").listFiles()!!.single()
        assertEquals("image", storage.read(photo).bufferedReader().use { it.readText() })
        assertEquals(55L, vm.ensureEntry())
        coVerify(exactly = 1) { repo.createEntry(any()) }
        coVerify(exactly = 1) { repo.addPhoto(match { it.entryId == 55L }) }
        vm.discardDraft()
        dispatcher.scheduler.runCurrent()
    }
}
