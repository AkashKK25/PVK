package com.parakeet.voicekeyboard.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.sqrt

class AudioRecorder {

    private var audioRecord: AudioRecord? = null
    private var recordingJob: Job? = null

    /** Each recording writes into its own list so a late reader thread can never leak into the next one. */
    @Volatile
    private var chunks = ArrayList<FloatArray>()

    @Volatile
    private var stopRequested = false

    @Volatile
    var isRecording: Boolean = false
        private set

    @SuppressLint("MissingPermission")
    fun start(
        scope: CoroutineScope,
        onAmplitude: (Float) -> Unit,
        onMaxDurationReached: () -> Unit,
    ): Boolean {
        if (isRecording) return false

        val minBufBytes = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBufBytes == AudioRecord.ERROR || minBufBytes == AudioRecord.ERROR_BAD_VALUE) {
            return false
        }

        val bufferSize = maxOf(minBufBytes * 2, SAMPLE_RATE / 5 * 2)
        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize,
            )
        } catch (_: Exception) {
            return false
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            return false
        }

        // Start the hardware first: if another app owns the microphone (e.g. a call) we must not
        // pretend to be listening.
        try {
            record.startRecording()
        } catch (_: Exception) {
            record.release()
            return false
        }
        if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            record.release()
            return false
        }

        val myChunks = ArrayList<FloatArray>()
        chunks = myChunks
        stopRequested = false
        audioRecord = record
        isRecording = true

        recordingJob = scope.launch(Dispatchers.IO) {
            val shortBuf = ShortArray(CHUNK_SAMPLES)
            var totalSamples = 0
            while (isActive) {
                val read = record.read(shortBuf, 0, shortBuf.size)
                if (read > 0) {
                    val floats = FloatArray(read)
                    var sumSq = 0.0
                    for (i in 0 until read) {
                        val v = shortBuf[i] / 32768.0f
                        floats[i] = v
                        sumSq += v * v
                    }
                    synchronized(myChunks) {
                        myChunks.add(floats)
                    }
                    totalSamples += read
                    val rms = sqrt(sumSq / read).toFloat().coerceIn(0f, 1f)
                    onAmplitude(rms)

                    if (totalSamples >= MAX_SAMPLES) {
                        // isRecording stays true until the caller collects the audio via finishRecording().
                        onMaxDurationReached()
                        break
                    }
                } else if (read < 0) {
                    // The recorder was stopped, released or failed; nothing more to read.
                    break
                }
                // One last read after the stop request keeps the final fraction of a second of speech.
                if (stopRequested) break
            }
        }
        return true
    }

    /**
     * Stops recording and returns everything captured, including the last audio block that was still
     * being read when the user let go (so the final word is not clipped).
     */
    suspend fun finishRecording(): FloatArray {
        isRecording = false
        stopRequested = true
        val job = recordingJob
        val record = audioRecord
        val mine = chunks
        recordingJob = null
        audioRecord = null

        if (job != null) {
            withTimeoutOrNull(JOIN_TIMEOUT_MS) { job.join() }
            job.cancel()
        }
        releaseRecord(record)
        return flatten(mine)
    }

    /** Immediate stop for cases where the audio is thrown away anyway (keyboard hidden / destroyed). */
    fun stopAndCollect(): FloatArray {
        isRecording = false
        stopRequested = true
        val mine = chunks
        recordingJob?.cancel()
        recordingJob = null
        val record = audioRecord
        audioRecord = null
        releaseRecord(record)
        return flatten(mine)
    }

    private fun releaseRecord(record: AudioRecord?) {
        if (record == null) return
        try {
            if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                record.stop()
            }
        } catch (_: IllegalStateException) {
        } finally {
            try {
                record.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun flatten(list: ArrayList<FloatArray>): FloatArray {
        synchronized(list) {
            val totalSize = list.sumOf { it.size }
            val result = FloatArray(totalSize)
            var offset = 0
            for (chunk in list) {
                chunk.copyInto(result, offset)
                offset += chunk.size
            }
            return result
        }
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        private const val CHUNK_SAMPLES = 1600 // 100 ms at 16 kHz
        private const val MAX_SECONDS = 60
        private const val MAX_SAMPLES = SAMPLE_RATE * MAX_SECONDS
        private const val JOIN_TIMEOUT_MS = 600L
    }
}
