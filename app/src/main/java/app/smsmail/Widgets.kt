package app.smsmail

import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Region
import android.graphics.drawable.Drawable
import android.os.Build
import android.view.View
import android.view.animation.Interpolator
import android.view.animation.PathInterpolator
import android.widget.ScrollView

/** Material 3 easing curves. PathInterpolator on Android 5+, the same curve computed by hand before that. */
object Motion {
    /** Emphasized decelerate: things arriving on screen. */
    val enter: TimeInterpolator = bezier(0.05f, 0.7f, 0.1f, 1f)
    /** Emphasized accelerate: things leaving the screen. */
    val exit: TimeInterpolator = bezier(0.3f, 0f, 0.8f, 0.15f)
    /** Standard: small changes that stay on screen (switches, colours). */
    val standard: TimeInterpolator = bezier(0.2f, 0f, 0f, 1f)

    const val SHORT = 150L
    const val MEDIUM = 300L
    const val LONG = 450L

    private fun bezier(x1: Float, y1: Float, x2: Float, y2: Float): TimeInterpolator =
        if (Build.VERSION.SDK_INT >= 21) PathInterpolator(x1, y1, x2, y2) else CubicBezier(x1, y1, x2, y2)

    fun lerpColor(a: Int, b: Int, t: Float): Int {
        fun m(x: Int, y: Int) = Math.round(x + (y - x) * t)
        return Color.argb(m(Color.alpha(a), Color.alpha(b)), m(Color.red(a), Color.red(b)),
            m(Color.green(a), Color.green(b)), m(Color.blue(a), Color.blue(b)))
    }
}

/** CSS-style cubic-bezier easing for Android 4.x. */
class CubicBezier(private val x1: Float, private val y1: Float, private val x2: Float, private val y2: Float) : Interpolator {
    private fun bx(u: Float) = 3 * (1 - u) * (1 - u) * u * x1 + 3 * (1 - u) * u * u * x2 + u * u * u
    private fun by(u: Float) = 3 * (1 - u) * (1 - u) * u * y1 + 3 * (1 - u) * u * u * y2 + u * u * u
    private fun dx(u: Float) = 3 * (1 - u) * (1 - u) * x1 + 6 * (1 - u) * u * (x2 - x1) + 3 * u * u * (1 - x2)

    override fun getInterpolation(t: Float): Float {
        if (t <= 0f) return 0f
        if (t >= 1f) return 1f
        var u = t
        repeat(8) {
            val err = bx(u) - t
            if (Math.abs(err) < 1e-4f) return by(u)
            val d = dx(u)
            if (Math.abs(d) < 1e-6f) return@repeat
            u = (u - err / d).coerceIn(0f, 1f)
        }
        var lo = 0f; var hi = 1f
        repeat(24) {
            val x = bx(u)
            if (Math.abs(x - t) < 1e-4f) return by(u)
            if (x < t) lo = u else hi = u
            u = (lo + hi) / 2
        }
        return by(u)
    }
}

/** A drawable whose 0..1 progress glides to a target with Material motion. */
abstract class AnimatedDrawable : StateDrawable() {
    protected var progress = 0f
    private var animator: ValueAnimator? = null
    private var started = false

    fun animateTo(target: Float, animate: Boolean = true) {
        if (!started || !animate) {
            started = true
            animator?.cancel()
            progress = target
            invalidateSelf()
            return
        }
        if (animator?.isRunning != true && progress == target) return
        animator?.cancel()
        animator = ValueAnimator.ofFloat(progress, target).apply {
            duration = Motion.MEDIUM
            interpolator = Motion.standard
            addUpdateListener { progress = it.animatedValue as Float; invalidateSelf() }
            start()
        }
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/** Material 3 switch, used as the button drawable of a CheckBox so it keeps checked state and accessibility. */
class SwitchDrawable(private val p: Palette, private val density: Float) : AnimatedDrawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val check = IconDrawable(Icons.CHECK, (16 * density).toInt(), p.onPrimaryContainer)
    private var enabled = true
    private var pressed = false

    override fun getIntrinsicWidth() = (52 * density).toInt()
    override fun getIntrinsicHeight() = (32 * density).toInt()
    override fun isStateful() = true

    override fun onState(state: IntArray): Boolean {
        val checked = state.contains(android.R.attr.state_checked)
        enabled = state.contains(android.R.attr.state_enabled)
        pressed = state.contains(android.R.attr.state_pressed)
        animateTo(if (checked) 1f else 0f)
        invalidateSelf()
        return true
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val d = density
        val t = progress
        val top = b.top + (b.height() - 32 * d) / 2
        val left = b.left.toFloat()
        val alpha = if (enabled) 255 else 97
        rect.set(left, top, left + 52 * d, top + 32 * d)
        paint.style = Paint.Style.FILL
        paint.color = Motion.lerpColor(p.surfaceContainerHighest, p.primary, t)
        paint.alpha = alpha
        canvas.drawRoundRect(rect, 16 * d, 16 * d, paint)
        if (t < 1f) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2 * d
            paint.color = p.outline
            paint.alpha = (alpha * (1 - t)).toInt()
            rect.inset(d, d)
            canvas.drawRoundRect(rect, 15 * d, 15 * d, paint)
        }
        val r = (if (pressed) 14f else 8f + 4f * t) * d
        val cx = left + (16 + 20 * t) * d
        val cy = top + 16 * d
        paint.style = Paint.Style.FILL
        paint.color = Motion.lerpColor(p.outline, p.onPrimary, t)
        paint.alpha = alpha
        canvas.drawCircle(cx, cy, r, paint)
        if (t > 0.5f) {
            val s = (8 * d).toInt()
            check.setBounds((cx - s).toInt(), (cy - s).toInt(), (cx + s).toInt(), (cy + s).toInt())
            check.alpha = ((t - 0.5f) * 2 * alpha).toInt()
            check.draw(canvas)
        }
    }
}

/** Material 3 radio indicator: a ring that fills with a dot when selected. */
class RadioDrawable(private val p: Palette, private val density: Float) : AnimatedDrawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun getIntrinsicWidth() = (24 * density).toInt()
    override fun getIntrinsicHeight() = (24 * density).toInt()

    override fun draw(canvas: Canvas) {
        val cx = bounds.exactCenterX(); val cy = bounds.exactCenterY()
        val t = progress
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2 * density
        paint.color = Motion.lerpColor(p.onSurfaceVariant, p.primary, t)
        canvas.drawCircle(cx, cy, 9 * density, paint)
        if (t > 0f) {
            paint.style = Paint.Style.FILL
            paint.color = p.primary
            canvas.drawCircle(cx, cy, 5 * density * t, paint)
        }
    }
}

/** Outlined text field border with a gap in the top edge for the floating label. */
class OutlineDrawable(private val density: Float) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val rect = RectF()
    private val notch = RectF()
    var color = Color.GRAY; set(v) { field = v; invalidateSelf() }
    var width = 1f; set(v) { field = v; invalidateSelf() }
    var radius = 4f
    /** Gap in the top edge, in pixels from the left; zero width = no gap. */
    var notchLeft = 0f
    var notchWidth = 0f; set(v) { field = v; invalidateSelf() }

    override fun draw(canvas: Canvas) {
        val w = width * density
        paint.color = color
        paint.strokeWidth = w
        rect.set(bounds)
        rect.inset(w / 2, w / 2)
        val save = canvas.save()
        if (notchWidth > 0f) {
            notch.set(bounds.left + notchLeft, bounds.top.toFloat() - 1, bounds.left + notchLeft + notchWidth, bounds.top + w + 1)
            @Suppress("DEPRECATION")
            if (Build.VERSION.SDK_INT >= 26) canvas.clipOutRect(notch) else canvas.clipRect(notch, Region.Op.DIFFERENCE)
        }
        canvas.drawRoundRect(rect, radius * density, radius * density, paint)
        canvas.restoreToCount(save)
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/** Material 3 linear progress indicator (determinate), with the gap and stop dot of the 2024 spec. */
class LinearProgress(ctx: Context, private val p: Palette) : View(ctx) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val d = ctx.resources.displayMetrics.density
    private var shown = 0f
    private var animator: ValueAnimator? = null

    var progress = 0f
        set(v) {
            field = v.coerceIn(0f, 1f)
            animator?.cancel()
            animator = ValueAnimator.ofFloat(shown, field).apply {
                duration = Motion.MEDIUM
                interpolator = Motion.standard
                addUpdateListener { shown = it.animatedValue as Float; invalidate() }
                start()
            }
        }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), (4 * d).toInt())
    }

    override fun onDraw(canvas: Canvas) {
        val h = height.toFloat()
        val w = width.toFloat()
        val r = h / 2
        val split = w * shown
        val gap = if (shown in 0.001f..0.999f) 4 * d else 0f
        paint.color = p.secondaryContainer
        if (split + gap < w) {
            rect.set(split + gap, 0f, w, h)
            canvas.drawRoundRect(rect, r, r, paint)
            paint.color = p.primary
            canvas.drawCircle(w - r, r, r, paint) // stop indicator
        }
        if (split > 0f) {
            paint.color = p.primary
            rect.set(0f, 0f, split, h)
            canvas.drawRoundRect(rect, r, r, paint)
        }
    }
}

/** ScrollView that never grows taller than [maxHeight] pixels (dialog messages). */
@SuppressLint("ViewConstructor")
class CappedScrollView(ctx: Context, private val maxHeight: Int) : ScrollView(ctx) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(maxHeight, MeasureSpec.AT_MOST))
    }
}
