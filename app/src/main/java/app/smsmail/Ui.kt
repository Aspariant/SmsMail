package app.smsmail

import android.app.Activity
import android.widget.Toast
import java.text.DateFormat
import java.util.Calendar
import java.util.Date

/** Formatting helpers shared by the screens. The views themselves come from [Kit]. */
object Ui {
    /** "14:05" today, otherwise a short date. */
    fun shortTime(t: Long): String {
        val now = Calendar.getInstance()
        val then = Calendar.getInstance().apply { timeInMillis = t }
        return when {
            now.get(Calendar.YEAR) == then.get(Calendar.YEAR) &&
                now.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR) ->
                DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(t))
            else -> DateFormat.getDateInstance(DateFormat.SHORT).format(Date(t))
        }
    }

    fun fullTime(t: Long): String = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(t))

    fun toast(a: Activity, s: String) = Toast.makeText(a, s, Toast.LENGTH_SHORT).show()

    /** Same phone number, ignoring formatting (+966 5… vs 05…). */
    fun sameNumber(a: String, b: String): Boolean {
        if (a == b) return true
        val x = a.filter { it.isDigit() }; val y = b.filter { it.isDigit() }
        return x.length >= 7 && y.length >= 7 && x.takeLast(7) == y.takeLast(7)
    }
}
