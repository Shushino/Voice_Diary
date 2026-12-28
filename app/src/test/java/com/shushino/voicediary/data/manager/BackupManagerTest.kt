package com.shushino.voicediary.data.manager

import android.content.Context
import com.shushino.voicediary.domain.model.DiaryEntry
import com.shushino.voicediary.domain.model.Mood
import com.shushino.voicediary.domain.model.Photo
import com.shushino.voicediary.domain.model.VoiceNote
import com.shushino.voicediary.domain.repository.DiaryRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipInputStream

class BackupManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val files = PrivateFiles { ByteArray(32) { 42 } }
    private lateinit var context: Context
    private lateinit var diaryRepository: DiaryRepository
    private lateinit var backupManager: BackupManager
    private lateinit var filesRoot: File

    @Before
    fun setUp() {
        filesRoot = tempFolder.newFolder("files")
        context = mockk(relaxed = true)
        every { context.filesDir } returns filesRoot
        diaryRepository = mockk(relaxed = true)
        val transaction = mockk<RestoreTransaction>()
        coEvery { transaction.run(any()) } coAnswers { firstArg<suspend () -> Unit>().invoke() }
        backupManager = BackupManager(context, diaryRepository, files, transaction)
    }

    @Test
    fun exportThenImport_roundTripsEntryAndMedia() = runBlocking {
        val audioFile = File(filesRoot, "voicenotes").also { it.mkdirs() }.let { dir ->
            File(dir, "clip.m4a").also { it.writeText("AUDIO-BYTES") }
        }
        val photoFile = File(filesRoot, "photos").also { it.mkdirs() }.let { dir ->
            File(dir, "shot.jpg").also { it.writeText("PHOTO-BYTES") }
        }

        val entry = DiaryEntry(
            id = 99L,
            title = "Trip",
            body = "Nice day",
            mood = Mood.HAPPY,
            tags = listOf("travel"),
            createdAt = 1000L,
            updatedAt = 2000L,
            deletedAt = null
        )

        coEvery { diaryRepository.getVoiceNotesForEntry(99L) } returns flowOf(
            listOf(
                VoiceNote(
                    id = 1L,
                    entryId = 99L,
                    filePath = audioFile.absolutePath,
                    durationMs = 1234L,
                    label = "memo",
                    transcript = "hello",
                    createdAt = 1000L,
                    deletedAt = null
                )
            )
        )
        coEvery { diaryRepository.getPhotosForEntry(99L) } returns flowOf(
            listOf(
                Photo(
                    id = 2L,
                    entryId = 99L,
                    filePath = photoFile.absolutePath,
                    createdAt = 1000L
                )
            )
        )

        val baos = ByteArrayOutputStream()
        backupManager.exportToStream(listOf(entry), baos, includeAudio = true, includeImages = true)
        val zipBytes = baos.toByteArray()

        // manifest must be first zip entry
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            val first = zis.nextEntry
            assertEquals("manifest.json", first?.name)
        }

        val createdEntry = slot<DiaryEntry>()
        coEvery { diaryRepository.createEntry(capture(createdEntry)) } returns 55L
        coEvery { diaryRepository.addVoiceNote(any()) } returns Unit
        coEvery { diaryRepository.addPhoto(any()) } returns Unit

        val importRoot = tempFolder.newFolder("import_files")
        backupManager.importFromStream(ByteArrayInputStream(zipBytes), filesRoot = importRoot)

        assertEquals("Trip", createdEntry.captured.title)
        assertEquals("Nice day", createdEntry.captured.body)
        assertEquals(Mood.HAPPY, createdEntry.captured.mood)
        assertEquals(listOf("travel"), createdEntry.captured.tags)

        coVerify(exactly = 1) {
            diaryRepository.addVoiceNote(
                match {
                    it.entryId == 55L && it.durationMs == 1234L && it.label == "memo" &&
                        it.createdAt == 1000L // original media timestamp preserved
                }
            )
        }
        coVerify(exactly = 1) { diaryRepository.addPhoto(match { it.entryId == 55L && it.createdAt == 1000L }) }

        val importedAudio = File(importRoot, "voicenotes").listFiles()?.firstOrNull()
        val importedPhoto = File(importRoot, "photos").listFiles()?.firstOrNull()
        assertTrue(importedAudio != null && files.read(importedAudio).bufferedReader().use { it.readText() } == "AUDIO-BYTES")
        assertTrue(importedPhoto != null && files.read(importedPhoto).bufferedReader().use { it.readText() } == "PHOTO-BYTES")
    }

    @Test
    fun importFromStream_skipsEntriesThatAlreadyExist() = runBlocking {
        val manifest = """[{"id":99,"title":"Trip","body":"B","mood":"CALM","tags":[],
            "createdAt":1,"updatedAt":2,"voiceNotes":[],"photos":[]}]"""
        val baos = ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(java.util.zip.ZipEntry("manifest.json"))
            zos.write(manifest.toByteArray())
            zos.closeEntry()
        }

        // Same entry already on this device: same createdAt + title + body (the id may differ)
        coEvery { diaryRepository.getAllEntriesSync() } returns listOf(
            DiaryEntry(id = 7L, title = "Trip", body = "B", mood = Mood.CALM, tags = emptyList(), createdAt = 1L, updatedAt = 1L, deletedAt = null)
        )
        coEvery { diaryRepository.createEntry(any()) } returns 55L

        backupManager.importFromStream(ByteArrayInputStream(baos.toByteArray()), filesRoot = filesRoot)

        coVerify(exactly = 0) { diaryRepository.createEntry(any()) }
    }

    @Test
    fun importFromStream_doesNotSkipDifferentEntryThatShareADatabaseId() = runBlocking {
        // Regression: ids are auto-numbered per install. A backup from another phone can
        // contain id 99 for a completely different entry than the local id 99.
        val manifest = """[{"id":99,"title":"Trip","body":"B","mood":"CALM","tags":[],
            "createdAt":1,"updatedAt":2,"voiceNotes":[],"photos":[]}]"""
        val baos = ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(java.util.zip.ZipEntry("manifest.json"))
            zos.write(manifest.toByteArray())
            zos.closeEntry()
        }

        coEvery { diaryRepository.getAllEntriesSync() } returns listOf(
            DiaryEntry(id = 99L, title = "Existing", body = "x", mood = Mood.CALM, tags = emptyList(), createdAt = 5000L, updatedAt = 5000L, deletedAt = null)
        )
        coEvery { diaryRepository.createEntry(any()) } returns 55L

        backupManager.importFromStream(ByteArrayInputStream(baos.toByteArray()), filesRoot = filesRoot)

        coVerify(exactly = 1) { diaryRepository.createEntry(any()) }
    }

    @Test
    fun importFromStream_importsUnknownEntries() = runBlocking {
        val manifest = """[{"id":99,"title":"Trip","body":"B","mood":"CALM","tags":[],
            "createdAt":1,"updatedAt":2,"voiceNotes":[],"photos":[]}]"""
        val baos = ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(java.util.zip.ZipEntry("manifest.json"))
            zos.write(manifest.toByteArray())
            zos.closeEntry()
        }

        coEvery { diaryRepository.getAllEntriesSync() } returns emptyList()
        coEvery { diaryRepository.createEntry(any()) } returns 55L

        backupManager.importFromStream(ByteArrayInputStream(baos.toByteArray()), filesRoot = filesRoot)

        coVerify(exactly = 1) { diaryRepository.createEntry(any()) }
    }

    @Test
    fun importFromStream_fallsBackToNowWhenLegacyBackupHasNoMediaTimestamp() = runBlocking {
        // A 1.x backup: voiceNotes have no createdAt field at all
        val manifest = """[{"id":5,"title":"Old","body":"B","mood":"CALM","tags":[],
            "createdAt":1,"updatedAt":2,
            "voiceNotes":[{"originalFilename":"a.m4a","durationMs":5,"label":null,"transcript":null}],
            "photos":[]}]"""
        val audio = File(filesRoot, "voicenotes").also { it.mkdirs() }.let { dir ->
            File(dir, "a.m4a").also { it.writeText("AUDIO") }
        }
        val baos = ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(java.util.zip.ZipEntry("manifest.json"))
            zos.write(manifest.toByteArray())
            zos.closeEntry()
            zos.putNextEntry(java.util.zip.ZipEntry("audio/5_a.m4a"))
            zos.write("AUDIO".toByteArray())
            zos.closeEntry()
        }

        coEvery { diaryRepository.getAllEntriesSync() } returns emptyList()
        coEvery { diaryRepository.createEntry(any()) } returns 77L

        val importedNote = slot<VoiceNote>()
        coEvery { diaryRepository.addVoiceNote(capture(importedNote)) } returns Unit

        backupManager.importFromStream(ByteArrayInputStream(baos.toByteArray()), filesRoot = filesRoot)

        // createdAt must fall back to something sensible (import time), not 0
        assert(importedNote.captured.createdAt > 0L)
    }

    private fun backupWithPhoto(includeFile: Boolean, second: Boolean = false): ByteArray {
        val stream = ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(stream).use { zip ->
            zip.putNextEntry(java.util.zip.ZipEntry("manifest.json"))
            val more = if (second) """,{"originalFilename":"b.jpg"}""" else ""
            zip.write("""[{"id":1,"title":"Trip","body":"B","mood":"CALM","tags":[],
                "createdAt":1,"updatedAt":2,"voiceNotes":[],"photos":[{"originalFilename":"a.jpg"}$more]}]""".toByteArray())
            if (includeFile) {
                zip.putNextEntry(java.util.zip.ZipEntry("photos/1_a.jpg"))
                zip.write("picture".toByteArray())
                if (second) {
                    zip.putNextEntry(java.util.zip.ZipEntry("photos/1_b.jpg"))
                    zip.write("another".toByteArray())
                }
            }
        }
        return stream.toByteArray()
    }

    @Test fun encryptedArchiveChecksFinalSegmentBeforeRestore() = runBlocking {
        val output = ByteArrayOutputStream()
        val password = "portable test phrase"
        BackupEnvelope.encrypt(output, password).use { it.write(backupWithPhoto(true)) }
        val bytes = output.toByteArray()
        fun open(input: ByteArray) = BackupEnvelope.decrypt(input.inputStream(), password)
        assertTrue(runCatching { backupManager.importFromStream(open(bytes.copyOf(bytes.size - 1))) }.isFailure)
        coVerify(exactly = 0) { diaryRepository.createEntry(any()) }
        backupManager.importFromStream(open(bytes))
        coVerify(exactly = 1) { diaryRepository.addPhoto(any()) }
    }

    @Test fun missingAttachmentDoesNotCreateRows() = runBlocking {
        assertTrue(runCatching { backupManager.importFromStream(backupWithPhoto(false).inputStream()) }.isFailure)
        coVerify(exactly = 0) { diaryRepository.createEntry(any()) }
    }

    @Test fun failedDatabaseWriteRemovesStagedFiles() = runBlocking {
        coEvery { diaryRepository.addPhoto(any()) } throws IllegalStateException("full")
        assertTrue(runCatching { backupManager.importFromStream(backupWithPhoto(true).inputStream()) }.isFailure)
        assertTrue(filesRoot.walk().none { it.isFile })
    }

    @Test fun restoreRepairsExistingEntryOnlyOnce() = runBlocking {
        coEvery { diaryRepository.getAllEntriesSync() } returns listOf(
            DiaryEntry(id = 7L, title = "Trip", body = "B", mood = Mood.CALM, tags = emptyList(),
                createdAt = 1L, updatedAt = 2L, deletedAt = null)
        )
        val photo = slot<Photo>()
        coEvery { diaryRepository.addPhoto(capture(photo)) } returns Unit
        every { diaryRepository.getPhotosForEntry(7L) } returns flowOf(emptyList())
        backupManager.importFromStream(backupWithPhoto(true).inputStream())
        every { diaryRepository.getPhotosForEntry(7L) } returns flowOf(listOf(photo.captured))
        backupManager.importFromStream(backupWithPhoto(true).inputStream())
        coVerify(exactly = 0) { diaryRepository.createEntry(any()) }
        coVerify(exactly = 1) { diaryRepository.addPhoto(any()) }
        assertEquals(1, filesRoot.walk().count { it.isFile })
    }

    @Test
    fun importFromStream_rejectsMissingManifestFirst() = runBlocking {
        val baos = ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(java.util.zip.ZipEntry("audio/1_x.m4a"))
            zos.write("x".toByteArray())
            zos.closeEntry()
        }

        val result = runCatching {
            backupManager.importFromStream(ByteArrayInputStream(baos.toByteArray()), filesRoot)
        }
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message?.contains("manifest.json") == true)
    }

    @Test fun restoreLimitsCleanUpStagedFiles() = runBlocking {
        for ((single, total) in listOf(6L to 100L, 10L to 12L)) {
            val result = runCatching {
                backupManager.importFromStream(backupWithPhoto(true, true).inputStream(), filesRoot, single, total)
            }
            assertTrue(result.exceptionOrNull() is RestoreLimitException)
            assertTrue(filesRoot.walk().none { it.isFile })
        }
        coVerify(exactly = 0) { diaryRepository.createEntry(any()) }
    }

    @Test fun repairKeepsRowIdAndCanBeExportedAgain() = runBlocking {
        val entry = DiaryEntry(id = 7, title = "Trip", body = "B", mood = Mood.CALM,
            tags = emptyList(), createdAt = 1, updatedAt = 2, deletedAt = null)
        coEvery { diaryRepository.getAllEntriesSync() } returns listOf(entry)
        var row = Photo(id = 45, entryId = 7, filePath = File(filesRoot, "a.jpg").path, createdAt = 10)
        every { diaryRepository.getPhotosForEntry(7) } answers { flowOf(listOf(row)) }
        coEvery { diaryRepository.addPhoto(any()) } coAnswers { row = firstArg() }
        repeat(2) { backupManager.importFromStream(backupWithPhoto(true).inputStream()) }
        assertEquals(45L, row.id)
        assertTrue(File(row.filePath).isFile)
        coVerify(exactly = 1) { diaryRepository.addPhoto(any()) }
        backupManager.exportToStream(listOf(entry), ByteArrayOutputStream(), false, true)
    }

    @Test fun trashMatchIsReportedAndLeftUntouched() = runBlocking {
        coEvery { diaryRepository.getAllEntriesSync() } returns listOf(
            DiaryEntry(id = 7, title = "Trip", body = "B", mood = Mood.CALM, tags = emptyList(),
                createdAt = 1, updatedAt = 2, deletedAt = 3, isDeleted = true))
        assertTrue(backupManager.importFromStream(backupWithPhoto(true).inputStream()).contains("Skipped 1"))
        assertTrue(filesRoot.walk().none { it.isFile })
        coVerify(exactly = 0) { diaryRepository.addPhoto(any()) }
    }
}
