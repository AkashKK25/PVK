package com.parakeet.voicekeyboard.model

import java.util.Locale

/** Which sherpa-onnx recognizer config a model needs. */
enum class ModelFamily {
    PARAKEET_CTC,
    PARAKEET_TRANSDUCER,
    MOONSHINE,
    WHISPER,
}

/**
 * One file the engine needs. [bytes] is the exact size published in the upstream archive
 * (used for the free-space estimate and to recognise models installed by older app versions).
 */
class ModelFile(val name: String, val bytes: Long)

enum class ParakeetModelSpec(
    val id: String,
    val displayName: String,
    val folderName: String,
    val archiveUrl: String,
    val family: ModelFamily,
    /** Size of the .tar.bz2 download. */
    val archiveBytes: Long,
    val files: List<ModelFile>,
    val blurb: String,
) {
    PARAKEET_CTC_110M(
        id = "parakeet-tdt-ctc-110m-int8",
        displayName = "Parakeet TDT-CTC 110M (int8, English)",
        folderName = "sherpa-onnx-nemo-parakeet_tdt_ctc_110m-en-36000-int8",
        archiveUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-nemo-parakeet_tdt_ctc_110m-en-36000-int8.tar.bz2",
        family = ModelFamily.PARAKEET_CTC,
        archiveBytes = 104_337_827L,
        files = listOf(
            ModelFile("model.int8.onnx", 131_652_171L),
            ModelFile("tokens.txt", 9_953L),
        ),
        blurb = "Default. Fast and light, English only.",
    ),
    PARAKEET_TDT_V2(
        id = "parakeet-tdt-0.6b-v2-int8",
        displayName = "Parakeet TDT 0.6B v2 (int8, English)",
        folderName = "sherpa-onnx-nemo-parakeet-tdt-0.6b-v2-int8",
        archiveUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-nemo-parakeet-tdt-0.6b-v2-int8.tar.bz2",
        family = ModelFamily.PARAKEET_TRANSDUCER,
        archiveBytes = 482_440_461L,
        files = listOf(
            ModelFile("encoder.int8.onnx", 652_282_309L),
            ModelFile("decoder.int8.onnx", 7_257_753L),
            ModelFile("joiner.int8.onnx", 1_739_080L),
            ModelFile("tokens.txt", 9_384L),
        ),
        blurb = "Most accurate English model here. Needs a phone with plenty of RAM.",
    ),
    PARAKEET_TDT_V3(
        id = "parakeet-tdt-0.6b-v3-int8",
        displayName = "Parakeet TDT 0.6B v3 (int8, 25 languages)",
        folderName = "sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8",
        archiveUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8.tar.bz2",
        family = ModelFamily.PARAKEET_TRANSDUCER,
        archiveBytes = 487_211_443L,
        files = listOf(
            ModelFile("encoder.int8.onnx", 652_282_294L),
            ModelFile("decoder.int8.onnx", 11_845_274L),
            ModelFile("joiner.int8.onnx", 6_355_277L),
            ModelFile("tokens.txt", 93_939L),
        ),
        blurb = "25 European languages. Needs a phone with plenty of RAM.",
    ),
    MOONSHINE_TINY_EN(
        id = "moonshine-tiny-en-int8",
        displayName = "Moonshine Tiny (int8, English)",
        folderName = "sherpa-onnx-moonshine-tiny-en-int8",
        archiveUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-moonshine-tiny-en-int8.tar.bz2",
        family = ModelFamily.MOONSHINE,
        archiveBytes = 107_600_538L,
        files = listOf(
            ModelFile("preprocess.onnx", 6_800_738L),
            ModelFile("encode.int8.onnx", 18_249_187L),
            ModelFile("uncached_decode.int8.onnx", 53_216_096L),
            ModelFile("cached_decode.int8.onnx", 45_264_830L),
            ModelFile("tokens.txt", 436_688L),
        ),
        blurb = "Built for phones. Very fast, English only.",
    ),
    MOONSHINE_BASE_EN(
        id = "moonshine-base-en-int8",
        displayName = "Moonshine Base (int8, English)",
        folderName = "sherpa-onnx-moonshine-base-en-int8",
        archiveUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-moonshine-base-en-int8.tar.bz2",
        family = ModelFamily.MOONSHINE,
        archiveBytes = 250_807_309L,
        files = listOf(
            ModelFile("preprocess.onnx", 14_077_290L),
            ModelFile("encode.int8.onnx", 50_311_494L),
            ModelFile("uncached_decode.int8.onnx", 122_120_451L),
            ModelFile("cached_decode.int8.onnx", 99_983_837L),
            ModelFile("tokens.txt", 436_688L),
        ),
        blurb = "More accurate than Tiny, still quick. English only.",
    ),
    WHISPER_TINY_EN(
        id = "whisper-tiny-en-int8",
        displayName = "Whisper Tiny (int8, English)",
        folderName = "sherpa-onnx-whisper-tiny.en",
        archiveUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-whisper-tiny.en.tar.bz2",
        family = ModelFamily.WHISPER,
        archiveBytes = 118_071_777L,
        files = listOf(
            ModelFile("tiny.en-encoder.int8.onnx", 12_937_772L),
            ModelFile("tiny.en-decoder.int8.onnx", 89_853_865L),
            ModelFile("tiny.en-tokens.txt", 835_554L),
        ),
        blurb = "Smallest Whisper. English only, basic accuracy.",
    ),
    WHISPER_BASE_EN(
        id = "whisper-base-en-int8",
        displayName = "Whisper Base (int8, English)",
        folderName = "sherpa-onnx-whisper-base.en",
        archiveUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-whisper-base.en.tar.bz2",
        family = ModelFamily.WHISPER,
        archiveBytes = 208_576_005L,
        files = listOf(
            ModelFile("base.en-encoder.int8.onnx", 29_120_534L),
            ModelFile("base.en-decoder.int8.onnx", 130_669_978L),
            ModelFile("base.en-tokens.txt", 835_554L),
        ),
        blurb = "Balanced Whisper. English only.",
    );

    val isTransducer: Boolean
        get() = family == ModelFamily.PARAKEET_TRANSDUCER

    /** Bytes the extracted model occupies on disk. */
    val installedBytes: Long
        get() = files.sumOf { it.bytes }

    /** Longest chunk (in seconds) one decode pass may take, or 0 when the model has no such limit. */
    val maxChunkSeconds: Int
        get() = when (family) {
            ModelFamily.WHISPER, ModelFamily.MOONSHINE -> 28
            else -> 0
        }

    fun requiredFiles(): List<String> = files.map { it.name }

    fun sizeLabel(): String =
        "Download ${formatMb(archiveBytes)} · uses ${formatMb(installedBytes)} of storage"

    companion object {
        fun fromId(id: String?): ParakeetModelSpec =
            entries.firstOrNull { it.id == id } ?: PARAKEET_CTC_110M

        fun fromFolderName(name: String): ParakeetModelSpec? =
            entries.firstOrNull { it.folderName == name }

        fun formatMb(bytes: Long): String {
            val mb = bytes / 1_000_000.0
            return if (mb >= 1000.0) {
                String.format(Locale.US, "%.2f GB", mb / 1000.0)
            } else {
                String.format(Locale.US, "%d MB", Math.round(mb))
            }
        }
    }
}
