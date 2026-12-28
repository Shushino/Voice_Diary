package com.shushino.voicediary.data.manager

import android.content.Context
import com.google.crypto.tink.subtle.AesGcmHkdfStreaming
import com.shushino.voicediary.di.DatabaseModule
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.*
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.inject.Inject
import javax.inject.Singleton

internal fun streamCipher(key: ByteArray) = AesGcmHkdfStreaming(key, "HmacSha256", 32, 65536, 0)

@Singleton
class PrivateFiles internal constructor(key: () -> ByteArray) {
    @Inject constructor(@ApplicationContext context: Context) :
        this({ DatabaseModule.getOrCreateDatabaseKey(context, "private_files_key") })

    private val cipher by lazy { streamCipher(key()) }
    private val magic = "VDMEDIA1".toByteArray()

    fun sealDraft(bytes: ByteArray): ByteArray = ByteArrayOutputStream().also {
        cipher.newEncryptingStream(it, "draft".toByteArray()).use { out -> out.write(bytes) }
    }.toByteArray()

    fun openDraft(bytes: ByteArray) =
        cipher.newDecryptingStream(bytes.inputStream(), "draft".toByteArray()).use { it.readBytes() }

    private fun File.binding() = "${parentFile!!.name}/$name".toByteArray()

    // The format marker lives outside the stream. A sliced channel exposes just the
    // ciphertext to Tink, including for Media3 range reads.
    fun write(file: File, input: InputStream, limit: Long = Long.MAX_VALUE, closeBeforeMove: Boolean = false): Long {
        var total = 0L
        file.parentFile!!.mkdirs()
        val tmp = File.createTempFile(".sealed", ".tmp", file.parentFile)
        try {
            tmp.outputStream().use { out ->
                out.write(magic)
                cipher.newEncryptingStream(out, file.binding()).use { encrypted ->
                    val buffer = ByteArray(65536)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        total += n
                        require(total <= limit) { "File too large" }
                        encrypted.write(buffer, 0, n)
                    }
                }
            }
            if (closeBeforeMove) input.close()
            Files.move(tmp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            return total
        } finally {
            tmp.delete()
        }
    }

    fun upgrade(file: File): Unit = synchronized(PrivateFiles::class.java) {
        file.inputStream().use { input ->
            val header = ByteArray(magic.size)
            if (input.read(header) == header.size && magic.contentEquals(header)) return
            input.channel.position(0)
            write(file, input, closeBeforeMove = true)
        }
    }

    fun read(file: File): InputStream {
        upgrade(file)
        val input = file.inputStream()
        return try {
            input.channel.position(magic.size.toLong())
            cipher.newDecryptingStream(input, file.binding())
        } catch (e: Exception) {
            input.close()
            throw e
        }
    }

    fun seekable(file: File): SeekableByteChannel {
        upgrade(file)
        val raw = file.inputStream().channel
        val offset = magic.size.toLong()
        return try {
            raw.position(offset)
            val slice = object : SeekableByteChannel by raw {
                override fun size() = raw.size() - offset
                override fun position() = raw.position() - offset
                override fun position(newPosition: Long): SeekableByteChannel {
                    require(newPosition >= 0)
                    raw.position(newPosition + offset)
                    return this
                }
            }
            cipher.newSeekableDecryptingChannel(slice, file.binding())
        } catch (e: Exception) {
            raw.close()
            throw e
        }
    }
}

internal object BackupEnvelope {
    private val magic = "VDIARY01".toByteArray()

    private fun derive(password: String, salt: ByteArray): AesGcmHkdfStreaming {
        val spec = PBEKeySpec(password.toCharArray(), salt, 600_000, 256)
        return try {
            streamCipher(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded)
        } finally {
            spec.clearPassword()
        }
    }

    fun encrypt(output: OutputStream, password: String): OutputStream {
        require(password.length >= 12) { "Use at least 12 characters" }
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        output.write(magic)
        output.write(salt)
        return derive(password, salt).newEncryptingStream(output, magic)
    }

    fun decrypt(input: InputStream, password: String): InputStream {
        val data = DataInputStream(input.buffered())
        data.mark(magic.size)
        val header = ByteArray(magic.size).also { data.readFully(it) }
        if (header[0] == 80.toByte() && header[1] == 75.toByte()) {
            require(password.isEmpty()) { "Leave password blank for a legacy ZIP" }
            data.reset()
            return data
        }
        require(header.contentEquals(magic)) { "Unrecognized backup" }
        require(password.isNotEmpty()) { "Password required" }
        val salt = ByteArray(16).also { data.readFully(it) }
        return derive(password, salt).newDecryptingStream(data, magic)
    }
}
