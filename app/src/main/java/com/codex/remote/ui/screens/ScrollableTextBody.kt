package com.codex.remote.ui.screens

import android.content.Context
import android.graphics.Typeface
import android.util.TypedValue
import android.view.MotionEvent
import android.view.ViewGroup
import android.widget.TextView
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.widget.NestedScrollView
import com.codex.remote.ui.theme.MonoText

/** Keep the Compose row finite while the native text layout retains all of its content. */
internal class ScrollableTextView @JvmOverloads constructor(
    context: Context,
    private val prioritizeTouchScroll: Boolean = false,
) : NestedScrollView(context) {
    val textView = TextView(context).apply {
        setTextIsSelectable(true)
        includeFontPadding = false
    }
    private var contentKey: Any? = null
    private var followOnNextLayout = false
    private var ownsTouchScroll = false

    init {
        addView(textView, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val handled = super.dispatchTouchEvent(event)
        if (prioritizeTouchScroll) {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    ownsTouchScroll = handled && (canScrollVertically(-1) || canScrollVertically(1))
                    if (ownsTouchScroll) {
                        // Compose must pass the moves to the native scroll view before the outer list handles them.
                        parent?.requestDisallowInterceptTouchEvent(true)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (ownsTouchScroll) {
                    ownsTouchScroll = false
                    parent?.requestDisallowInterceptTouchEvent(false)
                }
            }
        }
        return handled
    }

    fun updateContent(key: Any, follow: Boolean, update: (TextView) -> Unit) {
        if (contentKey == key) {
            if (!follow) followOnNextLayout = false
            return
        }
        val atBottom = !canScrollVertically(1)
        val hadContent = contentKey != null
        contentKey = key
        update(textView)
        followOnNextLayout = follow && hadContent && atBottom
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (followOnNextLayout) {
            followOnNextLayout = false
            scrollTo(0, (textView.bottom - height + paddingBottom).coerceAtLeast(0))
        }
    }
}

@Composable
internal fun ScrollableTextBody(
    text: String,
    modifier: Modifier = Modifier,
    mono: Boolean = false,
    followOutput: Boolean = false,
) {
    val style = if (mono) MonoText else MaterialTheme.typography.bodyMedium
    val color = MaterialTheme.colorScheme.onSurface.toArgb()
    val density = LocalDensity.current
    val fontSize = with(density) { style.fontSize.toPx() }
    val lineHeight = with(density) { style.lineHeight.toPx() }
    AndroidView(
        factory = { ScrollableTextView(it, prioritizeTouchScroll = true) },
        update = { view ->
            view.textView.apply {
                setTextColor(color)
                typeface = if (mono) Typeface.MONOSPACE else Typeface.DEFAULT
                setTextSize(TypedValue.COMPLEX_UNIT_PX, fontSize)
                setLineSpacing(lineHeight - paint.fontSpacing, 1f)
            }
            view.updateContent(text, followOutput) { it.text = text }
        },
        // AndroidView does not clip native drawing to its Compose layout bounds by default.
        modifier = modifier.fillMaxWidth().heightIn(max = 480.dp).clipToBounds(),
    )
}
