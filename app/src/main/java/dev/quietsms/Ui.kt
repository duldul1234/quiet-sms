package dev.quietsms

import android.content.Context
import android.content.res.ColorStateList
import android.text.format.DateUtils
import android.widget.TextView
import java.util.Calendar

object Fmt {
    private const val DAY = 86_400_000L

    /** List timestamps like Google Messages: time today, weekday this week, otherwise date. */
    fun date(ctx: Context, t: Long): String = when {
        DateUtils.isToday(t) -> DateUtils.formatDateTime(ctx, t, DateUtils.FORMAT_SHOW_TIME)
        System.currentTimeMillis() - t < 6 * DAY ->
            DateUtils.formatDateTime(ctx, t, DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_ABBREV_WEEKDAY)
        else -> DateUtils.formatDateTime(ctx, t, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH)
    }

    fun time(ctx: Context, t: Long): String = DateUtils.formatDateTime(ctx, t, DateUtils.FORMAT_SHOW_TIME)

    /** Day separator text in a conversation. */
    fun day(ctx: Context, t: Long): String = when {
        DateUtils.isToday(t) -> "Today"
        DateUtils.isToday(t + DAY) -> "Yesterday"
        else -> DateUtils.formatDateTime(
            ctx, t,
            DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_ALL
        )
    }

    fun sameDay(a: Long, b: Long): Boolean {
        val ca = Calendar.getInstance().apply { timeInMillis = a }
        val cb = Calendar.getInstance().apply { timeInMillis = b }
        return ca.get(Calendar.YEAR) == cb.get(Calendar.YEAR) && ca.get(Calendar.DAY_OF_YEAR) == cb.get(Calendar.DAY_OF_YEAR)
    }
}

/** Coloured initial circles, stable per sender. */
object Avatar {
    private val colors = intArrayOf(
        0xFF1A73E8.toInt(), // blue
        0xFFE8710A.toInt(), // orange
        0xFF188038.toInt(), // green
        0xFFD93025.toInt(), // red
        0xFF9334E6.toInt(), // purple
        0xFF12B5CB.toInt(), // teal
        0xFFE52592.toInt(), // pink
        0xFFF29900.toInt(), // amber
    )

    fun bind(v: TextView, key: String, label: String) {
        v.backgroundTintList = ColorStateList.valueOf(colors[(key.hashCode() and 0x7fffffff) % colors.size])
        val ch = label.firstOrNull { it.isLetterOrDigit() }
        v.text = if (ch == null || ch.isDigit()) "#" else ch.uppercaseChar().toString()
    }
}
