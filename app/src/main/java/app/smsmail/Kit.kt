package app.smsmail

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.TextWatcher
import android.text.style.AbsoluteSizeSpan
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * Material 3 components built in code. One Kit per screen: [install] picks the theme before
 * super.onCreate, then the screen builds its views from here. Everything is drawn by the app
 * (shapes, icons, switches, text fields), so Android 4.1 looks like Android 16, only flatter
 * (no ripples or shadows before Android 5).
 */
class Kit private constructor(val a: Activity, val p: Palette) {

    companion object {
        const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
        private const val BIG = 24f
        private const val SMALL = 6f

        /** Call before super.onCreate. [dark] forces a mode (the call screen is always dark). */
        fun install(a: Activity, dark: Boolean? = null): Kit {
            val d = dark ?: Palette.isDark(a)
            a.setTheme(if (d) R.style.AppTheme_Dark else R.style.AppTheme)
            return Kit(a, Palette.of(a, d))
        }

        val regular: Typeface by lazy { Typeface.create("sans-serif", Typeface.NORMAL) }
        val medium: Typeface by lazy {
            if (Build.VERSION.SDK_INT >= 21) Typeface.create("sans-serif-medium", Typeface.NORMAL)
            else Typeface.create("sans-serif", Typeface.BOLD)
        }
    }

    /** Material 3 type scale: size, line height, tracking (sp) and weight. */
    enum class T(val size: Float, val line: Float, val track: Float, val medium: Boolean) {
        DISPLAY_M(45f, 52f, 0f, false), DISPLAY_S(36f, 44f, 0f, false),
        HEADLINE_L(32f, 40f, 0f, false), HEADLINE_M(28f, 36f, 0f, false), HEADLINE_S(24f, 32f, 0f, false),
        TITLE_L(22f, 28f, 0f, false), TITLE_M(16f, 24f, 0.15f, true), TITLE_S(14f, 20f, 0.1f, true),
        BODY_L(16f, 24f, 0.5f, false), BODY_M(14f, 20f, 0.25f, false), BODY_S(12f, 16f, 0.4f, false),
        LABEL_L(14f, 20f, 0.1f, true), LABEL_M(12f, 16f, 0.5f, true), LABEL_S(11f, 16f, 0.5f, true),
    }

    enum class Mood { GOOD, WARN, BAD, NEUTRAL, ACCENT }
    enum class B { FILLED, TONAL, OUTLINED, TEXT, DANGER }
    enum class I { STANDARD, TONAL, FILLED }

    private val metrics = a.resources.displayMetrics
    private val screenDp = minOf(metrics.widthPixels, metrics.heightPixels) / metrics.density

    /**
     * Material 3 sizes assume a phone at least 360 dp wide. Smaller phones (320 dp, like the
     * Galaxy S II) get the whole layout scaled down to fit; text shrinks less, so it stays readable.
     */
    val scale = if (screenDp < 360f) maxOf(0.84f, screenDp / 360f) else 1f
    private val textScale = (1f + scale) / 2f

    /** Screens too short for a large collapsing title (under 600 dp tall). */
    val short = maxOf(metrics.widthPixels, metrics.heightPixels) / metrics.density < 600f

    private val density = metrics.density * scale
    fun dp(v: Int) = Math.round(v * density)
    fun dpf(v: Float) = v * density
    /** Text size in pixels: [v] sp, following the user's font size, shrunk on small phones. */
    fun sp(v: Float) = v * metrics.scaledDensity * (if (v >= 22f) scale else textScale)

    /** Raised top bar and grouped items on dark screens. */
    val lifted: Int get() = if (p.dark) p.surfaceContainer else p.surfaceContainerHigh
    /** Boxes inside an item (code, QR frame). */
    val inset: Int get() = if (p.dark) p.surfaceContainerHighest else p.surfaceContainer

    // ---------------------------------------------------------------- window

    var root: FrameLayout? = null
        private set
    private var snackOffset = 16

    /** Puts [body] on screen, with an optional floating action button, and colours the system bars. */
    fun setContent(body: View, fab: View? = null) {
        val r = FrameLayout(a)
        r.setBackgroundColor(p.background)
        r.addView(body, FrameLayout.LayoutParams(MATCH, MATCH))
        if (fab != null) {
            r.addView(fab, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.BOTTOM or Gravity.RIGHT).apply {
                setMargins(dp(16), dp(16), dp(16), dp(16))
            })
            snackOffset = 88
        }
        root = r
        a.setContentView(r)
        bars(p.background)
    }

    @Suppress("DEPRECATION")
    fun bars(color: Int) {
        a.window.setBackgroundDrawable(ColorDrawable(color))
        if (Build.VERSION.SDK_INT < 21) return
        val w = a.window
        w.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        val light = !p.dark
        var flags = w.decorView.systemUiVisibility
        if (Build.VERSION.SDK_INT >= 23) {
            w.statusBarColor = color
            flags = if (light) flags or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
            else flags and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv()
        } else {
            // Android 5: status bar icons are always white.
            w.statusBarColor = if (light) p.onSurfaceVariant else color
        }
        if (Build.VERSION.SDK_INT >= 27) {
            w.navigationBarColor = color
            flags = if (light) flags or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            else flags and View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv()
        } else if (!light) {
            w.navigationBarColor = color
        }
        w.decorView.systemUiVisibility = flags
    }

    // ---------------------------------------------------------------- text & layout

    fun text(s: CharSequence = "", t: T = T.BODY_M, color: Int = p.onSurface) =
        TextView(a).apply { text = s; style(this, t, color) }

    fun style(v: TextView, t: T, color: Int? = null) {
        v.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(t.size))
        v.typeface = if (t.medium) medium else regular
        if (Build.VERSION.SDK_INT >= 21) v.letterSpacing = t.track / t.size
        if (color != null) v.setTextColor(color)
        val fm = v.paint.fontMetricsInt
        v.setLineSpacing(maxOf(0f, sp(t.line) - (fm.descent - fm.ascent)), 1f)
    }

    /** Layout params for a LinearLayout child. Width/height in pixels (or MATCH / WRAP), margins in dp. */
    fun lp(w: Int = MATCH, h: Int = WRAP, weight: Float = 0f, t: Int = 0, b: Int = 0, l: Int = 0, r: Int = 0, g: Int = -1) =
        LinearLayout.LayoutParams(w, h, weight).apply {
            setMargins(dp(l), dp(t), dp(r), dp(b))
            if (g != -1) gravity = g
        }

    fun col(padH: Int = 0, padV: Int = 0) = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(padH), dp(padV), dp(padH), dp(padV))
    }

    fun line(gravity: Int = Gravity.CENTER_VERTICAL) = LinearLayout(a).apply {
        orientation = LinearLayout.HORIZONTAL
        this.gravity = gravity
    }

    fun space(h: Int) = View(a).apply { layoutParams = LinearLayout.LayoutParams(1, dp(h)) }

    // ---------------------------------------------------------------- shapes

    fun round(color: Int, radius: Float, stroke: Int = 0, strokeWidth: Float = 0f) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dpf(radius)
        if (strokeWidth > 0f) setStroke(Math.max(1, Math.round(dpf(strokeWidth))), stroke)
    }

    fun oval(color: Int) = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }

    /** A background whose corners and fill can change later (grouped items, selected choices). */
    class Bg(
        val drawable: Drawable,
        private val all: List<GradientDrawable>,
        private val fills: List<GradientDrawable>,
        private val pressed: List<GradientDrawable>,
        private val content: Int,
        private val density: Float,
    ) {
        var fill = 0
            private set

        fun corners(top: Float, bottom: Float) {
            val t = top * density; val b = bottom * density
            val r = floatArrayOf(t, t, t, t, b, b, b, b)
            all.forEach { it.cornerRadii = r }
        }

        fun radii(r: FloatArray) = all.forEach { it.cornerRadii = r }

        fun setFill(color: Int) {
            fill = color
            fills.forEach { it.setColor(color) }
            pressed.forEach { it.setColor(Tone.over(color, content, 0.12f)) }
        }

        fun animateFill(to: Int) {
            val from = fill
            if (from == to) return
            ValueAnimator.ofObject(ArgbEvaluator(), from, to).apply {
                duration = Motion.MEDIUM
                interpolator = Motion.standard
                addUpdateListener { setFill(it.animatedValue as Int) }
                start()
            }
        }
    }

    /**
     * Pressable background: ripple on Android 5+, a pressed colour before that.
     * [content] is the colour of what sits on top; the state layer is made from it.
     */
    fun pressable(
        color: Int, content: Int, radius: Float = 0f, oval: Boolean = false,
        stroke: Int = 0, strokeWidth: Float = 0f, disabled: Int? = null, insetV: Int = 0, insetH: Int = 0,
    ): Bg {
        val all = ArrayList<GradientDrawable>()
        val fills = ArrayList<GradientDrawable>()
        val pressed = ArrayList<GradientDrawable>()
        fun shape(c: Int, withStroke: Boolean = true) = GradientDrawable().apply {
            if (oval) shape = GradientDrawable.OVAL else cornerRadius = dpf(radius)
            setColor(c)
            if (withStroke && strokeWidth > 0f) setStroke(Math.max(1, Math.round(dpf(strokeWidth))), stroke)
            all += this
        }
        val pressedColor = if (Color.alpha(color) == 0) Tone.alpha(content, 0.12f) else Tone.over(color, content, 0.12f)
        val d: Drawable = if (Build.VERSION.SDK_INT >= 21) {
            val normal = shape(color).also { fills += it }
            val base: Drawable = if (disabled != null) StateListDrawable().apply {
                addState(intArrayOf(-android.R.attr.state_enabled), shape(disabled, false))
                addState(intArrayOf(), normal)
            } else normal
            RippleDrawable(ColorStateList.valueOf(Tone.alpha(content, 0.16f)), base, shape(Color.WHITE, false))
        } else StateListDrawable().apply {
            if (disabled != null) addState(intArrayOf(-android.R.attr.state_enabled), shape(disabled, false))
            val pr = shape(pressedColor)
            if (Color.alpha(color) != 0) pressed += pr
            addState(intArrayOf(android.R.attr.state_pressed), pr)
            addState(intArrayOf(android.R.attr.state_focused), pr)
            addState(intArrayOf(), shape(color).also { fills += it })
        }
        val out = if (insetV > 0 || insetH > 0) InsetDrawable(d, dp(insetH), dp(insetV), dp(insetH), dp(insetV)) else d
        return Bg(out, all, fills, pressed, content, density).also { if (Color.alpha(color) != 0) it.setFill(color) }
    }

    fun mood(m: Mood): Pair<Int, Int> = when (m) {
        Mood.GOOD -> p.successContainer to p.onSuccessContainer
        Mood.WARN -> p.warningContainer to p.onWarningContainer
        Mood.BAD -> p.errorContainer to p.onErrorContainer
        Mood.ACCENT -> p.primaryContainer to p.onPrimaryContainer
        Mood.NEUTRAL -> p.surfaceContainerHighest to p.onSurfaceVariant
    }

    // ---------------------------------------------------------------- motion

    /**
     * Children fade and rise into place one after another, the first time a screen shows.
     * Without withLayer(): a child taller than the graphics chip's largest texture (2048 px
     * on some old phones) would crash the app. Android uses a layer by itself where one fits.
     */
    fun enter(container: ViewGroup, step: Long = 40L) {
        var i = 0
        for (c in 0 until container.childCount) {
            val v = container.getChildAt(c)
            if (v.visibility != View.VISIBLE) continue
            v.alpha = 0f
            v.translationY = dpf(24f)
            v.animate().alpha(1f).translationY(0f)
                .setStartDelay(Math.min(i, 8) * step)
                .setDuration(Motion.LONG + 100)
                .setInterpolator(Motion.enter)
                .start()
            i++
        }
    }

    /** Pressed buttons sink a little, like a physical key. */
    @SuppressLint("ClickableViewAccessibility")
    fun squish(v: View, amount: Float = 0.94f) {
        v.setOnTouchListener { view, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> view.animate().scaleX(amount).scaleY(amount)
                    .setStartDelay(0).setDuration(Motion.SHORT - 50).setInterpolator(Motion.standard).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> view.animate().scaleX(1f).scaleY(1f)
                    .setStartDelay(0).setDuration(Motion.MEDIUM).setInterpolator(Motion.enter).start()
            }
            false
        }
    }

    // ---------------------------------------------------------------- icons & buttons

    fun icon(path: String, color: Int, size: Int = 24) = ImageView(a).apply {
        setImageDrawable(IconDrawable(path, dp(size), color))
        layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
    }

    fun iconButton(path: String, desc: String, kind: I = I.STANDARD, color: Int? = null, onClick: () -> Unit) =
        ImageButton(a).apply {
            val (bg, fg) = when (kind) {
                I.STANDARD -> Color.TRANSPARENT to (color ?: p.onSurfaceVariant)
                I.TONAL -> p.secondaryContainer to (color ?: p.onSecondaryContainer)
                I.FILLED -> p.primary to (color ?: p.onPrimary)
            }
            setImageDrawable(IconDrawable(path, dp(24), fg))
            @Suppress("DEPRECATION")
            setBackgroundDrawable(pressable(bg, fg, oval = true, insetV = 4, insetH = 4).drawable)
            setPadding(0, 0, 0, 0)
            scaleType = ImageView.ScaleType.CENTER
            contentDescription = desc
            if (Build.VERSION.SDK_INT >= 26) tooltipText = desc
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
            setOnClickListener { onClick() }
        }

    /** Common button: 40dp pill (48dp touch target), label large, optional leading icon. */
    fun button(label: String, kind: B = B.FILLED, icon: String? = null, onClick: () -> Unit): Button {
        val (bg, fg) = when (kind) {
            B.FILLED -> p.primary to p.onPrimary
            B.TONAL -> p.secondaryContainer to p.onSecondaryContainer
            B.OUTLINED -> Color.TRANSPARENT to p.primary
            B.TEXT -> Color.TRANSPARENT to p.primary
            B.DANGER -> p.error to p.onError
        }
        val pad = if (kind == B.TEXT) 12 else 24
        val padStart = if (icon != null) pad - 8 else pad
        return MdButton(a, dp(padStart), dp(pad)).apply {
            text = label
            isAllCaps = false
            gravity = Gravity.CENTER
            style(this, T.LABEL_L)
            maxLines = 2
            val disabledFg = Tone.alpha(p.onSurface, 0.38f)
            val colors = ColorStateList(
                arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
                intArrayOf(disabledFg, fg),
            )
            setTextColor(colors)
            minHeight = 0; minWidth = 0
            minimumHeight = dp(48); minimumWidth = dp(48)
            setPadding(dp(padStart), dp(10), dp(pad), dp(10))
            if (Build.VERSION.SDK_INT >= 21) { stateListAnimator = null; elevation = 0f }
            @Suppress("DEPRECATION")
            setBackgroundDrawable(
                pressable(
                    bg, fg, radius = 20f,
                    stroke = p.outlineVariant, strokeWidth = if (kind == B.OUTLINED) 1f else 0f,
                    disabled = if (kind == B.FILLED || kind == B.TONAL || kind == B.DANGER) Tone.alpha(p.onSurface, 0.12f) else null,
                    insetV = 4,
                ).drawable
            )
            if (icon != null) {
                setCompoundDrawablesWithIntrinsicBounds(IconDrawable(icon, dp(18), colors), null, null, null)
                compoundDrawablePadding = dp(8)
            }
            setOnClickListener { onClick() }
            if (kind == B.FILLED || kind == B.TONAL || kind == B.DANGER) squish(this, 0.97f)
        }
    }

    /** Floating action button; extended (icon + label) when [label] is given. */
    fun fab(icon: String, label: String?, desc: String = label ?: "", onClick: () -> Unit): View {
        val fg = p.onPrimaryContainer
        val v: View = if (label == null) ImageButton(a).apply {
            setImageDrawable(IconDrawable(icon, dp(24), fg))
            scaleType = ImageView.ScaleType.CENTER
            contentDescription = desc
            layoutParams = FrameLayout.LayoutParams(dp(56), dp(56))
            minimumWidth = dp(56); minimumHeight = dp(56)
        } else MdButton(a, dp(16), dp(20)).apply {
            text = label
            isAllCaps = false
            style(this, T.LABEL_L, fg)
            gravity = Gravity.CENTER
            minHeight = 0; minWidth = 0
            minimumHeight = dp(56)
            setPadding(dp(16), 0, dp(20), 0)
            setCompoundDrawablesWithIntrinsicBounds(IconDrawable(icon, dp(24), fg), null, null, null)
            compoundDrawablePadding = dp(12)
        }
        @Suppress("DEPRECATION")
        v.setBackgroundDrawable(pressable(p.primaryContainer, fg, radius = 16f).drawable)
        if (v is ImageButton) v.setPadding(0, 0, 0, 0)
        if (Build.VERSION.SDK_INT >= 21) { v.stateListAnimator = null; v.elevation = dpf(6f) }
        v.setOnClickListener { onClick() }
        squish(v, 0.95f)
        return v
    }

    // ---------------------------------------------------------------- containers

    fun card(color: Int = p.item, radius: Float = BIG, pad: Int = 20) = col(pad, pad).apply {
        @Suppress("DEPRECATION")
        setBackgroundDrawable(round(color, radius))
    }

    /** Section title above a group, in the primary colour like Android's own settings. */
    fun header(s: String) = text(s, T.TITLE_S, p.primary).apply {
        layoutParams = lp(t = 24, b = 8, l = 16, r = 16)
    }

    /** Secondary explanatory text. */
    fun note(s: CharSequence) = text(s, T.BODY_M, p.onSurfaceVariant)

    /**
     * Items that belong together: rounded as one block, outer corners large and inner corners
     * small, with a hairline gap between them. Corners follow whichever items are visible.
     */
    inner class Group : LinearLayout(a) {
        init {
            orientation = VERTICAL
            dividerDrawable = GradientDrawable().apply { setColor(Color.TRANSPARENT); setSize(1, dp(2)) }
            showDividers = SHOW_DIVIDER_MIDDLE
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val shown = (0 until childCount).map { getChildAt(it) }.filter { it.visibility != GONE }
            shown.forEachIndexed { i, v ->
                (v.tag as? Bg)?.corners(if (i == 0) BIG else SMALL, if (i == shown.size - 1) BIG else SMALL)
            }
            super.onLayout(changed, l, t, r, b)
        }

        /** Adds a plain block (not a [Row]) as one item of the group. */
        fun block(v: LinearLayout, pad: Int = 20): LinearLayout {
            val bg = pressable(p.item, p.onSurface)
            @Suppress("DEPRECATION")
            v.setBackgroundDrawable(bg.drawable)
            v.tag = bg
            v.setPadding(dp(pad), dp(pad), dp(pad), dp(pad))
            addView(v, lp())
            return v
        }
    }

    fun group() = Group()

    /**
     * List item: optional leading icon in a tonal square, headline, supporting text, and a
     * trailing slot (status icon, switch, chevron).
     */
    inner class Row(
        title: CharSequence, sub: CharSequence?, iconPath: String?, onClick: (() -> Unit)?,
        iconBg: Int = p.secondaryContainer, iconFg: Int = p.onSecondaryContainer,
    ) : LinearLayout(a) {
        val title: TextView = text(title, T.BODY_L, p.onSurface)
        val sub: TextView = text(sub ?: "", T.BODY_M, p.onSurfaceVariant)
        val bg = pressable(p.item, p.onSurface)
        val titleLine: LinearLayout = line()
        val end: LinearLayout = line()
        var lead: ImageView? = null
            private set
        private val leadBox: FrameLayout?

        init {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(if (sub.isNullOrEmpty()) 56 else 72)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            @Suppress("DEPRECATION")
            setBackgroundDrawable(bg.drawable)
            tag = bg
            leadBox = if (iconPath != null) FrameLayout(a).apply {
                @Suppress("DEPRECATION")
                setBackgroundDrawable(round(iconBg, 12f))
                val ic = ImageView(a).apply { setImageDrawable(IconDrawable(iconPath, dp(24), iconFg)) }
                lead = ic
                addView(ic, FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER))
            } else null
            leadBox?.let { addView(it, lp(dp(40), dp(40), r = 16)) }
            val texts = col()
            titleLine.addView(this.title, lp(0, WRAP, 1f))
            texts.addView(titleLine, lp())
            texts.addView(this.sub, lp())
            if (sub.isNullOrEmpty()) this.sub.visibility = GONE
            addView(texts, lp(0, WRAP, 1f))
            addView(end, lp(WRAP, WRAP, l = 12))
            if (onClick != null) setOnClickListener { onClick() } else isClickable = false
        }

        fun setSub(s: CharSequence?) {
            sub.text = s ?: ""
            sub.visibility = if (s.isNullOrEmpty()) GONE else VISIBLE
        }

        fun setTrailing(v: View?) {
            end.removeAllViews()
            if (v != null) end.addView(v)
        }

        fun setIcon(path: String, bgColor: Int, fgColor: Int) {
            @Suppress("DEPRECATION")
            leadBox?.setBackgroundDrawable(round(bgColor, 12f))
            lead?.setImageDrawable(IconDrawable(path, dp(24), fgColor))
        }

        fun chevron() = setTrailing(icon(Icons.CHEVRON, p.onSurfaceVariant))
    }

    fun row(
        title: CharSequence, sub: CharSequence? = null, icon: String? = null, onClick: (() -> Unit)? = null,
    ) = Row(title, sub, icon, onClick)

    /** Trailing state for a status row: green check, amber warning, or nothing. */
    fun statusIcon(ok: Boolean?): View? = when (ok) {
        true -> icon(Icons.CHECK_CIRCLE, p.success)
        false -> icon(Icons.WARNING, p.warning)
        null -> null
    }

    /** A row whose trailing Material switch toggles when the row is tapped. */
    fun switchRow(title: String, sub: String?, icon: String?, checked: Boolean, onChange: (Boolean) -> Unit): Pair<Row, CheckBox> {
        val cb = CheckBox(a).apply {
            setButtonDrawable(SwitchDrawable(p, density))
            @Suppress("DEPRECATION")
            setBackgroundDrawable(null)
            setPadding(0, 0, 0, 0)
            minWidth = dp(52); minimumWidth = dp(52); minHeight = dp(32); minimumHeight = dp(32)
            isChecked = checked
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val row = Row(title, sub, icon, { cb.toggle() })
        row.setTrailing(cb)
        cb.setOnCheckedChangeListener { _, c -> onChange(c) }
        row.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = android.widget.Switch::class.java.name
                info.isCheckable = true
                info.isChecked = cb.isChecked
            }
        }
        return row to cb
    }

    class Option(val title: String, val sub: String? = null, val icon: String? = null, val badge: String? = null)

    /** Single choice as list items with radio indicators; the chosen item is tinted. */
    inner class Choices(val group: Group, private val options: List<Option>, initial: Int, private val onChange: (Int) -> Unit) {
        private val rows = ArrayList<Row>()
        private val radios = ArrayList<RadioDrawable>()
        var selected = initial
            private set

        init {
            options.forEachIndexed { i, o ->
                val r = Row(o.title, o.sub, o.icon, { select(i) })
                if (o.badge != null) {
                    (r.titleLine.parent as LinearLayout).addView(text(o.badge, T.LABEL_S, p.onTertiaryContainer).apply {
                        @Suppress("DEPRECATION")
                        setBackgroundDrawable(round(p.tertiaryContainer, 8f))
                        setPadding(dp(8), dp(2), dp(8), dp(2))
                    }, 0, lp(WRAP, WRAP, b = 4))
                }
                val radio = RadioDrawable(p, density)
                r.setTrailing(ImageView(a).apply { setImageDrawable(radio) })
                r.accessibilityDelegate = object : View.AccessibilityDelegate() {
                    override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                        super.onInitializeAccessibilityNodeInfo(host, info)
                        info.className = android.widget.RadioButton::class.java.name
                        info.isCheckable = true
                        info.isChecked = selected == i
                    }
                }
                rows += r; radios += radio
                group.addView(r, lp())
            }
            paint(false)
        }

        fun select(i: Int, notify: Boolean = true) {
            if (i == selected) return
            selected = i
            paint(true)
            if (notify) onChange(i)
        }

        private fun paint(animate: Boolean) {
            rows.forEachIndexed { i, r ->
                val on = i == selected
                val fill = if (on) p.secondaryContainer else p.item
                if (animate) r.bg.animateFill(fill) else r.bg.setFill(fill)
                r.title.setTextColor(if (on) p.onSecondaryContainer else p.onSurface)
                // The chosen item's icon tile turns solid, so it still reads as a tile on the tinted fill.
                options[i].icon?.let { r.setIcon(it, if (on) p.primary else p.secondaryContainer, if (on) p.onPrimary else p.onSecondaryContainer) }
                radios[i].animateTo(if (on) 1f else 0f, animate)
            }
        }
    }

    /** Material 3 segmented button (single select). */
    inner class Segmented(options: List<String>, initial: Int, private val onChange: (Int) -> Unit) : LinearLayout(a) {
        private val segs = ArrayList<MdButton>()
        var selected = initial
            private set

        init {
            orientation = HORIZONTAL
            @Suppress("DEPRECATION")
            setBackgroundDrawable(round(Color.TRANSPARENT, 20f, p.outline, 1f))
            dividerDrawable = GradientDrawable().apply { setColor(p.outline); setSize(Math.max(1, dp(1)), 1) }
            showDividers = SHOW_DIVIDER_MIDDLE
            setPadding(dp(1), dp(1), dp(1), dp(1))
            options.forEachIndexed { i, label ->
                val s = MdButton(a, dp(12), dp(12)).apply {
                    text = label
                    isAllCaps = false
                    gravity = Gravity.CENTER
                    style(this, T.LABEL_L)
                    setSingleLine()
                    minHeight = 0; minWidth = 0; minimumHeight = dp(38)
                    if (Build.VERSION.SDK_INT >= 21) stateListAnimator = null
                    setOnClickListener { pick(i) }
                }
                segs += s
                addView(s, lp(0, dp(38), 1f))
            }
            paint()
        }

        private fun pick(i: Int) {
            if (i == selected) return
            selected = i
            paint()
            onChange(i)
        }

        private fun paint() {
            val n = segs.size
            segs.forEachIndexed { i, s ->
                val on = i == selected
                val fg = if (on) p.onSecondaryContainer else p.onSurface
                val bg = pressable(if (on) p.secondaryContainer else Color.TRANSPARENT, fg)
                val r = 19f
                val rad = floatArrayOf(
                    if (i == 0) r else 0f, if (i == 0) r else 0f, if (i == n - 1) r else 0f, if (i == n - 1) r else 0f,
                    if (i == n - 1) r else 0f, if (i == n - 1) r else 0f, if (i == 0) r else 0f, if (i == 0) r else 0f,
                ).map { it * density }.toFloatArray()
                bg.radii(rad)
                @Suppress("DEPRECATION")
                s.setBackgroundDrawable(bg.drawable)
                s.setTextColor(fg)
                s.setCompoundDrawablesWithIntrinsicBounds(
                    if (on) IconDrawable(Icons.CHECK, dp(18), fg) else null, null, null, null
                )
                s.compoundDrawablePadding = dp(6)
                s.contentDescription = s.text.toString() + if (on) ", selected" else ""
            }
        }
    }

    /** Outlined text field with a floating label and optional supporting text below. */
    inner class Field(private val label: String, inputType: Int, monospace: Boolean = false) : LinearLayout(a) {
        val edit = EditText(a)
        private val labelView = text(label, T.BODY_L, p.onSurfaceVariant)
        private val outline = OutlineDrawable(density)
        private val support = text("", T.BODY_S, p.onSurfaceVariant)
        private var floated: Boolean? = null

        init {
            orientation = VERTICAL
            clipChildren = false
            setPadding(0, dp(8), 0, 0)
            val box = FrameLayout(a).apply { clipChildren = false; clipToPadding = false }
            @Suppress("DEPRECATION")
            box.setBackgroundDrawable(outline)
            outline.radius = 4f
            edit.inputType = inputType
            style(edit, T.BODY_L, p.onSurface)
            if (monospace) edit.typeface = Typeface.MONOSPACE
            @Suppress("DEPRECATION")
            edit.setBackgroundDrawable(null)
            edit.minHeight = dp(56)
            edit.setPadding(dp(16), dp(16), dp(16), dp(16))
            edit.highlightColor = Tone.alpha(p.primary, 0.3f)
            if (Build.VERSION.SDK_INT >= 29) {
                edit.textCursorDrawable = GradientDrawable().apply { setColor(p.primary); setSize(dp(2), 1) }
            }
            if (Build.VERSION.SDK_INT >= 26) edit.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            edit.contentDescription = label
            box.addView(edit, FrameLayout.LayoutParams(MATCH, WRAP))
            labelView.gravity = Gravity.CENTER_VERTICAL
            labelView.setSingleLine()
            labelView.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            box.addView(labelView, FrameLayout.LayoutParams(WRAP, dp(56), Gravity.TOP or Gravity.LEFT).apply { leftMargin = dp(16) })
            labelView.pivotX = 0f
            labelView.pivotY = dpf(28f)
            addView(box, lp())
            support.setPadding(dp(16), dp(4), dp(16), 0)
            support.visibility = GONE
            addView(support, lp())
            edit.setOnFocusChangeListener { _, _ -> update(true) }
            edit.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) = update(true)
            })
            update(false)
        }

        var text: String
            get() = edit.text.toString()
            set(v) = edit.setText(v)

        fun setSupporting(s: String?) {
            support.text = s ?: ""
            support.visibility = if (s.isNullOrEmpty()) GONE else VISIBLE
        }

        private fun update(animate: Boolean) {
            val focused = edit.hasFocus()
            val up = focused || edit.text.isNotEmpty()
            outline.color = if (focused) p.primary else p.outline
            outline.width = if (focused) 2f else 1f
            labelView.setTextColor(if (focused) p.primary else p.onSurfaceVariant)
            if (up == floated) return
            floated = up
            val ty = if (up) -dpf(28f) else 0f
            val s = if (up) 0.75f else 1f
            outline.notchLeft = dpf(12f)
            outline.notchWidth = if (up) labelView.paint.measureText(label) * 0.75f + dpf(8f) else 0f
            if (animate) {
                labelView.animate().translationY(ty).scaleX(s).scaleY(s)
                    .setDuration(Motion.SHORT + 50).setInterpolator(Motion.standard).start()
            } else {
                labelView.translationY = ty; labelView.scaleX = s; labelView.scaleY = s
            }
        }
    }

    // ---------------------------------------------------------------- small pieces

    /** Status pill: tinted container, dot and short label. */
    fun pill(label: String, m: Mood): TextView {
        val (bg, fg) = mood(m)
        return text(label, T.LABEL_M, fg).apply {
            @Suppress("DEPRECATION")
            setBackgroundDrawable(round(bg, 8f))
            setPadding(dp(10), dp(5), dp(12), dp(5))
            val dot = oval(fg).apply { setSize(dp(8), dp(8)) }
            setCompoundDrawablesWithIntrinsicBounds(dot, null, null, null)
            compoundDrawablePadding = dp(8)
            gravity = Gravity.CENTER_VERTICAL
        }
    }

    /** Inline message with an icon, coloured by [m]. */
    fun banner(m: Mood, iconPath: String, message: CharSequence): LinearLayout {
        val (bg, fg) = mood(m)
        return line(Gravity.TOP).apply {
            @Suppress("DEPRECATION")
            setBackgroundDrawable(round(bg, 16f))
            setPadding(dp(16), dp(14), dp(16), dp(14))
            addView(icon(iconPath, fg, 20), lp(dp(20), dp(20), r = 12, t = 1))
            addView(text(message, T.BODY_M, fg), lp(0, WRAP, 1f))
        }
    }

    /** Monospace, selectable text in a sunken box (URLs, codes). */
    fun code(s: CharSequence = "") = text(s, T.BODY_M, p.onSurface).apply {
        typeface = Typeface.MONOSPACE
        setTextIsSelectable(true)
        @Suppress("DEPRECATION")
        setBackgroundDrawable(round(inset, 12f))
        setPadding(dp(14), dp(12), dp(14), dp(12))
    }

    /** Round avatar with the first letter of [name], or a person icon for numbers. */
    fun bindAvatar(v: TextView, name: String, size: Int) {
        val pairs = listOf(
            p.primaryContainer to p.onPrimaryContainer,
            p.secondaryContainer to p.onSecondaryContainer,
            p.tertiaryContainer to p.onTertiaryContainer,
        )
        val (bg, fg) = pairs[(name.hashCode() and 0x7fffffff) % pairs.size]
        val first = name.trim().firstOrNull()
        v.gravity = Gravity.CENTER
        v.setTextColor(fg)
        v.typeface = medium
        v.setTextSize(TypedValue.COMPLEX_UNIT_PX, dpf(size * 0.42f))
        v.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        if (first != null && first.isLetter()) {
            v.text = first.uppercaseChar().toString()
            @Suppress("DEPRECATION")
            v.setBackgroundDrawable(oval(bg))
        } else {
            v.text = ""
            val inset = dp(size / 5)
            @Suppress("DEPRECATION")
            v.setBackgroundDrawable(LayerDrawable(arrayOf(oval(bg), InsetDrawable(IconDrawable(Icons.PERSON, dp(size), fg), inset))))
        }
    }

    fun avatar(name: String, size: Int = 40) = TextView(a).apply {
        bindAvatar(this, name, size)
        layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
    }

    fun progress() = LinearProgress(a, p)

    // ---------------------------------------------------------------- top bar & pages

    inner class TopBar(title: String, back: Boolean) {
        val view: LinearLayout = line().apply {
            minimumHeight = dp(64)
            setPadding(dp(if (back) 4 else 16), 0, dp(4), 0)
            setBackgroundColor(p.background)
        }
        val titleView: TextView = text(title, T.TITLE_L, p.onSurface).apply {
            setSingleLine()
            ellipsize = TextUtils.TruncateAt.END
        }
        val titleBox: LinearLayout = line()
        private val actions = line()
        private var isLifted = false
        private var anim: ValueAnimator? = null
        private var titleShown = true

        init {
            if (back) view.addView(iconButton(Icons.BACK, "Back") {
                @Suppress("DEPRECATION") a.onBackPressed()
            })
            titleBox.addView(titleView, lp(0, WRAP, 1f))
            view.addView(titleBox, lp(0, WRAP, 1f, l = if (back) 4 else 0))
            view.addView(actions, lp(WRAP, WRAP))
        }

        fun action(path: String, desc: String, onClick: () -> Unit): ImageButton =
            iconButton(path, desc, onClick = onClick).also { actions.addView(it) }

        /** Material 3 top app bars take a container colour once content scrolls under them. */
        fun lift(on: Boolean) {
            if (on == isLifted) return
            isLifted = on
            val from = (view.background as? ColorDrawable)?.color ?: p.background
            val to = if (on) this@Kit.lifted else p.background
            anim?.cancel()
            anim = ValueAnimator.ofObject(ArgbEvaluator(), from, to).apply {
                duration = Motion.MEDIUM
                interpolator = Motion.standard
                addUpdateListener {
                    val c = it.animatedValue as Int
                    view.setBackgroundColor(c)
                    if (Build.VERSION.SDK_INT >= 23 || (Build.VERSION.SDK_INT >= 21 && p.dark)) a.window.statusBarColor = c
                }
                start()
            }
        }

        fun showTitle(show: Boolean, animate: Boolean = true) {
            if (show == titleShown) return
            titleShown = show
            val t = if (show) 1f else 0f
            if (animate) titleView.animate().alpha(t).translationY(if (show) 0f else dpf(6f))
                .setDuration(Motion.SHORT + 50).setInterpolator(Motion.standard).start()
            else { titleView.alpha = t; titleView.translationY = if (show) 0f else dpf(6f) }
        }
    }

    class Page(val view: LinearLayout, val column: LinearLayout, val scroll: ScrollView)

    /**
     * Top bar over a scrolling column. With [largeTitle] the title starts big in the content
     * and moves into the bar once it scrolls away.
     */
    fun scrollPage(bar: TopBar, largeTitle: String? = null, bottomPad: Int = 32): Page {
        val column = col().apply { setPadding(dp(16), 0, dp(16), dp(bottomPad)) }
        var big: TextView? = null
        // On short screens the title stays in the bar: the big one would take a fifth of the screen.
        if (largeTitle != null && !short) {
            big = text(largeTitle, T.HEADLINE_L, p.onSurface).apply { setPadding(dp(4), dp(4), dp(4), dp(16)) }
            column.addView(big, lp())
            bar.showTitle(false, animate = false)
        }
        val scroll = ScrollView(a).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            addView(column, FrameLayout.LayoutParams(MATCH, WRAP))
        }
        val page = col()
        page.addView(bar.view, lp())
        page.addView(scroll, lp(MATCH, 0, 1f))
        scroll.viewTreeObserver.addOnScrollChangedListener {
            val y = scroll.scrollY
            bar.lift(y > 0)
            big?.let { bar.showTitle(y > it.bottom - dp(12)) }
        }
        return Page(page, column, scroll)
    }

    // ---------------------------------------------------------------- dialog & snackbar

    /** Material 3 basic dialog. [onConfirm] null = information only. */
    fun dialog(
        title: String, message: CharSequence, iconPath: String? = null,
        confirm: String = "OK", onConfirm: (() -> Unit)? = null,
        cancel: String? = null, danger: Boolean = false, selectable: Boolean = false,
    ) {
        val d = Dialog(a)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val box = col(24, 24)
        @Suppress("DEPRECATION")
        box.setBackgroundDrawable(round(p.surfaceContainerHigh, 28f))
        if (iconPath != null) box.addView(icon(iconPath, p.secondary), lp(dp(24), dp(24), b = 16, g = Gravity.CENTER_HORIZONTAL))
        box.addView(text(title, T.HEADLINE_S, p.onSurface).apply {
            if (iconPath != null) gravity = Gravity.CENTER_HORIZONTAL
        }, lp(b = 16))
        val maxH = (a.resources.displayMetrics.heightPixels * 0.55f).toInt()
        val msg = text(message, T.BODY_M, p.onSurfaceVariant).apply { setTextIsSelectable(selectable) }
        box.addView(CappedScrollView(a, maxH).apply { addView(msg) }, lp())
        val buttons = line(Gravity.RIGHT or Gravity.CENTER_VERTICAL)
        if (cancel != null) buttons.addView(button(cancel, B.TEXT) { d.dismiss() }, lp(WRAP, WRAP, r = 8))
        buttons.addView(button(confirm, B.TEXT) { d.dismiss(); onConfirm?.invoke() }.apply {
            if (danger) setTextColor(p.error)
        }, lp(WRAP, WRAP))
        box.addView(buttons, lp(t = 20, r = -8))
        d.setContentView(box)
        d.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        d.show()
        val width = Math.min(a.resources.displayMetrics.widthPixels - dp(48), dp(560))
        d.window?.setLayout(width, WRAP)
        box.alpha = 0f; box.scaleX = 0.92f; box.scaleY = 0.92f
        box.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(Motion.MEDIUM).setInterpolator(Motion.enter).start()
    }

    private var snack: View? = null

    /** Material 3 snackbar at the bottom of the screen (a toast if the screen has no content yet). */
    fun snack(message: String) {
        val r = root
        if (r == null || a.isFinishing) { Toast.makeText(a, message, Toast.LENGTH_SHORT).show(); return }
        snack?.let { r.removeView(it) }
        val v = text(message, T.BODY_M, p.inverseOnSurface).apply {
            @Suppress("DEPRECATION")
            setBackgroundDrawable(round(p.inverseSurface, 8f))
            setPadding(dp(16), dp(14), dp(16), dp(14))
            if (Build.VERSION.SDK_INT >= 21) elevation = dpf(6f)
        }
        r.addView(v, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM).apply {
            setMargins(dp(16), 0, dp(16), dp(snackOffset))
        })
        snack = v
        v.alpha = 0f; v.translationY = dpf(24f)
        v.animate().alpha(1f).translationY(0f).setDuration(Motion.MEDIUM).setInterpolator(Motion.enter).start()
        v.postDelayed({
            v.animate().alpha(0f).translationY(dpf(12f)).setDuration(Motion.SHORT + 50).setInterpolator(Motion.exit)
                .withEndAction { r.removeView(v); if (snack === v) snack = null }.start()
        }, 3200)
    }

    // ---------------------------------------------------------------- keypad

    /** 4 × 3 phone keypad with round keys. Long-press 0 gives "+". */
    fun keypad(keyColor: Int = p.surfaceContainerHigh, onKey: (String) -> Unit): LinearLayout {
        val grid = col()
        for (r in 0 until 4) {
            val row = line(Gravity.CENTER)
            for (c in 0 until 3) {
                val i = r * 3 + c
                val key = DialerActivity.KEYS[i]
                val sub = DialerActivity.LETTERS[i]
                val label = SpannableStringBuilder(key).append("\n")
                val start = label.length
                label.append(if (sub.isEmpty()) " " else sub)
                label.setSpan(AbsoluteSizeSpan(Math.round(sp(11f))), start, label.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                label.setSpan(ForegroundColorSpan(p.onSurfaceVariant), start, label.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                val k = TextView(a).apply {
                    text = label
                    gravity = Gravity.CENTER
                    setTextColor(p.onSurface)
                    typeface = regular
                    setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(28f))
                    includeFontPadding = false
                    setLineSpacing(0f, 0.95f)
                    @Suppress("DEPRECATION")
                    setBackgroundDrawable(pressable(keyColor, p.onSurface, oval = true).drawable)
                    contentDescription = when (key) { "*" -> "Star"; "#" -> "Pound"; else -> key }
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { onKey(key) }
                    if (key == "0") setOnLongClickListener { onKey("+"); true }
                }
                squish(k, 0.92f)
                row.addView(k, lp(dp(72), dp(72), l = 12, r = 12, t = 5, b = 5))
            }
            grid.addView(row, lp())
        }
        return grid
    }
}

/**
 * Button that keeps its icon and label centred together when it is wider than its content
 * (Button would pin the icon to the left edge).
 */
@SuppressLint("ViewConstructor")
class MdButton(ctx: Context, private val padStart: Int, private val padEnd: Int) : Button(ctx) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val icon = compoundDrawables[0]
        if (icon != null && paddingLeft != padStart) setPadding(padStart, paddingTop, padEnd, paddingBottom)
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        if (icon == null || MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.EXACTLY) return
        val content = icon.intrinsicWidth + compoundDrawablePadding + paint.measureText(text.toString())
        val side = Math.max(padStart, ((measuredWidth - content) / 2).toInt() - 1)
        if (side != paddingLeft) {
            setPadding(side, paddingTop, side, paddingBottom)
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }
}
