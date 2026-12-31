package com.tvspam.phone

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.widget.AppCompatImageView
import androidx.appcompat.widget.AppCompatTextView

/**
 * A key of the on-screen remote. It acts and vibrates as soon as it is touched, so it can be
 * used without looking. With [repeats] it keeps going while held, like on a real remote.
 */
@SuppressLint("ViewConstructor")
class Key(
    context: Context,
    name: String,
    icon: Int = 0,
    iconRotation: Float = 0f,
    private val main: Boolean = false,
    private val repeats: Boolean = false,
    private val onPress: () -> Unit,
) : FrameLayout(context) {

    private val face = GradientDrawable().apply { cornerRadius = 14 * resources.displayMetrics.density }
    private var isFlat = false
    private var iconView: ImageView? = null
    private var textView: TextView? = null

    private val repeat = object : Runnable {
        override fun run() {
            onPress()
            postDelayed(this, REPEAT_MS)
        }
    }

    init {
        contentDescription = name
        isClickable = true
        isFocusable = true
        background = RippleDrawable(ColorStateList.valueOf(0x40808080), face, null)
        if (icon != 0) {
            iconView = AppCompatImageView(context).apply {
                setImageResource(icon)
                rotation = iconRotation
            }
        } else {
            textView = AppCompatTextView(context).apply {
                text = name
                textSize = 15f
                gravity = Gravity.CENTER
                maxLines = 1
            }
        }
        val size = LayoutParams.WRAP_CONTENT
        addView(iconView ?: textView, LayoutParams(size, size, Gravity.CENTER))
        isActivated = false
        setOnClickListener { onPress() }   // for accessibility services; touches go below
    }

    /** Activated: the mode this key switches on is on. */
    override fun setActivated(activated: Boolean) {
        super.setActivated(activated)
        val strong = main || activated
        face.setColor(context.getColor(if (strong) R.color.key_main else R.color.key))
        val ink = context.getColor(
            when {
                !strong -> R.color.key_text
                isFlat -> R.color.key_main
                else -> R.color.key_main_text
            }
        )
        iconView?.setColorFilter(ink)
        textView?.setTextColor(ink)
    }

    fun setIcon(icon: Int, name: String) {
        iconView?.setImageResource(icon)
        contentDescription = name
    }

    /** No background, for the small keys between the picture and the remote. */
    fun flat(): Key {
        isFlat = true
        background = RippleDrawable(ColorStateList.valueOf(0x40808080), null, face.apply { setColor(Color.WHITE) })
        return this
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return true
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                isPressed = true
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                onPress()
                if (repeats) postDelayed(repeat, REPEAT_AFTER_MS)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isPressed = false
                removeCallbacks(repeat)
            }
        }
        return true
    }

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        alpha = if (enabled) 1f else 0.4f
        if (!enabled) removeCallbacks(repeat)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        removeCallbacks(repeat)
    }

    private companion object {
        const val REPEAT_AFTER_MS = 450L
        const val REPEAT_MS = 120L
    }
}
