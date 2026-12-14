package com.parakeet.voicekeyboard.asr

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineMoonshineModelConfig
import com.k2fsa.sherpa.onnx.OfflineNemoEncDecCtcModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import com.parakeet.voicekeyboard.model.ModelFamily
import com.parakeet.voicekeyboard.model.ParakeetModelSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

class ParakeetAsrEngine {

    private val mutex = Mutex()

    @Volatile
    private var recognizer: OfflineRecognizer? = null

    @Volatile
    private var loadedModelId: String? = null

    @Volatile
    private var loadedMaxChunkSeconds: Int = 0

    val isReady: Boolean
        get() = recognizer != null

    fun isReadyFor(modelId: String): Boolean =
        recognizer != null && loadedModelId == modelId

    /**
     * Loads [spec]. [onNativeLoadStart] / [onNativeLoadEnd] bracket the native call so the caller can
     * leave a breadcrumb: if the process dies inside it (corrupt model, out of memory) the Java
     * crash logger never runs, but the leftover breadcrumb tells the next start what happened.
     */
    suspend fun ensureLoaded(
        spec: ParakeetModelSpec,
        modelDir: File,
        numThreads: Int = 2,
        onNativeLoadStart: () -> Unit = {},
        onNativeLoadEnd: () -> Unit = {},
    ) = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (recognizer != null && loadedModelId == spec.id) {
                return@withLock
            }
            recognizer?.release()
            recognizer = null
            loadedModelId = null
            loadedMaxChunkSeconds = 0

            for (required in spec.files) {
                val f = File(modelDir, required.name)
                check(f.isFile && f.length() > 0L) { "Model file missing or empty: ${required.name}" }
            }

            val modelConfig = when (spec.family) {
                ModelFamily.PARAKEET_TRANSDUCER -> OfflineModelConfig(
                    transducer = OfflineTransducerModelConfig(
                        encoder = File(modelDir, "encoder.int8.onnx").absolutePath,
                        decoder = File(modelDir, "decoder.int8.onnx").absolutePath,
                        joiner = File(modelDir, "joiner.int8.onnx").absolutePath,
                    ),
                    tokens = File(modelDir, "tokens.txt").absolutePath,
                    modelType = "nemo_transducer",
                    numThreads = numThreads,
                    provider = "cpu",
                )
                ModelFamily.PARAKEET_CTC -> OfflineModelConfig(
                    nemo = OfflineNemoEncDecCtcModelConfig(
                        model = File(modelDir, "model.int8.onnx").absolutePath,
                    ),
                    tokens = File(modelDir, "tokens.txt").absolutePath,
                    numThreads = numThreads,
                    provider = "cpu",
                )
                ModelFamily.MOONSHINE -> OfflineModelConfig(
                    moonshine = OfflineMoonshineModelConfig(
                        preprocessor = File(modelDir, "preprocess.onnx").absolutePath,
                        encoder = File(modelDir, "encode.int8.onnx").absolutePath,
                        uncachedDecoder = File(modelDir, "uncached_decode.int8.onnx").absolutePath,
                        cachedDecoder = File(modelDir, "cached_decode.int8.onnx").absolutePath,
                    ),
                    tokens = File(modelDir, "tokens.txt").absolutePath,
                    numThreads = numThreads,
                    provider = "cpu",
                )
                ModelFamily.WHISPER -> OfflineModelConfig(
                    whisper = OfflineWhisperModelConfig(
                        encoder = File(modelDir, fileEndingWith(spec, "-encoder.int8.onnx")).absolutePath,
                        decoder = File(modelDir, fileEndingWith(spec, "-decoder.int8.onnx")).absolutePath,
                        language = "en",
                        task = "transcribe",
                    ),
                    tokens = File(modelDir, fileEndingWith(spec, "-tokens.txt")).absolutePath,
                    numThreads = numThreads,
                    provider = "cpu",
                )
            }

            val config = OfflineRecognizerConfig(
                featConfig = FeatureConfig(
                    sampleRate = 16000,
                    featureDim = 80,
                ),
                modelConfig = modelConfig,
                decodingMethod = "greedy_search",
            )

            onNativeLoadStart()
            try {
                recognizer = OfflineRecognizer(
                    assetManager = null,
                    config = config,
                )
            } finally {
                onNativeLoadEnd()
            }
            loadedMaxChunkSeconds = spec.maxChunkSeconds
            loadedModelId = spec.id
        }
    }

    suspend fun transcribe(
        samples: FloatArray,
        sampleRate: Int = 16000,
    ): String = withContext(Dispatchers.Default) {
        mutex.withLock {
            val rec = recognizer ?: return@withLock ""
            if (samples.isEmpty()) return@withLock ""

            val maxSeconds = loadedMaxChunkSeconds
            if (maxSeconds <= 0 || samples.size <= maxSeconds * sampleRate) {
                return@withLock decodeOne(rec, samples, sampleRate)
            }

            // Whisper and Moonshine only handle short clips per pass, so long recordings are cut
            // at the quietest moment near the limit and the pieces are joined.
            val pieces = splitAtQuietPoints(samples, sampleRate, maxSeconds)
            pieces
                .map { decodeOne(rec, it, sampleRate) }
                .filter { it.isNotBlank() }
                .joinToString(" ")
        }
    }

    suspend fun release() = withContext(Dispatchers.IO) {
        mutex.withLock {
            recognizer?.release()
            recognizer = null
            loadedModelId = null
            loadedMaxChunkSeconds = 0
        }
    }

    private fun decodeOne(rec: OfflineRecognizer, samples: FloatArray, sampleRate: Int): String {
        val stream = rec.createStream()
        try {
            stream.acceptWaveform(samples, sampleRate)
            rec.decode(stream)
            return rec.getResult(stream).text.trim()
        } finally {
            stream.release()
        }
    }

    private fun fileEndingWith(spec: ParakeetModelSpec, suffix: String): String =
        spec.files.first { it.name.endsWith(suffix) }.name

    private fun splitAtQuietPoints(
        samples: FloatArray,
        sampleRate: Int,
        maxSeconds: Int,
    ): List<FloatArray> {
        val maxLen = maxSeconds * sampleRate
        val searchWindow = 6 * sampleRate
        val frame = sampleRate / 10
        val hop = frame / 2
        val pieces = ArrayList<FloatArray>()
        var start = 0
        while (samples.size - start > maxLen) {
            val searchFrom = start + maxLen - searchWindow
            val searchTo = start + maxLen
            var bestCut = searchTo
            var bestEnergy = Float.MAX_VALUE
            var pos = searchFrom
            while (pos + frame <= searchTo) {
                var energy = 0f
                for (i in pos until pos + frame) {
                    val v = samples[i]
                    energy += v * v
                }
                if (energy < bestEnergy) {
                    bestEnergy = energy
                    bestCut = pos + frame / 2
                }
                pos += hop
            }
            pieces.add(samples.copyOfRange(start, bestCut))
            start = bestCut
        }
        pieces.add(samples.copyOfRange(start, samples.size))
        return pieces
    }
}
