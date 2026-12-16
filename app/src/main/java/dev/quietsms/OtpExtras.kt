package dev.quietsms

import android.Manifest
import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.widget.RemoteViews

/**
 * Home-screen widget: the newest code from the last 15 minutes, tap to copy. Updates when an OTP arrives
 * and clears itself when the code is stale (one inexact, non-waking alarm). No polling.
 */
class OtpWidget : AppWidgetProvider() {
    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        val pending = goAsync()
        SmsRepo.reader.execute {
            try { render(ctx) } catch (e: Exception) { Diag.error("otp widget", e) } finally { pending.finish() }
        }
    }

    companion object {
        private const val WINDOW_MS = 15 * 60_000L

        private fun ids(ctx: Context): IntArray =
            AppWidgetManager.getInstance(ctx).getAppWidgetIds(ComponentName(ctx, OtpWidget::class.java))

        /** Redraws all widgets. Call off the main thread (reads the SMS store). Cheap no-op without widgets. */
        fun render(ctx: Context) {
            val app = ctx.applicationContext
            val ids = ids(app)
            if (ids.isEmpty()) return
            val s = Settings(app)
            val v = RemoteViews(app.packageName, R.layout.widget_otp)
            val openApp = PendingIntent.getActivity(
                app, 7002, Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val hit = if (s.appLock || app.checkSelfPermission(Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) null
            else try { SmsRepo.latestOtpHit(app, WINDOW_MS) } catch (e: Exception) { null }
            when {
                s.appLock -> {
                    v.setTextViewText(R.id.widget_code, "Locked")
                    v.setTextViewText(R.id.widget_from, "App lock is on: open Quiet SMS")
                    v.setOnClickPendingIntent(R.id.widget_root, openApp)
                }
                hit != null -> {
                    v.setTextViewText(R.id.widget_code, hit.code)
                    v.setTextViewText(R.id.widget_from, "${Sender.display(hit.address)} · tap to copy")
                    val copy = Intent(app, NotificationActionReceiver::class.java)
                        .setAction(NotificationActionReceiver.COPY)
                        .putExtra("code", hit.code)
                        .putExtra("msg_id", hit.id)
                    v.setOnClickPendingIntent(
                        R.id.widget_root,
                        PendingIntent.getBroadcast(app, 7001, copy, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                    )
                    scheduleRefresh(app, ids, hit.date + WINDOW_MS + 1000)
                }
                else -> {
                    v.setTextViewText(R.id.widget_code, "No code")
                    v.setTextViewText(R.id.widget_from, "Codes from the last 15 min show here")
                    v.setOnClickPendingIntent(R.id.widget_root, openApp)
                }
            }
            AppWidgetManager.getInstance(app).updateAppWidget(ids, v)
        }

        /** Non-waking, inexact: the widget clears the next time the phone is awake after the code goes stale. */
        private fun scheduleRefresh(ctx: Context, ids: IntArray, at: Long) {
            val i = Intent(ctx, OtpWidget::class.java)
                .setAction(AppWidgetManager.ACTION_APPWIDGET_UPDATE)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, ids)
            val pi = PendingIntent.getBroadcast(ctx, 7003, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            ctx.getSystemService(AlarmManager::class.java).set(AlarmManager.RTC, at, pi)
        }
    }
}

/**
 * Optional: once an OTP's code has been copied, delete that message 10 minutes later. Never deletes a
 * message from a kept sender, or one that no longer looks like an OTP. Queue lives in private prefs;
 * one inexact, non-waking alarm runs it, and opening the app also runs anything overdue.
 */
object OtpAutoDelete {
    private const val DELAY_MS = 10 * 60_000L
    private const val PREFS = "otp_delete_queue"
    private const val KEY = "queue"

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Call after a code from SMS [msgId] was copied. Does nothing unless the setting is on. */
    fun copied(ctx: Context, msgId: Long?) {
        if (msgId == null || msgId <= 0 || !Settings(ctx).deleteCopiedOtp) return
        synchronized(this) {
            val q = queue(ctx).filterKeys { it != msgId } + (msgId to System.currentTimeMillis() + DELAY_MS)
            save(ctx, q)
        }
        schedule(ctx)
    }

    /** Deletes overdue entries. Call off the main thread. */
    fun runDue(ctx: Context) {
        val now = System.currentTimeMillis()
        val due: List<Long>
        synchronized(this) {
            val q = queue(ctx)
            if (q.isEmpty()) return
            due = q.filterValues { it <= now }.keys.toList()
            if (due.isEmpty()) { schedule(ctx); return }
            save(ctx, q - due.toSet())
        }
        val s = Settings(ctx)
        var deleted = 0
        if (SmsRepo.isDefault(ctx)) {
            for (id in due) {
                val (address, body) = SmsRepo.messageById(ctx, id) ?: continue
                if (s.isKept(address) || Otp.find(body) == null) continue
                deleted += SmsRepo.deleteMessage(ctx, id)
            }
        }
        if (deleted > 0) {
            s.recordDeleted(deleted)
            SmsRepo.cache = null
            OtpWidget.render(ctx)
        }
        Diag.log("copied OTPs auto-deleted: $deleted of ${due.size}")
        schedule(ctx)
    }

    private fun schedule(ctx: Context) {
        val next = queue(ctx).values.minOrNull() ?: return
        val pi = PendingIntent.getBroadcast(
            ctx, 7004, Intent(ctx, OtpDeleteReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        ctx.getSystemService(AlarmManager::class.java).set(AlarmManager.RTC, next, pi)
    }

    private fun queue(ctx: Context): Map<Long, Long> =
        prefs(ctx).getStringSet(KEY, emptySet()).orEmpty().mapNotNull { e ->
            val (id, due) = e.split(':').takeIf { it.size == 2 } ?: return@mapNotNull null
            (id.toLongOrNull() ?: return@mapNotNull null) to (due.toLongOrNull() ?: return@mapNotNull null)
        }.toMap()

    private fun save(ctx: Context, q: Map<Long, Long>) {
        prefs(ctx).edit().putStringSet(KEY, q.map { "${it.key}:${it.value}" }.toSet()).apply()
    }
}

/** Alarm target for [OtpAutoDelete]. Not exported. */
class OtpDeleteReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val pending = goAsync()
        SmsRepo.io.execute {
            try { OtpAutoDelete.runDue(ctx) } catch (e: Exception) { Diag.error("otp auto-delete", e) } finally { pending.finish() }
        }
    }
}
