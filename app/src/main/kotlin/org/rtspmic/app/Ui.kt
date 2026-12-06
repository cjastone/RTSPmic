package org.rtspmic.app

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.text.InputType
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView

/** An icon button in a screen header. */
class HeaderAction(val icon: Int, val description: String, val onClick: () -> Unit)

/** One button in [Ui.buttonRow]. */
class ButtonSpec(val text: String, val onClick: () -> Unit)

enum class Tone { PRIMARY, TONAL, TEXT, DANGER }

/**
 * Small view-building toolkit so the UI stays a few readable files instead of dozens of XML layouts, and so it needs no
 * AndroidX or Material library (the APK stays tiny and API 24 behaves the same as API 37).
 *
 * Controls are the platform's own (Button, Switch, SeekBar, EditText, Spinner, AlertDialog) drawn by the device theme
 * (`android:Theme.DeviceDefault`), and accent / text / ripple colours come from that theme. Only the page layout is ours:
 * rounded cards on a flat background, small uppercase section headings, status colours. Surfaces come from
 * `res/values[-night]/colors.xml`, so the app follows the system dark mode automatically.
 */
class Ui(private val ctx: Context) {
    val density = ctx.resources.displayMetrics.density
    fun dp(v: Int) = (v * density).toInt()

    /**
     * Resolves a colour. [TEXT_PRIMARY], [TEXT_SECONDARY], [ACCENT] and [HIGHLIGHT] are not fixed colours: they are read from
     * the active system theme (`textColorPrimary`, `textColorSecondary`, `colorAccent`, `colorControlHighlight`), so text,
     * accents and ripples use whatever the device's own theme defines (including Material You on Android 12+).
     * Anything else is a palette resource from `res/values[-night]/colors.xml`.
     */
    fun color(id: Int): Int = when (id) {
        TEXT_PRIMARY -> themeColor(android.R.attr.textColorPrimary)
        TEXT_SECONDARY -> themeColor(android.R.attr.textColorSecondary)
        ACCENT -> themeColor(android.R.attr.colorAccent)
        HIGHLIGHT -> themeColor(android.R.attr.colorControlHighlight)
        else -> ctx.getColor(id)
    }

    private fun themeColor(attr: Int): Int {
        val a = ctx.obtainStyledAttributes(intArrayOf(attr))
        try { return a.getColor(0, Color.GRAY) } finally { a.recycle() }
    }

    private val matchParent = ViewGroup.LayoutParams.MATCH_PARENT
    private val wrap = ViewGroup.LayoutParams.WRAP_CONTENT
    private val medium: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)

    // ---------------------------------------------------------------- drawing helpers

    private fun shape(fill: Int, radiusDp: Int, stroke: Int? = null, strokeDp: Int = 1) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radiusDp).toFloat()
        if (stroke != null) setStroke(dp(strokeDp).coerceAtLeast(1), stroke)
    }

    private fun pressable(fill: Int, radiusDp: Int, stroke: Int? = null): Drawable =
        RippleDrawable(ColorStateList.valueOf(color(HIGHLIGHT)), shape(fill, radiusDp, stroke), shape(Color.BLACK, radiusDp))

    private fun text(t: String, sp: Float, colorId: Int, bold: Boolean = false) = TextView(ctx).apply {
        text = t
        textSize = sp
        setTextColor(color(colorId))
        if (bold) setTypeface(medium, Typeface.BOLD)
    }

    private fun heading(v: View) {
        if (Build.VERSION.SDK_INT >= 28) v.isAccessibilityHeading = true
    }

    /** Adds [v] with a top margin (none if it is the first child). Returns [v]. */
    fun <V : View> LinearLayout.place(v: V, top: Int = 12, w: Int = matchParent, h: Int = wrap): V {
        addView(v, LinearLayout.LayoutParams(w, h).apply { topMargin = if (childCount == 0) 0 else dp(top) })
        return v
    }

    // ---------------------------------------------------------------- screen frame

    /**
     * A full screen: header (back button, title, icon actions), scrolling content, optional fixed footer.
     * On wide screens the content column is capped at 640dp and centred.
     */
    fun screen(
        title: String,
        onBack: (() -> Unit)? = null,
        actions: List<HeaderAction> = emptyList(),
        footer: (LinearLayout.() -> Unit)? = null,
        build: LinearLayout.() -> Unit
    ): View {
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(R.color.ui_bg))
            fitsSystemWindows = true
        }

        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(if (onBack != null) 4 else 16), dp(8), dp(12), dp(4))
        }
        if (onBack != null) header.addView(iconButton(R.drawable.ic_back, "Back", filled = false, onClick = onBack), LinearLayout.LayoutParams(dp(48), dp(48)))
        val titleView = text(title, if (onBack == null) 26f else 20f, TEXT_PRIMARY, bold = true).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            if (onBack != null) setPadding(dp(4), 0, 0, 0)
        }
        heading(titleView)
        header.addView(titleView, LinearLayout.LayoutParams(0, wrap, 1f))
        for (a in actions) {
            header.addView(iconButton(a.icon, a.description, filled = true, onClick = a.onClick),
                LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(8) })
        }
        root.addView(header, LinearLayout.LayoutParams(matchParent, wrap))

        val column = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(28))   // 8dp + the header's 4dp bottom padding = a 12dp gap under the title row
            build()
            // The column itself takes the initial focus. Otherwise the first field/dropdown gets it on open and the
            // ScrollView may scroll to reveal it, which makes a long form open slightly off the top.
            descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
            isFocusableInTouchMode = true
        }
        val maxWidth = dp(640)
        val scroll = ScrollView(ctx).apply {
            isFillViewport = true
            val w = if (ctx.resources.displayMetrics.widthPixels > maxWidth) maxWidth else matchParent
            addView(column, FrameLayout.LayoutParams(w, wrap).apply { gravity = Gravity.CENTER_HORIZONTAL })
        }
        root.addView(scroll, LinearLayout.LayoutParams(matchParent, 0, 1f))

        if (footer != null) {
            root.addView(View(ctx).apply { setBackgroundColor(color(R.color.ui_line)) }, LinearLayout.LayoutParams(matchParent, dp(1)))
            val bar = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(color(R.color.ui_bg))
                setPadding(dp(16), dp(10), dp(16), dp(10))
                footer()
            }
            root.addView(bar, LinearLayout.LayoutParams(matchParent, wrap))
        }
        return root
    }

    /** Makes [v] react to taps with a ripple when [onClick] is given, and plain again when it is null. Safe to call on every refresh. */
    fun tappable(v: View, radiusDp: Int = 0, onClick: (() -> Unit)?) {
        if (onClick == null) {
            if (v.foreground != null) { v.foreground = null; v.setOnClickListener(null); v.isClickable = false }
            return
        }
        if (v.foreground == null) v.foreground = RippleDrawable(ColorStateList.valueOf(color(HIGHLIGHT)), null, shape(Color.BLACK, radiusDp))
        v.setOnClickListener { onClick() }
    }

    /** [compactDp] shrinks the icon with the button (used for the small copy buttons); otherwise the icon keeps its natural size. */
    fun iconButton(icon: Int, description: String, filled: Boolean = true, tonal: Boolean = false, compactDp: Int? = null, onClick: () -> Unit): ImageButton =
        ImageButton(ctx).apply {
            setImageResource(icon)
            imageTintList = ColorStateList.valueOf(color(if (filled || tonal) TEXT_PRIMARY else TEXT_SECONDARY))
            contentDescription = description
            if (compactDp != null) {
                val inset = dp(compactDp / 4)
                setPadding(inset, inset, inset, inset)
                scaleType = ImageView.ScaleType.FIT_CENTER
            } else scaleType = ImageView.ScaleType.CENTER
            background = pressable(
                when { tonal -> color(R.color.ui_tonal); filled -> color(R.color.ui_card); else -> Color.TRANSPARENT }, 100
            )
            setOnClickListener { onClick() }
        }

    // ---------------------------------------------------------------- structure

    /** Small red uppercase heading that introduces a group of cards. */
    fun LinearLayout.section(t: String): TextView = text(t, 12f, ACCENT, bold = true).apply {
        isAllCaps = true
        letterSpacing = 0.1f
        // The big gap separates a heading from the card above it; as the first item on a screen there is nothing above.
        setPadding(dp(4), dp(if (this@section.childCount == 0) 4 else 24), dp(4), dp(8))
        tag = SECTION
        heading(this)
        place(this, 0)
    }

    fun LinearLayout.card(vPad: Int = 16, well: Boolean = false, build: LinearLayout.() -> Unit): LinearLayout {
        val c = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(vPad), dp(16), dp(vPad))
            background = if (well) shape(color(R.color.ui_well), 16, color(R.color.ui_line)) else shape(color(R.color.ui_card), 20)
            tag = CARD
            build()
        }
        val prev = if (childCount > 0) getChildAt(childCount - 1) else null
        place(c, if (prev == null || prev.tag == SECTION) 0 else 12)
        return c
    }

    /** An inner container whose rows can be shown or hidden together; [top] is the gap above it (lost while it is hidden). */
    fun LinearLayout.group(top: Int = 16, build: LinearLayout.() -> Unit): LinearLayout =
        LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; build() }.also { place(it, top) }

    fun LinearLayout.cardTitle(t: String): TextView = text(t, 16f, TEXT_PRIMARY, bold = true).also { heading(it); place(it, 20) }

    fun LinearLayout.divider(top: Int = 14) = place(View(ctx).apply { setBackgroundColor(color(R.color.ui_line)) }, top, h = dp(1))

    // ---------------------------------------------------------------- text

    /** Setting / field title. */
    fun LinearLayout.label(t: String): TextView = text(t, 15f, TEXT_PRIMARY).apply { typeface = medium }.also { place(it, 16) }

    /** Small muted explanation under a title or control. */
    fun LinearLayout.help(t: String): TextView = text(t, 12.5f, TEXT_SECONDARY).apply { setLineSpacing(dp(2).toFloat(), 1f) }.also { place(it, 4) }

    fun LinearLayout.body(t: String = ""): TextView = text(t, 14.5f, TEXT_PRIMARY).apply { setLineSpacing(dp(2).toFloat(), 1f) }.also { place(it, 6) }

    /** A small uppercase caption followed by a paragraph. */
    fun LinearLayout.fact(caption: String, t: String) {
        place(text(caption, 11f, TEXT_SECONDARY, bold = true).apply { isAllCaps = true; letterSpacing = 0.08f }, 14)
        place(text(t, 14.5f, TEXT_PRIMARY).apply { setLineSpacing(dp(2).toFloat(), 1f) }, 2)
    }

    /** Label on the left, value on the right; consecutive rows get a hairline between them. Returns the value view. */
    fun LinearLayout.kv(caption: String, value: String = ""): TextView {
        if (childCount > 0 && getChildAt(childCount - 1).tag == KV) place(View(ctx).apply { setBackgroundColor(color(R.color.ui_line)) }, 0, h = dp(1))
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, dp(10))
            tag = KV
        }
        row.addView(text(caption, 14f, TEXT_SECONDARY), LinearLayout.LayoutParams(wrap, wrap).apply { marginEnd = dp(16) })
        val v = text(value, 14.5f, TEXT_PRIMARY, bold = true).apply { gravity = Gravity.END; fontFeatureSettings = "tnum" }
        row.addView(v, LinearLayout.LayoutParams(0, wrap, 1f))
        place(row, 0)
        return v
    }

    /** A warning line under the [kv] row above it, right-aligned like the values; hidden until [RowWarning.show] is given text. */
    inner class RowWarning(val view: TextView) {
        fun show(t: String) {
            if (t.isEmpty()) { view.visibility = View.GONE; return }
            view.text = SpannableStringBuilder().append("Warning:", StyleSpan(Typeface.BOLD), Spannable.SPAN_EXCLUSIVE_EXCLUSIVE).append(" $t")
            view.visibility = View.VISIBLE
        }
    }

    fun LinearLayout.rowWarning(): RowWarning {
        val v = text("", 13f, R.color.state_recovering).apply {
            gravity = Gravity.END
            setPadding(0, 0, 0, dp(10))
            setLineSpacing(dp(2).toFloat(), 1f)
            tag = KV   // so the next kv row still draws its hairline above itself
            visibility = View.GONE
        }
        place(v, 0)
        return RowWarning(v)
    }

    /** Monospace block (log, recent errors). */
    fun LinearLayout.logText(sp: Float = 11.5f): TextView =
        text("", sp, TEXT_PRIMARY).apply { typeface = Typeface.MONOSPACE; setTextIsSelectable(true); setLineSpacing(dp(2).toFloat(), 1f) }.also { place(it, 0) }

    /** Title on the left, value on the right, a copy button at the end: used for the stream addresses. Returns the value view. */
    fun LinearLayout.addressRow(caption: String, onCopy: () -> Unit): TextView {
        val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        col.addView(text(caption, 11f, TEXT_SECONDARY, bold = true).apply { isAllCaps = true; letterSpacing = 0.08f })
        val value = text("", 14.5f, TEXT_PRIMARY).apply { setTextIsSelectable(true); typeface = Typeface.MONOSPACE; setPadding(0, dp(2), 0, 0) }
        col.addView(value)
        row.addView(col, LinearLayout.LayoutParams(0, wrap, 1f).apply { marginEnd = dp(8) })
        row.addView(iconButton(R.drawable.ic_copy, "Copy $caption address", filled = false, tonal = true, compactDp = 32, onClick = onCopy), LinearLayout.LayoutParams(dp(32), dp(32)))
        place(row, 10)
        return value
    }

    // ---------------------------------------------------------------- buttons

    /**
     * A real [Button]. The device's own button background is not used for PRIMARY and TONAL because OEM themes draw it in
     * their own (often near-black) colour: both are filled from the one theme accent so they match the switches, sliders
     * and headings. PRIMARY = solid accent, TONAL = translucent accent with accent text, TEXT / DANGER = borderless.
     */
    private fun newButton(label: String, tone: Tone): Button {
        val accent = color(ACCENT)
        return Button(ctx, null, 0, if (tone == Tone.TEXT || tone == Tone.DANGER) android.R.style.Widget_DeviceDefault_Button_Borderless else android.R.style.Widget_DeviceDefault_Button).apply {
            text = label
            isAllCaps = false
            textSize = 15f
            typeface = medium
            maxLines = 1 // a label must never wrap: a wrapped label was clipped inside its fixed-height button
            ellipsize = android.text.TextUtils.TruncateAt.END
            when (tone) {
                Tone.PRIMARY, Tone.TONAL -> {
                    val fill = if (tone == Tone.PRIMARY) accent else (accent and 0x00FFFFFF) or (0x2E shl 24)
                    background = pressable(fill, 100)
                    setTextColor(if (tone == Tone.PRIMARY) readableOn(accent) else accent)
                    stateListAnimator = null // no raised shadow
                    minimumHeight = dp(48)
                    setPadding(dp(16), dp(10), dp(16), dp(10))
                }
                Tone.TEXT -> setTextColor(accent)
                Tone.DANGER -> setTextColor(color(R.color.state_error))
            }
        }
    }

    /** Black or white, whichever is easier to read on [bg]. */
    private fun readableOn(bg: Int): Int {
        val lum = (0.299 * Color.red(bg) + 0.587 * Color.green(bg) + 0.114 * Color.blue(bg)) / 255
        return if (lum > 0.6) 0xFF111111.toInt() else Color.WHITE
    }

    fun LinearLayout.button(t: String, tone: Tone = Tone.TONAL, onClick: () -> Unit): Button =
        newButton(t, tone).also { b -> b.setOnClickListener { onClick() }; place(b, 14) }

    /** Equal-width buttons side by side. */
    fun LinearLayout.buttonRow(vararg buttons: ButtonSpec, tone: Tone = Tone.TONAL) {
        val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        buttons.forEachIndexed { i, s ->
            val b = newButton(s.text, tone).apply { setOnClickListener { s.onClick() } }
            row.addView(b, LinearLayout.LayoutParams(0, wrap, s.text.length + 6f).apply { if (i > 0) marginStart = dp(10) })
        }
        place(row, 14)
    }

    // ---------------------------------------------------------------- status

    inner class StatusChip(private val dot: View, private val label: TextView) {
        fun set(text: String, color: Int) {
            label.text = text
            label.setTextColor(color)
            dot.background = shape(color, 100)
        }
    }

    fun LinearLayout.statusChip(top: Int = 0): StatusChip {
        val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val dot = View(ctx)
        val label = text("", 13f, TEXT_PRIMARY, bold = true).apply { isAllCaps = true; letterSpacing = 0.1f }
        row.addView(dot, LinearLayout.LayoutParams(dp(10), dp(10)).apply { marginEnd = dp(8) })
        row.addView(label, LinearLayout.LayoutParams(wrap, wrap))
        place(row, top)
        return StatusChip(dot, label)
    }

    /** A tinted warning strip, hidden until [text] is given. */
    inner class Notice(val box: LinearLayout, val message: TextView) {
        fun show(t: String) {
            message.text = t
            box.visibility = if (t.isEmpty()) View.GONE else View.VISIBLE
        }

        /** Same as [show] with a bold "Warning:" in front. */
        fun showWarning(t: String) {
            if (t.isEmpty()) { show(""); return }
            message.text = SpannableStringBuilder().append("Warning:", StyleSpan(Typeface.BOLD), Spannable.SPAN_EXCLUSIVE_EXCLUSIVE).append(" $t")
            box.visibility = View.VISIBLE
        }
    }

    fun LinearLayout.notice(): Notice {
        val tone = color(R.color.state_recovering)
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = shape((tone and 0x00FFFFFF) or (0x26 shl 24), 12)
            visibility = View.GONE
        }
        box.addView(ImageView(ctx).apply { setImageResource(R.drawable.ic_warning); imageTintList = ColorStateList.valueOf(tone) },
            LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(10); topMargin = dp(1) })
        val msg = text("", 13.5f, TEXT_PRIMARY).apply { setLineSpacing(dp(2).toFloat(), 1f) }
        box.addView(msg, LinearLayout.LayoutParams(0, wrap, 1f))
        place(box, 14)
        return Notice(box, msg)
    }

    // ---------------------------------------------------------------- inputs

    /** Stock [Switch] with its title on the left; the optional explanation goes underneath. */
    fun LinearLayout.switchRow(title: String, checked: Boolean, note: String? = null, onChange: ((Boolean) -> Unit)? = null): Switch {
        val sw = Switch(ctx).apply {
            text = title
            textSize = 15f
            isChecked = checked
            minimumHeight = dp(48)
            onChange?.let { cb -> setOnCheckedChangeListener { _, v -> cb(v) } }
        }
        place(sw, 10)
        if (note != null) help(note)
        return sw
    }

    /** Stock [EditText] (the theme draws the field and its focus highlight). */
    fun LinearLayout.field(value: String, numeric: Boolean = false, signed: Boolean = false, password: Boolean = false, hint: String? = null): EditText =
        EditText(ctx).apply {
            setText(value)
            this.hint = hint
            setSingleLine()
            inputType = when {
                password -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                numeric -> InputType.TYPE_CLASS_NUMBER or (if (signed) InputType.TYPE_NUMBER_FLAG_SIGNED else 0)
                else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            }
            place(this, 6)
        }

    /**
     * Stock [Spinner] drawn as an outlined box with a chevron, so it reads as a dropdown. (The platform's own spinner
     * background is just an underline and a tiny arrow, which is easy to miss.) Use through [ValueSpinner].
     *
     * Samsung's Spinner (seen on a Galaxy S7, Android 8) swaps in its own button background from inside onMeasure, which wipes
     * the outline, so once ours is set the background is locked against anyone else's.
     */
    fun newSelect(): Spinner = object : Spinner(ctx) {
        private var locked = false

        @Suppress("DEPRECATION")
        override fun setBackgroundDrawable(background: Drawable?) {
            if (!locked) super.setBackgroundDrawable(background)
        }

        fun lockBackground(d: Drawable) {
            locked = false
            super.setBackgroundDrawable(d)
            locked = true
        }
    }.apply {
        val secondary = color(TEXT_SECONDARY)
        val outline = shape(color(R.color.ui_well), 12, (secondary and 0x00FFFFFF) or (0xA0 shl 24), 1)
        val chevron = ctx.getDrawable(R.drawable.ic_chevron_down)!!.mutate().apply { setTint(secondary) }
        val box = LayerDrawable(arrayOf(outline, chevron)).apply {
            setLayerSize(1, dp(22), dp(22))
            setLayerGravity(1, Gravity.END or Gravity.CENTER_VERTICAL)
            setLayerInsetEnd(1, dp(12))
        }
        lockBackground(RippleDrawable(ColorStateList.valueOf(color(HIGHLIGHT)), box, shape(Color.BLACK, 12)))
        setPadding(dp(14), dp(8), dp(44), dp(8))
        minimumHeight = dp(48)
    }

    inner class SliderRow(private val seek: SeekBar, private val valueView: TextView, private val min: Int, private val fmt: (Int) -> String) {
        var value: Int
            get() = seek.progress + min
            set(v) { seek.progress = (v - min).coerceIn(0, seek.max); valueView.text = fmt(value) }

        init {
            seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) { valueView.text = fmt(value) }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
            valueView.text = fmt(value)
        }
    }

    /** Title on the left, current value on the right, slider underneath. */
    fun LinearLayout.slider(title: String, lo: Int, hi: Int, initial: Int, fmt: (Int) -> String): SliderRow {
        val head = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(text(title, 15f, TEXT_PRIMARY).apply { typeface = medium }, LinearLayout.LayoutParams(0, wrap, 1f))
        val valueView = text("", 14f, ACCENT, bold = true).apply { fontFeatureSettings = "tnum" }
        head.addView(valueView, LinearLayout.LayoutParams(wrap, wrap))
        place(head, 16)
        val seek = SeekBar(ctx).apply {
            max = hi - lo
            progress = (initial - lo).coerceIn(0, hi - lo)
            // Tinted explicitly: several device themes colour the slider with their own blue whatever the theme attributes say.
            val accent = color(ACCENT)
            progressTintList = ColorStateList.valueOf(accent)
            thumbTintList = ColorStateList.valueOf(accent)
            progressBackgroundTintList = ColorStateList.valueOf((accent and 0x00FFFFFF) or (0x4D shl 24))
            contentDescription = title
        }
        place(seek, 4)
        return SliderRow(seek, valueView, lo, fmt)
    }

    private companion object {
        // Sentinels for colours that come from the system theme rather than from our palette; see [color].
        const val TEXT_PRIMARY = -1
        const val TEXT_SECONDARY = -2
        const val ACCENT = -3
        const val HIGHLIGHT = -4
        const val SECTION = "section"
        const val CARD = "card"
        const val KV = "kv"
    }
}

/** A stock [Spinner] that maps displayed labels to typed values. */
class ValueSpinner<T>(private val ctx: Context) {
    val view: Spinner = Ui(ctx).newSelect()
    private var values: List<T> = emptyList()

    /** Called only when the user picks a different entry, never while [set] repopulates the list. */
    var onSelected: (() -> Unit)? = null

    init {
        view.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) { onSelected?.invoke() }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
    }

    fun set(items: List<Pair<String, T>>, selected: T?) {
        values = items.map { it.second }
        val adapter = object : ArrayAdapter<String>(ctx, android.R.layout.simple_spinner_item, items.map { it.first }) {
            // Some device themes make the stock spinner rows very large; pin them to the same 15sp as the rest of the form.
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                (super.getView(position, convertView, parent) as TextView).apply { textSize = 15f }

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View =
                (super.getDropDownView(position, convertView, parent) as TextView).apply { textSize = 15f }
        }
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        val listener = onSelected
        onSelected = null // do not fire while repopulating
        view.adapter = adapter
        view.setSelection(values.indexOf(selected).takeIf { it >= 0 } ?: 0, false)
        onSelected = listener
    }

    val selected: T? get() = values.getOrNull(view.selectedItemPosition)
}

fun Activity.toast(msg: String) = android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_LONG).show()
