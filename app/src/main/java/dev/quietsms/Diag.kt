package dev.quietsms

import android.app.Application
import android.app.role.RoleManager
import android.content.Context
import android.os.Build
import android.provider.Telephony
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Installs crash capture for the whole app. */
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Diag.install(this)
    }
}

/**
 * Private diagnostics log (app storage only, never sent anywhere by the app). Records timings, counts and
 * errors — never message text, phone numbers or sender IDs. The user shares it manually from Settings.
 */
object Diag {
    private const val FILE = "diagnostics.log"
    private const val MAX_BYTES = 192 * 1024
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    @Volatile private var dir: File? = null

    fun install(app: Application) {
        dir = app.filesDir
        log("app start (pid ${android.os.Process.myPid()})")
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            error("CRASH on thread ${t.name}", e)
            previous?.uncaughtException(t, e)
        }
    }

    @Synchronized
    fun log(msg: String) {
        val d = dir ?: return
        try {
            val f = File(d, FILE)
            f.appendText("${fmt.format(Date())}  $msg\n")
            if (f.length() > MAX_BYTES) {
                val keep = f.readText().takeLast(MAX_BYTES / 2)
                f.writeText("…(older entries trimmed)\n" + keep.substringAfter('\n'))
            }
        } catch (e: Exception) { /* never let logging break the app */ }
    }

    fun error(where: String, e: Throwable) {
        val frames = e.stackTrace.take(10).joinToString("\n") { "      at $it" }
        val cause = e.cause?.let { "\n    caused by ${it.javaClass.name}: ${it.message?.take(200)}" } ?: ""
        log("ERROR $where: ${e.javaClass.name}: ${e.message?.take(300)}$cause\n$frames")
    }

    /** Times [block] and logs it as "[what]: N ms". */
    inline fun <T> timed(what: String, block: () -> T): T {
        val t0 = android.os.SystemClock.elapsedRealtime()
        try {
            return block()
        } finally {
            log("$what: ${android.os.SystemClock.elapsedRealtime() - t0} ms")
        }
    }

    @Synchronized
    fun clear() { dir?.let { File(it, FILE).delete() } }

    /** Full report: device and app state, then the log. Call off the main thread (counts may wait on a busy database). */
    fun report(ctx: Context): String {
        val s = Settings(ctx)
        val roleHeld = if (Build.VERSION.SDK_INT >= 29) {
            val rm = ctx.getSystemService(RoleManager::class.java)
            rm?.takeIf { it.isRoleAvailable(RoleManager.ROLE_SMS) }?.isRoleHeld(RoleManager.ROLE_SMS)?.toString() ?: "unavailable"
        } else "n/a"
        val version = try { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName } catch (e: Exception) { "?" }
        // The SMS database can be locked by a long delete; don't let the report hang on it.
        val pool = Executors.newSingleThreadExecutor()
        val total = try {
            pool.submit<String> { SmsRepo.totalCount(ctx).toString() }.get(8, TimeUnit.SECONDS)
        } catch (e: Exception) { "timed out after 8 s (database busy?)" } finally { pool.shutdownNow() }
        val log = try { synchronized(this) { dir?.let { File(it, FILE) }?.takeIf { it.exists() }?.readText() } } catch (e: Exception) { null }
        return buildString {
            appendLine("Quiet SMS diagnostics — ${fmt.format(Date())}")
            appendLine("No message text, numbers or sender IDs are included.")
            appendLine()
            appendLine("App ${version}; Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}); ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("SMS role held: $roleHeld; system default is this app: ${Telephony.Sms.getDefaultSmsPackage(ctx) == ctx.packageName}")
            appendLine("Messages stored: $total")
            appendLine("Last inbox load: ${SmsRepo.cache?.size ?: 0} conversations, ${SmsRepo.lastLoadMs} ms via ${SmsRepo.lastLoadPath}")
            appendLine("Rules: business ${s.businessDays} d, OTP ${s.otpHours} h, personal ${s.personalDays} d; " +
                "kept ${s.keptKeys.size}, blocked ${s.blockedKeys.size}, discard spam ${s.discardSpam}")
            appendLine("Totals: deleted ${s.totalDeleted}, discarded ${s.totalDiscarded}, last cleanup ${s.lastCleanupCount}")
            appendLine("Fresh start backup: ${s.backupCount} messages, restored ${s.restoredUpTo}")
            appendLine("Overnight: running=${OvernightDeleteService.running}, " +
                (if (OvernightDeleteService.running) "${OvernightDeleteService.done} of ${OvernightDeleteService.total}, " +
                    "${"%.2f".format(OvernightDeleteService.ratePerSec())}/s, " else "") +
                "saved job=${s.overnightJob.ifEmpty { "none" }}; measured ${s.msPerRow} ms/row")
            appendLine()
            appendLine("---- log ----")
            append(log ?: "(empty)")
        }
    }
}
