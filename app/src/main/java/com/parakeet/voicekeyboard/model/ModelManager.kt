package com.parakeet.voicekeyboard.model

import android.content.Context
import java.io.File

/**
 * Knows where models live, which one is selected and whether a model is fully installed.
 *
 * A model counts as installed only when its folder holds every required file AND a
 * [MARKER_FILE] written by the installer after a fully verified extraction. Folders that were
 * installed by older app versions (no marker) are accepted only when every file has exactly the
 * published size, then adopted by writing the marker.
 */
class ModelManager(private val context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val modelsRoot: File = File(context.filesDir, "models").apply { mkdirs() }
    val downloadsDir: File = File(context.filesDir, "downloads").apply { mkdirs() }

    fun getSelectedModel(): ParakeetModelSpec {
        val savedId = prefs.getString(KEY_SELECTED_MODEL, ParakeetModelSpec.PARAKEET_CTC_110M.id)
        return ParakeetModelSpec.fromId(savedId)
    }

    fun setSelectedModel(spec: ParakeetModelSpec) {
        prefs.edit().putString(KEY_SELECTED_MODEL, spec.id).apply()
    }

    fun getModelDir(spec: ParakeetModelSpec): File = File(modelsRoot, spec.folderName)

    fun tempDir(spec: ParakeetModelSpec): File = File(modelsRoot, ".tmp-${spec.folderName}")

    fun partialFile(spec: ParakeetModelSpec): File =
        File(downloadsDir, "${spec.folderName}.tar.bz2.part")

    /** Bytes of an unfinished download that can still be resumed (0 when none). */
    fun partialBytes(spec: ParakeetModelSpec): Long {
        val f = partialFile(spec)
        return if (f.isFile) f.length() else 0L
    }

    fun isModelInstalled(spec: ParakeetModelSpec = getSelectedModel()): Boolean {
        val dir = getModelDir(spec)
        if (!dir.isDirectory) return false

        val marker = File(dir, MARKER_FILE)
        if (marker.isFile) {
            val recorded = readMarker(marker)
            return spec.files.all { required ->
                val f = File(dir, required.name)
                val size = recorded[required.name]
                f.isFile && f.length() > 0L && size != null && f.length() == size
            }
        }

        // Folder from an older app version: trust it only if every file has the exact published size.
        val legacyOk = spec.files.all { required ->
            val f = File(dir, required.name)
            f.isFile && f.length() == required.bytes
        }
        if (legacyOk) {
            writeMarker(dir, spec)
        }
        return legacyOk
    }

    private fun loadMarker(spec: ParakeetModelSpec): File =
        File(context.filesDir, "loading-${spec.id}.marker")

    /** Written just before native model loading starts; removed when loading finishes or throws. */
    fun markLoadStarted(spec: ParakeetModelSpec) {
        loadingInThisProcess = true
        try {
            loadMarker(spec).writeText(System.currentTimeMillis().toString())
        } catch (_: Exception) {
        }
    }

    fun markLoadFinished(spec: ParakeetModelSpec) {
        try {
            loadMarker(spec).delete()
        } catch (_: Exception) {
        }
        loadingInThisProcess = false
    }

    /**
     * True when a previous process started loading this model and never finished: it died natively
     * (crash or out-of-memory kill). A load that is running right now in this process doesn't count.
     */
    fun previousLoadDied(spec: ParakeetModelSpec): Boolean =
        !loadingInThisProcess && loadMarker(spec).exists()

    /** Persistent "don't auto-retry" flag, set after a native load death and cleared from the setup screen. */
    fun hadFailedLoad(spec: ParakeetModelSpec): Boolean =
        prefs.getBoolean(KEY_FAILED_LOAD_PREFIX + spec.id, false)

    fun setFailedLoad(spec: ParakeetModelSpec, failed: Boolean) {
        prefs.edit().putBoolean(KEY_FAILED_LOAD_PREFIX + spec.id, failed).apply()
        if (!failed && !loadingInThisProcess) {
            try {
                loadMarker(spec).delete()
            } catch (_: Exception) {
            }
        }
    }

    fun deleteModel(spec: ParakeetModelSpec = getSelectedModel()): Boolean {
        val dir = getModelDir(spec)
        val ok = if (dir.exists()) dir.deleteRecursively() else true
        tempDir(spec).deleteRecursively()
        setFailedLoad(spec, false)
        return ok
    }

    fun deletePartial(spec: ParakeetModelSpec) {
        partialFile(spec).delete()
        tempDir(spec).deleteRecursively()
    }

    internal fun writeMarker(dir: File, spec: ParakeetModelSpec) {
        val text = buildString {
            append("id=").append(spec.id).append('\n')
            for (required in spec.files) {
                val len = File(dir, required.name).length()
                append(required.name).append('=').append(len).append('\n')
            }
        }
        File(dir, MARKER_FILE).writeText(text)
    }

    private fun readMarker(marker: File): Map<String, Long> {
        val result = HashMap<String, Long>()
        try {
            marker.readLines().forEach { line ->
                val idx = line.lastIndexOf('=')
                if (idx > 0) {
                    val key = line.substring(0, idx)
                    val value = line.substring(idx + 1).trim().toLongOrNull()
                    if (key != "id" && value != null) result[key] = value
                }
            }
        } catch (_: Exception) {
        }
        return result
    }

    companion object {
        const val MARKER_FILE = ".complete"

        @Volatile
        private var loadingInThisProcess = false

        private const val PREFS_NAME = "parakeet_prefs"
        private const val KEY_SELECTED_MODEL = "selected_model_id"
        private const val KEY_FAILED_LOAD_PREFIX = "failed_load_"
    }
}
