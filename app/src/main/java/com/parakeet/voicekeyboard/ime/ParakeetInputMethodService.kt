package com.parakeet.voicekeyboard.ime

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.ContextThemeWrapper
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.parakeet.voicekeyboard.R
import com.parakeet.voicekeyboard.asr.ParakeetAsrEngine
import com.parakeet.voicekeyboard.audio.AudioRecorder
import com.parakeet.voicekeyboard.model.ModelManager
import com.parakeet.voicekeyboard.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class ParakeetInputMethodService : InputMethodService(), KeyboardPages.Host {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var modelManager: ModelManager
    private val asrEngine = ParakeetAsrEngine()
    private val audioRecorder = AudioRecorder()

    private var tvStatus: TextView? = null
    private var tvMicHint: TextView? = null
    private var statusDot: View? = null
    private var progressAudioLevel: ProgressBar? = null
    private var btnMic: ImageButton? = null
    private var btnSymbols: Button? = null
    private var btnSwitchIme: ImageButton? = null
    private var voicePage: View? = null
    private var symbolsPage: View? = null
    private var qwertyPage: View? = null

    private var pages: KeyboardPages? = null
    private var currentPage = KeyboardPages.Page.VOICE

    /** The text of the last dictation, kept only so Undo can remove exactly that text. */
    private var lastCommittedText = ""
    private var micDownTimeMs = 0L
    private var micTapToStop = false
    private var lastSpaceAtMs = 0L

    /** Incremented whenever a different text field takes over, so late dictation results are dropped. */
    private var inputSession = 0

    /** True between "stop" and the moment the recorder has handed over its audio. */
    private var finishing = false
    private var pendingTranscriptions = 0
    private var loadJob: Job? = null
    private var loadingModelId: String? = null

    private val repeatHandler = Handler(Looper.getMainLooper())
    private val repeatBackspaceRunnable = object : Runnable {
        override fun run() {
            performBackspace()
            repeatHandler.postDelayed(this, 65L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        modelManager = ModelManager(applicationContext)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreateInputView(): View {
        pages?.dismissPopups()

        val themedContext = ContextThemeWrapper(this, R.style.Theme_ParakeetVoiceKeyboard)
        val inflater = LayoutInflater.from(themedContext)
        val root = inflater.inflate(R.layout.keyboard_view, null)

        tvStatus = root.findViewById(R.id.tvStatus)
        tvMicHint = root.findViewById(R.id.tvMicHint)
        statusDot = root.findViewById(R.id.statusDot)
        progressAudioLevel = root.findViewById(R.id.progressAudioLevel)
        btnMic = root.findViewById(R.id.btnMic)
        btnSymbols = root.findViewById(R.id.btnSymbols)
        btnSwitchIme = root.findViewById(R.id.btnSwitchIme)
        voicePage = root.findViewById(R.id.voicePage)
        symbolsPage = root.findViewById(R.id.symbolsPage)
        qwertyPage = root.findViewById(R.id.qwertyPage)
        currentPage = KeyboardPages.Page.VOICE

        val keyPages = KeyboardPages(themedContext, inflater, this)
        keyPages.build(
            root.findViewById<LinearLayout>(R.id.symbolsPage),
            root.findViewById<LinearLayout>(R.id.qwertyPage),
        )
        pages = keyPages

        root.findViewById<ImageButton>(R.id.btnSettings).setOnClickListener {
            performKeyHaptic(it)
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        }

        // Top bar: ?123 toggles numbers/symbols, the keyboard icon toggles the QWERTY letters.
        btnSymbols?.setOnClickListener {
            performKeyHaptic(it)
            showPage(
                if (currentPage == KeyboardPages.Page.SYMBOLS) {
                    KeyboardPages.Page.VOICE
                } else {
                    KeyboardPages.Page.SYMBOLS
                },
            )
        }
        btnSwitchIme?.setOnClickListener {
            performKeyHaptic(it)
            showPage(
                if (currentPage == KeyboardPages.Page.QWERTY) {
                    KeyboardPages.Page.VOICE
                } else {
                    KeyboardPages.Page.QWERTY
                },
            )
        }

        val comma = root.findViewById<Button>(R.id.btnComma)
        val apostrophe = root.findViewById<Button>(R.id.btnApostrophe)
        val quote = root.findViewById<Button>(R.id.btnQuote)

        // The two quote keys always match the width of the comma key.
        comma.addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
            val width = right - left
            if (width > 0) {
                comma.post { matchKeyWidth(width, apostrophe, quote) }
            }
        }

        comma.setOnClickListener { performKeyHaptic(it); commitSimpleText(", ") }
        root.findViewById<Button>(R.id.btnPeriod).setOnClickListener {
            performKeyHaptic(it)
            commitSimpleText(". ")
        }
        root.findViewById<Button>(R.id.btnQuestion).setOnClickListener {
            performKeyHaptic(it)
            commitSimpleText("? ")
        }
        apostrophe.setOnClickListener { performKeyHaptic(it); commitSimpleText("'") }
        quote.setOnClickListener { performKeyHaptic(it); commitSimpleText("\"") }
        root.findViewById<Button>(R.id.btnSpace).setOnClickListener {
            performKeyHaptic(it)
            commitSimpleText(" ")
        }

        root.findViewById<View>(R.id.btnUndo).setOnClickListener {
            performKeyHaptic(it)
            undoLastDictation()
        }

        root.findViewById<ImageButton>(R.id.btnEnter).setOnClickListener {
            performKeyHaptic(it)
            onEnterKey()
        }

        root.findViewById<ImageButton>(R.id.btnBackspace).setOnTouchListener { v, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                performKeyHaptic(v)
            }
            onBackspaceTouch(event)
        }

        btnMic?.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    micDownTimeMs = SystemClock.elapsedRealtime()
                    if (!audioRecorder.isRecording) {
                        startDictation(v)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val heldMs = SystemClock.elapsedRealtime() - micDownTimeMs
                    if (audioRecorder.isRecording) {
                        if (heldMs > 350L) {
                            stopAndTranscribe(v)
                        } else if (micTapToStop) {
                            stopAndTranscribe(v)
                        } else {
                            micTapToStop = true
                            tvMicHint?.text = "Tap to Stop"
                        }
                    }
                    true
                }
                else -> false
            }
        }

        loadSelectedModelAsync()
        return root
    }

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        if (!restarting) {
            // A different text field: nothing dictated before may be undone or delivered here.
            inputSession++
            lastCommittedText = ""
            lastSpaceAtMs = 0L
            pages?.resetShift()
        }
    }

    override fun onFinishInput() {
        lastCommittedText = ""
        lastSpaceAtMs = 0L
        super.onFinishInput()
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        loadSelectedModelAsync()
        if (currentPage == KeyboardPages.Page.QWERTY) {
            pages?.updateAutoShift()
        }
    }

    override fun onUpdateSelection(
        oldSelStart: Int,
        oldSelEnd: Int,
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int,
    ) {
        super.onUpdateSelection(
            oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd,
        )
        if (currentPage == KeyboardPages.Page.QWERTY) {
            pages?.updateAutoShift()
        }
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        super.onFinishInputView(finishingInput)
        repeatHandler.removeCallbacks(repeatBackspaceRunnable)
        pages?.dismissPopups()
        if (audioRecorder.isRecording) {
            audioRecorder.stopAndCollect()
            setIdleUi()
        }
    }

    override fun onDestroy() {
        repeatHandler.removeCallbacks(repeatBackspaceRunnable)
        pages?.dismissPopups()
        if (audioRecorder.isRecording) {
            audioRecorder.stopAndCollect()
        }
        serviceScope.launch {
            try {
                asrEngine.release()
            } catch (_: Throwable) {
            } finally {
                serviceScope.cancel()
            }
        }
        super.onDestroy()
    }

    // ---------------------------------------------------------------------------------------------
    // Pages

    private fun showPage(page: KeyboardPages.Page) {
        if (page == currentPage) return
        // Leaving the voice page while recording: finish and transcribe what was said so far.
        if (audioRecorder.isRecording) {
            stopAndTranscribe(null)
        }
        currentPage = page

        // The voice page stays INVISIBLE (not GONE) so the keyboard never gets shorter than it is.
        voicePage?.visibility = if (page == KeyboardPages.Page.VOICE) View.VISIBLE else View.INVISIBLE
        symbolsPage?.visibility = if (page == KeyboardPages.Page.SYMBOLS) View.VISIBLE else View.GONE
        qwertyPage?.visibility = if (page == KeyboardPages.Page.QWERTY) View.VISIBLE else View.GONE

        btnSymbols?.setBackgroundResource(
            if (page == KeyboardPages.Page.SYMBOLS) R.drawable.bg_key_active else R.drawable.bg_key,
        )
        btnSwitchIme?.setBackgroundResource(
            if (page == KeyboardPages.Page.QWERTY) R.drawable.bg_key_active else R.drawable.bg_key,
        )
        pages?.onShown(page)
    }

    private fun matchKeyWidth(width: Int, vararg keys: View) {
        for (key in keys) {
            val lp = key.layoutParams ?: continue
            if (lp.width != width) {
                lp.width = width
                key.layoutParams = lp
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // KeyboardPages.Host

    override fun onKeyText(text: String) {
        currentInputConnection?.commitText(text, 1)
        lastCommittedText = ""
        lastSpaceAtMs = 0L
        pages?.updateAutoShift()
    }

    override fun onSpaceKey() {
        val ic = currentInputConnection ?: return
        val now = SystemClock.elapsedRealtime()
        if (lastSpaceAtMs != 0L && now - lastSpaceAtMs < 400L && allowsAutoPunctuation()) {
            // Double space after a word becomes ". "
            val before = ic.getTextBeforeCursor(2, 0)?.toString().orEmpty()
            if (before.length == 2 && before[1] == ' ' && before[0].isLetterOrDigit()) {
                ic.beginBatchEdit()
                ic.deleteSurroundingText(1, 0)
                ic.commitText(". ", 1)
                ic.endBatchEdit()
                lastSpaceAtMs = 0L
                lastCommittedText = ""
                pages?.updateAutoShift()
                return
            }
        }
        ic.commitText(" ", 1)
        lastSpaceAtMs = now
        lastCommittedText = ""
        pages?.updateAutoShift()
    }

    override fun onEnterKey() {
        val ic = currentInputConnection ?: return
        lastCommittedText = ""
        lastSpaceAtMs = 0L

        val info = currentInputEditorInfo
        var handled = false
        if (info != null && (info.imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION) == 0) {
            val action = info.imeOptions and EditorInfo.IME_MASK_ACTION
            if (info.actionLabel != null && info.actionId != 0) {
                handled = ic.performEditorAction(info.actionId)
            } else if (action != EditorInfo.IME_ACTION_NONE &&
                action != EditorInfo.IME_ACTION_UNSPECIFIED
            ) {
                handled = ic.performEditorAction(action)
            }
        }
        if (!handled) {
            sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
        }
        pages?.updateAutoShift()
    }

    override fun onBackspaceTouch(event: MotionEvent): Boolean {
        return when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                performBackspace()
                repeatHandler.removeCallbacks(repeatBackspaceRunnable)
                repeatHandler.postDelayed(repeatBackspaceRunnable, 350L)
                true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                repeatHandler.removeCallbacks(repeatBackspaceRunnable)
                true
            }
            else -> false
        }
    }

    override fun onSwitchPage(page: KeyboardPages.Page) {
        showPage(page)
    }

    override fun performKeyHaptic(view: View) {
        // Follows the system "touch feedback" setting.
        view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
    }

    override fun wantsAutoCaps(): Boolean {
        val info = currentInputEditorInfo ?: return false
        if (!allowsAutoPunctuation()) return false
        val ic = currentInputConnection ?: return false
        return ic.getCursorCapsMode(info.inputType) != 0
    }

    /** False for password, e-mail, URL and number fields, where auto-capitalising or ". " would be wrong. */
    private fun allowsAutoPunctuation(): Boolean {
        val info = currentInputEditorInfo ?: return false
        val type = info.inputType
        if ((type and InputType.TYPE_MASK_CLASS) != InputType.TYPE_CLASS_TEXT) return false
        return when (type and InputType.TYPE_MASK_VARIATION) {
            InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
            InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS,
            InputType.TYPE_TEXT_VARIATION_URI,
            InputType.TYPE_TEXT_VARIATION_FILTER,
            -> false
            else -> true
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Model loading and dictation

    private fun loadSelectedModelAsync() {
        val spec = modelManager.getSelectedModel()
        if (!modelManager.isModelInstalled(spec)) {
            tvStatus?.text = getString(R.string.status_no_model)
            return
        }
        if (!hasMicPermission()) {
            tvStatus?.text = getString(R.string.status_no_permission)
            return
        }
        if (asrEngine.isReadyFor(spec.id)) {
            if (!audioRecorder.isRecording && pendingTranscriptions == 0 && !finishing) {
                tvStatus?.text = getString(R.string.status_ready)
            }
            return
        }

        // If the app died while loading this model last time, don't walk into the same crash again.
        val died = modelManager.previousLoadDied(spec)
        if (died || modelManager.hadFailedLoad(spec)) {
            if (died) {
                modelManager.setFailedLoad(spec, true)
                modelManager.markLoadFinished(spec)
            }
            tvStatus?.text = getString(R.string.status_load_failed)
            return
        }

        tvStatus?.text = getString(R.string.status_loading)
        if (loadJob?.isActive == true && loadingModelId == spec.id) {
            return
        }
        loadingModelId = spec.id
        loadJob = serviceScope.launch {
            try {
                asrEngine.ensureLoaded(
                    spec,
                    modelManager.getModelDir(spec),
                    onNativeLoadStart = { modelManager.markLoadStarted(spec) },
                    onNativeLoadEnd = { modelManager.markLoadFinished(spec) },
                )
                if (!audioRecorder.isRecording && pendingTranscriptions == 0 && !finishing) {
                    tvStatus?.text = getString(R.string.status_ready)
                }
            } catch (t: Throwable) {
                tvStatus?.text = "Load error: ${t.message ?: t.javaClass.simpleName}"
            }
        }
    }

    private fun startDictation(source: View?) {
        if (finishing) return
        if (!hasMicPermission()) {
            tvStatus?.text = getString(R.string.status_no_permission)
            return
        }
        val spec = modelManager.getSelectedModel()
        if (!modelManager.isModelInstalled(spec)) {
            tvStatus?.text = getString(R.string.status_no_model)
            return
        }
        if (!asrEngine.isReadyFor(spec.id)) {
            loadSelectedModelAsync()
            return
        }

        val started = audioRecorder.start(
            scope = serviceScope,
            onAmplitude = { rms ->
                val scaled = (rms * 400f).toInt().coerceIn(4, 100)
                repeatHandler.post {
                    progressAudioLevel?.progress = scaled
                }
            },
            onMaxDurationReached = {
                repeatHandler.post {
                    stopAndTranscribe(null)
                }
            },
        )

        if (started) {
            micTapToStop = false
            source?.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            tvStatus?.text = getString(R.string.status_listening)
            tvMicHint?.text = "Release or Tap"
            btnMic?.setBackgroundResource(R.drawable.bg_mic_recording)
            statusDot?.setBackgroundResource(R.drawable.bg_mic_recording)
            progressAudioLevel?.visibility = View.VISIBLE
            progressAudioLevel?.progress = 10
        } else {
            tvStatus?.text = "Microphone unavailable"
            repeatHandler.postDelayed({
                if (!audioRecorder.isRecording && !finishing && pendingTranscriptions == 0) {
                    loadSelectedModelAsync()
                }
            }, 2000L)
        }
    }

    private fun stopAndTranscribe(source: View?) {
        if (finishing || !audioRecorder.isRecording) return
        finishing = true
        source?.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        setIdleUi()
        tvStatus?.text = getString(R.string.status_transcribing)
        val session = inputSession

        serviceScope.launch {
            val samples = try {
                audioRecorder.finishRecording()
            } finally {
                finishing = false
            }

            if (samples.size < AudioRecorder.SAMPLE_RATE / 4) {
                if (!audioRecorder.isRecording && pendingTranscriptions == 0) {
                    tvStatus?.text = getString(R.string.status_ready)
                }
                return@launch
            }

            pendingTranscriptions++
            var error: String? = null
            try {
                val text = asrEngine.transcribe(samples, AudioRecorder.SAMPLE_RATE)
                // Only deliver into the field the user was dictating into.
                if (text.isNotBlank() && session == inputSession) {
                    commitDictatedText(text)
                }
            } catch (t: Throwable) {
                error = "Error: ${t.message ?: t.javaClass.simpleName}"
            } finally {
                pendingTranscriptions--
            }

            if (error != null) {
                tvStatus?.text = error
            } else if (!audioRecorder.isRecording && pendingTranscriptions == 0) {
                tvStatus?.text = getString(R.string.status_ready)
            }
        }
    }

    private fun setIdleUi() {
        micTapToStop = false
        tvMicHint?.text = "Tap or Hold"
        btnMic?.setBackgroundResource(R.drawable.bg_mic_idle)
        statusDot?.setBackgroundResource(R.drawable.bg_mic_idle)
        progressAudioLevel?.visibility = View.INVISIBLE
        progressAudioLevel?.progress = 0
    }

    private fun commitDictatedText(rawText: String) {
        val ic = currentInputConnection ?: return
        val before = ic.getTextBeforeCursor(1, 0)?.toString().orEmpty()
        val needsLeadingSpace = before.isNotEmpty() && !before.last().isWhitespace()
        val finalText = if (needsLeadingSpace) " $rawText" else rawText
        ic.commitText(finalText, 1)
        lastCommittedText = finalText
        lastSpaceAtMs = 0L
    }

    private fun commitSimpleText(text: String) {
        currentInputConnection?.commitText(text, 1)
        lastCommittedText = ""
        lastSpaceAtMs = 0L
    }

    private fun undoLastDictation() {
        val ic = currentInputConnection ?: return
        val expected = lastCommittedText
        if (expected.isEmpty()) return
        lastCommittedText = ""
        // Only delete if the text before the cursor is still exactly what was dictated;
        // otherwise the cursor moved or the text was edited and Undo must not eat something else.
        val before = ic.getTextBeforeCursor(expected.length, 0)?.toString()
        if (before == null || before.equals(expected, ignoreCase = true)) {
            ic.deleteSurroundingText(expected.length, 0)
        }
    }

    private fun performBackspace() {
        val ic = currentInputConnection ?: return
        val selected = ic.getSelectedText(0)
        if (!selected.isNullOrEmpty()) {
            ic.commitText("", 1)
        } else {
            // Remove a whole emoji / surrogate pair at once instead of half of it.
            val before = ic.getTextBeforeCursor(2, 0)
            val length = if (before != null && before.length == 2 &&
                Character.isHighSurrogate(before[0]) && Character.isLowSurrogate(before[1])
            ) {
                2
            } else {
                1
            }
            ic.deleteSurroundingText(length, 0)
        }
        lastCommittedText = ""
        lastSpaceAtMs = 0L
        if (currentPage != KeyboardPages.Page.VOICE) {
            pages?.updateAutoShift()
        }
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
}
