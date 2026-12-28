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
        val vm = RecordingViewModel(mockk(), mockk(), recorder).also { it.io = dispatcher }
        repeat(2) {
            val file = folder.newFile()
            vm.start(file.absolutePath) { fail("Discard must not attach") }
            assertTrue(vm.state.value.isRecording)
            vm.discard()
            runCurrent()
            assertEquals(RecordingUiState(), vm.state.value)
            verify(atLeast = 1) { handle.close() }
        }
        verify(exactly = 2) { recorder.stopRecording() }
    }

    @Test fun firstPhotoUsesNewEntryAndNextAttachmentReusesIt() = runBlocking {
        val repo = mockk<DiaryRepository>(relaxed = true)
        coEvery { repo.createEntry(any()) } returns 55L
        val drafts = mockk<DraftManager>(relaxed = true)
        every { drafts.draftFlow(any()) } returns flowOf(null)
        val storage = PrivateFiles { ByteArray(32) { 7 } }
        val tx = mockk<com.shushino.voicediary.data.manager.RestoreTransaction>()
        coEvery { tx.run(any()) } coAnswers { firstArg<suspend () -> Unit>().invoke() }
        val vm = CreateEditViewModel(repo, storage, drafts, SavedStateHandle(), tx)
        dispatcher.scheduler.runCurrent()
        val ctx = mockk<android.content.Context>()
        val uri = mockk<android.net.Uri>()
        every { ctx.filesDir } returns folder.root
        val resolver = mockk<android.content.ContentResolver>()
        every { ctx.contentResolver } returns resolver
        every { resolver.openInputStream(uri) } returns "image".byteInputStream()
        assertTrue(vm.attachPhoto(ctx, uri))
        val photo = folder.root.resolve("photos").listFiles()!!.single()
        assertEquals("image", storage.read(photo).bufferedReader().use { it.readText() })
        assertEquals(55L, vm.state.value.entryId)
        vm.onBodyChange("After the photo")
        dispatcher.scheduler.advanceTimeBy(1550)
        coVerify { drafts.saveDraft(match { it.body == "After the photo" }, 55L) }
        coVerify(exactly = 1) { repo.createEntry(any()) }
        coVerify(exactly = 1) { repo.addPhoto(match { it.entryId == 55L }) }
        vm.discardDraft()
        dispatcher.scheduler.runCurrent()
    }

    @Test fun retryDoesNotFinalizeTwiceOrDiscardSource() = runTest {
        val recorder = mockk<AudioRecorderManager>(relaxed = true)
        val source = java.io.RandomAccessFile(folder.newFile(), "rw")
        source.write("audio".toByteArray())
        every { recorder.startRecording(any()) } returns source
        every { recorder.stopRecording() } returns true
        val context = mockk<android.content.Context>()
        every { context.filesDir } returns folder.root
        val files = PrivateFiles { ByteArray(32) { 5 } }
        val vm = RecordingViewModel(context, files, recorder).also { it.io = dispatcher }
        var calls = 0
        vm.start("retry.m4a") {
            if (++calls == 1) error("busy")
            assertEquals("audio", files.read(java.io.File(it.filePath)).bufferedReader().use { r -> r.readText() })
        }
        vm.stopAndSave()
        runCurrent()
        assertTrue(vm.state.value.retry)
        assertTrue(source.channel.isOpen)
        vm.stopAndSave()
        runCurrent()
        assertTrue(vm.state.value.isFinished)
        assertFalse(source.channel.isOpen)
        verify(exactly = 1) { recorder.stopRecording() }
    }

    @Test fun damagedDraftAndPartialSpeech() {
        val files = PrivateFiles { ByteArray(32) { 5 } }
        for (raw in listOf("sealed:!", "sealed:AAAA", "{}")) {
            assertTrue(runCatching { decodeDraft(raw, files) }.isFailure)
        }
        assertNull(partialTranscript(emptyList()))
        assertEquals("[Partial transcript] first last", partialTranscript(listOf("first", "last")))
    }

    @Test fun inactiveCardCannotSeekAnotherClip() {
        assertNull(seekTarget("b", "a", 900, 1000))
        assertNull(seekTarget("a", "a", 900, Long.MIN_VALUE))
        assertEquals(0L, seekTarget("a", "a", -500, 1000))
        assertEquals(1000L, seekTarget("a", "a", 1100, 1000))
    }

    @Test fun cleanupPreservesReferencesAndUnknownFiles() {
        val saved = folder.newFile("rec_1234567890123.m4a")
        val orphan = folder.newFile("photo_1234567890123.jpg")
        val unknown = folder.newFile("other.dat")
        repeat(2) {
            com.shushino.voicediary.reconcileMedia(listOf(saved, orphan, unknown), setOf(saved.path))
        }
        assertTrue(saved.exists())
        assertTrue(unknown.exists())
        assertFalse(orphan.exists())
    }

    @Test fun automaticStopNeedsNoSheetCollector() = runTest {
        val recorder = mockk<AudioRecorderManager>(relaxed = true)
        val source = java.io.RandomAccessFile(folder.newFile(), "rw")
        source.write("audio".toByteArray())
        every { recorder.startRecording(any()) } returns source
        every { recorder.stopRecording() } returns true
        val context = mockk<android.content.Context>()
        every { context.filesDir } returns folder.root
        val vm = RecordingViewModel(context, PrivateFiles { ByteArray(32) }, recorder)
        vm.io = dispatcher
        var elapsed = 1L
        vm.now = { elapsed }
        var saved = 0
        vm.start("limit.m4a") { saved++ }
        elapsed += 600000
        advanceTimeBy(501)
        runCurrent()
        assertEquals(1, saved)
        assertTrue(vm.state.value.isFinished)
        verify(exactly = 1) { recorder.stopRecording() }
    }
}
