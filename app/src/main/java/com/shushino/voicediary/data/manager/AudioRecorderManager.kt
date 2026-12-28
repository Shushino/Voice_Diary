package com.shushino.voicediary.data.manager

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.os.Process
import android.os.SystemClock
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileDescriptor
import java.io.RandomAccessFile
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.concurrent.thread

@Singleton
class AudioRecorderManager @Inject constructor(
    @ApplicationContext private val context: Context
) {
    @Volatile private var session: Capture? = null
    @Volatile private var gain = VoiceGain.multiplier(VoiceGain.DEFAULT_DB)

    fun setGain(db: Int) { gain = VoiceGain.multiplier(db) }

    fun startRecording(file: File): RandomAccessFile {
        check(session == null)
        val handle = RandomAccessFile(file, "rw")
        try {
            // Keep only an open descriptor until the recording is sealed.
            check(file.delete())
            session = Capture(openMic(), handle.fd)
            return handle
        } catch (e: Exception) {
            handle.close()
            throw e
        }
    }

    private fun openMic(): AudioRecord {
        check(context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
        val channel = AudioFormat.CHANNEL_IN_MONO
        val pcm = AudioFormat.ENCODING_PCM_16BIT
        for (rate in intArrayOf(48000, 44100, 16000)) {
            val min = AudioRecord.getMinBufferSize(rate, channel, pcm)
            if (min <= 0) continue
            val mic = try {
                AudioRecord(MediaRecorder.AudioSource.MIC, rate, channel, pcm, maxOf(min * 4, rate / 2))
            } catch (_: IllegalArgumentException) {
                continue
            }
            if (mic.state == AudioRecord.STATE_INITIALIZED) return mic
            mic.release()
        }
        error("No supported microphone format")
    }

    fun pauseRecording() { session?.pause() }
    fun resumeRecording() { session?.resume() }
    fun getAmplitude(): Int = session?.peak?.getAndSet(0) ?: 0
    fun hasFailed(): Boolean = session?.let { it.failed || it.interrupted } == true

    fun stopRecording(): Boolean {
        val current = session ?: return false
        return current.finish().also { session = null }
    }

    private inner class Capture(private val mic: AudioRecord, output: FileDescriptor) {
        private val encoder: MediaCodec
        private val muxer: MediaMuxer
        private val worker: Thread
        val peak = AtomicInteger()
        @Volatile private var stopping = false
        @Volatile private var paused = false
        @Volatile var interrupted = false
            private set
        @Volatile var failed = false
            private set
        private var samplesWritten = 0L
        private var track = -1
        private val rate = mic.sampleRate
        private val info = MediaCodec.BufferInfo()
        private val mono = ShortArray(1024)

        init {
            try {
                encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                try {
                    val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, 1)
                    format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    format.setInteger(MediaFormat.KEY_BIT_RATE, if (rate >= 44100) 96000 else 48000)
                    encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    encoder.start()
                    muxer = MediaMuxer(output, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                    try {
                        mic.startRecording()
                        check(mic.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                        worker = thread(name = "VoiceDiary capture") { capture() }
                    } catch (e: Exception) {
                        muxer.release()
                        throw e
                    }
                } catch (e: Exception) {
                    encoder.release()
                    throw e
                }
            } catch (e: Exception) {
                mic.release()
                throw e
            }
        }

        @Synchronized fun pause() {
            if (!failed && !paused && !stopping) {
                paused = true
                mic.stop()
            }
        }

        @Synchronized fun resume() {
            if (!failed && paused && !stopping) {
                mic.startRecording()
                paused = false
            }
        }

        fun finish(): Boolean {
            stopping = true
            worker.join()
            return !worker.isAlive && !failed && samplesWritten > 0L && track >= 0
        }

        @Synchronized private fun read(): Int =
            if (paused || stopping) 0 else mic.read(mono, 0, mono.size, AudioRecord.READ_NON_BLOCKING)

        private fun capture() {
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                while (!stopping) {
                    val count = read()
                    if (count < 0) {
                        interrupted = true
                        break
                    }
                    if (count == 0) {
                        Thread.sleep(if (paused) 20L else 5L)
                        continue
                    }
                    val level = VoiceGain.apply(mono, count, gain)
                    peak.accumulateAndGet(level) { old, value -> maxOf(old, value) }
                    queue(count)
                    drain(false)
                }
                if (!paused) runCatching { mic.stop() }
                queue(0)
                drain(true)
                if (track >= 0) {
                    muxer.stop()
                }
            } catch (e: Exception) {
                failed = true
                Log.e("VoiceDiary", "Audio capture failed", e)
            } finally {
                mic.release()
                runCatching { encoder.release() }
                runCatching { muxer.release() }
            }
        }

        // Timestamps advance only with captured frames, excluding paused time.
        private fun queue(count: Int) {
            val deadline = SystemClock.elapsedRealtime() + 500
            while (true) {
                val index = encoder.dequeueInputBuffer(10000)
                if (index >= 0) {
                    if (count > 0) {
                        requireNotNull(encoder.getInputBuffer(index)).order(ByteOrder.nativeOrder())
                            .asShortBuffer().put(mono, 0, count)
                    }
                    encoder.queueInputBuffer(index, 0, count * 2, samplesWritten * 1000000L / rate,
                        if (count == 0) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                    samplesWritten += count
                    return
                }
                drain(false)
                check(SystemClock.elapsedRealtime() < deadline) { "AAC input timeout" }
            }
        }

        private fun drain(final: Boolean) {
            val deadline = SystemClock.elapsedRealtime() + 1000
            while (true) {
                val index = encoder.dequeueOutputBuffer(info, if (final) 10000 else 0)
                when {
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        track = muxer.addTrack(encoder.outputFormat)
                        muxer.start()
                    }
                    index >= 0 -> {
                        try {
                            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                                muxer.writeSampleData(track, requireNotNull(encoder.getOutputBuffer(index)), info)
                            }
                        } finally {
                            encoder.releaseOutputBuffer(index, false)
                        }
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                    }
                    !final -> return
                }
                check(SystemClock.elapsedRealtime() < deadline) { "AAC output timeout" }
            }
        }
    }
}
