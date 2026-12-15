package app.smsmail

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build

/**
 * Material 3 colour roles for one screen.
 *
 * Android 12+ (Material You): the colours come from the wallpaper. Android 14+ has every
 * role as a system colour; on 12 and 13 they are read from the system tonal palettes.
 * Older versions use a fixed Material 3 scheme made from the app's teal seed (#00677F),
 * so every phone gets the same structure, only the hue differs.
 */
class Palette(
    val dark: Boolean,
    val dynamic: Boolean,
    val primary: Int, val onPrimary: Int, val primaryContainer: Int, val onPrimaryContainer: Int,
    val secondary: Int, val onSecondary: Int, val secondaryContainer: Int, val onSecondaryContainer: Int,
    val tertiary: Int, val onTertiary: Int, val tertiaryContainer: Int, val onTertiaryContainer: Int,
    val error: Int, val onError: Int, val errorContainer: Int, val onErrorContainer: Int,
    val surface: Int, val surfaceDim: Int, val surfaceBright: Int,
    val surfaceContainerLowest: Int, val surfaceContainerLow: Int, val surfaceContainer: Int,
    val surfaceContainerHigh: Int, val surfaceContainerHighest: Int,
    val onSurface: Int, val onSurfaceVariant: Int, val outline: Int, val outlineVariant: Int,
    val inverseSurface: Int, val inverseOnSurface: Int, val inversePrimary: Int,
) {
    /** Screen background: tinted in light mode so grouped items stand out, plain surface in dark mode. */
    val background: Int get() = if (dark) surface else surfaceContainer

    /** Grouped list items and cards that sit on [background]. */
    val item: Int get() = if (dark) surfaceContainerHigh else surfaceContainerLowest

    // Call and status colours. Fixed hues (green = good / answer, red = stop) at Material tones.
    val success: Int get() = if (dark) 0xFF62DCA8.toInt() else 0xFF006C4B.toInt()
    val onSuccess: Int get() = if (dark) 0xFF003825.toInt() else Color.WHITE
    val successContainer: Int get() = if (dark) 0xFF005137.toInt() else 0xFF9DF5CC.toInt()
    val onSuccessContainer: Int get() = if (dark) 0xFF9DF5CC.toInt() else 0xFF002114.toInt()
    val warning: Int get() = if (dark) 0xFFF5BE48.toInt() else 0xFF7A5900.toInt()
    val warningContainer: Int get() = if (dark) 0xFF5C4200.toInt() else 0xFFFFDEA6.toInt()
    val onWarningContainer: Int get() = if (dark) 0xFFFFDEA6.toInt() else 0xFF261900.toInt()
    val answer: Int get() = 0xFF1B8A5A.toInt()
    val hangUp: Int get() = 0xFFDE3730.toInt()

    companion object {

        /** Whether the app shows dark colours: the user's choice, or the system's on "system". */
        fun isDark(ctx: Context): Boolean = when (Store(ctx).theme()) {
            "dark" -> true
            "light" -> false
            else -> (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
        }

        fun of(ctx: Context, dark: Boolean): Palette = when {
            Build.VERSION.SDK_INT >= 34 -> try { system34(ctx, dark) } catch (_: Exception) { fixed(dark) }
            Build.VERSION.SDK_INT >= 31 -> try { system31(ctx, dark) } catch (_: Exception) { fixed(dark) }
            else -> fixed(dark)
        }

        private fun c(ctx: Context, id: Int): Int =
            @Suppress("DEPRECATION") ctx.resources.getColor(id)

        /** Android 14+: the system has every Material 3 role for light and dark. */
        private fun system34(ctx: Context, dark: Boolean): Palette {
            val r = android.R.color::class.java
            fun role(name: String) = c(ctx, r.getField("system_${name}_${if (dark) "dark" else "light"}").getInt(null))
            fun pal(name: String, n: Int) = c(ctx, r.getField("system_${name}_$n").getInt(null))
            return Palette(
                dark, true,
                role("primary"), role("on_primary"), role("primary_container"), role("on_primary_container"),
                role("secondary"), role("on_secondary"), role("secondary_container"), role("on_secondary_container"),
                role("tertiary"), role("on_tertiary"), role("tertiary_container"), role("on_tertiary_container"),
                role("error"), role("on_error"), role("error_container"), role("on_error_container"),
                role("surface"), role("surface_dim"), role("surface_bright"),
                role("surface_container_lowest"), role("surface_container_low"), role("surface_container"),
                role("surface_container_high"), role("surface_container_highest"),
                role("on_surface"), role("on_surface_variant"), role("outline"), role("outline_variant"),
                if (dark) pal("neutral1", 100) else pal("neutral1", 800),
                if (dark) pal("neutral1", 800) else pal("neutral1", 50),
                if (dark) pal("accent1", 600) else pal("accent1", 200),
            )
        }

        /**
         * Android 12 and 13: only the tonal palettes exist (system_accent1_600 is tone 40, …).
         * The surface tones in between (98, 96, 94, …) are made by setting the lightness.
         */
        private fun system31(ctx: Context, dark: Boolean): Palette {
            val r = android.R.color::class.java
            fun p(name: String, n: Int) = c(ctx, r.getField("system_${name}_$n").getInt(null))
            val n1 = p("neutral1", 500)
            fun n(tone: Double) = Tone.set(n1, tone)
            val err = fixed(dark)
            return if (!dark) Palette(
                false, true,
                p("accent1", 600), p("accent1", 0), p("accent1", 100), p("accent1", 900),
                p("accent2", 600), p("accent2", 0), p("accent2", 100), p("accent2", 900),
                p("accent3", 600), p("accent3", 0), p("accent3", 100), p("accent3", 900),
                err.error, err.onError, err.errorContainer, err.onErrorContainer,
                n(98.0), n(87.0), n(98.0),
                p("neutral1", 0), n(96.0), n(94.0), n(92.0), p("neutral1", 100),
                p("neutral1", 900), p("neutral2", 700), p("neutral2", 500), p("neutral2", 200),
                p("neutral1", 800), p("neutral1", 50), p("accent1", 200),
            ) else Palette(
                true, true,
                p("accent1", 200), p("accent1", 800), p("accent1", 700), p("accent1", 100),
                p("accent2", 200), p("accent2", 800), p("accent2", 700), p("accent2", 100),
                p("accent3", 200), p("accent3", 800), p("accent3", 700), p("accent3", 100),
                err.error, err.onError, err.errorContainer, err.onErrorContainer,
                n(6.0), n(6.0), n(24.0),
                n(4.0), p("neutral1", 900), n(12.0), n(17.0), n(22.0),
                p("neutral1", 100), p("neutral2", 200), p("neutral2", 400), p("neutral2", 700),
                p("neutral1", 100), p("neutral1", 800), p("accent1", 600),
            )
        }

        /** Material 3 "tonal spot" scheme from the seed #00677F (Android 11 and older). */
        fun fixed(dark: Boolean): Palette = if (!dark) Palette(
            false, false,
            0xFF06677F.toInt(), 0xFFFFFFFF.toInt(), 0xFFB6EAFF.toInt(), 0xFF004E60.toInt(),
            0xFF4C626A.toInt(), 0xFFFFFFFF.toInt(), 0xFFCFE6F1.toInt(), 0xFF344A52.toInt(),
            0xFF5A5C7E.toInt(), 0xFFFFFFFF.toInt(), 0xFFE0E0FF.toInt(), 0xFF424465.toInt(),
            0xFFBA1A1A.toInt(), 0xFFFFFFFF.toInt(), 0xFFFFDAD6.toInt(), 0xFF93000A.toInt(),
            0xFFF5FAFD.toInt(), 0xFFD6DBDE.toInt(), 0xFFF5FAFD.toInt(),
            0xFFFFFFFF.toInt(), 0xFFEFF4F7.toInt(), 0xFFEAEFF1.toInt(), 0xFFE4E9EC.toInt(), 0xFFDEE3E6.toInt(),
            0xFF171C1F.toInt(), 0xFF40484C.toInt(), 0xFF70787C.toInt(), 0xFFBFC8CC.toInt(),
            0xFF2C3134.toInt(), 0xFFEDF1F4.toInt(), 0xFF88D1EB.toInt(),
        ) else Palette(
            true, false,
            0xFF88D1EB.toInt(), 0xFF003543.toInt(), 0xFF004E60.toInt(), 0xFFB6EAFF.toInt(),
            0xFFB3CAD4.toInt(), 0xFF1E333B.toInt(), 0xFF344A52.toInt(), 0xFFCFE6F1.toInt(),
            0xFFC3C3EB.toInt(), 0xFF2C2E4D.toInt(), 0xFF424465.toInt(), 0xFFE0E0FF.toInt(),
            0xFFFFB4AB.toInt(), 0xFF690005.toInt(), 0xFF93000A.toInt(), 0xFFFFDAD6.toInt(),
            0xFF0F1416.toInt(), 0xFF0F1416.toInt(), 0xFF353A3C.toInt(),
            0xFF0A0F11.toInt(), 0xFF171C1F.toInt(), 0xFF1B2023.toInt(), 0xFF252B2D.toInt(), 0xFF303638.toInt(),
            0xFFDEE3E6.toInt(), 0xFFBFC8CC.toInt(), 0xFF8A9296.toInt(), 0xFF40484C.toInt(),
            0xFFDEE3E6.toInt(), 0xFF2C3134.toInt(), 0xFF06677F.toInt(),
        )
    }
}

/** Colour arithmetic used by the palette and the components. */
object Tone {

    /** [color] at [alpha] (0..1). */
    fun alpha(color: Int, alpha: Float): Int =
        (Math.round(Color.alpha(color) * alpha) shl 24) or (color and 0xFFFFFF)

    /** [overlay] painted over [base] at [amount] (0..1), the way Material state layers work. */
    fun over(base: Int, overlay: Int, amount: Float): Int {
        fun mix(a: Int, b: Int) = Math.round(a + (b - a) * amount)
        return Color.argb(
            Color.alpha(base),
            mix(Color.red(base), Color.red(overlay)),
            mix(Color.green(base), Color.green(overlay)),
            mix(Color.blue(base), Color.blue(overlay)),
        )
    }

    /**
     * Same hue and colourfulness at another Material tone. Tone is CIE L*, so this
     * converts to CIELAB, sets L and converts back.
     */
    fun set(color: Int, tone: Double): Int {
        val lab = toLab(color)
        return fromLab(tone, lab[1], lab[2])
    }

    private fun lin(c: Int): Double {
        val v = c / 255.0
        return if (v <= 0.04045) v / 12.92 else Math.pow((v + 0.055) / 1.055, 2.4)
    }

    private fun delin(v: Double): Int {
        val c = if (v <= 0.0031308) v * 12.92 else 1.055 * Math.pow(v, 1 / 2.4) - 0.055
        return Math.round(c.coerceIn(0.0, 1.0) * 255).toInt()
    }

    private const val XN = 0.95047
    private const val YN = 1.0
    private const val ZN = 1.08883

    private fun f(t: Double) = if (t > 216.0 / 24389) Math.cbrt(t) else (24389.0 / 27 * t + 16) / 116
    private fun fi(t: Double) = if (t * t * t > 216.0 / 24389) t * t * t else (116 * t - 16) / (24389.0 / 27)

    private fun toLab(color: Int): DoubleArray {
        val r = lin(Color.red(color)); val g = lin(Color.green(color)); val b = lin(Color.blue(color))
        val x = 0.4124 * r + 0.3576 * g + 0.1805 * b
        val y = 0.2126 * r + 0.7152 * g + 0.0722 * b
        val z = 0.0193 * r + 0.1192 * g + 0.9505 * b
        val fx = f(x / XN); val fy = f(y / YN); val fz = f(z / ZN)
        return doubleArrayOf(116 * fy - 16, 500 * (fx - fy), 200 * (fy - fz))
    }

    private fun fromLab(l: Double, a: Double, b: Double): Int {
        val fy = (l + 16) / 116
        val x = XN * fi(fy + a / 500)
        val y = YN * fi(fy)
        val z = ZN * fi(fy - b / 200)
        val r = 3.2406 * x - 1.5372 * y - 0.4986 * z
        val g = -0.9689 * x + 1.8758 * y + 0.0415 * z
        val bl = 0.0557 * x - 0.2040 * y + 1.0570 * z
        return Color.rgb(delin(r), delin(g), delin(bl))
    }
}
