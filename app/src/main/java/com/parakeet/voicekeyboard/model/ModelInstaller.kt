package com.parakeet.voicekeyboard.model

import android.content.Context
import android.os.StatFs
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

class InsufficientSpaceException(val neededBytes: Long, val availableBytes: Long) :
    IOException(
        "Not enough free storage: need ${ParakeetModelSpec.formatMb(neededBytes)} free, " +
            "only ${ParakeetModelSpec.formatMb(availableBytes)} available.",
    )

class HttpStatusException(val code: Int, url: String) :
    IOException("Server answered HTTP $code for $url")

typealias InstallProgress = (phase: Phase, doneBytes: Long, totalBytes: Long, message: String) -> Unit

/**
 * Downloads and installs model archives safely:
 *  - checks free space before and after downloading,
 *  - resumes interrupted downloads (HTTP Range) and retries dropped connections,
 *  - extracts only the files the engine needs into a temporary folder,
 *  - verifies every file's size against the tar entry, writes a completion marker,
 *    and only then moves the folder into place, so a half-installed model can never be loaded.
 */
class ModelInstaller(context: Context) {

    private val manager = ModelManager(context)
    private val storagePath: String = context.filesDir.absolutePath

    @Volatile
    private var activeConnection: HttpURLConnection? = null

    /** Unblocks a read that is waiting on the network so cancellation takes effect quickly. */
    fun abort() {
        try {
            activeConnection?.disconnect()
        } catch (_: Exception) {
        }
    }

    suspend fun install(spec: ParakeetModelSpec, onProgress: InstallProgress) =
        withContext(Dispatchers.IO) {
            val job = currentCoroutineContext()[Job]
            val cancelled: () -> Boolean = { job?.isActive == false }

            val part = manager.partialFile(spec)
            val tmp = manager.tempDir(spec)
            tmp.deleteRecursively()

            val haveBytes = if (part.isFile) part.length() else 0L
            val needed = (spec.archiveBytes - haveBytes).coerceAtLeast(0L) +
                spec.installedBytes + SAFETY_MARGIN_BYTES
            checkSpace(needed)

            onProgress(Phase.DOWNLOADING, haveBytes, spec.archiveBytes, "Connecting to GitHub...")
            downloadWithResume(spec, part, cancelled) { done, total, message ->
                onProgress(Phase.DOWNLOADING, done, total, message)
            }

            // The archive is on disk now; extraction needs room for the model files themselves.
            checkSpace(spec.installedBytes + SAFETY_MARGIN_BYTES)

            val required = spec.requiredFiles().toSet()
            val found = HashSet<String>()
            onProgress(Phase.EXTRACTING, 0L, spec.installedBytes, "Unpacking model (a few minutes)...")
            tmp.mkdirs()
            var lastReport = 0L
            part.inputStream().use { input ->
                extractArchive(
                    input = input,
                    cancelled = cancelled,
                    resolve = { _, file ->
                        if (file in required) {
                            found.add(file)
                            File(tmp, file)
                        } else {
                            null
                        }
                    },
                    stopWhen = { found.size == required.size },
                    onBytes = { extracted ->
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastReport >= 250L) {
                            lastReport = now
                            onProgress(Phase.EXTRACTING, extracted, spec.installedBytes, "Unpacking model...")
                        }
                    },
                )
            }

            onProgress(Phase.EXTRACTING, spec.installedBytes, spec.installedBytes, "Verifying files...")
            commit(spec)
            part.delete()
            onProgress(Phase.DONE, spec.installedBytes, spec.installedBytes, "Installed ${spec.displayName}")
        }

    /** Installs a model from a .tar.bz2 the user picked (no network). Returns the installed models. */
    suspend fun importArchive(
        input: InputStream,
        onProgress: InstallProgress,
    ): List<ParakeetModelSpec> = withContext(Dispatchers.IO) {
        val job = currentCoroutineContext()[Job]
        val cancelled: () -> Boolean = { job?.isActive == false }

        checkSpace(MIN_IMPORT_FREE_BYTES)
        val found = HashMap<ParakeetModelSpec, MutableSet<String>>()
        var lastReport = 0L
        onProgress(Phase.EXTRACTING, 0L, 0L, "Unpacking archive...")
        try {
            extractArchive(
                input = input,
                cancelled = cancelled,
                resolve = { top, file ->
                    val spec = ParakeetModelSpec.fromFolderName(top)
                    if (spec != null && file in spec.requiredFiles()) {
                        found.getOrPut(spec) { HashSet() }.add(file)
                        File(manager.tempDir(spec), file)
                    } else {
                        null
                    }
                },
                stopWhen = { found.any { (spec, names) -> names.size == spec.files.size } },
                onBytes = { extracted ->
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastReport >= 250L) {
                        lastReport = now
                        onProgress(
                            Phase.EXTRACTING, extracted, 0L,
                            "Unpacking archive... ${extracted / 1_000_000L} MB",
                        )
                    }
                },
            )

            val complete = found.filter { (spec, names) -> names.size == spec.files.size }.keys.toList()
            if (complete.isEmpty()) {
                throw IOException(
                    "This archive is not one of the supported models. Pick a .tar.bz2 downloaded from the " +
                        "sherpa-onnx asr-models release for a model listed in this app.",
                )
            }
            for (spec in complete) {
                onProgress(Phase.EXTRACTING, 0L, 0L, "Verifying ${spec.displayName}...")
                commit(spec)
            }
            onProgress(Phase.DONE, 0L, 0L, "Imported ${complete.joinToString { it.displayName }}")
            complete
        } finally {
            for (spec in found.keys) {
                manager.tempDir(spec).deleteRecursively()
            }
        }
    }

    // ---------------------------------------------------------------------------------------------

    private fun commit(spec: ParakeetModelSpec) {
        val tmp = manager.tempDir(spec)
        val missing = spec.files.filter { required ->
            val f = File(tmp, required.name)
            !(f.isFile && f.length() > 0L)
        }
        if (missing.isNotEmpty()) {
            tmp.deleteRecursively()
            throw IOException("Archive is missing: ${missing.joinToString { it.name }}")
        }
        manager.writeMarker(tmp, spec)

        val finalDir = manager.getModelDir(spec)
        if (finalDir.exists() && !finalDir.deleteRecursively()) {
            tmp.deleteRecursively()
            throw IOException("Could not replace the existing model folder.")
        }
        if (!tmp.renameTo(finalDir)) {
            tmp.deleteRecursively()
            throw IOException("Could not move the verified model into place.")
        }
        manager.setFailedLoad(spec, false)
    }

    private fun availableBytes(): Long =
        try {
            StatFs(storagePath).availableBytes
        } catch (_: Exception) {
            Long.MAX_VALUE
        }

    private fun checkSpace(neededBytes: Long) {
        val available = availableBytes()
        if (available < neededBytes) throw InsufficientSpaceException(neededBytes, available)
    }

    private fun extractArchive(
        input: InputStream,
        cancelled: () -> Boolean,
        resolve: (topFolder: String, fileName: String) -> File?,
        stopWhen: () -> Boolean,
        onBytes: (extractedBytes: Long) -> Unit,
    ) {
        BufferedInputStream(input, 256 * 1024).use { buffered ->
            BZip2CompressorInputStream(buffered, true).use { bz2 ->
                TarArchiveInputStream(bz2).use { tar ->
                    val buffer = ByteArray(128 * 1024)
                    var extractedTotal = 0L
                    var entry = tar.nextEntry
                    while (entry != null) {
                        if (cancelled()) throw CancellationException("Cancelled")

                        if (!entry.isDirectory && !entry.isSymbolicLink && !entry.isLink) {
                            var name = entry.name.replace('\\', '/')
                            while (name.startsWith("./")) name = name.substring(2)
                            name = name.trimStart('/')
                            val parts = name.split('/')
                            if (parts.size == 2 && parts[1].isNotEmpty()) {
                                val dest = resolve(parts[0], parts[1])
                                if (dest != null) {
                                    dest.parentFile?.mkdirs()
                                    var written = 0L
                                    FileOutputStream(dest).use { out ->
                                        while (true) {
                                            val n = tar.read(buffer)
                                            if (n < 0) break
                                            if (cancelled()) throw CancellationException("Cancelled")
                                            out.write(buffer, 0, n)
                                            written += n
                                            extractedTotal += n
                                            onBytes(extractedTotal)
                                        }
                                    }
                                    if (written != entry.size) {
                                        throw IOException(
                                            "Archive entry ${parts[1]} is incomplete ($written of ${entry.size} bytes).",
                                        )
                                    }
                                }
                            }
                        }

                        if (stopWhen()) break
                        entry = tar.nextEntry
                    }
                }
            }
        }
    }

    private fun downloadWithResume(
        spec: ParakeetModelSpec,
        part: File,
        cancelled: () -> Boolean,
        report: (done: Long, total: Long, message: String) -> Unit,
    ) {
        var attempt = 0
        while (true) {
            if (cancelled()) throw CancellationException("Cancelled")
            try {
                downloadOnce(spec.archiveUrl, part, spec.archiveBytes, cancelled, report)
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: InsufficientSpaceException) {
                throw e
            } catch (e: IOException) {
                if (cancelled()) throw CancellationException("Cancelled")
                val fatal = e is HttpStatusException &&
                    e.code in 400..499 && e.code != 408 && e.code != 429
                attempt++
                if (fatal || attempt >= MAX_ATTEMPTS) throw e
                val kept = if (part.isFile) part.length() else 0L
                report(kept, spec.archiveBytes, "Connection lost, retrying ($attempt of ${MAX_ATTEMPTS - 1})...")
                sleepCancellable(2_000L * (1L shl (attempt - 1)), cancelled)
            }
        }
    }

    private fun downloadOnce(
        url: String,
        part: File,
        estimatedTotal: Long,
        cancelled: () -> Boolean,
        report: (done: Long, total: Long, message: String) -> Unit,
    ) {
        var existing = if (part.isFile) part.length() else 0L
        val conn = openWithRedirects(url, existing)
        try {
            var append = false
            val total: Long
            when (val code = conn.responseCode) {
                200 -> {
                    existing = 0L
                    total = conn.contentLengthLong
                }
                206 -> {
                    val header = conn.getHeaderField("Content-Range")
                    val start = parseRangeStart(header)
                    if (start == null || start != existing) {
                        part.delete()
                        throw IOException("Server resumed from an unexpected position; restarting.")
                    }
                    total = parseRangeTotal(header)
                        ?: if (conn.contentLengthLong >= 0L) existing + conn.contentLengthLong else -1L
                    append = true
                }
                416 -> {
                    val knownTotal = parseRangeTotal(conn.getHeaderField("Content-Range"))
                    if (existing > 0L && knownTotal != null && knownTotal == existing) {
                        report(existing, existing, "Download complete")
                        return
                    }
                    part.delete()
                    throw IOException("Server rejected the resume position; restarting.")
                }
                else -> throw HttpStatusException(code, url)
            }

            val shownTotal = if (total > 0L) total else estimatedTotal
            conn.inputStream.use { input ->
                FileOutputStream(part, append).use { out ->
                    val buffer = ByteArray(128 * 1024)
                    var done = existing
                    var lastReport = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        if (cancelled()) throw CancellationException("Cancelled")
                        out.write(buffer, 0, n)
                        done += n
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastReport >= 200L) {
                            lastReport = now
                            report(done, shownTotal, "Downloading")
                        }
                    }
                }
            }

            val finalSize = part.length()
            if (total > 0L && finalSize != total) {
                throw IOException("Connection closed early ($finalSize of $total bytes).")
            }
            report(finalSize, if (total > 0L) total else finalSize, "Download complete")
        } finally {
            try {
                conn.disconnect()
            } catch (_: Exception) {
            }
            activeConnection = null
        }
    }

    private fun openWithRedirects(startUrl: String, existing: Long): HttpURLConnection {
        var current = startUrl
        var redirects = 0
        while (true) {
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 20_000
                readTimeout = 30_000
                requestMethod = "GET"
                setRequestProperty("Accept-Encoding", "identity")
                setRequestProperty("User-Agent", "ParakeetVoiceKeyboard/1.1")
                if (existing > 0L) setRequestProperty("Range", "bytes=$existing-")
            }
            activeConnection = conn
            val code = conn.responseCode
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                if (redirects >= 8) {
                    conn.disconnect()
                    throw IOException("Too many redirects.")
                }
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrEmpty()) throw IOException("Redirect without a Location header.")
                current = URL(URL(current), location).toString()
                redirects++
            } else {
                return conn
            }
        }
    }

    private fun parseRangeStart(header: String?): Long? {
        if (header == null) return null
        val match = RANGE_REGEX.find(header) ?: return null
        return match.groupValues[1].toLongOrNull()
    }

    private fun parseRangeTotal(header: String?): Long? {
        if (header == null) return null
        val match = TOTAL_REGEX.find(header) ?: return null
        return match.groupValues[1].toLongOrNull()
    }

    private fun sleepCancellable(totalMs: Long, cancelled: () -> Boolean) {
        var left = totalMs
        while (left > 0L) {
            if (cancelled()) throw CancellationException("Cancelled")
            val step = if (left < 250L) left else 250L
            Thread.sleep(step)
            left -= step
        }
    }

    companion object {
        private const val SAFETY_MARGIN_BYTES = 128L * 1024L * 1024L
        private const val MIN_IMPORT_FREE_BYTES = 300L * 1024L * 1024L
        private const val MAX_ATTEMPTS = 5
        private val RANGE_REGEX = Regex("""bytes\s+(\d+)-(\d+)/(\d+|\*)""")
        private val TOTAL_REGEX = Regex("""/(\d+)\s*$""")
    }
}
