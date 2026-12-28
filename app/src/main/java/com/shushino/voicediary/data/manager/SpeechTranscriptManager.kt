package com.shushino.voicediary.data.manager

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.annotation.RequiresApi
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.*
import java.io.OutputStream
import java.nio.ByteOrder
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SpeechTranscriptManager @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var currentJob: Job? = null

    fun transcribeFile(filePath: String, durationMs: Long, onSuccess: (String) -> Unit, onError: (String) -> Unit) {
        if (currentJob?.isActive == true) {
            onError("Finish the current transcription first.")
            return
        }
        currentJob = scope.launch {
            try {
                if (Build.VERSION.SDK_INT < 33 || !SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
                    onError("On-device transcription requires Android 13 and an installed speech model.")
                    return@launch
                }
                val result = withTimeout(maxOf(12 * 60_000L, durationMs.coerceAtMost(Long.MAX_VALUE - 120_000L) + 120_000L)) { recognize(filePath) }
                check(result.isNotBlank()) { "No speech detected." }
                onSuccess(result)
            } catch (e: TimeoutCancellationException) {
                onError("Transcription timed out.")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onError(e.message ?: "Unable to transcribe this recording on this device.")
            }
        }
    }

    @RequiresApi(33)
    private suspend fun recognize(path: String): String = coroutineScope {
        val result = CompletableDeferred<String>()
        val phrases = mutableListOf<String>()
        val listener = object : RecognitionListener {
            private fun append(bundle: Bundle) {
                bundle.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()?.let { phrases.add(it) }
            }
            override fun onSegmentResults(segmentResults: Bundle) = append(segmentResults)
            override fun onEndOfSegmentedSession() { result.complete(phrases.joinToString(" ")) }
            override fun onResults(results: Bundle) {
                append(results)
                onEndOfSegmentedSession()
            }
            override fun onError(error: Int) {
                if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                    partialTranscript(phrases)?.let {
                        result.complete(it)
                        return
                    }
                }
                result.completeExceptionally(IllegalStateException(
                    when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
                            "No speech recognized. Check the recording and your offline language."
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Allow microphone access for transcription."
                        else -> "Offline recognition failed ($error). Check your installed speech language."
                    }
                ))
            }
            override fun onReadyForSpeech(params: Bundle?) = Unit
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit
            override fun onPartialResults(partialResults: Bundle?) = Unit
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        }

        val (reader, writer) = ParcelFileDescriptor.createPipe()
        val recognizer = try {
            SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        } catch (e: Exception) {
            reader.close()
            writer.close()
            throw e
        }
        try {
            recognizer.setRecognitionListener(listener)
            recognizer.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, reader)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16000)
                putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
            })
            val feed = launch(Dispatchers.IO) {
                try {
                    ParcelFileDescriptor.AutoCloseOutputStream(writer).use { decode(path, it) }
                } catch (e: Exception) {
                    result.completeExceptionally(e)
                }
            }
            try {
                result.await()
            } finally {
                feed.cancel()
            }
        } finally {
            recognizer.destroy()
            reader.close()
            writer.close()
        }
    }

    private suspend fun decode(path: String, out: OutputStream) {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, mediaUri(context, path), null)
            val track = (0 until extractor.trackCount).first {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            }
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val decoder = MediaCodec.createDecoderByType(requireNotNull(format.getString(MediaFormat.KEY_MIME)))
            try {
                decoder.configure(format, null, null, 0)
                decoder.start()
                var ended = false
                val info = MediaCodec.BufferInfo()
                var phase = 0
                var sumForOutput = 0L
                var framesForOutput = 0
                var sent = 0L
                val started = SystemClock.elapsedRealtime()
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val input = if (ended) -1 else decoder.dequeueInputBuffer(10000)
                    if (input >= 0) {
                        val count = extractor.readSampleData(requireNotNull(decoder.getInputBuffer(input)), 0)
                        ended = count < 0
                        decoder.queueInputBuffer(input, 0, count.coerceAtLeast(0),
                            extractor.sampleTime.coerceAtLeast(0), if (ended) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                        if (!ended) extractor.advance()
                    }
                    val output = decoder.dequeueOutputBuffer(info, 10000)
                    if (output < 0) continue
                    if (info.size > 0) {
                        val pcm = decoder.outputFormat
                        val rate = pcm.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        val channels = pcm.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        require(rate in 8000..384000 && channels in 1..32)
                        require(!pcm.containsKey(MediaFormat.KEY_PCM_ENCODING) ||
                            pcm.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_16BIT)
                        val samples = requireNotNull(decoder.getOutputBuffer(output))
                            .order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                        val bytes = java.io.ByteArrayOutputStream()
                        while (samples.remaining() >= channels) {
                            var sum = 0
                            repeat(channels) { sum += samples.get() }
                            sumForOutput += sum / channels
                            framesForOutput++
                            phase += 16000
                            if (phase >= rate) {
                                val mono = (sumForOutput / framesForOutput).toInt()
                                sumForOutput = 0
                                framesForOutput = 0
                                while (phase >= rate) {
                                    bytes.write(mono)
                                    bytes.write(mono shr 8)
                                    phase -= rate
                                }
                            }
                        }
                        // Some Android recognizers drop the beginning of a file when
                        // fed faster than microphone speed. Send 20 ms of mono PCM per tick.
                        val pcmBytes = bytes.toByteArray()
                        for (offset in pcmBytes.indices step 640) {
                            currentCoroutineContext().ensureActive()
                            val n = minOf(640, pcmBytes.size - offset)
                            out.write(pcmBytes, offset, n)
                            sent += n
                            val ahead = sent / 32 - (SystemClock.elapsedRealtime() - started)
                            if (ahead > 0) delay(ahead)
                        }
                    }
                    decoder.releaseOutputBuffer(output, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            } finally {
                decoder.release()
            }
        } finally {
            extractor.release()
        }
    }

    fun cancelCurrent() {
        currentJob?.cancel()
        currentJob = null
    }
}

internal fun partialTranscript(phrases: List<String>): String? =
    phrases.joinToString(" ").trim().takeIf { it.isNotEmpty() }?.let { "[Partial transcript] $it" }
