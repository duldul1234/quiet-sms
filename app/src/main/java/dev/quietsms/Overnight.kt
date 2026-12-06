package dev.quietsms

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock

/**
 * Overnight delete: runs a delete plan in the background with the screen off, as a foreground service with a
 * progress notification. For stores where the phone's database needs ~0.25 s per deleted message, so a big
 * backlog takes many hours. Resumable: Stop (or a reboot) keeps the job name; starting again re-plans and continues.
 *
 * Battery: if started on the charger it pauses when unplugged (for over a minute); otherwise it pauses at
 * [MIN_BATTERY]%. "Plugged in" is read from the charger state, not "charging", because phones that hold the
 * battery at 80% report "not charging" while plugged in.
 */
class OvernightDeleteService : Service() {
    companion object {
        private const val ACTION_START = "dev.quietsms.overnight.START"
        private const val EXTRA_JOB = "job"
        private const val CHANNEL = "overnight"
        private const val NID = 4242
        private const val MIN_BATTERY = 25
        private const val UNPLUG_GRACE_MS = 60_000L
        private const val WAKE_TIMEOUT_MS = 60 * 60_000L   // renewed on progress; lapses only if a run stalls
        private const val WAKE_RENEW_MS = 10 * 60_000L

        @Volatile var running = false; private set
        @Volatile var stopRequested = false
        @Volatile var done = 0; private set
        @Volatile var total = 0; private set
        @Volatile var startedAt = 0L; private set
        @Volatile var job = ""; private set

        fun start(ctx: Context, job: String) {
            ctx.startForegroundService(Intent(ctx, OvernightDeleteService::class.java).setAction(ACTION_START).putExtra(EXTRA_JOB, job))
        }

        fun ratePerSec(): Double {
            val secs = (SystemClock.elapsedRealtime() - startedAt) / 1000.0
            return if (secs > 0 && done > 0) done / secs else 0.0
        }

        fun ensureChannel(ctx: Context) {
            ctx.getSystemService(NotificationManager::class.java)
                .createNotificationChannel(NotificationChannel(CHANNEL, "Overnight delete", NotificationManager.IMPORTANCE_LOW))
        }
    }

    private enum class Pause { NONE, UNPLUGGED, LOW_BATTERY }

    private var wake: PowerManager.WakeLock? = null
    private var lastWakeRenew = 0L
    private var lastNotify = 0L
    private var lastLog = 0L
    private var startedPlugged = false
    private var unpluggedSince = 0L
    @Volatile private var pause = Pause.NONE

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Must go foreground promptly after startForegroundService, whatever happens next.
        ensureChannel(this)
        goForeground(if (running) progressNotification() else build("Counting messages…", 0, 0, indeterminate = true))
        val j = intent?.getStringExtra(EXTRA_JOB)
        if (running) return START_NOT_STICKY
        if (intent?.action != ACTION_START || j.isNullOrEmpty()) { stopSelf(); return START_NOT_STICKY }
        begin(j)
        return START_NOT_STICKY
    }

    private fun goForeground(n: Notification) {
        if (Build.VERSION.SDK_INT >= 34) startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(NID, n)
    }

    private fun begin(j: String) {
        val s = Settings(this)
        s.overnightJob = j
        job = j; running = true; stopRequested = false; done = 0; total = 0; startedAt = SystemClock.elapsedRealtime()
        pause = Pause.NONE
        val (plugged, pct) = power()
        startedPlugged = plugged
        unpluggedSince = 0L
        // CPU stays on with the screen off. Renewed as batches finish, so a stalled run can't hold it for long.
        wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "QuietSMS:overnight")
            .apply { setReferenceCounted(false); acquire(WAKE_TIMEOUT_MS) }
        lastWakeRenew = SystemClock.elapsedRealtime()
        Diag.log("overnight start: ${SmsRepo.labelFor(s, j)}; plugged=$plugged, battery=$pct%")
        SmsRepo.bulk.execute {
            var deleted = 0
            var failed = false
            var planned = 0
            try {
                val plan = Diag.timed("overnight plan") { SmsRepo.planFor(this, s, j) }
                planned = plan.total
                total = planned
                startedAt = SystemClock.elapsedRealtime()
                if (planned > 0 && !shouldStop()) {
                    deleted = SmsRepo.execute(this, plan, progress = { d, t -> onProgress(d, t) }, cancelled = { shouldStop() })
                }
                if (deleted > 0) { if (j == SmsRepo.JOB_CLEANUP) s.recordCleanup(deleted) else s.recordDeleted(deleted) }
            } catch (e: Exception) {
                failed = true
                Diag.error("overnight", e)
            } finally {
                val finished = !failed && !stopRequested && pause == Pause.NONE
                if (finished) s.overnightJob = ""
                Diag.log("overnight end: deleted $deleted of $planned; finished=$finished, stopped=$stopRequested, pause=$pause, failed=$failed")
                wake?.let { if (it.isHeld) it.release() }
                wake = null
                running = false
                SmsRepo.cache = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                val left = maxOf(0, planned - deleted)
                val resume = "⋮ → Overnight delete → Resume continues."
                val text = when {
                    failed -> "Stopped by an error after deleting $deleted. Settings → Diagnostics has details. $resume"
                    pause == Pause.UNPLUGGED -> "Paused because the phone was unplugged, after deleting $deleted ($left left). $resume"
                    pause == Pause.LOW_BATTERY -> "Paused at $MIN_BATTERY% battery after deleting $deleted ($left left). Plug in, then $resume"
                    stopRequested -> "Stopped after deleting $deleted ($left left). $resume"
                    planned == 0 -> "Nothing to delete."
                    else -> "Done: deleted $deleted messages."
                }
                getSystemService(NotificationManager::class.java).notify(NID + 1, build(text, 0, 0, ongoing = false))
                stopSelf()
            }
        }
    }

    /** Charger state and battery %, from the sticky battery broadcast (no receiver registered). */
    private fun power(): Pair<Boolean, Int> {
        val i = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val plugged = (i?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        val level = i?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = i?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        return plugged to (if (level >= 0 && scale > 0) level * 100 / scale else -1)
    }

    /** Checked between batches. */
    private fun shouldStop(): Boolean {
        if (stopRequested) return true
        val (plugged, pct) = power()
        val now = SystemClock.elapsedRealtime()
        if (plugged) { unpluggedSince = 0L; return false }
        if (startedPlugged) {
            // Ignore a wiggled cable; a minute off the charger means the phone was picked up.
            if (unpluggedSince == 0L) unpluggedSince = now
            if (now - unpluggedSince >= UNPLUG_GRACE_MS) { pause = Pause.UNPLUGGED; return true }
        }
        if (pct in 0 until MIN_BATTERY) { pause = Pause.LOW_BATTERY; return true }
        return false
    }

    private fun onProgress(d: Int, t: Int) {
        done = d
        val now = SystemClock.elapsedRealtime()
        if (now - lastWakeRenew >= WAKE_RENEW_MS) {
            lastWakeRenew = now
            wake?.acquire(WAKE_TIMEOUT_MS) // not reference-counted: this just pushes the timeout out
        }
        if (now - lastNotify >= 5_000) {
            lastNotify = now
            getSystemService(NotificationManager::class.java).notify(NID, progressNotification())
        }
        if (now - lastLog >= 10 * 60_000) {
            lastLog = now
            Diag.log("overnight progress: $d of $t, ${"%.2f".format(ratePerSec())}/s")
        }
    }

    private fun progressNotification(): Notification {
        val d = done
        val t = total
        if (t == 0) return build("Counting messages…", 0, 0, indeterminate = true)
        val rate = ratePerSec()
        val left = if (rate > 0) ((t - d) / rate).toLong() else -1L
        return build("Deleted $d of $t · ${"%.1f".format(rate)}/s · ${eta(left)}", d, t)
    }

    private fun eta(secs: Long): String = when {
        secs < 0 -> "estimating"
        secs < 5400 -> "about ${secs / 60} min left"
        secs < 48 * 3600 -> "about ${secs / 3600} h left"
        else -> "about ${secs / 86400} days left"
    }

    private fun build(text: String, d: Int, t: Int, indeterminate: Boolean = false, ongoing: Boolean = true): Notification {
        val open = PendingIntent.getActivity(
            this, NID, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val b = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_msg)
            .setContentTitle(if (ongoing) "Overnight delete running" else "Overnight delete")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)
            .setCategory(Notification.CATEGORY_PROGRESS)
        if (ongoing) {
            b.setProgress(maxOf(t, 1), d, indeterminate)
            val stop = PendingIntent.getBroadcast(
                this, NID, Intent(this, NotificationActionReceiver::class.java).setAction(NotificationActionReceiver.STOP_OVERNIGHT),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            b.addAction(Notification.Action.Builder(null as Icon?, "Stop", stop).build())
        }
        return b.build()
    }

    override fun onDestroy() {
        // If the system ends the service early, stop the loop after the current batch.
        if (running) stopRequested = true
        super.onDestroy()
    }
}
