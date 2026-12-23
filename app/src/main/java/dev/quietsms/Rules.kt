package dev.quietsms

import android.content.Context
import android.content.SharedPreferences
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

/** Classifies sender addresses. Pure Kotlin: covered by unit tests. */
object Sender {
    // Indian DLT headers: "AX-HDFCBK", "VM-HDFCBK", "JD-HDFCBK-S" (operator prefix + header + optional category suffix).
    private val dlt = Regex("^[A-Z]{2}-([A-Z0-9]{2,12})(?:-([A-Z]))?$", RegexOption.IGNORE_CASE)

    /** Alphanumeric IDs and short codes are businesses; full phone numbers are people. */
    fun isBusiness(address: String?): Boolean {
        if (address.isNullOrBlank()) return false
        if (address.any { it.isLetter() }) return true
        return address.count { it.isDigit() } <= 6
    }

    /** Stable key so all operator-prefix variants of one header are treated as one sender. */
    fun key(address: String?): String {
        val a = address?.trim().orEmpty()
        dlt.matchEntire(a)?.let { return it.groupValues[1].uppercase() }
        if (a.any { it.isLetter() }) return a.uppercase()
        val digits = a.filter { it.isDigit() }
        return if (digits.length > 10) digits.takeLast(10) else digits
    }

    /**
     * Category suffix of a DLT header (e.g. 'P' in "JD-BRAND-P"), or null if absent.
     * Reported TRAI convention: P promotional, S service, T transactional, G government — verify before relying on it.
     */
    fun category(address: String?): Char? =
        dlt.matchEntire(address?.trim().orEmpty())?.groupValues?.get(2)?.firstOrNull()?.uppercaseChar()

    fun display(address: String?): String {
        val a = address?.trim().orEmpty()
        return if (isBusiness(a)) key(a) else a
    }
}

/** Detects one-time codes. Picks the number closest to an OTP keyword, skipping amounts, accounts and dates. */
object Otp {
    private val keyword = Regex(
        "\\b(otp|one[ -]?time|verification|verify|passcode|password|pin|code)\\b",
        RegexOption.IGNORE_CASE
    )
    // "123456", "1234", or split "123 456" / "123-456".
    private val candidate = Regex("(?<![\\d.,/:])(\\d{3}[ -]\\d{3}|\\d{4,8})(?!\\d|[.,/:-]\\d)")
    private const val MAX_DISTANCE = 60
    /** Ranking handicap for non-6-digit codes: most OTPs are 6 digits, while 4-digit numbers are often card/account tails. */
    private const val NON_SIX_PENALTY = 20

    // Card/account/reference/amount labels directly before a number (word-bounded, so "users" or "hours" don't match "rs").
    private val labelBefore = Regex(
        "(?:\\b(?:ending(?: in| with)?|card(?: no\\.?)?|a/c(?: no\\.?)?|acct|account(?: no\\.?)?|no\\.?|ref(?: no\\.?)?|utr|rs\\.?|inr|aed|usd)|₹)[\\s:#.*-]*$",
        RegexOption.IGNORE_CASE
    )

    fun find(body: String?): String? {
        if (body.isNullOrEmpty()) return null
        val keys = keyword.findAll(body).map { it.range }.toList()
        if (keys.isEmpty()) return null
        var best: String? = null
        var bestScore = Int.MAX_VALUE
        for (m in candidate.findAll(body)) {
            val s = m.range.first
            val prev = if (s > 0) body[s - 1] else ' '
            if (prev == 'x' || prev == 'X' || prev == '*') continue              // masked account "XX1234"
            if (prev == '-' && s > 1 && body[s - 2].isDigit()) continue          // dates "06-12-2026"
            if (labelBefore.containsMatchIn(body.substring(maxOf(0, s - 16), s))) continue // "card ending 4321", "Rs. 1499"
            val distance = keys.minOf { k ->
                when {
                    s > k.last -> s - k.last
                    k.first > m.range.last -> k.first - m.range.last
                    else -> 0
                }
            }
            if (distance > MAX_DISTANCE) continue
            val digits = m.value.filter { it.isDigit() }
            val score = distance + if (digits.length == 6) 0 else NON_SIX_PENALTY
            if (score < bestScore) {
                bestScore = score
                best = digits
            }
        }
        return best
    }
}

/**
 * On-device spam heuristic. Deliberately simple and conservative: it only *suggests* spam; the user
 * reviews the Spam filter before deleting, and it never applies to OTPs or saved contacts.
 */
object Spam {
    private val link = Regex(
        "(https?://|www\\.|\\b(bit\\.ly|tinyurl\\.com|cutt\\.ly|rb\\.gy|is\\.gd|t\\.ly|wa\\.me|t\\.me)/)",
        RegexOption.IGNORE_CASE
    )

    /** Starting list; editable in Settings. */
    const val DEFAULT_WORDS =
        "lottery, you have won, you won, prize money, lucky draw, part time job, part-time job, work from home, " +
            "daily income, earn upto, earn up to, loan approved, pre-approved loan, instant loan, " +
            "update your kyc, kyc update, kyc expired, kyc pending, account will be blocked, " +
            "will be disconnected, claim now, claim your, free gift"

    /**
     * [knownContact]: true = saved contact (never spam), false = unknown number, null = can't tell.
     * Rules: a spam phrase from anyone, or a link from an unknown personal number (registered businesses
     * send from sender IDs, so links from random 10-digit numbers are a common scam pattern).
     */
    fun suspected(address: String?, body: String?, words: String, knownContact: Boolean?): Boolean {
        if (body.isNullOrEmpty() || knownContact == true) return false
        if (Otp.find(body) != null) return false
        if (Settings.containsAny(body, words)) return true
        return knownContact == false && !Sender.isBusiness(address) && link.containsMatchIn(body)
    }
}

/** Who gets a notification. Pure functions so the rules can be unit-tested. */
object Alerts {
    /**
     * Is this sender silenced? The sender's own choice ([mode] "mute" / "notify") wins; otherwise the defaults
     * for their kind. [known]: saved in contacts; null = can't tell (no contacts access), which never silences.
     */
    fun silenced(
        mode: String?, business: Boolean, known: Boolean?,
        silenceBusiness: Boolean, silencePersonal: Boolean, quietUnknown: Boolean,
    ): Boolean = when (mode) {
        "mute" -> true
        "notify" -> false
        else -> if (business) silenceBusiness else silencePersonal || (quietUnknown && known == false)
    }

    /** Does an incoming message notify? If not, it is stored as already read. OTPs and "always notify" words win. */
    fun notifies(silenced: Boolean, otp: Boolean, notifyOtp: Boolean, forced: Boolean, spam: Boolean): Boolean =
        !spam && ((otp && notifyOtp) || forced || !silenced)
}

/**
 * Scam shield: a short warning for messages that look like common SMS scams. Advisory only (nothing is
 * deleted or blocked). Registered business sender IDs are hard to spoof, so most checks apply to phone
 * numbers that aren't saved contacts.
 */
object Scam {
    private val link = Regex(
        "(https?://|www\\.|\\b[a-z0-9-]+\\.(ly|gd|me|io|xyz|top|link|click|info|online|site|in|com)/)",
        RegexOption.IGNORE_CASE
    )
    private val apk = Regex("\\.apk\\b", RegexOption.IGNORE_CASE)
    // "share / send / tell … OTP / code / PIN" within a few words.
    private val asksForCode = Regex(
        "\\b(share|send|tell|forward|give|read out|provide)\\b[^.\\n]{0,30}\\b(otp|code|pin|cvv|password)\\b",
        RegexOption.IGNORE_CASE
    )
    private val pressure = listOf(
        "kyc", "blocked", "suspended", "deactivat", "disconnect", "expire", "expiring", "verify now",
        "verify immediately", "update your pan", "pan card", "refund", "reward point", "you have won", "you won",
        "lottery", "prize", "urgent", "immediately", "last date", "final notice", "electricity", "customs",
        "on hold", "income tax", "penalty", "arrest",
    )

    // "Do not share", "never send", "don't tell": the usual safe OTP wording, not a request.
    private val negation = Regex("(\\bnot|\\bnever|n't|\\bdont)\\s*$", RegexOption.IGNORE_CASE)
    private fun negated(body: String, at: Int) = negation.containsMatchIn(body.substring(maxOf(0, at - 12), at))

    const val INSTALL ="Possible scam: links that install apps (.apk) are a common way to take over bank accounts. Don't install it."
    const val ASKS_CODE = "Possible scam: a number you haven't saved is asking for a code. Never share OTPs, PINs or CVVs."
    const val LINK_PRESSURE = "Possible scam: a link plus pressure (KYC, blocked, expiring, refund). Don't tap it; check in the official app instead."

    /** [known]: saved contact (never warned), false/null = not known. Returns a warning or null. */
    fun warning(address: String?, body: String?, known: Boolean?): String? {
        if (body.isNullOrBlank() || known == true) return null
        if (apk.containsMatchIn(body)) return INSTALL
        if (Sender.isBusiness(address)) return null
        if (asksForCode.findAll(body).any { !negated(body, it.range.first) }) return ASKS_CODE
        val lower = body.lowercase()
        if (link.containsMatchIn(body) && pressure.any { it in lower }) return LINK_PRESSURE
        return null
    }
}

/** What a business message is about, for the Transactions / Deliveries / Offers tabs. */
enum class Topic { OTP, TRANSACTION, DELIVERY, OFFER, OTHER }

object Topics {
    private val amount = Regex("(₹|\\b(rs|inr)\\.?)\\s?[0-9]", RegexOption.IGNORE_CASE)
    private val moneyMoved = Regex(
        "\\b(debited|credited|spent|withdrawn|withdrawal|transferred|received|paid|sent|refunded|reversed|" +
            "txn|transaction|purchase|avl bal|available balance|a/c|acct|upi|neft|imps|rtgs|emi|payment)\\b",
        RegexOption.IGNORE_CASE
    )
    private val delivery = Regex(
        "\\b(out for delivery|delivered|shipped|dispatched|in transit|courier|awb|tracking (id|no|number)|" +
            "track (your )?(order|package|parcel|shipment)|picked up|parcel|shipment|arriving (today|tomorrow|by)|" +
            "order (#|no|id|number))",
        RegexOption.IGNORE_CASE
    )
    private val offer = Regex(
        "(\\b(offer|discount|cashback|sale|deal|deals|coupon|promo|voucher|hurry|shop now|buy now|use code|" +
            "limited time|t&c|tnc|upto|flat)\\b|\\d+\\s?% off|\\bfree\\b)",
        RegexOption.IGNORE_CASE
    )

    /** Topic of a message. Personal numbers are always OTHER (except OTP); OTP wins over everything. */
    fun of(address: String?, body: String?): Topic {
        val b = body.orEmpty()
        if (Otp.find(b) != null) return Topic.OTP
        if (!Sender.isBusiness(address)) return Topic.OTHER
        if (amount.containsMatchIn(b) && moneyMoved.containsMatchIn(b) && !offer.containsMatchIn(b)) return Topic.TRANSACTION
        if (delivery.containsMatchIn(b)) return Topic.DELIVERY
        if (offer.containsMatchIn(b) || Sender.category(address) == 'P') return Topic.OFFER
        if (amount.containsMatchIn(b) && moneyMoved.containsMatchIn(b)) return Topic.TRANSACTION
        return Topic.OTHER
    }
}

/** Saved replies: one per line in Settings. */
object QuickReplies {
    const val DEFAULT = "On my way\nCall you back soon\nOk 👍\nThanks!\nCan't talk now, will text later"
    const val MAX = 8

    fun parse(text: String?): List<String> =
        text.orEmpty().split('\n').map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(MAX)
}

/** User settings, per-sender overrides, keyword rules and cleanup stats. */
class Settings(ctx: Context) {
    private val p: SharedPreferences = ctx.applicationContext.getSharedPreferences("settings", Context.MODE_PRIVATE)

    private fun bool(k: String, d: Boolean) = object : ReadWriteProperty<Any?, Boolean> {
        override fun getValue(thisRef: Any?, property: KProperty<*>) = p.getBoolean(k, d)
        override fun setValue(thisRef: Any?, property: KProperty<*>, value: Boolean) { p.edit().putBoolean(k, value).apply() }
    }

    private fun int(k: String, d: Int) = object : ReadWriteProperty<Any?, Int> {
        override fun getValue(thisRef: Any?, property: KProperty<*>) = p.getInt(k, d)
        override fun setValue(thisRef: Any?, property: KProperty<*>, value: Int) { p.edit().putInt(k, value).apply() }
    }

    private fun str(k: String, d: String) = object : ReadWriteProperty<Any?, String> {
        override fun getValue(thisRef: Any?, property: KProperty<*>) = p.getString(k, d) ?: d
        override fun setValue(thisRef: Any?, property: KProperty<*>, value: String) { p.edit().putString(k, value).apply() }
    }

    // Notifications
    var silenceBusiness by bool("silence_business", true)
    var silencePersonal by bool("silence_personal", false)
    var quietUnknown by bool("quiet_unknown", true)   // personal numbers not in contacts: no notification, stored read
    var notifyOtp by bool("notify_otp", true)
    var autoCopyOtp by bool("auto_copy_otp", true)
    var hideOnLockScreen by bool("hide_on_lock", true)
    var deleteCopiedOtp by bool("delete_copied_otp", false) // delete an OTP message 10 min after its code is copied
    var quickReplies by str("quick_replies", QuickReplies.DEFAULT)

    // Rules (comma-separated, case-insensitive)
    var notifyWords by str("notify_words", "")
    var discardWords by str("discard_words", "")
    var discardPromo by bool("discard_promo", false)

    // Spam
    var spamWords by str("spam_words", Spam.DEFAULT_WORDS)
    var discardSpam by bool("discard_spam", false)

    // Privacy
    var appLock by bool("app_lock", false)
    var secureScreen by bool("secure_screen", true)
    var contactNames by bool("contact_names", true)
    var contactsAsked by bool("contacts_asked", false) // asked for contacts access once at first launch

    // Retention (0 = never; otpHours 0 = same as business)
    var businessDays by int("business_days", 7)
    var otpHours by int("otp_hours", 24)
    var personalDays by int("personal_days", 0)

    // UI state
    var filter by int("filter", 0)          // 0 all, 1 personal, 2 OTP, 3 business, 4 spam
    var sendSubId by int("send_sub_id", -1) // -1 = system default SIM
    var initialCleanupDone by bool("initial_cleanup_done", false)

    // Fresh start (backup → user clears the SMS store → restore)
    var backupCount by int("backup_count", 0)        // messages in the backup file, 0 = no backup
    var backupPreTotal by int("backup_pre_total", 0) // store size when the backup was made
    var restoredUpTo by int("restored_up_to", 0)     // lines restored so far (resumable)
    var overnightJob by str("overnight_job", "")      // unfinished background delete to resume, "" = none
    var msPerRow by int("ms_per_row_v2", 0)          // measured delete cost (conversation-ordered), 0 = not measured yet

    /**
     * [known]: is this personal number saved in contacts (null = unknown or not looked up). Pass it wherever the
     * lookup is available so unknown numbers count as silenced; bulk "delete muted" passes nothing on purpose.
     */
    fun isSilenced(address: String?, known: Boolean? = null): Boolean = Alerts.silenced(
        p.getString("mode_" + Sender.key(address), null), Sender.isBusiness(address), known,
        silenceBusiness, silencePersonal, quietUnknown,
    )

    fun setSilenced(address: String?, silenced: Boolean) {
        p.edit().putString("mode_" + Sender.key(address), if (silenced) "mute" else "notify").apply()
    }

    /** Kept senders are never auto-deleted or bulk-deleted. */
    val keptKeys: Set<String> get() = p.getStringSet("kept", emptySet()) ?: emptySet()

    fun isKept(address: String?) = Sender.key(address) in keptKeys

    fun setKept(address: String?, kept: Boolean) {
        val s = keptKeys.toMutableSet()
        val k = Sender.key(address)
        if (kept) s.add(k) else s.remove(k)
        p.edit().putStringSet("kept", s).apply()
    }

    /** Blocked senders: new messages are discarded on arrival. Separate from the phone's call blocklist. */
    val blockedKeys: Set<String> get() = p.getStringSet("blocked", emptySet()) ?: emptySet()

    fun isBlocked(address: String?) = Sender.key(address) in blockedKeys

    fun setBlocked(address: String?, blocked: Boolean) {
        val s = blockedKeys.toMutableSet()
        val k = Sender.key(address)
        if (blocked) s.add(k) else s.remove(k)
        p.edit().putStringSet("blocked", s).apply()
        if (blocked) setKept(address, false)
    }

    // Stats
    val lastCleanupAt get() = p.getLong("last_cleanup_at", 0L)
    val lastCleanupCount get() = p.getInt("last_cleanup_count", 0)
    val totalDeleted get() = p.getLong("total_deleted", 0L)
    val totalDiscarded get() = p.getLong("total_discarded", 0L)

    fun recordCleanup(n: Int) {
        p.edit().putLong("last_cleanup_at", System.currentTimeMillis()).putInt("last_cleanup_count", n)
            .putLong("total_deleted", totalDeleted + n).apply()
    }

    fun recordDeleted(n: Int) = p.edit().putLong("total_deleted", totalDeleted + n).apply()
    fun recordDiscarded() = p.edit().putLong("total_discarded", totalDiscarded + 1).apply()

    companion object {
        fun words(csv: String): List<String> = csv.split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        fun containsAny(body: String, csv: String): Boolean {
            val lower = body.lowercase()
            return words(csv).any { it in lower }
        }
    }
}

/** Cleans what other apps pass in through sms: / smsto: links. */
object SmsLink {
    private const val MAX_NUMBER = 20
    private const val MAX_DRAFT = 1600 // about ten SMS parts

    /** First recipient as a dialable number, or "" (which opens a blank new message). Sender names are not accepted. */
    fun number(target: String?): String {
        val first = target.orEmpty().substringBefore('?').split(',', ';').first().trim()
        if (first.any { it.isLetter() }) return ""
        val kept = first.filter { it in '0'..'9' || it == '*' || it == '#' || it == '+' }
        val n = (if (kept.startsWith("+")) "+" else "") + kept.filter { it != '+' }
        return if (n.length <= MAX_NUMBER && n.any { it in '0'..'9' }) n else ""
    }

    fun draft(text: String?): String = text.orEmpty().take(MAX_DRAFT)
}
