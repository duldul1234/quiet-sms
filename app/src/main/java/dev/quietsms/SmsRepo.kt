package dev.quietsms

import android.app.PendingIntent
import android.app.role.RoleManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.SystemClock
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
    /** Saved in contacts? null = unknown (business sender or no contacts permission). */
    var known: Boolean? = null
    val displayName: String get() = name ?: Sender.display(address)
}

class Msg(val id: Long, val body: String, val date: Long, val type: Int, val read: Boolean, val subId: Int)

class SearchHit(val address: String, val body: String, val date: Long)

/** All access to the system SMS store. Only the default SMS app may write. */
object SmsRepo {
    /** Writes and heavy scans (cleanup, bulk delete, export). */
    val io: ExecutorService = Executors.newSingleThreadExecutor()
    /** Screen loads only, so the UI never waits behind a cleanup. */
    val reader: ExecutorService = Executors.newSingleThreadExecutor()
    /** Opening a conversation: its own thread, so it never waits behind an inbox reload. */
    val chat: ExecutorService = Executors.newSingleThreadExecutor()
    const val THREAD_LIMIT = 500

    /** Last loaded inbox, kept for the life of the process so reopening the list is instant. */
    @Volatile var cache: List<Conversation>? = null
    @Volatile var lastLoadMs = 0L
    @Volatile var lastLoadPath = "not loaded yet"

    private val URI: Uri = Sms.CONTENT_URI
    private val THREADS_URI: Uri = Uri.parse("content://mms-sms/conversations?simple=true")
    private val CANONICAL_URI: Uri = Uri.parse("content://mms-sms/canonical-addresses")
    private const val HOUR = 3_600_000L
    private const val DAY = 24 * HOUR

    /** SQL for "business sender": any letter in the address, or a short code. Mirrors [Sender.isBusiness]. */
    /** Address without '+', spaces or dashes, so the SQL counts digits the way [Sender.isBusiness] does. */
    private val DIGITS_ONLY = "replace(replace(replace(trim(${Sms.ADDRESS}), '+', ''), ' ', ''), '-', '')"
    private val BIZ = "(${Sms.ADDRESS} GLOB '*[A-Za-z]*' OR (length($DIGITS_ONLY) BETWEEN 1 AND 6))"

    /** Role check first (reliable on Android 10+), then the legacy API. */
    fun isDefault(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 29) {
            val rm = ctx.getSystemService(RoleManager::class.java)
            if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_SMS) && rm.isRoleHeld(RoleManager.ROLE_SMS)) return true
        }
        return Telephony.Sms.getDefaultSmsPackage(ctx) == ctx.packageName
    }

    // ---------------------------------------------------------------- conversations

    /** Conversations grouped by sender key, newest first. Uses the small threads table; falls back to a full scan. */
    fun conversations(ctx: Context, settings: Settings): List<Conversation> {
        val t0 = SystemClock.elapsedRealtime()
        val result = try {
            conversationsFast(ctx, settings).also { lastLoadPath = "threads table" }
        } catch (e: Exception) {
            conversationsSlow(ctx, settings).also { lastLoadPath = "full scan fallback (${e.javaClass.simpleName})" }
        }
        lastLoadMs = SystemClock.elapsedRealtime() - t0
        cache = result
        return result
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

    /** Newest [THREAD_LIMIT] SMS and MMS messages of these threads, returned oldest-first. MMS ids are negative. */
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
        out.addAll(mmsMessages(ctx, threadIds))
        out.sortByDescending { it.date }
        val newest = if (out.size > THREAD_LIMIT) out.subList(0, THREAD_LIMIT).toMutableList() else out
        newest.reverse()
        return newest
    }

    private val MMS_URI: Uri = Uri.parse("content://mms")
    private val MMS_PART_URI: Uri = Uri.parse("content://mms/part")

    /** Text of MMS messages (group chats, pictures, some long texts). Attachments show as a placeholder. */
    private fun mmsMessages(ctx: Context, threadIds: LongArray): List<Msg> {
        val out = ArrayList<Msg>()
        try {
            ctx.contentResolver.query(
                MMS_URI, arrayOf("_id", "date", "msg_box", "read", "sub_id"),
                "thread_id IN (${threadIds.joinToString(",")})", null, "date DESC"
            )?.use { c ->
                while (out.size < THREAD_LIMIT && c.moveToNext()) {
                    val id = c.getLong(0)
                    // MMS dates are in seconds; msg_box uses the same numbers as SMS types (1 inbox, 2 sent, 4 outbox, 5 failed).
                    out.add(Msg(-id, mmsText(ctx, id), c.getLong(1) * 1000, c.getInt(2), c.getInt(3) != 0, c.getInt(4)))
                }
            }
        } catch (e: Exception) { /* MMS store unavailable */ }
        return out
    }

    private fun mmsText(ctx: Context, id: Long): String {
        val text = StringBuilder()
        var attachments = 0
        ctx.contentResolver.query(MMS_PART_URI, arrayOf("ct", "text"), "mid = ?", arrayOf(id.toString()), null)?.use { c ->
            while (c.moveToNext()) {
                when (val ct = c.getString(0).orEmpty()) {
                    "text/plain" -> c.getString(1)?.let { if (text.isNotEmpty()) text.append('\n'); text.append(it) }
                    "application/smil" -> Unit
                    else -> if (ct.isNotEmpty()) attachments++
                }
            }
        }
        if (attachments > 0) {
            if (text.isNotEmpty()) text.append('\n')
            text.append(if (attachments == 1) "[Attachment]" else "[$attachments attachments]")
        }
        return text.toString()
    }

    private fun deleteMmsInThreads(ctx: Context, threadIds: LongArray): Int = try {
        if (threadIds.isEmpty()) 0 else ctx.contentResolver.delete(MMS_URI, "thread_id IN (${threadIds.joinToString(",")})", null)
    } catch (e: Exception) { 0 }

    fun markRead(ctx: Context, threadIds: LongArray) {
        if (threadIds.isEmpty() || !isDefault(ctx)) return
        val v = ContentValues().apply { put(Sms.READ, 1); put(Sms.SEEN, 1) }
        ctx.contentResolver.update(URI, v, "${inThreads(threadIds)} AND ${Sms.READ} = 0", null)
        try {
            val mv = ContentValues().apply { put("read", 1); put("seen", 1) }
            ctx.contentResolver.update(MMS_URI, mv, "thread_id IN (${threadIds.joinToString(",")}) AND read = 0", null)
        } catch (e: Exception) { /* MMS store unavailable */ }
    }

    /** Message total from the small threads table; falls back to counting rows. */
    fun totalCount(ctx: Context): Int {
        try {
            ctx.contentResolver.query(THREADS_URI, arrayOf("message_count"), null, null, null)?.use { c ->
                var n = 0
                while (c.moveToNext()) n += c.getInt(0)
                return n
            }
        } catch (e: Exception) { /* fall through */ }
        return ctx.contentResolver.query(URI, arrayOf(Sms._ID), null, null, null)?.use { it.count } ?: 0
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

    /** Deletes one message; negative ids are MMS (see [messages]). */
    fun deleteMessage(ctx: Context, id: Long): Int =
        if (id < 0) ctx.contentResolver.delete(Uri.withAppendedPath(MMS_URI, (-id).toString()), null, null)
        else ctx.contentResolver.delete(URI, "${Sms._ID} = ?", arrayOf(id.toString()))

    // ---------------------------------------------------------------- batched deletes
    //
    // Android's SMS store updates its conversation table for every deleted row, inside one transaction
    // per delete call. One call over a million rows locks the store for many minutes (the inbox can't
    // even read). So every large delete is planned first (ids only, cheap), then run in small id ranges:
    // each batch is short, progress is visible, it can be cancelled, and re-running simply continues.

    /** Rows matching [where] (null = exactly [ids]). [ids] are sorted ascending. */
    class DeleteJob(val where: String?, val args: Array<String>?, val ids: LongArray)

    /** [afterwards] runs once all batches finish (not when cancelled), e.g. removing MMS from deleted threads. */
    class DeletePlan(val jobs: List<DeleteJob>, val afterwards: ((Context) -> Int)? = null) {
        val total: Int get() = jobs.sumOf { it.ids.size }
    }

    private const val RANGE_BATCH = 2000
    private const val ID_BATCH = 500

    /** Matching ids, ascending. One small column, so even a million rows is only a few MB. */
    private fun scanIds(ctx: Context, where: String?, args: Array<String>?): LongArray {
        var out = LongArray(4096)
        var n = 0
        ctx.contentResolver.query(URI, arrayOf(Sms._ID), where, args, "${Sms._ID} ASC")?.use { c ->
            while (c.moveToNext()) {
                if (n == out.size) out = out.copyOf(n * 2)
                out[n++] = c.getLong(0)
            }
        }
        return out.copyOf(n)
    }

    private fun idsJob(ids: List<Long>) = DeleteJob(null, null, ids.sorted().toLongArray())

    /**
     * Runs [plan] batch by batch. Range batches re-apply the rule, so a row outside the rule is never
     * deleted even if it sits inside a range. Returns the number of rows deleted (also when cancelled).
     */
    fun execute(
        ctx: Context,
        plan: DeletePlan,
        progress: (done: Int, total: Int) -> Unit = { _, _ -> },
        cancelled: () -> Boolean = { false },
    ): Int {
        if (!isDefault(ctx)) return 0
        val total = plan.total
        var processed = 0
        var deleted = 0
        for (job in plan.jobs) {
            val ids = job.ids
            var i = 0
            while (i < ids.size) {
                if (cancelled()) return deleted
                if (job.where == null) {
                    val end = minOf(i + ID_BATCH, ids.size)
                    deleted += ctx.contentResolver.delete(URI, "${Sms._ID} IN (${ids.copyOfRange(i, end).joinToString(",")})", null)
                    processed += end - i
                    i = end
                } else {
                    val end = minOf(i + RANGE_BATCH, ids.size)
                    val args = (job.args ?: emptyArray()) + arrayOf(ids[i].toString(), ids[end - 1].toString())
                    deleted += ctx.contentResolver.delete(URI, "(${job.where}) AND ${Sms._ID} BETWEEN ? AND ?", args)
                    processed += end - i
                    i = end
                }
                progress(processed, total)
            }
        }
        plan.afterwards?.let { if (!cancelled()) deleted += it(ctx) }
        if (deleted > 0) cache = null
        return deleted
    }

    fun planThreads(ctx: Context, threadIds: LongArray): DeletePlan {
        if (threadIds.isEmpty()) return DeletePlan(emptyList())
        val w = inThreads(threadIds)
        return DeletePlan(listOf(DeleteJob(w, null, scanIds(ctx, w, null)))) { c -> deleteMmsInThreads(c, threadIds) }
    }

    /** Every message from currently silenced senders, except kept senders and locked messages. */
    fun planSilenced(ctx: Context, s: Settings): DeletePlan {
        val kept = s.keptKeys
        val ids = ArrayList<Long>()
        ctx.contentResolver.query(URI, arrayOf(Sms._ID, Sms.ADDRESS), "${Sms.LOCKED} = 0", null, null)?.use { c ->
            while (c.moveToNext()) {
                val a = c.getString(1)
                if (s.isSilenced(a) && Sender.key(a) !in kept) ids.add(c.getLong(0))
            }
        }
        return DeletePlan(listOf(idsJob(ids)))
    }

    /** Received messages from blocked senders, plus suspected spam. Kept senders and locked messages are skipped. */
    fun planSpam(ctx: Context, s: Settings): DeletePlan {
        val kept = s.keptKeys
        val blocked = s.blockedKeys
        val words = s.spamWords
        val ids = ArrayList<Long>()
        ctx.contentResolver.query(
            URI, arrayOf(Sms._ID, Sms.ADDRESS, Sms.BODY),
            "${Sms.LOCKED} = 0 AND ${Sms.TYPE} = ${Sms.MESSAGE_TYPE_INBOX}", null, null
        )?.use { c ->
            while (c.moveToNext()) {
                val a = c.getString(1)
                val key = Sender.key(a)
                if (key in kept) continue
                if (key in blocked || Spam.suspected(a, c.getString(2), words, Contacts.isKnown(ctx, a))) ids.add(c.getLong(0))
            }
        }
        return DeletePlan(listOf(idsJob(ids)))
    }

    // ---------------------------------------------------------------- bulk delete presets

    enum class Bulk {
        BUSINESS_OLD, BUSINESS_DAY, BUSINESS_ALL, EVERYTHING_30;

        fun label(s: Settings): String = when (this) {
            BUSINESS_OLD -> "Business messages older than ${bizDays(s)} days"
            BUSINESS_DAY -> "Business messages older than 1 day"
            BUSINESS_ALL -> "All business messages"
            EVERYTHING_30 -> "Everything older than 30 days"
        }
    }

    private fun bizDays(s: Settings) = if (s.businessDays > 0) s.businessDays else 7

    /** " AND thread_id NOT IN (...)" for kept senders, or "" when nothing is kept. */
    private fun keptExclusion(ctx: Context, s: Settings): String {
        if (s.keptKeys.isEmpty()) return ""
        val ids = conversations(ctx, s).filter { it.kept }.flatMap { it.threadIds }
        return if (ids.isEmpty()) "" else " AND ${Sms.THREAD_ID} NOT IN (${ids.joinToString(",")})"
    }

    private fun bulkWhere(ctx: Context, s: Settings, kind: Bulk): Pair<String, Array<String>?> {
        val now = System.currentTimeMillis()
        val base = "${Sms.LOCKED} = 0" + keptExclusion(ctx, s)
        return when (kind) {
            Bulk.BUSINESS_OLD -> "$BIZ AND ${Sms.DATE} < ? AND $base" to arrayOf((now - bizDays(s) * DAY).toString())
            Bulk.BUSINESS_DAY -> "$BIZ AND ${Sms.DATE} < ? AND $base" to arrayOf((now - DAY).toString())
            Bulk.BUSINESS_ALL -> "$BIZ AND $base" to null
            Bulk.EVERYTHING_30 -> "${Sms.DATE} < ? AND $base" to arrayOf((now - 30 * DAY).toString())
        }
    }

    fun planBulk(ctx: Context, s: Settings, kind: Bulk): DeletePlan {
        val (w, a) = bulkWhere(ctx, s, kind)
        return DeletePlan(listOf(DeleteJob(w, a, scanIds(ctx, w, a))))
    }

    // ---------------------------------------------------------------- retention

    /** Retention rules: business and personal age limits, plus a regex scan limited to the recent OTP window. */
    fun planCleanup(ctx: Context, s: Settings): DeletePlan {
        val now = System.currentTimeMillis()
        val base = "${Sms.LOCKED} = 0" + keptExclusion(ctx, s)
        val jobs = ArrayList<DeleteJob>()
        val bizCut = if (s.businessDays > 0) now - s.businessDays * DAY else null
        if (s.otpHours > 0) {
            val otpCut = now - s.otpHours * HOUR
            val lower = bizCut ?: 0L
            if (otpCut > lower) {
                val otpIds = ArrayList<Long>()
                ctx.contentResolver.query(
                    URI, arrayOf(Sms._ID, Sms.BODY),
                    "$BIZ AND ${Sms.DATE} < ? AND ${Sms.DATE} >= ? AND $base", arrayOf(otpCut.toString(), lower.toString()), null
                )?.use { c -> while (c.moveToNext()) if (Otp.find(c.getString(1)) != null) otpIds.add(c.getLong(0)) }
                jobs += idsJob(otpIds)
            }
        }
        if (bizCut != null) {
            val w = "$BIZ AND ${Sms.DATE} < ? AND $base"
            val a = arrayOf(bizCut.toString())
            jobs += DeleteJob(w, a, scanIds(ctx, w, a))
        }
        if (s.personalDays > 0) {
            val w = "NOT $BIZ AND ${Sms.DATE} < ? AND $base"
            val a = arrayOf((now - s.personalDays * DAY).toString())
            jobs += DeleteJob(w, a, scanIds(ctx, w, a))
        }
        return DeletePlan(jobs)
    }

    /** Background cleanup (daily job). Batched, so it can stop when the job is interrupted. */
    fun cleanup(ctx: Context, s: Settings, cancelled: () -> Boolean = { false }): Int {
        if (!isDefault(ctx)) return 0
        val n = execute(ctx, planCleanup(ctx, s), cancelled = cancelled)
        s.recordCleanup(n)
        cache = null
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
