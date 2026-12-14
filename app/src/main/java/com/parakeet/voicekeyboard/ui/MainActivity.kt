package com.parakeet.voicekeyboard.ui

import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.StatFs
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.parakeet.voicekeyboard.ParakeetApplication
import com.parakeet.voicekeyboard.R
import com.parakeet.voicekeyboard.model.DownloadState
import com.parakeet.voicekeyboard.model.DownloadStateHolder
import com.parakeet.voicekeyboard.model.ModelDownloadService
import com.parakeet.voicekeyboard.model.ModelManager
import com.parakeet.voicekeyboard.model.ParakeetModelSpec
import com.parakeet.voicekeyboard.model.Phase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.text.DateFormat
import java.util.Date

class MainActivity : AppCompatActivity() {

    private class ModelRow(
        val radio: RadioButton,
        val blurb: TextView,
        val state: TextView,
        val actions: View,
        val download: MaterialButton,
        val delete: MaterialButton,
    )

    private lateinit var modelManager: ModelManager
    private lateinit var prefs: SharedPreferences

    private lateinit var cardCrashLog: MaterialCardView
    private lateinit var tvCrashLog: TextView
    private lateinit var cardDiag: MaterialCardView
    private lateinit var tvDiag: TextView
    private lateinit var btnDiagRetry: MaterialButton
    private lateinit var btnDiagDismiss: MaterialButton
    private lateinit var tvPermissionStatus: TextView
    private lateinit var btnGrantPermission: MaterialButton
    private lateinit var llModels: LinearLayout
    private lateinit var tvModelStatus: TextView
    private lateinit var progressModelDownload: ProgressBar
    private lateinit var btnCancelDownload: MaterialButton
    private lateinit var btnImportModel: MaterialButton

    private val rows = LinkedHashMap<ParakeetModelSpec, ModelRow>()

    private var uiScope: CoroutineScope? = null
    private var lastPhase: Phase? = null
    private var lastModelId: String? = null
    private var keepScreenOn = false

    /** Model waiting for the notification-permission dialog to close before its download starts. */
    private var pendingDownloadId: String? = null

    private val requestMicPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { refreshPermissionUi() }

    private val requestNotificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        // Downloads work with or without notifications, so carry on either way.
        val id = pendingDownloadId
        pendingDownloadId = null
        if (id != null) {
            startDownloadNow(ParakeetModelSpec.fromId(id))
        }
    }

    private val pickArchiveLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) startImport(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        modelManager = ModelManager(applicationContext)
        prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        pendingDownloadId = savedInstanceState?.getString(STATE_PENDING_DOWNLOAD)

        cardCrashLog = findViewById(R.id.cardCrashLog)
        tvCrashLog = findViewById(R.id.tvCrashLog)
        cardDiag = findViewById(R.id.cardDiag)
        tvDiag = findViewById(R.id.tvDiag)
        btnDiagRetry = findViewById(R.id.btnDiagRetry)
        btnDiagDismiss = findViewById(R.id.btnDiagDismiss)
        tvPermissionStatus = findViewById(R.id.tvPermissionStatus)
        btnGrantPermission = findViewById(R.id.btnGrantPermission)
        llModels = findViewById(R.id.llModels)
        tvModelStatus = findViewById(R.id.tvModelStatus)
        progressModelDownload = findViewById(R.id.progressModelDownload)
        btnCancelDownload = findViewById(R.id.btnCancelDownload)
        btnImportModel = findViewById(R.id.btnImportModel)

        findViewById<MaterialButton>(R.id.btnClearCrashLog).setOnClickListener {
            File(filesDir, ParakeetApplication.CRASH_LOG_FILE).delete()
            cardCrashLog.visibility = View.GONE
        }

        btnDiagRetry.setOnClickListener {
            for (spec in ParakeetModelSpec.entries) {
                if (modelManager.hadFailedLoad(spec) || modelManager.previousLoadDied(spec)) {
                    modelManager.setFailedLoad(spec, false)
                }
            }
            refreshDiagnosticsUi()
        }
        btnDiagDismiss.setOnClickListener {
            // Hides the "last stopped" note only; a model that crashed on load stays flagged until Retry.
            prefs.edit().putLong(KEY_DIAG_DISMISSED, System.currentTimeMillis()).apply()
            refreshDiagnosticsUi()
        }

        btnGrantPermission.setOnClickListener {
            requestMicPermission.launch(Manifest.permission.RECORD_AUDIO)
        }

        buildModelRows()

        btnCancelDownload.setOnClickListener {
            ModelDownloadService.cancel(applicationContext)
        }

        btnImportModel.setOnClickListener {
            if (!DownloadStateHolder.current.isBusy) {
                pickArchiveLauncher.launch(arrayOf("*/*"))
            }
        }

        findViewById<MaterialButton>(R.id.btnEnableIme).setOnClickListener {
            startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
        }

        findViewById<MaterialButton>(R.id.btnSelectIme).setOnClickListener {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showInputMethodPicker()
        }

        refreshCrashLogUi()
        refreshDiagnosticsUi()
        refreshPermissionUi()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        pendingDownloadId?.let { outState.putString(STATE_PENDING_DOWNLOAD, it) }
    }

    override fun onStart() {
        super.onStart()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        uiScope = scope
        // The panel only ever renders the state the download service publishes, so it is correct
        // after rotation, after returning from the notification, and after the app was closed.
        scope.launch {
            DownloadStateHolder.state.collect { render(it) }
        }
    }

    override fun onStop() {
        uiScope?.cancel()
        uiScope = null
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        refreshCrashLogUi()
        refreshDiagnosticsUi()
        refreshPermissionUi()
        renderAll(DownloadStateHolder.current)
    }

    // ---------------------------------------------------------------------------------------------
    // Model list

    private fun buildModelRows() {
        llModels.removeAllViews()
        rows.clear()
        for (spec in ParakeetModelSpec.entries) {
            val view = layoutInflater.inflate(R.layout.item_model, llModels, false)
            val row = ModelRow(
                radio = view.findViewById(R.id.rbModel),
                blurb = view.findViewById(R.id.tvModelBlurb),
                state = view.findViewById(R.id.tvModelState),
                actions = view.findViewById(R.id.rowModelActions),
                download = view.findViewById(R.id.btnItemDownload),
                delete = view.findViewById(R.id.btnItemDelete),
            )
            row.radio.text = spec.displayName
            row.blurb.text = "${spec.blurb}\n${spec.sizeLabel()}"

            row.radio.setOnClickListener {
                if (!DownloadStateHolder.current.isBusy) {
                    modelManager.setSelectedModel(spec)
                }
                renderAll(DownloadStateHolder.current)
            }
            row.download.setOnClickListener { requestDownload(spec) }
            row.delete.setOnClickListener { confirmDelete(spec) }

            llModels.addView(view)
            rows[spec] = row
        }
    }

    private fun render(state: DownloadState) {
        val busy = state.isBusy

        if (busy != keepScreenOn) {
            keepScreenOn = busy
            if (busy) {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }

        progressModelDownload.visibility = if (busy) View.VISIBLE else View.GONE
        if (busy) {
            val indeterminate = state.totalBytes <= 0L
            if (progressModelDownload.isIndeterminate != indeterminate) {
                progressModelDownload.isIndeterminate = indeterminate
            }
            if (!indeterminate) {
                progressModelDownload.max = 100
                progressModelDownload.progress = state.percent
            }
        }
        btnCancelDownload.visibility = if (busy) View.VISIBLE else View.GONE
        btnImportModel.isEnabled = !busy
        tvModelStatus.text = statusText(state)

        if (state.phase != lastPhase || state.modelId != lastModelId) {
            renderRows(state)
        } else if (busy) {
            updateActiveRowText(state)
        }
    }

    /** Full redraw of the model rows (touches the disk to see what is installed). */
    private fun renderAll(state: DownloadState) {
        render(state)
        renderRows(state)
    }

    private fun renderRows(state: DownloadState) {
        lastPhase = state.phase
        lastModelId = state.modelId

        val busy = state.isBusy
        val selected = modelManager.getSelectedModel()
        for ((spec, row) in rows) {
            val installed = modelManager.isModelInstalled(spec)
            val partial = if (installed) 0L else modelManager.partialBytes(spec)
            val activeHere = busy && state.modelId == spec.id

            row.radio.isChecked = spec == selected
            row.radio.isEnabled = !busy

            row.state.text = when {
                activeHere -> activeRowText(state)
                installed -> "Installed"
                partial > 0L ->
                    "Paused · ${ParakeetModelSpec.formatMb(partial)} of " +
                        "${ParakeetModelSpec.formatMb(spec.archiveBytes)} downloaded"
                else -> "Not installed"
            }

            row.download.visibility = if (installed) View.GONE else View.VISIBLE
            row.download.text = if (partial > 0L) "Resume" else "Download"
            row.download.isEnabled = !busy

            row.delete.visibility = if (installed || partial > 0L) View.VISIBLE else View.GONE
            row.delete.text = if (installed) "Delete" else "Delete partial"
            row.delete.isEnabled = !busy

            row.actions.visibility =
                if (row.download.visibility == View.GONE && row.delete.visibility == View.GONE) {
                    View.GONE
                } else {
                    View.VISIBLE
                }
        }
    }

    private fun updateActiveRowText(state: DownloadState) {
        val id = state.modelId ?: return
        val spec = ParakeetModelSpec.entries.firstOrNull { it.id == id } ?: return
        rows[spec]?.state?.text = activeRowText(state)
    }

    private fun activeRowText(state: DownloadState): String = when (state.phase) {
        Phase.DOWNLOADING ->
            if (state.totalBytes > 0L) "Downloading… ${state.percent}%" else "Downloading…"
        Phase.EXTRACTING -> "Unpacking…"
        else -> "Starting…"
    }

    private fun statusText(state: DownloadState): String {
        val id = state.modelId
        val prefix = if (id != null) {
            ParakeetModelSpec.entries.firstOrNull { it.id == id }?.let { "${it.displayName}: " }.orEmpty()
        } else {
            ""
        }
        return when (state.phase) {
            Phase.DOWNLOADING ->
                if (state.totalBytes > 0L) {
                    "$prefix${ParakeetModelSpec.formatMb(state.doneBytes)} of " +
                        "${ParakeetModelSpec.formatMb(state.totalBytes)} · ${state.percent}%"
                } else {
                    prefix + state.message
                }
            Phase.STARTING, Phase.EXTRACTING -> prefix + state.message
            Phase.ERROR -> state.message
            Phase.CANCELLED ->
                if (id != null) "${state.message}. Tap Resume to continue." else state.message
            Phase.DONE -> state.message
            Phase.IDLE -> idleStatusText()
        }
    }

    private fun idleStatusText(): String {
        val spec = modelManager.getSelectedModel()
        val head = if (modelManager.isModelInstalled(spec)) {
            "Selected model is installed and ready."
        } else {
            "Selected model is not installed yet."
        }
        return "$head Free space: ${freeSpaceLabel()}"
    }

    private fun freeSpaceLabel(): String = try {
        ParakeetModelSpec.formatMb(StatFs(filesDir.path).availableBytes)
    } catch (_: Throwable) {
        "unknown"
    }

    // ---------------------------------------------------------------------------------------------
    // Actions

    private fun requestDownload(spec: ParakeetModelSpec) {
        if (DownloadStateHolder.current.isBusy) return
        if (Build.VERSION.SDK_INT >= 33 &&
            !askedNotificationPermission &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            askedNotificationPermission = true
            pendingDownloadId = spec.id
            requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            startDownloadNow(spec)
        }
    }

    private fun startDownloadNow(spec: ParakeetModelSpec) {
        if (DownloadStateHolder.current.isBusy) return
        // Lock the buttons right away, before the service has reported in.
        DownloadStateHolder.set(
            DownloadState(spec.id, Phase.STARTING, 0L, spec.archiveBytes, "Starting..."),
        )
        try {
            ModelDownloadService.startDownload(applicationContext, spec)
        } catch (t: Throwable) {
            DownloadStateHolder.set(
                DownloadState(
                    spec.id, Phase.ERROR, 0L, spec.archiveBytes,
                    ModelDownloadService.friendlyError(t),
                ),
            )
        }
    }

    private fun startImport(uri: Uri) {
        if (DownloadStateHolder.current.isBusy) return
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Throwable) {
            // Not every document provider offers a persistable grant; the service gets a temporary one.
        }
        DownloadStateHolder.set(DownloadState(null, Phase.STARTING, 0L, 0L, "Opening file..."))
        try {
            ModelDownloadService.startImport(applicationContext, uri)
        } catch (t: Throwable) {
            DownloadStateHolder.set(
                DownloadState(null, Phase.ERROR, 0L, 0L, ModelDownloadService.friendlyError(t)),
            )
        }
    }

    private fun confirmDelete(spec: ParakeetModelSpec) {
        if (DownloadStateHolder.current.isBusy) return
        val installed = modelManager.isModelInstalled(spec)
        AlertDialog.Builder(this)
            .setTitle(if (installed) "Delete ${spec.displayName}?" else "Delete partial download?")
            .setMessage(
                if (installed) {
                    "This frees ${ParakeetModelSpec.formatMb(spec.installedBytes)}. You can download it again later."
                } else {
                    "The partly downloaded file will be removed."
                },
            )
            .setPositiveButton("Delete") { _, _ ->
                if (!DownloadStateHolder.current.isBusy) {
                    modelManager.deleteModel(spec)
                    modelManager.deletePartial(spec)
                    DownloadStateHolder.set(DownloadState())
                    renderAll(DownloadStateHolder.current)
                    refreshDiagnosticsUi()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------------------------------------------------------------------------------------------
    // Crash log, diagnostics, permission

    private fun refreshCrashLogUi() {
        val crashFile = File(filesDir, ParakeetApplication.CRASH_LOG_FILE)
        if (crashFile.exists() && crashFile.length() > 0) {
            tvCrashLog.text = crashFile.readText().take(2500)
            cardCrashLog.visibility = View.VISIBLE
        } else {
            cardCrashLog.visibility = View.GONE
        }
    }

    private fun refreshDiagnosticsUi() {
        val lines = ArrayList<String>()

        val failed = ParakeetModelSpec.entries.filter {
            modelManager.hadFailedLoad(it) || modelManager.previousLoadDied(it)
        }
        for (spec in failed) {
            lines.add(
                "${spec.displayName} stopped the keyboard while loading, so the keyboard no longer " +
                    "tries to load it by itself. This usually means the phone ran out of memory. " +
                    "Choose a smaller model, or tap Retry loading.",
            )
        }

        val exitText = lastAbnormalExitText()
        if (exitText != null) lines.add(exitText)

        if (lines.isEmpty()) {
            cardDiag.visibility = View.GONE
            return
        }
        tvDiag.text = lines.joinToString("\n\n")
        btnDiagRetry.visibility = if (failed.isEmpty()) View.GONE else View.VISIBLE
        btnDiagDismiss.visibility = if (exitText == null) View.GONE else View.VISIBLE
        cardDiag.visibility = View.VISIBLE
    }

    /** Android 11+ remembers why this app's process last ended; report only abnormal endings. */
    private fun lastAbnormalExitText(): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return try {
            val dismissedAt = prefs.getLong(KEY_DIAG_DISMISSED, 0L)
            val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val exits = am.getHistoricalProcessExitReasons(packageName, 0, 8)
            for (info in exits) {
                if (info.timestamp <= dismissedAt) continue
                val what = when (info.reason) {
                    android.app.ApplicationExitInfo.REASON_CRASH_NATIVE ->
                        "crashed inside a native library (often a model that is too large or damaged)"
                    android.app.ApplicationExitInfo.REASON_LOW_MEMORY ->
                        "was stopped because the phone ran low on memory"
                    android.app.ApplicationExitInfo.REASON_SIGNALED ->
                        "was killed by the system (often because of low memory)"
                    android.app.ApplicationExitInfo.REASON_CRASH ->
                        "crashed (see the crash log)"
                    android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE ->
                        "was stopped for using too many resources"
                    else -> null
                }
                if (what != null) {
                    val whenText = DateFormat
                        .getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
                        .format(Date(info.timestamp))
                    return "Last time, the keyboard app $what. ($whenText)"
                }
            }
            null
        } catch (_: Throwable) {
            null
        }
    }

    private fun refreshPermissionUi() {
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        tvPermissionStatus.text = if (granted) {
            getString(R.string.step_permission_granted)
        } else {
            getString(R.string.step_permission_missing)
        }
        btnGrantPermission.isEnabled = !granted
    }

    companion object {
        private const val PREFS_NAME = "parakeet_prefs"
        private const val KEY_DIAG_DISMISSED = "diag_dismissed_ts"
        private const val STATE_PENDING_DOWNLOAD = "pending_download"

        /** Ask for notification permission at most once per app process. */
        private var askedNotificationPermission = false
    }
}
