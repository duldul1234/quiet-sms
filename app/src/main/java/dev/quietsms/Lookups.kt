package dev.quietsms

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager

/** Contact names for personal numbers and "is this a saved contact?" (needs READ_CONTACTS; asked once at first launch). */
object Contacts {
    /** Sender key (last 10 digits) → contact name, read in ONE query and kept for a few minutes. */
    @Volatile private var book: Map<String, String>? = null
    @Volatile private var bookAt = 0L
    private const val TTL_MS = 5 * 60_000L

    private fun permitted(ctx: Context) =
        ctx.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

    fun enabled(ctx: Context) = Settings(ctx).contactNames && permitted(ctx)

    @Synchronized
    private fun book(ctx: Context): Map<String, String> {
        val now = SystemClock.elapsedRealtime()
        book?.let { if (now - bookAt < TTL_MS) return it }
        val m = HashMap<String, String>()
        try {
            ctx.contentResolver.query(Phone.CONTENT_URI, arrayOf(Phone.NUMBER, Phone.DISPLAY_NAME), null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val key = Sender.key(c.getString(0) ?: continue)
                    if (key.isNotEmpty()) m.putIfAbsent(key, c.getString(1) ?: continue)
                }
            }
        } catch (e: Exception) { /* no contacts */ }
        book = m
        bookAt = now
        return m
    }

    /** Contact name when available, otherwise the sender's display form. Call off the main thread. */
    fun label(ctx: Context, address: String?): String {
        val a = address.orEmpty()
        if (Sender.isBusiness(a) || !enabled(ctx)) return Sender.display(a)
        return book(ctx)[Sender.key(a)] ?: Sender.display(a)
    }

    /** Is this personal number saved in contacts? null = can't tell (business sender or no permission). Off the main thread. */
    fun isKnown(ctx: Context, address: String?): Boolean? {
        val a = address.orEmpty()
        if (a.isBlank() || Sender.isBusiness(a) || !permitted(ctx)) return null
        return book(ctx).containsKey(Sender.key(a))
    }

    fun clear() { book = null }
}

/** Dual-SIM helpers (needs READ_PHONE_STATE, requested from Settings). */
object Sims {
    @SuppressLint("MissingPermission")
    fun active(ctx: Context): List<SubscriptionInfo> {
        if (ctx.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) return emptyList()
        return try {
            ctx.getSystemService(SubscriptionManager::class.java).activeSubscriptionInfoList ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun label(subs: List<SubscriptionInfo>, subId: Int): String? =
        subs.firstOrNull { it.subscriptionId == subId }?.let { "SIM ${it.simSlotIndex + 1}" }
}
