package com.parakeet.voicekeyboard.ime

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.parakeet.voicekeyboard.R

/**
 * Builds the numbers/symbols page and the QWERTY page into the containers of keyboard_view.xml.
 * The voice page stays in XML; this class never touches it.
 */
class KeyboardPages(
    private val context: Context,
    private val inflater: LayoutInflater,
    private val host: Host,
) {

    enum class Page { VOICE, SYMBOLS, QWERTY }

    interface Host {
        /** Insert [text] exactly as given (no extra spaces). */
        fun onKeyText(text: String)
        fun onSpaceKey()
        fun onEnterKey()

        /** Backspace press / hold-to-repeat; return value is the touch result. */
        fun onBackspaceTouch(event: MotionEvent): Boolean
        fun onSwitchPage(page: Page)
        fun performKeyHaptic(view: View)

        /** True when the text field wants a capital letter at the cursor (start of sentence etc.). */
        fun wantsAutoCaps(): Boolean
    }

    private enum class Shift { OFF, ONCE, LOCK }

    private var shift = Shift.OFF
    private var lastShiftTapAt = 0L
    private val letterKeys = ArrayList<Button>()
    private var shiftKey: ImageButton? = null
    private var symbolsContainer: LinearLayout? = null
    private var symbolsSubPage = 1
    private val handler = Handler(Looper.getMainLooper())
    private var previewPopup: PopupWindow? = null
    private var accentPopup: PopupWindow? = null

    fun build(symbols: LinearLayout, qwerty: LinearLayout) {
        symbolsContainer = symbols
        buildQwerty(qwerty)
        buildSymbols()
    }

    /** Called by the service whenever [page] becomes visible. */
    fun onShown(page: Page) {
        dismissPopups()
        when (page) {
            Page.QWERTY -> updateAutoShift()
            Page.SYMBOLS -> {
                if (symbolsSubPage != 1) {
                    symbolsSubPage = 1
                    buildSymbols()
                }
            }
            Page.VOICE -> Unit
        }
    }

    fun updateAutoShift() {
        if (shift == Shift.OFF && host.wantsAutoCaps()) {
            shift = Shift.ONCE
            applyShift()
        }
    }

    /** New text field: drop a one-shot shift (caps lock is kept). */
    fun resetShift() {
        if (shift == Shift.ONCE) {
            shift = Shift.OFF
            applyShift()
        }
    }

    fun dismissPopups() {
        hidePreview()
        try {
            accentPopup?.dismiss()
        } catch (_: Exception) {
        }
        accentPopup = null
    }

    // ---------------------------------------------------------------------------------------------
    // QWERTY page

    private fun buildQwerty(container: LinearLayout) {
        container.removeAllViews()
        letterKeys.clear()

        val numbers = newRow(container)
        "1234567890".forEach { addCharKey(numbers, it.toString()) }

        val top = newRow(container)
        "qwertyuiop".forEach { addCharKey(top, it.toString(), isLetter = true) }

        val home = newRow(container)
        addSpacer(home, 0.5f)
        "asdfghjkl".forEach { addCharKey(home, it.toString(), isLetter = true) }
        addSpacer(home, 0.5f)

        val bottomLetters = newRow(container)
        val shiftBtn = inflater.inflate(R.layout.key_image, bottomLetters, false) as ImageButton
        shiftBtn.setImageResource(R.drawable.ic_shift)
        shiftBtn.contentDescription = "Shift"
        shiftBtn.setOnClickListener {
            host.performKeyHaptic(it)
            val now = SystemClock.elapsedRealtime()
            shift = when (shift) {
                Shift.OFF -> Shift.ONCE
                Shift.ONCE -> if (now - lastShiftTapAt < 400L) Shift.LOCK else Shift.OFF
                Shift.LOCK -> Shift.OFF
            }
            lastShiftTapAt = now
            applyShift()
        }
        shiftKey = shiftBtn
        addKey(bottomLetters, shiftBtn, 1.5f)
        "zxcvbnm".forEach { addCharKey(bottomLetters, it.toString(), isLetter = true) }
        addBackspaceKey(bottomLetters, 1.5f)

        val bottom = newRow(container)
        addBottomRow(bottom, Page.SYMBOLS, "?123")
        applyShift()
    }

    // ---------------------------------------------------------------------------------------------
    // Numbers & symbols page

    private fun buildSymbols() {
        val container = symbolsContainer ?: return
        container.removeAllViews()

        if (symbolsSubPage == 1) {
            val r0 = newRow(container)
            "1234567890".forEach { addCharKey(r0, it.toString()) }
            val r1 = newRow(container)
            listOf("@", "#", "$", "%", "&", "-", "+", "(", ")", "/").forEach { addCharKey(r1, it) }
            val r2 = newRow(container)
            addTextKey(r2, "=\\<", 1.5f) {
                symbolsSubPage = 2
                buildSymbols()
            }
            listOf("*", "\"", "'", ":", ";", "!", "?").forEach { addCharKey(r2, it) }
            addBackspaceKey(r2, 1.5f)
        } else {
            val r0 = newRow(container)
            listOf("[", "]", "{", "}", "<", ">", "^", "~", "`", "\\").forEach { addCharKey(r0, it) }
            val r1 = newRow(container)
            listOf("_", "=", "|", "€", "£", "¥", "°", "•", "…", "§")
                .forEach { addCharKey(r1, it) }
            val r2 = newRow(container)
            addTextKey(r2, "?123", 1.5f) {
                symbolsSubPage = 1
                buildSymbols()
            }
            listOf("©", "®", "™", "±", "×", "÷", "¿", "¡")
                .forEach { addCharKey(r2, it) }
            addBackspaceKey(r2, 1.5f)
        }

        val bottom = newRow(container)
        addBottomRow(bottom, Page.QWERTY, "ABC")
    }

    /** [switchLabel]/[switchTo]: the page key at the left end (ABC from symbols, ?123 from QWERTY). */
    private fun addBottomRow(row: LinearLayout, switchTo: Page, switchLabel: String) {
        addTextKey(row, switchLabel, 1.4f) { host.onSwitchPage(switchTo) }

        val mic = inflater.inflate(R.layout.key_image, row, false) as ImageButton
        mic.setImageResource(R.drawable.ic_mic)
        mic.setBackgroundResource(R.drawable.bg_key_active)
        mic.contentDescription = "Voice keyboard"
        mic.setOnClickListener {
            host.performKeyHaptic(it)
            host.onSwitchPage(Page.VOICE)
        }
        addKey(row, mic, 1.2f)

        addCharKey(row, ",")

        val space = inflater.inflate(R.layout.key_button, row, false) as Button
        space.text = context.getString(R.string.key_space)
        space.textSize = 13f
        space.setTextColor(ContextCompat.getColor(context, R.color.kb_text_secondary))
        space.setOnClickListener {
            host.performKeyHaptic(it)
            host.onSpaceKey()
        }
        addKey(row, space, 4f)

        addCharKey(row, ".")

        val enter = inflater.inflate(R.layout.key_image, row, false) as ImageButton
        enter.setImageResource(R.drawable.ic_enter)
        enter.contentDescription = "Enter"
        enter.setOnClickListener {
            host.performKeyHaptic(it)
            host.onEnterKey()
        }
        addKey(row, enter, 1.4f)
    }

    // ---------------------------------------------------------------------------------------------
    // Key factories

    private fun dp(value: Int): Int =
        (value * context.resources.displayMetrics.density + 0.5f).toInt()

    private fun newRow(container: LinearLayout): LinearLayout {
        val row = LinearLayout(context)
        row.orientation = LinearLayout.HORIZONTAL
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        lp.setMargins(0, dp(2), 0, dp(2))
        container.addView(row, lp)
        return row
    }

    private fun addKey(row: LinearLayout, view: View, weight: Float) {
        val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight)
        lp.setMargins(dp(2), 0, dp(2), 0)
        row.addView(view, lp)
    }

    private fun addSpacer(row: LinearLayout, weight: Float) {
        val spacer = View(context)
        row.addView(spacer, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight))
    }

    private fun addTextKey(row: LinearLayout, label: String, weight: Float, onClick: () -> Unit) {
        val key = inflater.inflate(R.layout.key_button, row, false) as Button
        key.text = label
        key.textSize = 14f
        key.setOnClickListener {
            host.performKeyHaptic(it)
            onClick()
        }
        addKey(row, key, weight)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun addBackspaceKey(row: LinearLayout, weight: Float) {
        val key = inflater.inflate(R.layout.key_image, row, false) as ImageButton
        key.setImageResource(R.drawable.ic_backspace)
        key.contentDescription = "Backspace"
        key.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    host.performKeyHaptic(v)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.isPressed = false
                else -> Unit
            }
            host.onBackspaceTouch(event)
        }
        addKey(row, key, weight)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun addCharKey(row: LinearLayout, label: String, isLetter: Boolean = false) {
        val key = inflater.inflate(R.layout.key_button, row, false) as Button
        if (isLetter) {
            letterKeys.add(key)
            key.tag = label
        }
        key.text = if (isLetter) cased(label) else label

        var longPressed = false
        var longPressRunnable: Runnable? = null

        key.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    longPressed = false
                    v.isPressed = true
                    host.performKeyHaptic(v)
                    showPreview(v, key.text.toString())
                    val accents = if (isLetter) ACCENTS[label] else null
                    if (accents != null) {
                        val runnable = Runnable {
                            longPressed = true
                            hidePreview()
                            showAccents(v, accents)
                        }
                        longPressRunnable = runnable
                        handler.postDelayed(runnable, LONG_PRESS_MS)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    longPressRunnable?.let { handler.removeCallbacks(it) }
                    v.isPressed = false
                    hidePreview()
                    if (!longPressed) typeText(key.text.toString(), isLetter)
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    longPressRunnable?.let { handler.removeCallbacks(it) }
                    v.isPressed = false
                    hidePreview()
                    true
                }
                else -> true
            }
        }
        addKey(row, key, 1f)
    }

    // ---------------------------------------------------------------------------------------------
    // Typing, shift, popups

    private fun cased(label: String): String =
        if (shift == Shift.OFF) label.lowercase() else label.uppercase()

    private fun typeText(text: String, isLetter: Boolean) {
        host.onKeyText(text)
        if (isLetter && shift == Shift.ONCE) {
            shift = Shift.OFF
            applyShift()
        }
    }

    private fun applyShift() {
        for (key in letterKeys) {
            val base = key.tag as? String ?: continue
            key.text = cased(base)
        }
        val btn = shiftKey ?: return
        when (shift) {
            Shift.OFF -> {
                btn.setBackgroundResource(R.drawable.bg_key)
                btn.setImageResource(R.drawable.ic_shift)
            }
            Shift.ONCE -> {
                btn.setBackgroundResource(R.drawable.bg_key_active)
                btn.setImageResource(R.drawable.ic_shift)
            }
            Shift.LOCK -> {
                btn.setBackgroundResource(R.drawable.bg_key_active)
                btn.setImageResource(R.drawable.ic_shift_lock)
            }
        }
    }

    private fun showPreview(anchor: View, text: String) {
        hidePreview()
        try {
            val label = TextView(context)
            label.text = text
            label.textSize = 26f
            label.gravity = Gravity.CENTER
            label.setTextColor(ContextCompat.getColor(context, R.color.kb_text_primary))
            val bg = GradientDrawable()
            bg.setColor(ContextCompat.getColor(context, R.color.kb_key_pressed))
            bg.cornerRadius = dp(10).toFloat()
            label.background = bg

            val width = maxOf(anchor.width, dp(44))
            val height = dp(56)
            val popup = PopupWindow(label, width, height, false)
            popup.isTouchable = false
            popup.isFocusable = false

            val loc = IntArray(2)
            anchor.getLocationOnScreen(loc)
            val x = loc[0] + anchor.width / 2 - width / 2
            val y = loc[1] - height - dp(6)
            popup.showAtLocation(anchor, Gravity.NO_GRAVITY, x, y)
            previewPopup = popup
        } catch (_: Exception) {
            previewPopup = null
        }
    }

    private fun hidePreview() {
        try {
            previewPopup?.dismiss()
        } catch (_: Exception) {
        }
        previewPopup = null
    }

    private fun showAccents(anchor: View, accents: List<String>) {
        try {
            accentPopup?.dismiss()
            val row = LinearLayout(context)
            row.orientation = LinearLayout.HORIZONTAL
            val bg = GradientDrawable()
            bg.setColor(ContextCompat.getColor(context, R.color.kb_surface))
            bg.cornerRadius = dp(10).toFloat()
            row.background = bg
            row.setPadding(dp(4), dp(4), dp(4), dp(4))

            val popup = PopupWindow(
                row,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                false,
            )
            popup.isOutsideTouchable = true
            popup.isFocusable = false
            popup.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

            for (accent in accents) {
                val shown = if (shift == Shift.OFF) accent else accent.uppercase()
                val item = TextView(context)
                item.text = shown
                item.textSize = 22f
                item.gravity = Gravity.CENTER
                item.setTextColor(ContextCompat.getColor(context, R.color.kb_text_primary))
                item.setBackgroundResource(R.drawable.bg_key)
                item.setOnClickListener {
                    host.performKeyHaptic(it)
                    typeText(shown, true)
                    try {
                        popup.dismiss()
                    } catch (_: Exception) {
                    }
                    accentPopup = null
                }
                val lp = LinearLayout.LayoutParams(dp(40), dp(48))
                lp.setMargins(dp(2), 0, dp(2), 0)
                row.addView(item, lp)
            }

            row.measure(
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            )
            val loc = IntArray(2)
            anchor.getLocationOnScreen(loc)
            val screenWidth = context.resources.displayMetrics.widthPixels
            var x = loc[0] + anchor.width / 2 - row.measuredWidth / 2
            x = x.coerceIn(0, maxOf(0, screenWidth - row.measuredWidth))
            val y = loc[1] - row.measuredHeight - dp(6)
            popup.showAtLocation(anchor, Gravity.NO_GRAVITY, x, y)
            accentPopup = popup
        } catch (_: Exception) {
            accentPopup = null
        }
    }

    companion object {
        private const val LONG_PRESS_MS = 380L

        private val ACCENTS: Map<String, List<String>> = mapOf(
            "a" to listOf("à", "á", "â", "ä", "ã", "å", "æ", "ā"),
            "c" to listOf("ç", "ć", "č"),
            "d" to listOf("ð"),
            "e" to listOf("è", "é", "ê", "ë", "ē", "ę"),
            "i" to listOf("ì", "í", "î", "ï", "ī"),
            "l" to listOf("ł"),
            "n" to listOf("ñ", "ń"),
            "o" to listOf("ò", "ó", "ô", "ö", "õ", "ø", "œ", "ō"),
            "s" to listOf("ß", "š", "ś"),
            "u" to listOf("ù", "ú", "û", "ü", "ū"),
            "y" to listOf("ý", "ÿ"),
            "z" to listOf("ž", "ź", "ż"),
        )
    }
}
