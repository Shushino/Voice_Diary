package com.shushino.voicediary.data.manager

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

class PrivateFilesTest {
    @get:Rule val folder = TemporaryFolder()
    private val files = PrivateFiles { ByteArray(32) { it.toByte() } }

    @Test fun oldMediaMigratesOnceAndSupportsSeekingAcrossSegments() {
        val file = folder.newFile("memo.m4a")
        val bytes = ByteArray(220000) { (it % 251).toByte() }
        file.writeBytes(bytes)
        files.upgrade(file)
        val encrypted = file.readBytes()
        assertFalse(encrypted.contentEquals(bytes))
        files.upgrade(file)
        assertArrayEquals(encrypted, file.readBytes())
        assertArrayEquals(bytes, files.read(file).use { it.readBytes() })
        files.seekable(file).use { channel ->
            assertEquals(bytes.size.toLong(), channel.size())
            for (offset in listOf(65510, 164000, 0)) {
                val buf = ByteBuffer.allocate(512)
                channel.position(offset.toLong())
                while (buf.hasRemaining()) assertTrue(channel.read(buf) > 0)
                assertArrayEquals(bytes.copyOfRange(offset, offset + 512), buf.array())
            }
        }
    }

    @Test fun failedWritePreservesOriginal() {
        val file = folder.newFile()
        file.writeText("original")
        assertTrue(runCatching { files.write(file, "oversized".byteInputStream(), 3) }.isFailure)
        assertEquals("original", file.readText())
    }

    @Test fun draftsCannotBeReadWithAnotherKey() {
        val bytes = "very private".toByteArray()
        val sealed = files.sealDraft(bytes)
        assertArrayEquals(bytes, files.openDraft(sealed))
        assertTrue(runCatching { PrivateFiles { ByteArray(32) }.openDraft(sealed) }.isFailure)
    }

    @Test fun encryptedBackupRoundTripRejectsWrongPasswordAndTruncation() {
        val original = ByteArray(150000) { it.toByte() }
        val out = ByteArrayOutputStream()
        val password = "a long test phrase"
        BackupEnvelope.encrypt(out, password).use { it.write(original) }
        val bytes = out.toByteArray()
        fun open(data: ByteArray, pass: String) =
            BackupEnvelope.decrypt(data.inputStream(), pass).use { it.readBytes() }
        assertArrayEquals(original, open(bytes, password))
        assertTrue(runCatching { open(bytes, "different phrase") }.isFailure)
        assertTrue(runCatching { open(bytes.copyOf(bytes.size - 1), password) }.isFailure)
        val legacy = "PKlegacy test".toByteArray()
        assertArrayEquals(legacy, open(legacy, ""))
    }
}
