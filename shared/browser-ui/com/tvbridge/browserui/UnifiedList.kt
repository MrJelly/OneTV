package com.tvbridge.browserui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import kotlin.math.roundToInt

class UnifiedList(
    context: Context,
    val scale: Float,
    private val style: Style = Style()
) : LinearLayout(context) {
    class Row(
        val label: String,
        val value: String? = null,
        val checked: Boolean = false,
        val indent: Boolean = false,
        val footer: Boolean = false,
        val dialogButton: Boolean = false,
        val icon: String? = null,
        val actionLabel: String? = null,
        val onAction: (() -> Unit)? = null,
        val onLongClick: (() -> Boolean)? = null,
        val textColor: Int? = null,
        val onClick: () -> Unit
    )

    class Style(
        val rowHeightDp: Int = 40,
        val gapDp: Int = 6,
        val paddingDp: Int = 8,
        val textSize: Float = 30f,
        val rowPaddingDp: Int = 10,
        val indentPaddingDp: Int = 26,
        val centeredFooter: Boolean = true,
        val fillHeight: Boolean = false,
        val contentWidthDp: Int? = null,
        val showCheck: Boolean = true,
        val iconSizeDp: Int = 18,
        val panelBackground: Boolean = true,
        val rowBackdrop: ((Int, Boolean) -> Drawable)? = null,
        val rowBackground: (view: View, scale: Float, current: Boolean) -> Drawable = { _, s, current ->
            PlaybackButtonStyle.listRowStateList(s, 16f, current = current)
        },
        val footerBackground: (scale: Float) -> Drawable = { s ->
            PlaybackButtonStyle.listRowStateList(s, 16f)
        },
        val iconDrawable: ((String, Int) -> Drawable?)? = null,
        val checkDrawable: () -> Drawable = { PlaybackButtonStyle.checkMark() },
        val textColor: Int = Color.WHITE,
        val valueColor: Int = 0xccffffff.toInt(),
        val actionColor: Int = 0xccffffff.toInt(),
        val actionFocusedColor: Int = 0xff02d8f9.toInt(),
        val styleFooterButton: ((Button) -> Unit)? = null,
        val customRow: ((position: Int, row: Row, convert: View?, parent: ViewGroup) -> View?)? = null,
        val syncCustomRow: ((view: View, position: Int, row: Row, focused: Boolean) -> Unit)? = null,
        val requireFocus: Boolean = false
    )

    private fun dp(value: Int) = (value * 2f * scale).roundToInt()

    val listView: ListView = object : ListView(context) {
        override fun dispatchKeyEvent(event: KeyEvent): Boolean =
            if (isNavigation(event.keyCode)) dispatchNavigation(event) else super.dispatchKeyEvent(event)

        override fun layoutChildren() {
            super.layoutChildren()
            for (index in 0 until childCount) {
                getChildAt(index).isSelected = highlights(firstVisiblePosition + index)
            }
        }

        override fun dispatchDraw(canvas: android.graphics.Canvas) {
            val backdrop = style.rowBackdrop
            if (backdrop != null) {
                val first = firstVisiblePosition
                for (i in 0 until childCount) {
                    val child = getChildAt(i)
                    val drawable = backdrop(first + i, highlights(first + i) || child.isPressed)
                    drawable.setBounds(child.left, child.top, child.right, child.bottom)
                    drawable.draw(canvas)
                }
            }
            super.dispatchDraw(canvas)
        }
    }.apply {
        divider = ColorDrawable(Color.TRANSPARENT)
        dividerHeight = dp(style.gapDp)
        isVerticalScrollBarEnabled = false
        selector = ColorDrawable(Color.TRANSPARENT)
        descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        isSoundEffectsEnabled = false
        if (android.os.Build.VERSION.SDK_INT >= 26) defaultFocusHighlightEnabled = false
    }

    private var items: List<Row> = emptyList()
    private var footerRows: List<Row> = emptyList()
    private var footerViews: List<View> = emptyList()
    var focusedPosition = 0
        private set
    var footerPosition = -1
        private set
    private var actionFocused = false
    var onBeforeActivate: (() -> Unit)? = null
    var onFocusChanged: ((Int) -> Unit)? = null
    val itemCount get() = items.size
    val footerCount get() = footerRows.size

    private class Holder(val label: TextView, val value: TextView, val check: ImageView, val action: TextView, val icon: ImageView) {
        var position = -1
    }

    init {
        orientation = VERTICAL
        if (style.panelBackground) background = PlaybackButtonStyle.panelBackground(scale, 18f)
        setPadding(dp(style.paddingDp), dp(style.paddingDp), dp(style.paddingDp), dp(style.paddingDp))
        listView.setOnItemClickListener { _, _, position, _ ->
            val row = items.getOrNull(position) ?: return@setOnItemClickListener
            focusedPosition = position
            footerPosition = -1
            actionFocused = false
            syncSelection()
            onBeforeActivate?.invoke()
            row.onClick()
        }
        listView.setOnItemLongClickListener { _, _, position, _ ->
            val row = items.getOrNull(position) ?: return@setOnItemLongClickListener false
            focusedPosition = position
            syncSelection()
            row.onLongClick?.invoke() ?: false
        }
        listView.setOnFocusChangeListener { _, hasFocus -> if (hasFocus) footerPosition = -1; syncSelection() }
        if (style.requireFocus) listView.setOnScrollListener(object : AbsListView.OnScrollListener {
            override fun onScroll(view: AbsListView, first: Int, visible: Int, total: Int) = Unit
            override fun onScrollStateChanged(view: AbsListView, state: Int) {
                if (state == AbsListView.OnScrollListener.SCROLL_STATE_IDLE) restoreVisibleFocus()
            }
        })
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val widthDp = style.contentWidthDp
        if (widthDp == null) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            return
        }
        val desired = dp(widthDp)
        val mode = MeasureSpec.getMode(widthMeasureSpec)
        val size = MeasureSpec.getSize(widthMeasureSpec)
        val width = if (mode == MeasureSpec.UNSPECIFIED) desired else minOf(desired, size)
        super.onMeasure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), heightMeasureSpec)
    }

    fun setRows(rows: List<Row>, maxVisibleRows: Int = Int.MAX_VALUE, initialPosition: Int = -1) {
        val (buttons, content) = rows.partition { it.footer || it.dialogButton }
        display(content, buttons, maxVisibleRows, initialPosition)
    }

    /** Let ListView request content rows as needed. There are no footer buttons in this mode. */
    internal fun setContentRows(count: Int, initialPosition: Int, rowAt: (Int) -> Row) {
        require(count >= 0)
        val content = object : AbstractList<Row>() {
            override val size = count
            override fun get(index: Int) = rowAt(index)
        }
        display(content, emptyList(), Int.MAX_VALUE, initialPosition.coerceAtLeast(0))
    }

    private fun display(content: List<Row>, buttons: List<Row>, maxVisibleRows: Int, initialPosition: Int) {
        val hadListFocus = listView.hasFocus()
        val hadFooterFocus = footerPosition
        items = content
        footerRows = buttons
        focusedPosition = when {
            initialPosition >= 0 -> initialPosition.coerceIn(0, (items.size - 1).coerceAtLeast(0))
            else -> items.indexOfFirst { it.checked }.coerceAtLeast(0)
        }
        footerPosition = -1
        actionFocused = false
        if (style.requireFocus && style.fillHeight && listView.parent === this && items.isNotEmpty() && footerRows.isEmpty()) {
            val prevFirst = listView.firstVisiblePosition
            val prevOffset = listView.getChildAt(0)?.top?.minus(listView.paddingTop) ?: 0
            val keepScroll = if (hadListFocus) {
                prevFirst <= focusedPosition
            } else {
                val childIndex = focusedPosition - prevFirst
                val child = if (childIndex in 0 until listView.childCount) listView.getChildAt(childIndex) else null
                child != null && child.top >= listView.paddingTop && child.bottom <= listView.height - listView.paddingBottom
            }
            val first = if (keepScroll) prevFirst.coerceAtMost(items.lastIndex) else focusedPosition
            val offset = if (keepScroll && first == prevFirst) prevOffset else 0
            (listView.adapter as BaseAdapter).notifyDataSetChanged()
            listView.setSelectionFromTop(first, offset)
            listView.post { syncSelection() }
            return
        }
        removeAllViews()
        val rowHeight = dp(style.rowHeightDp).coerceAtLeast(1)
        val visible = items.size.coerceAtMost(maxVisibleRows.coerceAtLeast(if (items.isEmpty()) 0 else 1))
        val contentHeight = if (visible == 0) 0 else visible * rowHeight + (visible - 1) * dp(style.gapDp)
        listView.adapter = object : BaseAdapter() {
            override fun getCount() = items.size
            override fun getItem(position: Int) = items[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convert: View?, parent: ViewGroup): View =
                style.customRow?.invoke(position, items[position], convert, parent) ?: bindRow(position, convert)
        }
        if (items.isNotEmpty()) addView(listView, if (style.fillHeight) LayoutParams(-1, 0, 1f) else LayoutParams(-1, contentHeight))
        val footers = mutableListOf<View>()
        footerRows.forEachIndexed { index, row ->
            val button = Button(context).apply {
                text = row.label
                isAllCaps = false
                includeFontPadding = false
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                minWidth = if (row.dialogButton) dp(80) else dp(120)
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_PX, style.textSize * scale)
                setTextColor(style.textColor)
                background = style.footerBackground(scale)
                if (android.os.Build.VERSION.SDK_INT >= 21) {
                    backgroundTintList = null
                    stateListAnimator = null
                    elevation = 0f
                }
                if (android.os.Build.VERSION.SDK_INT >= 26) defaultFocusHighlightEnabled = false
                PlaybackButtonStyle.enableSingleTap(this)
                style.styleFooterButton?.invoke(this)
                setOnKeyListener { _, code, event -> isNavigation(code) && dispatchNavigation(event) }
                setOnFocusChangeListener { _, hasFocus ->
                    if (hasFocus) {
                        footerPosition = index
                        actionFocused = false
                    }
                    syncSelection()
                }
                setOnClickListener {
                    onBeforeActivate?.invoke()
                    row.onClick()
                }
            }
            footers += button
            addView(button, LayoutParams(if (row.dialogButton) -2 else -1, dp(style.rowHeightDp)).apply {
                if (items.isNotEmpty() || index > 0) topMargin = dp(style.gapDp)
                if (row.dialogButton) gravity = Gravity.CENTER_HORIZONTAL
            })
        }
        footerViews = footers
        if (hadListFocus && items.isNotEmpty()) {
            listView.requestFocusFromTouch()
            listView.setSelection(focusedPosition)
        } else if (hadFooterFocus >= 0) {
            footerViews.getOrNull(hadFooterFocus)?.let {
                footerPosition = hadFooterFocus
                it.requestFocusFromTouch()
            }
        }
        post { syncSelection() }
    }

    fun contentHeight(maxVisibleRows: Int = Int.MAX_VALUE): Int {
        val rowHeight = dp(style.rowHeightDp)
        val visible = items.size.coerceAtMost(maxVisibleRows)
        val listHeight = if (visible == 0) 0 else visible * rowHeight + (visible - 1) * dp(style.gapDp)
        val footerHeight = footerRows.size * rowHeight + (footerRows.size + if (items.isNotEmpty() && footerRows.isNotEmpty()) 0 else -1).coerceAtLeast(0) * dp(style.gapDp)
        return listHeight + footerHeight + dp(style.paddingDp) * 2
    }

    internal fun restoreVisibleFocus() {
        if (!isShown || listView.childCount == 0 || items.isEmpty()) return
        if (!listView.hasFocus() && rootView.findFocus() != null) return
        val first = listView.firstVisiblePosition
        val start = first + if (listView.getChildAt(0).top < listView.paddingTop) 1 else 0
        val last = listView.childCount - 1
        val end = first + last - if (listView.getChildAt(last).bottom > listView.height - listView.paddingBottom) 1 else 0
        if (start <= end && (!listView.hasFocus() || focusedPosition !in start..end)) focusRow(focusedPosition.coerceIn(start, end))
    }

    fun focusInitial() {
        if (items.isNotEmpty()) focusRow(focusedPosition)
        else footerViews.firstOrNull()?.requestFocusFromTouch()
    }

    fun focusRow(position: Int) {
        if (items.isEmpty()) return
        footerPosition = -1
        focusedPosition = position.coerceIn(0, items.lastIndex)
        actionFocused = false
        if (!listView.hasFocus()) listView.requestFocusFromTouch()
        val childIndex = focusedPosition - listView.firstVisiblePosition
        val child = if (childIndex in 0 until listView.childCount) listView.getChildAt(childIndex) else null
        val top = listView.paddingTop
        val bottom = listView.height - listView.paddingBottom
        val offset = when {
            !style.requireFocus -> child?.top?.minus(top) ?: 0
            child != null && child.top >= top && child.bottom <= bottom -> null
            focusedPosition == 0 || childIndex < 0 || child != null && child.top < top -> 0
            else -> (bottom - top - (child?.height ?: dp(style.rowHeightDp))).coerceAtLeast(0)
        }
        if (offset != null) {
            listView.setSelectionFromTop(focusedPosition, offset)
            listView.post { syncSelection() }
        }
        syncSelection()
        onFocusChanged?.invoke(focusedPosition)
    }

    private fun focusFooter(position: Int) {
        val footer = footerViews.getOrNull(position) ?: return
        footerPosition = position
        actionFocused = false
        footer.requestFocusFromTouch()
        syncSelection()
    }

    private fun isNavigation(code: Int) =
        code in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER

    private fun dispatchNavigation(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return true
        val code = event.keyCode
        if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER)
            return handleKeyCode(code, event.repeatCount)
        return moveFocus(code)
    }

    fun handleKey(event: KeyEvent): Boolean =
        isNavigation(event.keyCode) && (event.action != KeyEvent.ACTION_DOWN || handleKeyCode(event.keyCode, event.repeatCount))

    fun handleKeyCode(code: Int, repeatCount: Int = 0): Boolean {
        if (!isNavigation(code)) return false
        when (code) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> if (repeatCount == 0) activate()
            KeyEvent.KEYCODE_DPAD_DOWN -> when {
                footerPosition >= 0 -> focusFooter(footerPosition + 1)
                focusedPosition < items.size - 1 -> focusRow(focusedPosition + 1)
                else -> focusFooter(0)
            }
            KeyEvent.KEYCODE_DPAD_UP -> when {
                footerPosition > 0 -> focusFooter(footerPosition - 1)
                footerPosition == 0 -> if (items.isNotEmpty()) focusRow(items.lastIndex)
                focusedPosition > 0 -> focusRow(focusedPosition - 1)
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (footerPosition < 0 && items.getOrNull(focusedPosition)?.onAction != null && !actionFocused) {
                    actionFocused = true
                    syncSelection()
                }
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (actionFocused) {
                    actionFocused = false
                    syncSelection()
                }
            }
        }
        return true
    }

    fun moveFocus(code:Int):Boolean {
        val row=focusedPosition
        val footer=footerPosition
        val action=actionFocused
        handleKeyCode(code)
        return row!=focusedPosition||footer!=footerPosition||action!=actionFocused
    }

    fun activate() {
        val footer = footerViews.getOrNull(footerPosition)
        if (footer != null) {
            footer.performClick()
            return
        }
        val row = items.getOrNull(focusedPosition) ?: return
        if (actionFocused && row.onAction != null) row.onAction.invoke()
        else {
            onBeforeActivate?.invoke()
            row.onClick()
        }
    }

    private fun highlights(position: Int) = footerPosition < 0 && position == focusedPosition &&
        (!style.requireFocus || listView.hasFocus())

    fun syncSelection() {
        if (style.rowBackdrop != null) listView.invalidate()
        footerViews.forEachIndexed { index, footer -> footer.isSelected = index == footerPosition }
        for (i in 0 until listView.childCount) {
            val child = listView.getChildAt(i)
            val position = listView.firstVisiblePosition + i
            val row = items.getOrNull(position) ?: continue
            val focused = highlights(position)
            child.isSelected = focused
            if (style.requireFocus) child.isActivated = focused
            val holder = child.tag as? Holder
            if (holder != null && holder.position == position) {
                styleAction(holder, focused)
            } else {
                style.syncCustomRow?.invoke(child, position, row, focused)
            }
        }
    }

    private fun styleAction(holder: Holder, focused: Boolean) {
        holder.action.isSelected = focused && actionFocused
        holder.action.setTextColor(
            when {
                focused && actionFocused -> style.actionFocusedColor
                focused -> Color.WHITE
                else -> style.actionColor
            }
        )
        holder.action.setTypeface(null, Typeface.NORMAL)
    }

    private fun bindRow(position: Int, convert: View?): View {
        val row = items[position]
        val line: LinearLayout
        val holder: Holder
        if (convert is LinearLayout && convert.tag is Holder) {
            line = convert
            holder = convert.tag as Holder
        } else {
            val icon = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val label = TextView(context).apply {
                setTextColor(style.textColor)
                setTextSize(TypedValue.COMPLEX_UNIT_PX, style.textSize * scale)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            val value = TextView(context).apply {
                setTextColor(style.valueColor)
                setTextSize(TypedValue.COMPLEX_UNIT_PX, style.textSize * scale)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            val check = ImageView(context).apply {
                setImageDrawable(style.checkDrawable())
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val action = TextView(context).apply {
                setTextColor(style.actionColor)
                setTextSize(TypedValue.COMPLEX_UNIT_PX, style.textSize * scale)
                gravity = Gravity.CENTER
                isFocusable = false
                background = null
                minWidth = dp(36)
                setPadding(dp(12), 0, dp(4), 0)
            }
            holder = Holder(label, value, check, action, icon)
            line = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isFocusable = false
                isFocusableInTouchMode = false
                tag = holder
                layoutParams = AbsListView.LayoutParams(-1, dp(style.rowHeightDp))
                addView(icon, LayoutParams(dp(style.iconSizeDp), dp(style.iconSizeDp)).apply { marginEnd = dp(12) })
                addView(label, LayoutParams(0, -2, 1f))
                addView(value, LayoutParams(-2, -2).apply { marginStart = dp(8) })
                addView(check, LayoutParams(dp(18), dp(18)).apply { marginStart = dp(8) })
                addView(action, LayoutParams(-2, -1))
            }
        }
        holder.position = position
        line.layoutParams = AbsListView.LayoutParams(-1, dp(style.rowHeightDp))
        line.setPadding(dp(if (row.indent) style.indentPaddingDp else style.rowPaddingDp), 0, dp(style.rowPaddingDp), 0)
        val focused = highlights(position)
        line.isSelected = focused
        if (style.requireFocus) line.isActivated = focused
        line.isPressed = false
        if (style.rowBackdrop == null) line.background = style.rowBackground(line, scale, row.checked)
        val iconDrawable = row.icon?.let { style.iconDrawable?.invoke(it, style.textColor) }
        holder.icon.setImageDrawable(iconDrawable)
        holder.icon.visibility = if (iconDrawable != null) View.VISIBLE else View.GONE
        holder.label.text = row.label
        holder.label.setTextColor(row.textColor ?: style.textColor)
        holder.label.setTypeface(null, if (row.checked) Typeface.BOLD else Typeface.NORMAL)
        holder.value.text = row.value
        holder.value.visibility = if (row.value != null) View.VISIBLE else View.GONE
        holder.check.visibility = if (row.checked && style.showCheck) View.VISIBLE else View.GONE
        val hasAction = row.actionLabel != null && row.onAction != null
        holder.action.text = row.actionLabel
        holder.action.visibility = if (hasAction) View.VISIBLE else View.GONE
        holder.action.contentDescription = if (hasAction) "删除：${row.label}" else null
        styleAction(holder, focused)
        holder.action.setOnClickListener(if (hasAction) View.OnClickListener { row.onAction?.invoke() } else null)
        return line
    }
}
