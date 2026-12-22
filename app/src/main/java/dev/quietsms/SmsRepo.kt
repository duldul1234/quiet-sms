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

class SearchHit(val address: String, val body: String, val date: Long) {
    /** Contact name (or display form), looked up off the main thread before showing. */
    var name: String? = null
}

/** All access to the system SMS store. Only the default SMS app may write. */
object SmsRepo {
    /** Short writes only: saving incoming SMS, sending, single deletes. Never blocked by a long job. */
    val io: ExecutorService = Executors.newSingleThreadExecutor()
    /** Long jobs: bulk delete, cleanup, backup/restore, export. Kept apart so incoming SMS are saved promptly. */
    val bulk: ExecutorService = Executors.newSingleThreadExecutor()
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
            Diag.error("inbox fast path", e)
            conversationsSlow(ctx, settings).also { lastLoadPath = "full scan fallback (${e.javaClass.simpleName})" }
        }
        lastLoadMs = SystemClock.elapsedRealtime() - t0
        Diag.log("inbox load: ${result.size} conversations in $lastLoadMs ms via $lastLoadPath")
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

    /**
     * A saved SIM choice that no longer exists (SIMs can be renumbered after the SMS store is cleared)
     * falls back to the default SIM instead of failing. Unknown (no phone-state permission) keeps the choice.
     */
    private fun usableSub(ctx: Context, subId: Int): Int {
        if (subId < 0) return subId
        val active = Sims.active(ctx)
        return if (active.isEmpty() || active.any { it.subscriptionId == subId }) subId else -1
    }

    fun send(ctx: Context, address: String, text: String, requestedSubId: Int = -1) {
        val subId = usableSub(ctx, requestedSubId)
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

    // Batches size themselves so each delete call takes ~3–8 s. Measured on a 1M-message Pixel: ~0.25 s per row
    // PLUS ~0.5–1 s fixed per call, so tiny batches waste most of the time on overhead. 8 s is the ceiling so
    // an incoming SMS never waits long for the database. On fast phones batches grow to the caps.
    private const val START_BATCH = 20
    private const val MIN_BATCH = 5
    private const val GROW_BELOW_MS = 3000L
    private const val SHRINK_ABOVE_MS = 8000L
    private const val RANGE_CAP = 5000
    private const val ID_CAP = 500

    // Order matters. After a delete, Android re-counts and re-snippets EVERY conversation the deleted rows
    // belonged to. Ids are in arrival order, so with many senders interleaved, even 20 consecutive ids touch
    // ~10 conversations (some with 200k messages) — that bookkeeping was the ~270 ms per row measured.
    // So every plan is split into one job per conversation, biggest first: each batch touches one conversation.

    /** Growable primitive list (a million boxed Longs would waste tens of MB). */
    private class LongList {
        var a = LongArray(64); var n = 0
        fun add(v: Long) { if (n == a.size) a = a.copyOf(n * 2); a[n++] = v }
        fun toArray(): LongArray = a.copyOf(n)
    }

    /** Matching rows as one job per conversation (rule re-applied per batch), biggest conversation first. */
    private fun scanByThread(ctx: Context, where: String?, args: Array<String>?): List<DeleteJob> {
        val jobs = ArrayList<DeleteJob>()
        var tid = Long.MIN_VALUE
        var cur = LongList()
        fun emit() {
            if (cur.n == 0) return
            val w = if (where == null) "${Sms.THREAD_ID} = $tid" else "($where) AND ${Sms.THREAD_ID} = $tid"
            jobs += DeleteJob(w, args, cur.toArray())
            cur = LongList()
        }
        ctx.contentResolver.query(URI, arrayOf(Sms._ID, Sms.THREAD_ID), where, args, "${Sms.THREAD_ID} ASC, ${Sms._ID} ASC")?.use { c ->
            while (c.moveToNext()) {
                val t = c.getLong(1)
                if (t != tid) { emit(); tid = t }
                cur.add(c.getLong(0))
            }
        }
        emit()
        jobs.sortByDescending { it.ids.size }
        return jobs
    }

    /** Explicit (thread id → message ids) as one job per conversation, biggest first. */
    private fun idJobs(byThread: Map<Long, LongList>): List<DeleteJob> =
        byThread.values.map { DeleteJob(null, null, it.toArray().also { a -> a.sort() }) }.sortedByDescending { it.ids.size }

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
        if (!isDefault(ctx)) { Diag.log("delete skipped: not default SMS app"); return 0 }
        val total = plan.total
        val started = SystemClock.elapsedRealtime()
        Diag.log("delete start: $total rows in ${plan.jobs.size} job(s)")
        var processed = 0
        var deleted = 0
        var batch = START_BATCH
        var batches = 0
        try {
            for (job in plan.jobs) {
                val ids = job.ids
                val cap = if (job.where == null) ID_CAP else RANGE_CAP
                var i = 0
                while (i < ids.size) {
                    if (cancelled()) {
                        Diag.log("delete stopped by user: $deleted deleted of $total")
                        return deleted
                    }
                    val end = minOf(i + batch, ids.size)
                    val t0 = SystemClock.elapsedRealtime()
                    val n = if (job.where == null) {
                        ctx.contentResolver.delete(URI, "${Sms._ID} IN (${ids.copyOfRange(i, end).joinToString(",")})", null)
                    } else {
                        val args = (job.args ?: emptyArray()) + arrayOf(ids[i].toString(), ids[end - 1].toString())
                        ctx.contentResolver.delete(URI, "(${job.where}) AND ${Sms._ID} BETWEEN ? AND ?", args)
                    }
                    val ms = SystemClock.elapsedRealtime() - t0
                    deleted += n
                    processed += end - i
                    batches++
                    // Log the first few batches and then every 25th, so the log shows the real per-row cost.
                    if (batches <= 8 || batches % 25 == 0) {
                        Diag.log("delete batch #$batches (conversation of ${ids.size}): ${end - i} rows (${n} removed) in $ms ms; ${ms / maxOf(1, end - i)} ms/row")
                    }
                    val rows = end - i
                    batch = when {
                        // Grow toward ~5 s per call, using the measured per-row time.
                        ms < GROW_BELOW_MS -> minOf(maxOf(batch + 1, (rows * 5000L / maxOf(ms, 1L)).toInt()), batch * 2, cap)
                        ms > SHRINK_ABOVE_MS -> maxOf(batch * 2 / 3, MIN_BATCH)
                        else -> batch
                    }
                    i = end
                    progress(processed, total)
                }
            }
            plan.afterwards?.let { if (!cancelled()) deleted += it(ctx) }
        } catch (e: Exception) {
            Diag.error("delete after $deleted rows", e)
            throw e
        } finally {
            if (deleted > 0) cache = null
            // Remember this phone's per-row cost so the next confirmation can estimate the time up front.
            if (processed >= 5) Settings(ctx).msPerRow = ((SystemClock.elapsedRealtime() - started) / processed).toInt().coerceAtLeast(1)
        }
        Diag.log("delete done: $deleted rows in ${(SystemClock.elapsedRealtime() - started) / 1000} s")
        return deleted
    }

    fun planThreads(ctx: Context, threadIds: LongArray): DeletePlan {
        if (threadIds.isEmpty()) return DeletePlan(emptyList())
        val w = inThreads(threadIds)
        return DeletePlan(scanByThread(ctx, w, null)) { c -> deleteMmsInThreads(c, threadIds) }
    }

    /** Every message from currently silenced senders, except kept senders and locked messages. */
    fun planSilenced(ctx: Context, s: Settings): DeletePlan {
        val kept = s.keptKeys
        val byThread = HashMap<Long, LongList>()
        ctx.contentResolver.query(URI, arrayOf(Sms._ID, Sms.ADDRESS, Sms.THREAD_ID), "${Sms.LOCKED} = 0", null, null)?.use { c ->
            while (c.moveToNext()) {
                val a = c.getString(1)
                if (s.isSilenced(a) && Sender.key(a) !in kept) byThread.getOrPut(c.getLong(2)) { LongList() }.add(c.getLong(0))
            }
        }
        return DeletePlan(idJobs(byThread))
    }

    /** Received messages from blocked senders, plus suspected spam. Kept senders and locked messages are skipped. */
    fun planSpam(ctx: Context, s: Settings): DeletePlan {
        val kept = s.keptKeys
        val blocked = s.blockedKeys
        val words = s.spamWords
        val byThread = HashMap<Long, LongList>()
        ctx.contentResolver.query(
            URI, arrayOf(Sms._ID, Sms.ADDRESS, Sms.BODY, Sms.THREAD_ID),
            "${Sms.LOCKED} = 0 AND ${Sms.TYPE} = ${Sms.MESSAGE_TYPE_INBOX}", null, null
        )?.use { c ->
            while (c.moveToNext()) {
                val a = c.getString(1)
                val key = Sender.key(a)
                if (key in kept) continue
                if (key in blocked || Spam.suspected(a, c.getString(2), words, Contacts.isKnown(ctx, a))) {
                    byThread.getOrPut(c.getLong(3)) { LongList() }.add(c.getLong(0))
                }
            }
        }
        return DeletePlan(idJobs(byThread))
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
        return DeletePlan(scanByThread(ctx, w, a))
    }

    // Named plans, so a background run can be re-planned and resumed later (e.g. after a reboot).
    const val JOB_CLEANUP = "cleanup"
    const val JOB_SPAM = "spam"
    const val JOB_SILENCED = "silenced"
    fun bulkJob(kind: Bulk) = "bulk:${kind.name}"

    fun planFor(ctx: Context, s: Settings, job: String): DeletePlan = when {
        job == JOB_CLEANUP -> planCleanup(ctx, s)
        job == JOB_SPAM -> planSpam(ctx, s)
        job == JOB_SILENCED -> planSilenced(ctx, s)
        job.startsWith("bulk:") -> planBulk(ctx, s, Bulk.valueOf(job.removePrefix("bulk:")))
        else -> throw IllegalArgumentException("unknown job $job")
    }

    fun labelFor(s: Settings, job: String): String = when {
        job == JOB_CLEANUP -> "Apply cleanup rules"
        job == JOB_SPAM -> "Suspected spam and blocked senders"
        job == JOB_SILENCED -> "All from muted senders"
        job.startsWith("bulk:") -> try { Bulk.valueOf(job.removePrefix("bulk:")).label(s) } catch (e: Exception) { job }
        else -> job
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
                val otp = HashMap<Long, LongList>()
                ctx.contentResolver.query(
                    URI, arrayOf(Sms._ID, Sms.BODY, Sms.THREAD_ID),
                    "$BIZ AND ${Sms.DATE} < ? AND ${Sms.DATE} >= ? AND $base", arrayOf(otpCut.toString(), lower.toString()), null
                )?.use { c ->
                    while (c.moveToNext()) if (Otp.find(c.getString(1)) != null) otp.getOrPut(c.getLong(2)) { LongList() }.add(c.getLong(0))
                }
                jobs += idJobs(otp)
            }
        }
        if (bizCut != null) {
            jobs += scanByThread(ctx, "$BIZ AND ${Sms.DATE} < ? AND $base", arrayOf(bizCut.toString()))
        }
        if (s.personalDays > 0) {
            jobs += scanByThread(ctx, "NOT $BIZ AND ${Sms.DATE} < ? AND $base", arrayOf((now - s.personalDays * DAY).toString()))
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

    // ---------------------------------------------------------------- storage analysis (diagnostics)

    /**
     * One pass over the store: counts by age, sender type and message type, per-year counts, odd dates,
     * and the 10 biggest conversations. Counts only — no text, numbers or sender IDs. Slow on huge stores.
     */
    fun profile(ctx: Context, progress: (Int) -> Unit = {}): String {
        val now = System.currentTimeMillis()
        val y2000 = 946_684_800_000L
        val ages = linkedMapOf("≤1 day" to 0, "1–7 days" to 0, "7–30 days" to 0, "30–365 days" to 0, ">1 year" to 0,
            "date in future (>1 day ahead)" to 0, "date missing/before 2000" to 0)
        val years = java.util.TreeMap<Int, Int>()
        var biz = 0; var personal = 0; var personalSmsInOut = 0
        val types = java.util.TreeMap<Int, Int>()
        var rows = 0
        val t0 = SystemClock.elapsedRealtime()
        ctx.contentResolver.query(URI, arrayOf(Sms.DATE, Sms.ADDRESS, Sms.TYPE), null, null, null)?.use { c ->
            val cal = java.util.Calendar.getInstance()
            while (c.moveToNext()) {
                rows++
                val d = c.getLong(0)
                val age = now - d
                val bucket = when {
                    d < y2000 -> "date missing/before 2000"
                    age < -DAY -> "date in future (>1 day ahead)"
                    age <= DAY -> "≤1 day"
                    age <= 7 * DAY -> "1–7 days"
                    age <= 30 * DAY -> "7–30 days"
                    age <= 365 * DAY -> "30–365 days"
                    else -> ">1 year"
                }
                ages[bucket] = ages.getValue(bucket) + 1
                if (d >= y2000 && age >= -DAY) { cal.timeInMillis = d; val y = cal.get(java.util.Calendar.YEAR); years[y] = (years[y] ?: 0) + 1 }
                val t = c.getInt(2)
                types[t] = (types[t] ?: 0) + 1
                if (Sender.isBusiness(c.getString(1))) biz++ else {
                    personal++
                    if (t == Sms.MESSAGE_TYPE_INBOX || t == Sms.MESSAGE_TYPE_SENT) personalSmsInOut++
                }
                if (rows % 50_000 == 0) progress(rows)
            }
        }
        val scanMs = SystemClock.elapsedRealtime() - t0
        val top = ArrayList<Pair<Int, String>>()
        try {
            val addrs = canonical(ctx)
            ctx.contentResolver.query(THREADS_URI, arrayOf("message_count", "recipient_ids"), null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val a = firstRecipient(c.getString(1), addrs)
                    top += c.getInt(0) to (if (Sender.isBusiness(a)) "business" else "personal")
                }
            }
        } catch (e: Exception) { Diag.error("profile threads", e) }
        top.sortByDescending { it.first }
        val typeNames = mapOf(1 to "received", 2 to "sent", 3 to "draft", 4 to "outbox", 5 to "failed", 6 to "queued")
        return buildString {
            appendLine("Storage analysis: $rows SMS rows read in ${scanMs / 1000} s")
            appendLine("  By age: " + ages.entries.joinToString("; ") { "${it.key} ${it.value}" })
            appendLine("  By year: " + years.entries.joinToString("; ") { "${it.key} ${it.value}" })
            appendLine("  Senders: business $biz, personal $personal (personal sent/received = Fresh start backup size ≈ $personalSmsInOut)")
            appendLine("  Types: " + types.entries.joinToString("; ") { "${typeNames[it.key] ?: "type ${it.key}"} ${it.value}" })
            appendLine("  Conversations: ${top.size}; biggest: " + top.take(10).joinToString("; ") { "${it.first} (${it.second})" })
        }
    }

    // ---------------------------------------------------------------- fresh start (backup → clear store → restore)
    //
    // Deleting a huge backlog row by row can take days on some phones. Clearing Android's
    // "Phone and Messaging Storage" empties the whole SMS store instantly, so: back up the personal
    // messages (and kept senders) to private app storage, the user clears the store, then we restore.

    fun backupFile(ctx: Context) = java.io.File(ctx.filesDir, "fresh-start-backup.jsonl")

    /** Writes personal and kept-sender SMS (received and sent) as JSON lines to [w]. Returns the count. */
    fun writePersonal(ctx: Context, s: Settings, w: java.io.Writer, progress: (Int) -> Unit = {}): Int {
        val keptThreads = if (s.keptKeys.isEmpty()) emptyList() else conversations(ctx, s).filter { it.kept }.flatMap { it.threadIds }
        val where = "(NOT $BIZ" + (if (keptThreads.isEmpty()) "" else " OR ${Sms.THREAD_ID} IN (${keptThreads.joinToString(",")})") +
            ") AND ${Sms.TYPE} IN (${Sms.MESSAGE_TYPE_INBOX}, ${Sms.MESSAGE_TYPE_SENT})"
        var n = 0
        ctx.contentResolver.query(
            URI, arrayOf(Sms.ADDRESS, Sms.BODY, Sms.DATE, Sms.DATE_SENT, Sms.TYPE, Sms.READ, Sms.SUBSCRIPTION_ID),
            where, null, "${Sms.DATE} ASC"
        )?.use { c ->
            while (c.moveToNext()) {
                val o = org.json.JSONObject()
                    .put("a", c.getString(0).orEmpty()).put("b", c.getString(1).orEmpty())
                    .put("d", c.getLong(2)).put("ds", c.getLong(3)).put("t", c.getInt(4))
                    .put("r", c.getInt(5)).put("s", c.getInt(6))
                w.write(o.toString()); w.write("\n")
                if (++n % 500 == 0) progress(n)
            }
        } ?: throw IllegalStateException("SMS store unavailable")
        return n
    }

    /** One backup line → a row for the SMS store. Keeps the SIM only if it still exists. */
    private fun rowFrom(o: org.json.JSONObject, activeSubs: Set<Int>) = ContentValues().apply {
        put(Sms.ADDRESS, o.getString("a")); put(Sms.BODY, o.getString("b"))
        put(Sms.DATE, o.getLong("d")); put(Sms.DATE_SENT, o.optLong("ds"))
        put(Sms.TYPE, o.getInt("t")); put(Sms.READ, o.optInt("r", 1)); put(Sms.SEEN, 1)
        val sub = o.optInt("s", -1)
        if (sub >= 0 && (activeSubs.isEmpty() || sub in activeSubs)) put(Sms.SUBSCRIPTION_ID, sub)
    }

    /** Personal and kept-sender SMS as JSON lines in memory (for the encrypted backup). Returns bytes and count. */
    fun personalJsonl(ctx: Context, s: Settings): Pair<ByteArray, Int> {
        val out = java.io.ByteArrayOutputStream()
        val w = out.bufferedWriter()
        val n = writePersonal(ctx, s, w)
        w.flush()
        return out.toByteArray() to n
    }

    /**
     * Adds backed-up messages that aren't already on the phone (same sender, time and direction).
     * Safe to run twice. Returns (added, already there).
     */
    fun importJsonl(ctx: Context, data: ByteArray): Pair<Int, Int> {
        if (!isDefault(ctx)) throw IllegalStateException("Not the default SMS app")
        val activeSubs = Sims.active(ctx).map { it.subscriptionId }.toSet()
        var added = 0
        var skipped = 0
        val chunk = ArrayList<ContentValues>(200)
        fun flush() {
            if (chunk.isEmpty()) return
            added += ctx.contentResolver.bulkInsert(URI, chunk.toTypedArray())
            chunk.clear()
        }
        data.inputStream().bufferedReader().useLines { lines ->
            for (text in lines) {
                if (text.isBlank()) continue
                val o = org.json.JSONObject(text)
                val exists = ctx.contentResolver.query(
                    URI, arrayOf(Sms._ID), "${Sms.ADDRESS} = ? AND ${Sms.DATE} = ? AND ${Sms.TYPE} = ?",
                    arrayOf(o.getString("a"), o.getLong("d").toString(), o.getInt("t").toString()), null
                )?.use { it.count > 0 } ?: false
                if (exists) { skipped++; continue }
                chunk += rowFrom(o, activeSubs)
                if (chunk.size == 200) flush()
            }
        }
        flush()
        cache = null
        Diag.log("encrypted backup restored: $added added, $skipped already there")
        return added to skipped
    }

    /** Writes personal and kept-sender SMS (received and sent) as JSON lines for Fresh start. Returns the count. */
    fun backupPersonal(ctx: Context, s: Settings, progress: (Int) -> Unit = {}): Int {
        val tmp = java.io.File(ctx.filesDir, "fresh-start-backup.tmp")
        var n = 0
        Diag.timed("backup personal") {
            tmp.bufferedWriter().use { w -> n = writePersonal(ctx, s, w, progress) }
        }
        // Only replace a previous backup once the new one is complete.
        if (!tmp.renameTo(backupFile(ctx))) { backupFile(ctx).delete(); tmp.renameTo(backupFile(ctx)) }
        s.backupCount = n
        s.backupPreTotal = totalCount(ctx)
        s.restoredUpTo = 0
        Diag.log("backup written: $n messages; store had ${s.backupPreTotal}")
        return n
    }

    /** Re-inserts the backup from where it left off. Resumable; deletes the file when complete. Returns rows inserted. */
    fun restoreBackup(ctx: Context, s: Settings, progress: (done: Int, total: Int) -> Unit, cancelled: () -> Boolean): Int {
        if (!isDefault(ctx)) return 0
        val f = backupFile(ctx)
        if (!f.exists()) return 0
        val total = s.backupCount
        var line = 0
        var inserted = 0
        val chunk = ArrayList<ContentValues>(200)
        // SIM ids can change when the store is cleared: keep a message's SIM only if it still exists.
        val activeSubs = Sims.active(ctx).map { it.subscriptionId }.toSet()
        fun flush() {
            if (chunk.isEmpty()) return
            inserted += ctx.contentResolver.bulkInsert(URI, chunk.toTypedArray())
            chunk.clear()
            s.restoredUpTo = line
            progress(line, total)
        }
        Diag.log("restore start at line ${s.restoredUpTo} of $total")
        f.bufferedReader().useLines { lines ->
            for (text in lines) {
                line++
                if (line <= s.restoredUpTo) continue
                if (cancelled()) break
                chunk += rowFrom(org.json.JSONObject(text), activeSubs)
                if (chunk.size == 200) flush()
            }
        }
        flush()
        if (s.restoredUpTo >= total) {
            f.delete()
            s.backupCount = 0
            s.restoredUpTo = 0
            Diag.log("restore complete: $inserted inserted")
        } else Diag.log("restore paused at ${s.restoredUpTo} of $total")
        cache = null
        return inserted
    }

    fun discardBackup(ctx: Context, s: Settings) {
        backupFile(ctx).delete()
        s.backupCount = 0
        s.restoredUpTo = 0
        Diag.log("backup discarded")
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


    class OtpHit(val code: String, val address: String, val date: Long, val id: Long)

    /** Newest received message with a code, within [withinMs]. */
    fun latestOtpHit(ctx: Context, withinMs: Long): OtpHit? {
        ctx.contentResolver.query(
            URI, arrayOf(Sms.ADDRESS, Sms.BODY, Sms.DATE, Sms._ID),
            "${Sms.DATE} > ? AND ${Sms.TYPE} = ${Sms.MESSAGE_TYPE_INBOX}",
            arrayOf((System.currentTimeMillis() - withinMs).toString()), "${Sms.DATE} DESC"
        )?.use { c ->
            var scanned = 0
            while (scanned++ < 20 && c.moveToNext()) {
                val code = Otp.find(c.getString(1)) ?: continue
                return OtpHit(code, c.getString(0).orEmpty(), c.getLong(2), c.getLong(3))
            }
        }
        return null
    }

    fun latestOtp(ctx: Context, withinMs: Long): Pair<String, String>? =
        latestOtpHit(ctx, withinMs)?.let { it.code to it.address }

    /** Id of the newest received message in these threads (the one an inbox row shows), or null. */
    fun latestIncomingId(ctx: Context, threadIds: Collection<Long>): Long? {
        if (threadIds.isEmpty()) return null
        return ctx.contentResolver.query(
            URI, arrayOf(Sms._ID), "${inThreads(threadIds.toLongArray())} AND ${Sms.TYPE} = ${Sms.MESSAGE_TYPE_INBOX}",
            null, "${Sms.DATE} DESC"
        )?.use { if (it.moveToFirst()) it.getLong(0) else null }
    }

    /** Sender and text of one SMS, or null if it's gone. */
    fun messageById(ctx: Context, id: Long): Pair<String, String>? =
        ctx.contentResolver.query(URI, arrayOf(Sms.ADDRESS, Sms.BODY), "${Sms._ID} = ?", arrayOf(id.toString()), null)
            ?.use { if (it.moveToFirst()) it.getString(0).orEmpty() to it.getString(1).orEmpty() else null }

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
