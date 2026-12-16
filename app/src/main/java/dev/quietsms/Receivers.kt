package dev.quietsms

import android.Manifest
import android.app.Activity
import android.app.Service
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Telephony
import android.provider.Telephony.Sms
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.widget.Toast
import java.util.concurrent.TimeUnit

/** Incoming SMS. Runs only when a message arrives; nothing stays in memory afterwards. */
class SmsDeliverReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_DELIVER_ACTION) return
        val parts = Telephony.Sms.Intents.getMessagesFromIntent(intent)
        if (parts.isNullOrEmpty()) return
        val first = parts[0]
        val address = first.displayOriginatingAddress ?: first.originatingAddress ?: return
        val body = parts.joinToString("") { it.displayMessageBody.orEmpty() }
        val subId = intent.getIntExtra(SubscriptionManager.EXTRA_SUBSCRIPTION_INDEX, intent.getIntExtra("subscription", -1))

        val settings = Settings(ctx)
        val code = Otp.find(body)

        // Blocked senders: never stored, no notification.
        if (settings.isBlocked(address)) {
            settings.recordDiscarded()
            return
        }

        // Discard rules: the message is never stored. They never apply to OTPs.
        if (code == null && (
                (settings.discardPromo && Sender.category(address) == 'P') ||
                    Settings.containsAny(body, settings.discardWords))
        ) {
            settings.recordDiscarded()
            return
        }

        val forceNotify = Settings.containsAny(body, settings.notifyWords)
        // Clipboard on the main thread, before going async.
        if (code != null && settings.autoCopyOtp) Clip.copy(ctx, code, sensitive = true)

        val pending = goAsync()
        SmsRepo.io.execute {
            try {
                // Saved in contacts? (null for business senders or without contacts access.) Cached contact book.
                val known = Contacts.isKnown(ctx, address)
                // Suspected spam (never an OTP): discarded if the user chose that, otherwise stored silently.
                val spam = code == null && Spam.suspected(address, body, settings.spamWords, known)
                if (spam && settings.discardSpam) {
                    settings.recordDiscarded()
                    return@execute
                }
                val wanted = Alerts.notifies(
                    silenced = settings.isSilenced(address, known), otp = code != null, notifyOtp = settings.notifyOtp,
                    forced = forceNotify, spam = spam,
                )
                // If Android would block the notification (permission or channel off), treat it as skipped too.
                val show = wanted && Notifier.canPost(ctx, otp = code != null)
                // Every message that gets no notification is stored as already-read: no badge, nothing to clear later.
                val uri = SmsRepo.insertIncoming(ctx, address, body, first.timestampMillis, subId, first.serviceCenterAddress, read = !show)
                // Any notification that carries a code gets the Copy / Copy & delete buttons.
                if (show) Notifier.show(ctx, address, body, code, uri)
                if (code != null) {
                    // Auto-copied on arrival counts as copied for "delete after copying".
                    if (settings.autoCopyOtp && uri != null) OtpAutoDelete.copied(ctx, runCatching { ContentUris.parseId(uri) }.getOrNull())
                    OtpWidget.render(ctx)
                }
                val kind =when { Sender.isBusiness(address) -> "business"; known == true -> "contact"; known == false -> "unknown"; else -> "personal" }
                Diag.log("sms in: $kind, otp=${code != null}, spam=$spam, notified=$show" +
                    (if (wanted && !show) " (notifications blocked)" else "") + ", stored=${uri != null}")
                CleanupJob.schedule(ctx)
            } catch (e: Exception) {
                Diag.error("sms receive", e)
            } finally {
                pending.finish()
            }
        }
    }
}

/** MMS is intentionally not downloaded (transactional use only). Required to exist for the SMS role. */
class MmsReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) = Unit
}

/** Marks an outgoing message as sent or failed. */
class SmsSentReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val uri = intent.data ?: return
        val type = if (resultCode == Activity.RESULT_OK) Sms.MESSAGE_TYPE_SENT else Sms.MESSAGE_TYPE_FAILED
        val pending = goAsync()
        SmsRepo.io.execute {
            try {
                ctx.contentResolver.update(uri, ContentValues().apply { put(Sms.TYPE, type) }, null, null)
            } finally {
                pending.finish()
            }
        }
    }
}

/** "Reply with message" from the incoming-call screen. Required for the SMS role. */
class HeadlessSmsSendService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == TelephonyManager.ACTION_RESPOND_VIA_MESSAGE) {
            val text = intent.getStringExtra(Intent.EXTRA_TEXT)
            val address = intent.data?.schemeSpecificPart?.substringBefore('?')?.split(',', ';')?.firstOrNull()
            if (!text.isNullOrBlank() && !address.isNullOrBlank()) {
                val subId = Settings(this).sendSubId
                SmsRepo.io.execute { SmsRepo.send(this, address, text, subId) }
            }
        }
        stopSelf(startId)
        return START_NOT_STICKY
    }
}

/** Daily cleanup while the phone is idle (screen off, unused). Batched and interruptible, so the cost is tiny. */
class CleanupJob : JobService() {
    @Volatile private var stopped = false

    override fun onStartJob(params: JobParameters): Boolean {
        stopped = false
        // An overnight delete already owns the write thread and does the same work; try again tomorrow.
        if (OvernightDeleteService.running) { Diag.log("cleanup job skipped: overnight delete running"); return false }
        SmsRepo.bulk.execute {
            Diag.log("cleanup job start")
            try {
                SmsRepo.cleanup(this, Settings(this)) { stopped }
            } catch (e: Exception) {
                Diag.error("cleanup job", e)
            } finally {
                Diag.log("cleanup job end (interrupted=$stopped)")
                if (!stopped) jobFinished(params, false)
            }
        }
        return true
    }

    /** Charger unplugged or phone in use: stop after the current batch; the next run continues. */
    override fun onStopJob(params: JobParameters): Boolean {
        stopped = true
        return true
    }

    companion object {
        // ID 1 required charging + idle, which rarely coincide; ID 2 needs idle only (screen off, phone unused).
        private const val OLD_ID = 1
        private const val ID = 2

        fun schedule(ctx: Context) {
            val js = ctx.getSystemService(JobScheduler::class.java)
            if (js.getPendingJob(OLD_ID) != null) js.cancel(OLD_ID)
            if (js.getPendingJob(ID) != null) return
            js.schedule(
                JobInfo.Builder(ID, ComponentName(ctx, CleanupJob::class.java))
                    .setPeriodic(TimeUnit.DAYS.toMillis(1))
                    .setRequiresDeviceIdle(true)
                    .setPersisted(true)
                    .build()
            )
        }
    }
}

/** Quick Settings tile: copies the most recent OTP (last 15 min). Requires the device to be unlocked. */
class OtpTileService : TileService() {
    override fun onStartListening() {
        val t = qsTile ?: return
        t.state = Tile.STATE_INACTIVE
        t.label = "Latest OTP"
        t.updateTile()
    }

    override fun onClick() {
        if (isLocked) unlockAndRun { copyLatest() } else copyLatest()
    }

    private fun copyLatest() {
        SmsRepo.io.execute {
            val hit = if (checkSelfPermission(Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED)
                SmsRepo.latestOtpHit(this, 15 * 60_000L) else null
            if (hit != null) OtpAutoDelete.copied(this, hit.id)
            Handler(Looper.getMainLooper()).post {
                if (hit == null) {
                    Toast.makeText(this, "No OTP in the last 15 minutes", Toast.LENGTH_SHORT).show()
                } else {
                    Clip.copy(this, hit.code, sensitive = true)
                    Toast.makeText(this, "Copied OTP from ${Sender.display(hit.address)}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
}
