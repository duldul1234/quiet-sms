package dev.quietsms

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract.PhoneLookup
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager

/** Optional contact names for personal numbers (needs READ_CONTACTS, opt-in in Settings). */
object Contacts {
    private val cache = HashMap<String, String?>()

    fun enabled(ctx: Context) = Settings(ctx).contactNames &&
        ctx.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

    /** Contact name when available, otherwise the sender's display form. Call off the main thread. */
    fun label(ctx: Context, address: String?): String {
        val a = address.orEmpty()
        if (Sender.isBusiness(a) || !enabled(ctx)) return Sender.display(a)
        return lookup(ctx, a) ?: Sender.display(a)
    }

    /** Is this personal number saved in contacts? null = can't tell (business sender or no permission). Off the main thread. */
    fun isKnown(ctx: Context, address: String?): Boolean? {
        val a = address.orEmpty()
        if (a.isBlank() || Sender.isBusiness(a)) return null
        if (ctx.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return null
        return lookup(ctx, a) != null
    }

    @Synchronized
    private fun lookup(ctx: Context, a: String): String? {
        if (cache.containsKey(a)) return cache[a]
        val name = try {
            ctx.contentResolver.query(
                Uri.withAppendedPath(PhoneLookup.CONTENT_FILTER_URI, Uri.encode(a)),
                arrayOf(PhoneLookup.DISPLAY_NAME), null, null, null
            )?.use { if (it.moveToFirst()) it.getString(0) else null }
        } catch (e: Exception) {
            null
        }
        cache[a] = name
        return name
    }

    @Synchronized
    fun clear() = cache.clear()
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
