package com.shushino.voicediary.data.manager

import android.content.Context
import androidx.room.withTransaction
import com.shushino.voicediary.data.local.database.DiaryDatabase
import android.net.Uri
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.shushino.voicediary.data.model.EntryExportDto
import com.shushino.voicediary.data.model.PhotoExportDto
import com.shushino.voicediary.data.model.VoiceNoteExportDto
import com.shushino.voicediary.domain.model.DiaryEntry
import com.shushino.voicediary.domain.model.Mood
import com.shushino.voicediary.domain.model.Photo
import com.shushino.voicediary.domain.model.VoiceNote
import com.shushino.voicediary.domain.repository.DiaryRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.inject.Inject
import javax.inject.Singleton

class RestoreTransaction @Inject constructor(private val database: DiaryDatabase) {
    suspend fun run(block: suspend () -> Unit) = database.withTransaction { block() }
}

/** Thrown when there is nothing to export; callers show a friendly message, not a failure. */
class NoEntriesToExportException :
    IllegalStateException("No entries to export")

/**
 * Creates and restores `.vdiary` zip backups (manifest.json + audio/photos).
 * All zip/file work runs on [Dispatchers.IO].
 */
@Singleton
class BackupManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val diaryRepository: DiaryRepository,
    private val files: PrivateFiles,
    private val transaction: RestoreTransaction
) {

    private val gson = Gson()

    suspend fun exportAllEntries(
        destination: Uri, password: String, includeAudio: Boolean, includeImages: Boolean
    ): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val entries = diaryRepository.getAllActiveEntriesSync()
            if (entries.isEmpty()) throw NoEntriesToExportException()
            val output = context.contentResolver.openOutputStream(destination, "wt")
                ?: error("Cannot write to destination")
            output.use {
                exportToStream(entries, BackupEnvelope.encrypt(it, password), includeAudio, includeImages)
            }
            entries.size
        }
    }

    suspend fun importBackup(uri: Uri, password: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val input = context.contentResolver.openInputStream(uri) ?: error("Cannot open file")
            input.use { importFromStream(BackupEnvelope.decrypt(it, password)) }
        }
    }

    // Stage encrypted media before touching Room. Even the trailing authenticated
    // segments must be consumed, since ZipInputStream stops at the central directory.
    internal suspend fun importFromStream(
        inputStream: InputStream, filesRoot: File = context.filesDir
    ) = withContext(Dispatchers.IO) {
        val staged = mutableMapOf<String, File>()
        val unused = mutableListOf<File>()
        try {
            val entries = ZipInputStream(inputStream).use { zip ->
                require(zip.nextEntry?.name == "manifest.json") { "Expected manifest.json first" }
                val manifest = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val count = zip.read(buffer)
                    if (count < 0) break
                    require(manifest.size() + count <= 32 * 1024 * 1024) { "Manifest too large" }
                    manifest.write(buffer, 0, count)
                }
                val items: List<EntryExportDto> = gson.fromJson(
                    manifest.toString("UTF-8"), object : TypeToken<List<EntryExportDto>>() {}.type
                )
                require(items.distinctBy { it.id }.size == items.size) { "Duplicate entry ID" }
                val expected = mutableSetOf<String>()
                for (item in items) {
                    Mood.valueOf(item.mood)
                    item.voiceNotes.forEach { require(expected.add("audio/${item.id}_${it.originalFilename}")) }
                    item.photos.forEach { require(expected.add("photos/${item.id}_${it.originalFilename}")) }
                }
                while (true) {
                    val name = zip.nextEntry?.name ?: break
                    require(expected.remove(name)) { "Unexpected or duplicate attachment" }
                    val audio = name.startsWith("audio/")
                    val dir = File(filesRoot, if (audio) "voicenotes" else "photos")
                    val dest = File(dir, buildImportedFileName(if (audio) "audio" else "photo", name.substringAfter('_')))
                    staged[name] = dest
                    files.write(dest, zip)
                }
                require(expected.isEmpty()) { "Backup is missing attachments" }
                while (inputStream.read(buffer) >= 0) Unit
                items
            }

            transaction.run {
                val existing = diaryRepository.getAllEntriesSync().associateBy {
                    entryKey(it.createdAt, it.title, it.body)
                }
                for (item in entries) {
                    val old = existing[entryKey(item.createdAt, item.title, item.body)]
                    val id = old?.id ?: diaryRepository.createEntry(DiaryEntry(
                        title = item.title, body = item.body, mood = Mood.valueOf(item.mood),
                        tags = item.tags, createdAt = item.createdAt, updatedAt = item.updatedAt, deletedAt = null
                    ))
                    // Match by content because restored file names change. Treat duplicate
                    // clips as a multiset to preserve intentionally repeated attachments.
                    val audio = if (old != null && item.voiceNotes.isNotEmpty())
                        fingerprints(diaryRepository.getVoiceNotesForEntry(id).first().map { it.filePath })
                    else mutableListOf()
                    val photos = if (old != null && item.photos.isNotEmpty())
                        fingerprints(diaryRepository.getPhotosForEntry(id).first().map { it.filePath })
                    else mutableListOf()
                    for (note in item.voiceNotes) {
                        val dest = staged.getValue("audio/${item.id}_${note.originalFilename}")
                        if (audio.isNotEmpty() && audio.remove(fingerprint(dest))) unused.add(dest)
                        else diaryRepository.addVoiceNote(VoiceNote(
                            entryId = id, filePath = dest.absolutePath, durationMs = note.durationMs,
                            label = note.label, transcript = note.transcript,
                            createdAt = note.createdAt.takeIf { it > 0 } ?: System.currentTimeMillis(), deletedAt = null
                        ))
                    }
                    for (photo in item.photos) {
                        val dest = staged.getValue("photos/${item.id}_${photo.originalFilename}")
                        if (photos.isNotEmpty() && photos.remove(fingerprint(dest))) unused.add(dest)
                        else diaryRepository.addPhoto(Photo(
                            entryId = id, filePath = dest.absolutePath,
                            createdAt = photo.createdAt.takeIf { it > 0 } ?: System.currentTimeMillis()
                        ))
                    }
                }
            }
        } catch (failure: Throwable) {
            staged.values.forEach { it.delete() }
            throw failure
        }
        unused.forEach { it.delete() }
    }

    private fun fingerprints(paths: List<String>) =
        paths.map { File(it) }.filter { it.isFile }.map { fingerprint(it) }.toMutableList()

    private fun fingerprint(file: File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        files.read(file).use { input ->
            val buffer = ByteArray(65536)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return java.util.Base64.getEncoder().encodeToString(digest.digest())
    }

    /**
     * Writes a backup zip to [outputStream]. Exposed for round-trip unit tests.
     */
    internal suspend fun exportToStream(
        entries: List<DiaryEntry>,
        outputStream: OutputStream,
        includeAudio: Boolean = true,
        includeImages: Boolean = true
    ) {
        ZipOutputStream(outputStream).use { zos ->
            writeEntriesToZip(entries, zos, includeAudio, includeImages)
        }
    }

    private suspend fun writeEntriesToZip(
        entries: List<DiaryEntry>,
        zos: ZipOutputStream,
        includeAudio: Boolean,
        includeImages: Boolean
    ) {
        val exportDtos = mutableListOf<EntryExportDto>()
        val filesToInclude = mutableListOf<Pair<String, String>>()

        entries.forEach { entry ->
            val voiceNotes = if (includeAudio) {
                diaryRepository.getVoiceNotesForEntry(entry.id).first()
            } else emptyList()

            val photos = if (includeImages) {
                diaryRepository.getPhotosForEntry(entry.id).first()
            } else emptyList()

            val vnDtos = voiceNotes.map { vn ->
                val originalName = File(vn.filePath).name
                val zipPath = "audio/${entry.id}_$originalName"
                filesToInclude.add(zipPath to vn.filePath)

                VoiceNoteExportDto(
                    originalFilename = originalName,
                    durationMs = vn.durationMs,
                    label = vn.label,
                    transcript = vn.transcript,
                    createdAt = vn.createdAt
                )
            }

            val pDtos = photos.map { p ->
                val originalName = File(p.filePath).name
                val zipPath = "photos/${entry.id}_$originalName"
                filesToInclude.add(zipPath to p.filePath)

                PhotoExportDto(originalFilename = originalName, createdAt = p.createdAt)
            }

            exportDtos.add(
                EntryExportDto(
                    id = entry.id,
                    title = entry.title,
                    body = entry.body,
                    mood = entry.mood.name,
                    tags = entry.tags,
                    createdAt = entry.createdAt,
                    updatedAt = entry.updatedAt,
                    voiceNotes = vnDtos,
                    photos = pDtos
                )
            )
        }

        zos.putNextEntry(ZipEntry("manifest.json"))
        val manifest = gson.toJson(exportDtos).toByteArray()
        require(manifest.size <= 32 * 1024 * 1024) { "Manifest too large" }
        zos.write(manifest)
        zos.closeEntry()

        filesToInclude.forEach { (zipPath, localPath) ->
            zos.putNextEntry(ZipEntry(zipPath))
            files.read(File(localPath)).use { it.copyTo(zos) }
            zos.closeEntry()
        }
    }

    private fun entryKey(createdAt: Long, title: String?, body: String) =
        Triple(createdAt, title.orEmpty(), body)

    fun buildImportedFileName(prefix: String, originalFilename: String): String {
        val baseName = originalFilename
            .substringAfterLast('/')
            .substringAfterLast('\\')
        val safeName = baseName
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .trim('_')
            .take(120)
            .ifBlank { "file" }

        return "${prefix}_${UUID.randomUUID()}_$safeName"
    }
}
