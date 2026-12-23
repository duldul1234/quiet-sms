package dev.quietsms

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.widget.Toast

object Notifier {
    private const val CH_OTP = "otp"
    private const val CH_MSG = "messages"

    fun id(address: String?) = Sender.key(address).hashCode()

    fun ensureChannels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_OTP, "OTP codes", NotificationManager.IMPORTANCE_HIGH))
        nm.createNotificationChannel(NotificationChannel(CH_MSG, "Unmuted senders", NotificationManager.IMPORTANCE_HIGH))
    }

    /** Would a message notification actually appear? False if notifications are denied or the channel is turned off. */
    fun canPost(ctx: Context, otp: Boolean): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return false
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (!nm.areNotificationsEnabled()) return false
        ensureChannels(ctx)
        val ch = nm.getNotificationChannel(if (otp) CH_OTP else CH_MSG)
        return ch == null || ch.importance != NotificationManager.IMPORTANCE_NONE
    }

    /** Call off the main thread (contact lookup). */
    fun show(ctx: Context, address: String, body: String, otp: String?, msgUri: Uri?) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        ensureChannels(ctx)
        val settings = Settings(ctx)
        val id = id(address)
        val name = Contacts.label(ctx, address)
        val channel = if (otp != null) CH_OTP else CH_MSG
        val open = PendingIntent.getActivity(
            ctx, id,
            Intent(ctx, ThreadActivity::class.java).putExtra("address", address).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val b = Notification.Builder(ctx, channel)
            .setSmallIcon(R.drawable.ic_stat_msg)
            .setContentTitle(if (otp != null) "$otp  ·  $name" else name)
            .setContentText(body)
            // Conversation style: Android Auto only shows messaging notifications built this way.
            .setStyle(messaging(name, address, body))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setShowWhen(true)
        // Scam shield: flag it right on the notification.
        if (Scam.warning(address, body, Contacts.isKnown(ctx, address)) != null) b.setSubText("⚠ Possible scam")
        if (otp != null) {
            b.addAction(action(ctx, id, "Copy $otp", NotificationActionReceiver.COPY, address, otp, msgUri))
            if (msgUri != null) b.addAction(action(ctx, id, "Copy & delete", NotificationActionReceiver.COPY_DELETE, address, otp, msgUri))
            // A code from a person (e.g. someone sharing a delivery PIN) can still be answered.
            if (!Sender.isBusiness(address)) b.addAction(replyAction(ctx, id, address, settings))
            b.setTimeoutAfter(15 * 60_000L) // OTPs are useless after a few minutes
        } else {
            if (!Sender.isBusiness(address)) b.addAction(replyAction(ctx, id, address, settings))
            b.addAction(action(ctx, id, "Mark read", NotificationActionReceiver.MARK_READ, address, null, null,
                semantic = Notification.Action.SEMANTIC_ACTION_MARK_AS_READ))
            b.addAction(action(ctx, id, "Mute sender", NotificationActionReceiver.MUTE, address, null, null))
        }
        if (otp != null && lockScreenShowsAll(ctx)) {
            // PRIVATE would be shown in full with this phone setting, code included. SECRET keeps it off the lock
            // screen; it still rings, and appears in full once the phone is unlocked.
            b.setVisibility(Notification.VISIBILITY_SECRET)
        } else if (otp != null || settings.hideOnLockScreen) {
            b.setVisibility(Notification.VISIBILITY_PRIVATE)
            b.setPublicVersion(
                Notification.Builder(ctx, channel)
                    .setSmallIcon(R.drawable.ic_stat_msg)
                    .setContentTitle(if (otp != null) "OTP received" else "New message")
                    .build()
            )
        }
        ctx.getSystemService(NotificationManager::class.java).notify(id, b.build())
    }

    /**
     * Does the phone show full notification text while locked ("Show sensitive content")? Android ignores our
     * redacted version then. If the setting can't be read, assume it does.
     */
    private fun lockScreenShowsAll(ctx: Context): Boolean = try {
        android.provider.Settings.Secure.getInt(ctx.contentResolver, "lock_screen_allow_private_notifications") != 0
    } catch (e: Exception) { true }

    /** One-message conversation: the sender as a Person (Android Auto shows the name and reads the text aloud). */
    private fun messaging(name: String, address: String, body: String): Notification.Style {
        val now = System.currentTimeMillis()
        return if (Build.VERSION.SDK_INT >= 28) {
            val me = Person.Builder().setName("You").build()
            val sender = Person.Builder().setName(name).setKey(Sender.key(address)).build()
            Notification.MessagingStyle(me)
                .setGroupConversation(false)
                .addMessage(Notification.MessagingStyle.Message(body, now, sender))
        } else {
            @Suppress("DEPRECATION")
            Notification.MessagingStyle("You").addMessage(body, now, name)
        }
    }

    /**
     * Marks Reply / Mark read so Android Auto can run them in the background from the car.
     * Auto reads actions through androidx NotificationCompat, which takes "shows UI" and the
     * semantic action from these extras (and the platform semantic action on Android 9+).
     */
    private fun forCar(b: Notification.Action.Builder, semantic: Int): Notification.Action.Builder {
        if (Build.VERSION.SDK_INT >= 28) b.setSemanticAction(semantic)
        return b.addExtras(Bundle().apply {
            putBoolean("android.support.action.showsUserInterface", false)
            putInt("android.support.action.semanticAction", semantic)
        })
    }

    private fun action(
        ctx: Context, nid: Int, label: String, act: String, address: String, code: String?, uri: Uri?,
        semantic: Int = Notification.Action.SEMANTIC_ACTION_NONE,
    ): Notification.Action {
        val i = Intent(ctx, NotificationActionReceiver::class.java)
            .setAction(act)
            .putExtra("address", address)
            .putExtra("nid", nid)
        if (code != null) i.putExtra("code", code)
        if (uri != null) i.putExtra("uri", uri.toString())
        // Distinct request code per button (actions already differ; this keeps them independent regardless).
        val reqCode = nid * 31 + act.hashCode()
        val pi = PendingIntent.getBroadcast(ctx, reqCode, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val b = Notification.Action.Builder(null as Icon?, label, pi)
        if (semantic != Notification.Action.SEMANTIC_ACTION_NONE) forCar(b, semantic)
        return b.build()
    }

    const val REPLY_KEY = "reply_text"

    /** Inline "Reply" box on the notification. Mutable only because RemoteInput must add the typed text; the target is explicit. */
    private fun replyAction(ctx: Context, nid: Int, address: String, settings: Settings): Notification.Action {
        val i = Intent(ctx, NotificationActionReceiver::class.java)
            .setAction(NotificationActionReceiver.REPLY)
            .putExtra("address", address)
            .putExtra("nid", nid)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
        val pi = PendingIntent.getBroadcast(ctx, nid * 31 + NotificationActionReceiver.REPLY.hashCode(), i, flags)
        // Saved quick replies appear as one-tap choices (tapping one sends it).
        val choices = QuickReplies.parse(settings.quickReplies)
        val input = RemoteInput.Builder(REPLY_KEY).setLabel("Reply")
            .apply { if (choices.isNotEmpty()) setChoices(choices.toTypedArray<CharSequence>()) }
            .build()
        return forCar(
            Notification.Action.Builder(null as Icon?, "Reply", pi).addRemoteInput(input),
            Notification.Action.SEMANTIC_ACTION_REPLY
        ).build()
    }

    fun cancel(ctx: Context, address: String?) =
        ctx.getSystemService(NotificationManager::class.java).cancel(id(address))
}

object Clip {
    fun copy(ctx: Context, text: String, sensitive: Boolean) {
        val clip = ClipData.newPlainText("sms", text)
        if (sensitive) clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
        ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
        if (Build.VERSION.SDK_INT < 33) Toast.makeText(ctx, "Copied", Toast.LENGTH_SHORT).show()
    }
}

/** Handles the buttons on message notifications. */
class NotificationActionReceiver : BroadcastReceiver() {
    companion object {
        const val COPY = "dev.quietsms.action.COPY"
        const val COPY_DELETE = "dev.quietsms.action.COPY_DELETE"
        const val MARK_READ = "dev.quietsms.action.MARK_READ"
        const val MUTE = "dev.quietsms.action.MUTE"
        const val REPLY = "dev.quietsms.action.REPLY"
        const val STOP_OVERNIGHT = "dev.quietsms.action.STOP_OVERNIGHT"
    }

    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action == STOP_OVERNIGHT) {
            OvernightDeleteService.stopRequested = true
            Toast.makeText(ctx, "Stopping after the current batch", Toast.LENGTH_SHORT).show()
            return
        }
        val address = intent.getStringExtra("address").orEmpty()
        // The widget's Copy has no notification to dismiss.
        if (intent.hasExtra("nid")) ctx.getSystemService(NotificationManager::class.java).cancel(intent.getIntExtra("nid", 0))
        when (intent.action) {
            COPY -> {
                intent.getStringExtra("code")?.let { Clip.copy(ctx, it, sensitive = true) }
                // From the widget (msg_id) or a notification (uri): lets "delete after copying" find the message.
                val msgId = intent.getLongExtra("msg_id", -1L).takeIf { it > 0 }
                    ?: intent.getStringExtra("uri")?.let { runCatching { ContentUris.parseId(Uri.parse(it)) }.getOrNull() }
                OtpAutoDelete.copied(ctx, msgId)
            }
            COPY_DELETE -> {
                intent.getStringExtra("code")?.let { Clip.copy(ctx, it, sensitive = true) }
                val uri = intent.getStringExtra("uri")?.let(Uri::parse) ?: return
                background {
                    if (SmsRepo.isDefault(ctx)) ctx.contentResolver.delete(uri, null, null)
                    SmsRepo.cache = null
                    OtpWidget.render(ctx)
                }
            }
            MARK_READ -> background { SmsRepo.markRead(ctx, SmsRepo.threadIdsFor(ctx, address)); SmsRepo.cache = null }
            REPLY -> {
                val text = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(Notifier.REPLY_KEY)?.toString()?.trim()
                if (text.isNullOrEmpty() || address.isEmpty()) return
                if (!SmsRepo.isDefault(ctx)) {
                    Toast.makeText(ctx, "Set Quiet SMS as the default SMS app first", Toast.LENGTH_LONG).show()
                    return
                }
                val subId = Settings(ctx).sendSubId
                background {
                    SmsRepo.send(ctx, address, text, subId)
                    SmsRepo.markRead(ctx, SmsRepo.threadIdsFor(ctx, address))
                    SmsRepo.cache = null
                }
                Toast.makeText(ctx, "Sending to ${Sender.display(address)}", Toast.LENGTH_SHORT).show()
            }
            MUTE -> {
                Settings(ctx).setSilenced(address, true)
                Toast.makeText(ctx, "Muted ${Sender.display(address)}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun background(block: () -> Unit) {
        val pending = goAsync()
        SmsRepo.io.execute {
            try { block() } finally { pending.finish() }
        }
    }
}
