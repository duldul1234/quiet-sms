package dev.quietsms

import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Telephony
import android.provider.Telephony.Sms
import android.telephony.SmsManager
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class Conversation(
    val key: String,
    val address: String,
    val snippet: String,
    val date: Long,
    val silenced: Boolean,
    val kept: Boolean,
) {
    val threadIds = LinkedHashSet<Long>()
    var count = 0
    var unread = 0
    var name: String? = null
    val displayName: String get() = name ?: Sender.display(address)
}

class Msg(val id: Long, val body: String, val date: Long, val type: Int, val read: Boolean, val subId: Int)

class SearchHit(val address: String, val body: String, val date: Long)

/** All access to the system SMS store. Only the default SMS app may write. */
object SmsRepo {
    val io: ExecutorService = Executors.newSingleThreadExecutor()
    const val THREAD_LIMIT = 500

    private val URI: Uri = Sms.CONTENT_URI
    private val THREADS_URI: Uri = Uri.parse("content://mms-sms/conversations?simple=true")
    private val CANONICAL_URI: Uri = Uri.parse("content://mms-sms/canonical-addresses")
    private const val HOUR = 3_600_000L
    private const val DAY = 24 * HOUR

    fun isDefault(ctx: Context) = Telephony.Sms.getDefaultSmsPackage(ctx) == ctx.packageName

    // ---------------------------------------------------------------- conversations

    /** Conversations grouped by sender key, newest first. Uses the small threads table; falls back to a full scan. */
    fun conversations(ctx: Context, settings: Settings): List<Conversation> =
        try {
            conversationsFast(ctx, settings)
        } catch (e: Exception) {
            conversationsSlow(ctx, settings)
        }

    private fun canonical(ctx: Context): Map<Long, String> {
        val m = HashMap<Long, String>()
        ctx.contentResolver.query(CANONICAL_URI, arrayOf("_id", "address"), null, null, null)?.use { c ->
            while (c.moveToNext()) c.getString(1)?.let { m[c.getLong(0)] = it }
        } ?: throw IllegalStateException("canonical addresses unavailable")
        return m
    }

    private fun firstRecipient(ids: String?, addrs: Map<Long, String>): String? =
        ids?.trim()?.split(' ')?.firstOrNull()?.toLongOrNull()?.let { addrs[it] }

    private fun conversationsFast(ctx: Context, settings: Settings): List<Conversation> {
        val addrs = canonical(ctx)
        val kept = settings.keptKeys
        val byKey = LinkedHashMap<String, Conversation>()
        ctx.contentResolver.query(
            THREADS_URI, arrayOf("_id", "date", "message_count", "recipient_ids", "snippet", "read"),
            null, null, "date DESC"
        )?.use { c ->
            while (c.moveToNext()) {
                val count = c.getInt(2)
                if (count == 0) continue
                val address = firstRecipient(c.getString(3), addrs) ?: continue
                val key = Sender.key(address)
                val conv = byKey.getOrPut(key) {
                    Conversation(key, address, c.getString(4).orEmpty(), c.getLong(1), settings.isSilenced(address), key in kept)
                }
                conv.threadIds.add(c.getLong(0))
                conv.count += count
                if (c.getInt(5) == 0) conv.unread++
            }
        } ?: throw IllegalStateException("threads unavailable")
        return byKey.values.toList()
    }

    private fun conversationsSlow(ctx: Context, settings: Settings): List<Conversation> {
        val kept = settings.keptKeys
        val byKey = LinkedHashMap<String, Conversation>()
        ctx.contentResolver.query(
            URI, arrayOf(Sms.THREAD_ID, Sms.ADDRESS, Sms.BODY, Sms.DATE, Sms.READ, Sms.TYPE),
            null, null, "${Sms.DATE} DESC"
        )?.use { c ->
            while (c.moveToNext()) {
                val address = c.getString(1) ?: continue
                val key = Sender.key(address)
                val conv = byKey.getOrPut(key) {
                    Conversation(key, address, c.getString(2).orEmpty(), c.getLong(3), settings.isSilenced(address), key in kept)
                }
                conv.threadIds.add(c.getLong(0))
                conv.count++
                if (c.getInt(4) == 0 && c.getInt(5) == Sms.MESSAGE_TYPE_INBOX) conv.unread++
            }
        }
        return byKey.values.toList()
    }

    /** All thread ids whose address maps to the same sender key. */
    fun threadIdsFor(ctx: Context, address: String): LongArray {
        val key = Sender.key(address)
        val ids = LinkedHashSet<Long>()
        try {
            val canon = canonical(ctx).filterValues { Sender.key(it) == key }.keys.map { it.toString() }.toSet()
            if (canon.isNotEmpty()) {
                ctx.contentResolver.query(THREADS_URI, arrayOf("_id", "recipient_ids"), null, null, null)?.use { c ->
                    while (c.moveToNext()) {
                        val r = c.getString(1)?.trim()?.split(' ') ?: continue
                        if (r.size == 1 && r[0] in canon) ids.add(c.getLong(0))
                    }
                }
            }
        } catch (e: Exception) {
            ctx.contentResolver.query(URI, arrayOf(Sms.THREAD_ID, Sms.ADDRESS), null, null, null)?.use { c ->
                while (c.moveToNext()) if (Sender.key(c.getString(1)) == key) ids.add(c.getLong(0))
            }
        }
        if (ids.isEmpty() && address.isNotBlank()) ids.add(Telephony.Threads.getOrCreateThreadId(ctx, address))
        return ids.toLongArray()
    }

    private fun inThreads(ids: LongArray) = "${Sms.THREAD_ID} IN (${ids.joinToString(",")})"

    /** Newest [THREAD_LIMIT] messages, returned oldest-first. */
    fun messages(ctx: Context, threadIds: LongArray): List<Msg> {
        if (threadIds.isEmpty()) return emptyList()
        val out = ArrayList<Msg>()
        ctx.contentResolver.query(
            URI, arrayOf(Sms._ID, Sms.BODY, Sms.DATE, Sms.TYPE, Sms.READ, Sms.SUBSCRIPTION_ID),
            inThreads(threadIds), null, "${Sms.DATE} DESC"
        )?.use { c ->
            while (out.size < THREAD_LIMIT && c.moveToNext()) {
                out.add(Msg(c.getLong(0), c.getString(1).orEmpty(), c.getLong(2), c.getInt(3), c.getInt(4) != 0, c.getInt(5)))
            }
        }
        out.reverse()
        return out
    }

    fun markRead(ctx: Context, threadIds: LongArray) {
        if (threadIds.isEmpty() || !isDefault(ctx)) return
        val v = ContentValues().apply { put(Sms.READ, 1); put(Sms.SEEN, 1) }
        ctx.contentResolver.update(URI, v, "${inThreads(threadIds)} AND ${Sms.READ} = 0", null)
    }

    // ---------------------------------------------------------------- write

    fun insertIncoming(ctx: Context, address: String, body: String, sentAt: Long, subId: Int, sc: String?, read: Boolean): Uri? {
        val v = ContentValues().apply {
            put(Sms.ADDRESS, address)
            put(Sms.BODY, body)
            put(Sms.DATE, System.currentTimeMillis())
            put(Sms.DATE_SENT, sentAt)
            put(Sms.READ, if (read) 1 else 0)
            put(Sms.SEEN, if (read) 1 else 0)
            if (subId >= 0) put(Sms.SUBSCRIPTION_ID, subId)
            if (sc != null) put(Sms.SERVICE_CENTER, sc)
        }
        return ctx.contentResolver.insert(Sms.Inbox.CONTENT_URI, v)
    }

    @Suppress("DEPRECATION")
    private fun smsManager(ctx: Context, subId: Int): SmsManager {
        if (Build.VERSION.SDK_INT >= 31) {
            val base = ctx.getSystemService(SmsManager::class.java)
            return if (subId >= 0) base.createForSubscriptionId(subId) else base
        }
        return if (subId >= 0) SmsManager.getSmsManagerForSubscriptionId(subId) else SmsManager.getDefault()
    }

    fun send(ctx: Context, address: String, text: String, subId: Int = -1) {
        val v = ContentValues().apply {
            put(Sms.ADDRESS, address); put(Sms.BODY, text)
            put(Sms.DATE, System.currentTimeMillis()); put(Sms.READ, 1); put(Sms.SEEN, 1)
            if (subId >= 0) put(Sms.SUBSCRIPTION_ID, subId)
        }
        val uri = ctx.contentResolver.insert(Sms.Outbox.CONTENT_URI, v)
        try {
            val sm = smsManager(ctx, subId)
            val parts = sm.divideMessage(text)
            val sentPi = PendingIntent.getBroadcast(
                ctx, 0, Intent(ctx, SmsSentReceiver::class.java).setData(uri),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val sent = ArrayList<PendingIntent?>(parts.size).apply { for (i in parts.indices) add(if (i == parts.size - 1) sentPi else null) }
            sm.sendMultipartTextMessage(address, null, parts, sent, null)
        } catch (e: Exception) {
            if (uri != null) ctx.contentResolver.update(uri, ContentValues().apply { put(Sms.TYPE, Sms.MESSAGE_TYPE_FAILED) }, null, null)
        }
    }

    fun deleteThreads(ctx: Context, threadIds: LongArray): Int =
        if (threadIds.isEmpty()) 0 else ctx.contentResolver.delete(URI, inThreads(threadIds), null)

    fun deleteMessage(ctx: Context, id: Long): Int =
        ctx.contentResolver.delete(URI, "${Sms._ID} = ?", arrayOf(id.toString()))

    fun deleteIds(ctx: Context, ids: List<Long>): Int =
        ids.chunked(500).sumOf { chunk -> ctx.contentResolver.delete(URI, "${Sms._ID} IN (${chunk.joinToString(",")})", null) }

    /** Deletes every message from currently silenced senders, except kept senders and locked messages. */
    fun deleteSilenced(ctx: Context, settings: Settings): Int {
        val kept = settings.keptKeys
        val ids = ArrayList<Long>()
        ctx.contentResolver.query(URI, arrayOf(Sms._ID, Sms.ADDRESS), "${Sms.LOCKED} = 0", null, null)?.use { c ->
            while (c.moveToNext()) {
                val a = c.getString(1)
                if (settings.isSilenced(a) && Sender.key(a) !in kept) ids.add(c.getLong(0))
            }
        }
        val n = deleteIds(ctx, ids)
        settings.recordDeleted(n)
        return n
    }

    // ---------------------------------------------------------------- retention

    /** Ids of messages past their retention. Kept senders and locked messages are never included. */
    fun findExpired(ctx: Context, s: Settings): List<Long> {
        val limits = listOf(s.businessDays * DAY, s.otpHours * HOUR, s.personalDays * DAY).filter { it > 0 }
        if (limits.isEmpty()) return emptyList()
        val kept = s.keptKeys
        val now = System.currentTimeMillis()
        val ids = ArrayList<Long>()
        ctx.contentResolver.query(
            URI, arrayOf(Sms._ID, Sms.ADDRESS, Sms.BODY, Sms.DATE),
            "${Sms.DATE} < ? AND ${Sms.LOCKED} = 0", arrayOf((now - limits.min()).toString()), null
        )?.use { c ->
            while (c.moveToNext()) {
                val address = c.getString(1)
                if (Sender.key(address) in kept) continue
                val business = Sender.isBusiness(address)
                val limit = when {
                    business && s.otpHours > 0 && Otp.find(c.getString(2)) != null -> s.otpHours * HOUR
                    business -> s.businessDays * DAY
                    else -> s.personalDays * DAY
                }
                if (limit > 0 && c.getLong(3) < now - limit) ids.add(c.getLong(0))
            }
        }
        return ids
    }

    fun cleanup(ctx: Context, s: Settings): Int {
        if (!isDefault(ctx)) return 0
        val n = deleteIds(ctx, findExpired(ctx, s))
        s.recordCleanup(n)
        return n
    }

    // ---------------------------------------------------------------- search / OTP / export

    fun search(ctx: Context, query: String, limit: Int = 200): List<SearchHit> {
        val esc = query.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
        val out = ArrayList<SearchHit>()
        ctx.contentResolver.query(
            URI, arrayOf(Sms.ADDRESS, Sms.BODY, Sms.DATE),
            "${Sms.BODY} LIKE ? ESCAPE '\\'", arrayOf("%$esc%"), "${Sms.DATE} DESC"
        )?.use { c ->
            while (out.size < limit && c.moveToNext()) out.add(SearchHit(c.getString(0).orEmpty(), c.getString(1).orEmpty(), c.getLong(2)))
        }
        return out
    }

    /** Most recent OTP received within [withinMs]: (code, sender address). */
    fun latestOtp(ctx: Context, withinMs: Long): Pair<String, String>? {
        ctx.contentResolver.query(
            URI, arrayOf(Sms.ADDRESS, Sms.BODY),
            "${Sms.DATE} > ? AND ${Sms.TYPE} = ${Sms.MESSAGE_TYPE_INBOX}",
            arrayOf((System.currentTimeMillis() - withinMs).toString()), "${Sms.DATE} DESC"
        )?.use { c ->
            var scanned = 0
            while (scanned++ < 20 && c.moveToNext()) {
                val code = Otp.find(c.getString(1)) ?: continue
                return code to c.getString(0).orEmpty()
            }
        }
        return null
    }

    /** Writes messages as tab-separated text. [keys] = only these sender keys; null = everything. */
    fun export(ctx: Context, out: OutputStream, keys: Set<String>?): Int {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        val w = out.bufferedWriter()
        var n = 0
        w.write("date\tdirection\tsender\tmessage\n")
        ctx.contentResolver.query(URI, arrayOf(Sms.ADDRESS, Sms.BODY, Sms.DATE, Sms.TYPE), null, null, "${Sms.DATE} ASC")?.use { c ->
            while (c.moveToNext()) {
                val a = c.getString(0).orEmpty()
                if (keys != null && Sender.key(a) !in keys) continue
                val dir = if (c.getInt(3) == Sms.MESSAGE_TYPE_INBOX) "in" else "out"
                val body = c.getString(1).orEmpty().replace('\n', ' ').replace('\t', ' ')
                w.write("${fmt.format(Date(c.getLong(2)))}\t$dir\t$a\t$body\n")
                n++
            }
        }
        w.flush()
        return n
    }
}
