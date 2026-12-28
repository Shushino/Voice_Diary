package com.shushino.voicediary.data.manager

import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.shushino.voicediary.data.local.database.DiaryDatabase
import com.shushino.voicediary.data.repository.DiaryRepositoryImpl
import com.shushino.voicediary.domain.model.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.SecureRandom

class BackupDeviceTest {
    private class Fixture(context: Context, val dir: File) : AutoCloseable {
        private fun key() = ByteArray(32).also { SecureRandom().nextBytes(it) }
        private val scope = object : ContextWrapper(context) {
            override fun getFilesDir() = dir
        }
        private val db = Room.databaseBuilder(context, DiaryDatabase::class.java,
            dir.resolve("test.db").absolutePath)
            .openHelperFactory(SupportOpenHelperFactory(key())).build()
        val repo = DiaryRepositoryImpl(db.entryDao(), db.voiceNoteDao(), db.photoDao())
        val storage = PrivateFiles { key() }
        val backups = BackupManager(scope, repo, storage, RestoreTransaction(db))
        override fun close() = db.close()
    }

    @Test fun encryptedRestoreAcrossIndependentDiaries() = runBlocking {
        System.loadLibrary("sqlcipher")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "backup-check").toFile()
        try {
            val uri = Uri.fromFile(root.resolve("transfer.vdiary"))
            val pass = "instrumentation-test-only"
            val audio = ByteArray(180000) { (it % 251).toByte() }
            val photo = ByteArray(80000) { (it % 197).toByte() }
            val entry = DiaryEntry(title = "Device test", body = "Test body", tags = listOf("test"),
                createdAt = 1234L, updatedAt = 3456L, mood = Mood.CALM, deletedAt = null)
            Fixture(context, root.resolve("source").apply { mkdir() }).use { src ->
                val id = src.repo.createEntry(entry)
                val clip = src.dir.resolve("voicenotes/voice.m4a")
                val image = src.dir.resolve("photos/image.jpg")
                src.storage.write(clip, audio.inputStream())
                src.storage.write(image, photo.inputStream())
                src.repo.addVoiceNote(VoiceNote(entryId = id, filePath = clip.path, durationMs = 2500,
                    label = "label", transcript = "sample transcript", createdAt = 1235L, deletedAt = null))
                src.repo.addPhoto(Photo(entryId = id, filePath = image.path, createdAt = 1236L))
                assertEquals(1, src.backups.exportAllEntries(uri, pass, true, true).getOrThrow())
            }
            Fixture(context, root.resolve("destination").apply { mkdir() }).use { dest ->
                assertTrue(dest.backups.importBackup(uri, "wrong-password").isFailure)
                assertTrue(dest.repo.getAllEntriesSync().isEmpty())
                repeat(3) { iteration ->
                    dest.backups.importBackup(uri, pass).getOrThrow()
                    val restored = dest.repo.getAllEntriesSync().single()
                    assertEquals(entry.copy(id = restored.id), restored)
                    val note = dest.repo.getVoiceNotesForEntry(restored.id).first().single()
                    val picture = dest.repo.getPhotosForEntry(restored.id).first().single()
                    assertEquals("sample transcript", note.transcript)
                    assertEquals("label", note.label)
                    assertEquals(2500L, note.durationMs)
                    assertArrayEquals(audio, dest.storage.read(File(note.filePath)).use { it.readBytes() })
                    assertArrayEquals(photo, dest.storage.read(File(picture.filePath)).use { it.readBytes() })
                    if (iteration == 0) {
                        assertTrue(File(picture.filePath).delete())
                        assertTrue(File(note.filePath).delete())
                    }
                    if (iteration == 2) {
                        assertTrue(dest.backups.importBackup(uri, "incorrect-password").isFailure)
                        assertEquals(restored, dest.repo.getAllEntriesSync().single())
                        assertArrayEquals(audio, dest.storage.read(File(note.filePath)).use { it.readBytes() })
                        assertArrayEquals(photo, dest.storage.read(File(picture.filePath)).use { it.readBytes() })
                    }
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }
}
