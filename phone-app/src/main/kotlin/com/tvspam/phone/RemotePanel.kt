package com.tvspam.phone

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The remote control: the TV's screen, and below it (or beside it, when the phone is held
 * sideways) one of three sets of controls: the keys used all the time, the rare ones with the
 * picture settings, or a text field.
 */
@SuppressLint("ViewConstructor")
class RemotePanel(
    context: Context,
    private val tv: TvClient,
    private val scope: CoroutineScope,
    prefs: SharedPreferences,
    private val onLost: () -> Unit,
) : LinearLayout(context) {

    private enum class Mode { KEYS, MORE, TYPING }

    val screen = ScreenView(context, tv, scope, prefs) { render() }
    private val screenBox = FrameLayout(context)
    private val side = LinearLayout(context).apply { orientation = VERTICAL }
    private val hint = TextView(context)
    private val screenKey = Key(context, "Turn the screen off", R.drawable.ic_stop) { screen.wanted = !screen.wanted }.flat()
    private val typeKey = Key(context, "Type", R.drawable.ic_keyboard) { show(if (mode == Mode.TYPING) Mode.KEYS else Mode.TYPING) }.flat()
    private val moreKey = Key(context, "More", R.drawable.ic_more) { show(if (mode == Mode.MORE) Mode.KEYS else Mode.MORE) }.flat()
    private val tvKeys = ArrayList<Key>()   // useless without a connection
    private val qualityKeys = ArrayList<Key>()
    private val field = EditText(context)
    private val keys = keysView()
    private val more = moreView()
    private val typing = typingView()
    private var mode = Mode.KEYS

    // the text field mirrors into the TV's one
    private var sentText = ""
    private var resetting = false
    private val textMutex = Mutex()

    init {
        screenBox.addView(screen, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.CENTER))
        hint.apply {
            textSize = 13f
            maxLines = 2
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, dp(8), 0)
        }
        val strip = LinearLayout(context).apply {
            addView(hint, LayoutParams(0, MATCH, 1f))
            for (k in listOf(screenKey, typeKey, moreKey)) addView(k, LayoutParams(dp(52), MATCH))
        }
        side.addView(strip, LayoutParams(MATCH, dp(44)))
        val body = FrameLayout(context)
        body.addView(keys, FrameLayout.LayoutParams(MATCH, MATCH, Gravity.CENTER))
        body.addView(more, FrameLayout.LayoutParams(MATCH, MATCH))
        body.addView(typing, FrameLayout.LayoutParams(MATCH, WRAP))
        side.addView(body, LayoutParams(MATCH, 0, 1f))
        addView(screenBox)
        addView(side)

        // Closing the keyboard by any means brings the keys back. It resizes the window; the
        // insets themselves don't reach this view.
        var keyboardWasOpen = false
        viewTreeObserver.addOnGlobalLayoutListener {
            val open = ViewCompat.getRootWindowInsets(this)?.isVisible(WindowInsetsCompat.Type.ime()) == true
            if (keyboardWasOpen && !open && mode == Mode.TYPING) show(Mode.KEYS)
            keyboardWasOpen = open
        }
        setSideways(false)
        setConnected(false)
        show(Mode.KEYS)
    }

    /** The phone is held sideways: the picture gets the whole height, the keys go beside it. */
    fun setSideways(on: Boolean) {
        orientation = if (on) HORIZONTAL else VERTICAL
        screenBox.setBackgroundColor(if (on) Color.BLACK else Color.TRANSPARENT)
        screenBox.layoutParams = if (on) LayoutParams(0, MATCH, 1f) else LayoutParams(MATCH, WRAP)
        side.layoutParams = if (on) LayoutParams(dp(236), MATCH) else LayoutParams(MATCH, 0, 1f)
    }

    fun setConnected(on: Boolean) {
        tvKeys.forEach { it.isEnabled = on }
        typeKey.isEnabled = on
        if (!on && mode == Mode.TYPING) show(Mode.KEYS)
        screen.connected = on
        resetText()
        render()
    }

    private fun show(new: Mode) {
        val typed = mode == Mode.TYPING
        mode = new
        keys.visibility = if (new == Mode.KEYS) View.VISIBLE else View.GONE
        more.visibility = if (new == Mode.MORE) View.VISIBLE else View.GONE
        typing.visibility = if (new == Mode.TYPING) View.VISIBLE else View.GONE
        val keyboard = context.getSystemService(InputMethodManager::class.java)
        if (new == Mode.TYPING) {
            resetText()
            field.requestFocus()
            field.post { keyboard.showSoftInput(field, 0) }
        } else if (typed) {
            field.clearFocus()
            keyboard.hideSoftInputFromWindow(field.windowToken, 0)
        }
        render()
    }

    private fun render() {
        typeKey.isActivated = mode == Mode.TYPING
        moreKey.isActivated = mode == Mode.MORE
        if (screen.wanted) screenKey.setIcon(R.drawable.ic_stop, "Turn the screen off")
        else screenKey.setIcon(R.drawable.ic_play, "Turn the screen on")
        hint.text = screen.hint
        qualityKeys.forEachIndexed { i, k -> k.isActivated = i == screen.quality.ordinal }
    }

    // --- keys ---

    private fun keysView(): View {
        val rows = object : LinearLayout(context) {
            override fun onMeasure(w: Int, h: Int) {   // don't stretch the keys on tall phones
                val height = minOf(MeasureSpec.getSize(h), dp(400))
                super.onMeasure(w, MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
            }
        }.apply {
            orientation = VERTICAL
            setPadding(dp(6), 0, dp(6), dp(6))
        }
        rows.addView(
            keyRow(
                tvKey("Back", KeyEvent.KEYCODE_BACK, R.drawable.ic_back),
                tvKey("Home", KeyEvent.KEYCODE_HOME, R.drawable.ic_home),
                tvKey("Volume down", KeyEvent.KEYCODE_VOLUME_DOWN, R.drawable.ic_volume_down, repeats = true),
                tvKey("Mute", KeyEvent.KEYCODE_VOLUME_MUTE, R.drawable.ic_volume_off),
                tvKey("Volume up", KeyEvent.KEYCODE_VOLUME_UP, R.drawable.ic_volume_up, repeats = true),
            ), LayoutParams(MATCH, 0, 0.8f)
        )
        rows.addView(keyRow(null, arrow("Up", KeyEvent.KEYCODE_DPAD_UP, 0f), null), LayoutParams(MATCH, 0, 1f))
        rows.addView(
            keyRow(
                arrow("Left", KeyEvent.KEYCODE_DPAD_LEFT, 270f),
                tvKey("OK", KeyEvent.KEYCODE_DPAD_CENTER, main = true),
                arrow("Right", KeyEvent.KEYCODE_DPAD_RIGHT, 90f),
            ), LayoutParams(MATCH, 0, 1f)
        )
        rows.addView(keyRow(null, arrow("Down", KeyEvent.KEYCODE_DPAD_DOWN, 180f), null), LayoutParams(MATCH, 0, 1f))
        return rows
    }

    private fun moreView(): View {
        val col = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(6), 0, dp(6), dp(6))
        }
        fun add(vararg keys: Key?) = col.addView(keyRow(*keys), LayoutParams(MATCH, dp(60)))
        fun title(text: String) = col.addView(TextView(context).apply {
            this.text = text
            textSize = 13f
            setPadding(dp(8), dp(10), dp(8), dp(2))
        })
        add(
            tvKey("Power", KeyEvent.KEYCODE_POWER),
            tvKey("Source", KeyEvent.KEYCODE_TV_INPUT),
            tvKey("Menu", KeyEvent.KEYCODE_MENU),
        )
        title("Projector focus")
        add(
            tvKey("F \u2212", KEY_FOCUS_MINUS, repeats = true),
            tvKey("F +", KEY_FOCUS_PLUS, repeats = true),
        )
        title("TV is slow: free up its memory")
        add(Key(context, "Stop Google Play") { stopGooglePlay() }.also { tvKeys.add(it) })
        title("Picture on the phone: quality")
        for (q in ScreenView.Quality.values()) {
            qualityKeys.add(Key(context, q.label) { screen.quality = q; render() })
        }
        add(*qualityKeys.toTypedArray())
        title("Picture on the phone: straighten a tilted one")
        add(
            Key(context, "Tap corners") { show(Mode.KEYS); screen.startCalibration() },
            Key(context, "Reset") { screen.resetCalibration() },
        )
        return ScrollView(context).apply { addView(col) }
    }

    private fun arrow(name: String, code: Int, rotation: Float) =
        tvKey(name, code, R.drawable.ic_up, rotation, repeats = true)

    private fun tvKey(
        name: String, code: Int, icon: Int = 0, rotation: Float = 0f, main: Boolean = false, repeats: Boolean = false,
    ) = Key(context, name, icon, rotation, main, repeats) { send(code) }.also { tvKeys.add(it) }

    /** Equal keys side by side; null leaves a gap. */
    private fun keyRow(vararg keys: Key?) = LinearLayout(context).apply {
        for (k in keys) {
            addView(k ?: View(context), LayoutParams(0, MATCH, 1f).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) })
        }
    }

    private fun stopGooglePlay() {
        scope.launch {
            val result = try {
                if (tv.stopGooglePlay()) "Google Play is stopped on the TV until you open it there"
                else "The TV didn't let Google Play be stopped"
            } catch (e: Throwable) {
                "Couldn't reach the TV: ${e.message}"
            }
            Toast.makeText(context, result, Toast.LENGTH_LONG).show()
        }
    }

    private fun send(code: Int) {
        scope.launch {
            try {
                tv.key(code)
            } catch (e: Throwable) {
                onLost()
            }
        }
    }

    // --- typing ---

    private fun typingView(): View {
        field.apply {
            hint = "Goes to the TV as you type"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
                override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) = onTyped()
            })
            setOnEditorActionListener { _, _, _ -> enter(); true }
        }
        return LinearLayout(context).apply {
            setPadding(dp(10), 0, dp(6), dp(6))
            addView(field, LayoutParams(0, WRAP, 1f))
            addView(Key(context, "Enter", R.drawable.ic_enter) { enter() }, LayoutParams(dp(60), dp(48)))
        }
    }

    /** Each keystroke: a short wait, then send the latest difference, one at a time. */
    private fun onTyped() {
        if (resetting) return
        scope.launch {
            delay(90)
            textMutex.withLock { syncText(field.text.toString()) }
        }
    }

    /** Send only what changed: backspaces, then new characters. */
    private suspend fun syncText(current: String) {
        if (!tv.isConnected) return
        val same = current.commonPrefixWith(sentText).length
        try {
            tv.key(KeyEvent.KEYCODE_DEL, sentText.length - same)
            tv.typeText(current.substring(same))
            sentText = current
        } catch (e: Throwable) {
            onLost()
        }
    }

    private fun enter() {
        scope.launch {
            textMutex.withLock {
                syncText(field.text.toString())   // what was typed just now goes first
                send(KeyEvent.KEYCODE_ENTER)
                resetText()   // the TV's field usually changes after Enter
            }
        }
    }

    private fun resetText() {
        resetting = true
        field.setText("")
        resetting = false
        sentText = ""
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private companion object {
        const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

        // Focus +/- on the projector's own remote are these keys.
        const val KEY_FOCUS_PLUS = KeyEvent.KEYCODE_F4
        const val KEY_FOCUS_MINUS = KeyEvent.KEYCODE_F5
    }
}
