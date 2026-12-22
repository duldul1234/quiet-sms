package dev.quietsms

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.net.Uri
import android.provider.Telephony
import android.text.InputType
import android.view.ActionMode
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : BaseActivity() {
    private lateinit var list: ListView
    private lateinit var empty: TextView
    private var all: List<Conversation> = emptyList()
    private var loaded = false
    private var loadSeq = 0
    private val adapter = ConversationAdapter()
    private val handler = Handler(Looper.getMainLooper())
    private val reload = Runnable { load() }
    private val observer = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
            if (deleting) return // every batch fires a change; reload once at the end instead
            handler.removeCallbacks(reload)
            // Overnight delete changes the store every few seconds: refresh rarely so new messages still show up.
            handler.postDelayed(reload, if (OvernightDeleteService.running) 30_000L else 600L)
        }
    }
    // Index = saved filter number (order matters; the screen order is set in the layout).
    private val chipIds = intArrayOf(
        R.id.filter_all, R.id.filter_personal, R.id.filter_otp, R.id.filter_business, R.id.filter_spam,
        R.id.filter_txn, R.id.filter_delivery, R.id.filter_offers,
    )
    private var cleanupCheckRunning = false
    @Volatile private var deleting = false
    private var loadRunning = false
    private var restoreAsked = false
    private var loadAgain = false
    private var exportAll = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (SetupActivity.needed(this)) { openSetup(); return }
        setContentView(R.layout.activity_main)
        setupChrome(R.id.list, R.id.fab_holder)
        title = "Messages"
        list = findViewById(R.id.list)
        empty = findViewById(R.id.empty)
        list.emptyView = empty
        list.adapter = adapter
        list.setOnItemClickListener { _, _, pos, _ -> open(adapter.getItem(pos)) }
        list.choiceMode = ListView.CHOICE_MODE_MULTIPLE_MODAL
        list.setMultiChoiceModeListener(SelectionMode())

        val filters = findViewById<RadioGroup>(R.id.filters)
        filters.check(chipIds[settings.filter.coerceIn(0, chipIds.size - 1)])
        filters.setOnCheckedChangeListener { _, id ->
            settings.filter = chipIds.indexOf(id).coerceAtLeast(0)
            render()
        }

        findViewById<View>(R.id.search_pill).setOnClickListener { startActivity(Intent(this, SearchActivity::class.java)) }
        findViewById<View>(R.id.fab).setOnClickListener { startActivity(Intent(this, ThreadActivity::class.java)) }
        Notifier.ensureChannels(this)
        OvernightDeleteService.ensureChannel(this)
        CleanupJob.schedule(this)
        // Notifications, plus contacts once (names and "unknown number" detection are on by default).
        val wanted = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) wanted += Manifest.permission.POST_NOTIFICATIONS
        if ((settings.contactNames || settings.quietUnknown) && !settings.contactsAsked &&
            checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED
        ) {
            wanted += Manifest.permission.READ_CONTACTS
            settings.contactsAsked = true
        }
        if (wanted.isNotEmpty()) requestPermissions(wanted.toTypedArray(), REQ_NOTIF)

        // Show the last list immediately; a fresh load replaces it.
        SmsRepo.cache?.let { all = it; loaded = true; render() }
    }

    override fun onResume() {
        super.onResume()
        if (SetupActivity.needed(this)) { openSetup(); return }
        contentResolver.registerContentObserver(Telephony.Sms.CONTENT_URI, true, observer)
        load()
        if (settings.backupCount > 0) offerRestore() else maybeOfferInitialCleanup()
        // Catch up on "delete after copying" if its alarm was lost (e.g. after a restart).
        SmsRepo.io.execute { try { OtpAutoDelete.runDue(this) } catch (e: Exception) { Diag.error("otp auto-delete", e) } }
    }

    override fun onPause() {
        super.onPause()
        contentResolver.unregisterContentObserver(observer)
        handler.removeCallbacks(reload)
    }

    /** Not the default SMS app (never set, or another app took over): show the full-screen setup instead. */
    private fun openSetup() {
        startActivity(Intent(this, SetupActivity::class.java))
        finish()
    }

    private fun load() {
        if (checkSelfPermission(Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) {
            loaded = true; all = emptyList(); render(); return
        }
        // One load at a time: if one is already queued or running, ask it to run once more instead of stacking up.
        if (loadRunning) { loadAgain = true; return }
        loadRunning = true
        val seq = ++loadSeq
        // If the phone's database is busy (e.g. finishing a delete), say so instead of a silent spinner.
        handler.postDelayed({
            if (loadRunning && !loaded) empty.text = "Waiting for the phone's message database…\nIt may still be finishing a delete. This clears by itself."
        }, 4000)
        SmsRepo.reader.execute {
            val data = try { SmsRepo.conversations(this, settings) } catch (e: Exception) { Diag.error("inbox load", e); emptyList() }
            val names = Contacts.enabled(this)
            data.forEach {
                it.known = Contacts.isKnown(this, it.address)
                if (names && it.known == true) it.name = Contacts.label(this, it.address)
            }
            markQuietRead(data)
            runOnUiThread {
                loadRunning = false
                if (seq == loadSeq) {
                    loaded = true
                    all = data
                    render()
                }
                if (loadAgain) { loadAgain = false; load() }
            }
        }
    }

    /**
     * Unread messages that never got a notification (muted senders, unknown numbers, spam, blocked) are marked read,
     * e.g. older ones from before these rules or from another SMS app. Self-limiting: the next load finds none.
     * Skips a conversation whose latest message did notify (an OTP or an always-notify word).
     */
    private fun markQuietRead(data: List<Conversation>) {
        if (!SmsRepo.isDefault(this)) return
        val blocked = settings.blockedKeys
        val words = settings.spamWords
        val notifyWords = settings.notifyWords
        val quiet = data.filter { c ->
            c.unread > 0 &&
                (settings.isSilenced(c.address, c.known) || isSpam(c, blocked, words)) &&
                !(settings.notifyOtp && Otp.find(c.snippet) != null) &&
                !Settings.containsAny(c.snippet, notifyWords)
        }
        if (quiet.isEmpty()) return
        val ids = quiet.flatMap { it.threadIds }.toLongArray()
        quiet.forEach { it.unread = 0 } // shown as read right away
        SmsRepo.io.execute {
            try {
                SmsRepo.markRead(this, ids)
                Diag.log("marked read: ${quiet.size} conversation(s) with no notifications")
            } catch (e: Exception) { Diag.error("mark quiet read", e) }
        }
    }

    private fun isSpam(c: Conversation, blocked: Set<String>, words: String) =
        c.key in blocked || Spam.suspected(c.address, c.snippet, words, c.known)

    private fun render() {
        val blocked = settings.blockedKeys
        val words = settings.spamWords
        val filter = settings.filter
        val shown = if (filter == 4) all.filter { isSpam(it, blocked, words) } else {
            val clean = all.filter { !isSpam(it, blocked, words) }
            when (filter) {
                1 -> clean.filter { !Sender.isBusiness(it.address) }
                2 -> clean.filter { Otp.find(it.snippet) != null }
                3 -> clean.filter { Sender.isBusiness(it.address) }
                // Smart tabs: sorted by what the latest message says.
                5 -> clean.filter { Topics.of(it.address, it.snippet) == Topic.TRANSACTION }
                6 -> clean.filter { Topics.of(it.address, it.snippet) == Topic.DELIVERY }
                7 -> clean.filter { Topics.of(it.address, it.snippet) == Topic.OFFER }
                else -> clean
            }
        }
        empty.text = when {
            !loaded -> "Loading conversations…"
            filter == 1 -> "No personal messages"
            filter == 2 -> "No conversations whose latest message is an OTP"
            filter == 3 -> "No business messages"
            filter == 4 -> "No suspected spam or blocked senders"
            filter == 5 -> "No transaction alerts"
            filter == 6 -> "No delivery updates"
            filter == 7 -> "No offers"
            else -> "No messages"
        }
        adapter.set(shown)
    }

    private fun open(c: Conversation) = startActivity(
        Intent(this, ThreadActivity::class.java)
            .putExtra("thread_ids", c.threadIds.toLongArray())
            .putExtra("address", c.address)
    )


    private fun requireDefault(): Boolean {
        if (SmsRepo.isDefault(this)) return true
        Toast.makeText(this, "Set Quiet SMS as the default SMS app first", Toast.LENGTH_LONG).show()
        return false
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private fun pad() = (24 * resources.displayMetrics.density).toInt()

    /** Builds a delete plan on the write thread (counting only), then asks before deleting anything. */
    private fun planThenConfirm(
        title: String,
        detail: String = "Kept senders and locked messages are skipped. This cannot be undone.",
        planner: () -> SmsRepo.DeletePlan,
        isCleanup: Boolean = false,
        overnightJob: String? = null,
    ) {
        if (!requireDefault() || overnightBusy()) return
        val view = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pad(), pad(), pad(), pad())
            addView(ProgressBar(this@MainActivity))
            addView(TextView(this@MainActivity).apply { text = "Counting messages…"; setPadding(pad(), 0, 0, 0) })
        }
        val abandoned = AtomicBoolean(false)
        // Cancellable: counting waits on the phone's database, which may be busy.
        val counting = AlertDialog.Builder(this).setView(view).setCancelable(false)
            .setNegativeButton("Cancel") { _, _ -> abandoned.set(true) }.show()
        SmsRepo.bulk.execute {
            val plan = try { Diag.timed("plan: $title") { planner() } } catch (e: Exception) { Diag.error("plan: $title", e); null }
            runOnUiThread {
                if (isFinishing || abandoned.get()) return@runOnUiThread
                counting.dismiss()
                val n = plan?.total ?: -1
                if (n <= 0) { toast(if (n == 0) "Nothing to delete" else "Couldn't read messages"); return@runOnUiThread }
                // Estimate from this phone's measured speed (shown once something has been deleted before).
                val estSecs = if (settings.msPerRow > 0) n.toLong() * settings.msPerRow / 1000 else -1L
                val slow = estSecs > 3 * 3600
                // Long jobs belong in the background service: offer it when slow (or unmeasured and large).
                val offerOvernight = overnightJob != null && (slow || estSecs > 20 * 60 || (estSecs < 0 && n > 20_000))
                val estimate = (if (estSecs < 0) "" else "\n\nEstimated time on this phone: ${eta(estSecs)}.") +
                    (if (offerOvernight) "\n\nRun overnight keeps deleting in the background with the screen off " +
                        "(best on the charger). You can stop and resume it any time." else "")
                val b = AlertDialog.Builder(this)
                    .setTitle(title)
                    .setMessage("Delete $n messages? $detail$estimate")
                    .setPositiveButton(if (offerOvernight) "Delete now" else "Delete $n") { _, _ -> runDelete(plan!!, isCleanup) }
                    .setNegativeButton("Cancel", null)
                if (offerOvernight) b.setNeutralButton("Run overnight") { _, _ -> confirmOvernight(overnightJob!!) }
                b.show()
            }
        }
    }

    /**
     * Runs a plan in self-sizing batches with progress, speed and time left. Stop closes the dialog at once;
     * the one batch already inside the phone's database finishes in the background. Running it again continues.
     */
    private fun runDelete(plan: SmsRepo.DeletePlan, isCleanup: Boolean) {
        val total = plan.total
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = total }
        val label = TextView(this).apply { text = "Starting… the first batch is small to measure your phone's speed."; setPadding(0, pad() / 2, 0, 0) }
        val warn = TextView(this).apply { visibility = View.GONE; setPadding(0, pad() / 2, 0, 0) }
        val view = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad(), pad(), pad(), pad() / 2)
            addView(bar); addView(label); addView(warn)
        }
        val cancel = AtomicBoolean(false)
        val dialog = AlertDialog.Builder(this)
            .setTitle("Deleting messages")
            .setView(view)
            .setCancelable(false)
            .setNegativeButton("Stop", null)
            .show()
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
            cancel.set(true)
            dialog.dismiss()
            toast("Stopping. The batch already in progress finishes in the background.")
        }
        deleting = true
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val started = SystemClock.elapsedRealtime()
        SmsRepo.bulk.execute {
            val n = try {
                SmsRepo.execute(this, plan, progress = { done, _ ->
                    val secs = (SystemClock.elapsedRealtime() - started) / 1000.0
                    val rate = if (secs > 0) done / secs else 0.0
                    val left = if (rate > 0) ((total - done) / rate).toLong() else -1L
                    runOnUiThread {
                        if (!dialog.isShowing) return@runOnUiThread
                        bar.progress = done
                        label.text = "Deleted $done of $total\n${"%.1f".format(rate)} per second · ${eta(left)} left"
                        // A very slow store: point to the fast route instead of letting this run for days.
                        if (secs > 20 && left > 3 * 3600) {
                            warn.visibility = View.VISIBLE
                            warn.text = "Your phone's message database is deleting slowly. Stop this and use " +
                                "⋮ → Overnight delete instead: it keeps going with the screen off, on the charger. " +
                                "Nothing is lost by stopping."
                        }
                    }
                }, cancelled = { cancel.get() })
            } catch (e: Exception) { -1 }
            if (n > 0) { if (isCleanup) settings.recordCleanup(n) else settings.recordDeleted(n) }
            runOnUiThread {
                deleting = false
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                if (dialog.isShowing && !isFinishing) dialog.dismiss()
                toast(when {
                    n < 0 -> "Delete failed. Settings → Diagnostics has details."
                    cancel.get() -> "Stopped after deleting $n. Run it again to continue."
                    else -> "Deleted $n messages"
                })
                load()
            }
        }
    }

    private fun eta(secs: Long): String = when {
        secs < 0 -> "estimating time"
        secs < 90 -> "about $secs s"
        secs < 5400 -> "about ${secs / 60} min"
        secs < 48 * 3600 -> "about ${secs / 3600} h"
        else -> "about ${secs / 86400} days"
    }

    // ---- fresh start: back up personal → user clears the SMS store → restore ----

    private fun freshStartIntro() {
        if (!requireDefault()) return
        if (settings.backupCount > 0) { offerRestore(force = true); return }
        AlertDialog.Builder(this)
            .setTitle("Fresh start (fast cleanup)")
            .setMessage(
                "Deleting a very large backlog one message at a time can take days on some phones. This is faster:\n\n" +
                    "1. Quiet SMS backs up your personal messages and kept senders (text only) inside the app.\n" +
                    "2. You clear Android's \"Phone and Messaging Storage\". This erases ALL SMS and MMS on the phone instantly.\n" +
                    "3. Quiet SMS puts your personal messages back.\n\n" +
                    "Business messages, OTPs and MMS pictures are not kept. Chats inside Google Messages' chat features (RCS) are not affected. " +
                    "Clearing that storage can also reset mobile-data settings (APN), which usually come back on their own."
            )
            .setPositiveButton("Back up personal messages") { _, _ -> runBackup() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun runBackup() {
        val label = TextView(this).apply {
            text = "Backing up personal messages…\nThis reads every message on the phone, so it can take a few minutes before the count starts moving."
            setPadding(pad(), pad(), pad(), pad())
        }
        val dialog = AlertDialog.Builder(this).setView(label).setCancelable(false).show()
        SmsRepo.bulk.execute {
            val n = try {
                SmsRepo.backupPersonal(this, settings) { done -> runOnUiThread { label.text = "Backing up personal messages… $done" } }
            } catch (e: Exception) { Diag.error("backup", e); -1 }
            runOnUiThread {
                if (!isFinishing) dialog.dismiss()
                when {
                    n < 0 -> toast("Backup failed. Nothing was changed. Settings → Diagnostics has details.")
                    n == 0 -> toast("No personal messages found to back up")
                    else -> showClearStorageSteps(n)
                }
            }
        }
    }

    private fun showClearStorageSteps(n: Int) {
        val erase = maxOf(0, settings.backupPreTotal - n)
        AlertDialog.Builder(this)
            .setTitle("Backed up $n messages")
            .setMessage(
                "Kept: $n personal messages. Erased when you clear storage: about $erase messages " +
                    "(business, OTPs, drafts, MMS). Check these numbers before going on.\n\n" +
                    "Now clear the SMS store:\n\n" +
                    "1. Tap Open below. If it doesn't open, go to Settings → Apps → ⋮ Show system → \"Phone and Messaging Storage\".\n" +
                    "2. Storage → Clear storage (or Clear data).\n" +
                    "3. Come back to Quiet SMS. It will offer to restore your $n messages.\n\n" +
                    "If Clear storage is greyed out, keep this backup and clear the store from a computer instead: " +
                    "turn on USB debugging, connect the phone and run\n" +
                    "adb shell pm clear com.android.providers.telephony\n" +
                    "then restart the phone and open Quiet SMS.\n\n" +
                    "Optional: save a copy of the backup to your files first."
            )
            .setPositiveButton("Open") { _, _ -> openTelephonyStorage() }
            .setNeutralButton("Save a copy…") { _, _ -> saveBackupCopy() }
            .setNegativeButton("Later", null)
            .show()
    }

    private fun openTelephonyStorage() {
        try {
            startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:com.android.providers.telephony")))
        } catch (e: Exception) {
            Diag.error("open telephony settings", e)
            startActivity(Intent(android.provider.Settings.ACTION_MANAGE_ALL_APPLICATIONS_SETTINGS))
        }
    }

    private fun saveBackupCopy() {
        startActivityForResult(
            Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/json").putExtra(Intent.EXTRA_TITLE, "quiet-sms-personal-backup.jsonl"),
            REQ_BACKUP_COPY
        )
    }

    /** After the store was cleared, offer to put the backup back. [force] = opened from the menu. */
    private fun offerRestore(force: Boolean = false) {
        if (settings.backupCount == 0 || restoreAsked && !force || !SmsRepo.isDefault(this) || OvernightDeleteService.running) return
        restoreAsked = true
        SmsRepo.reader.execute {
            val now = try { SmsRepo.totalCount(this) } catch (e: Exception) { -1 }
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                val pre = settings.backupPreTotal
                val cleared = now in 0..maxOf(1000, pre / 20)
                if (!cleared && !force) return@runOnUiThread
                val left = settings.backupCount - settings.restoredUpTo
                AlertDialog.Builder(this)
                    .setTitle(if (cleared) "Restore $left personal messages?" else "Backup waiting")
                    .setMessage(
                        if (cleared) "The SMS store looks cleared. Put your backed-up personal messages back?"
                        else "The SMS store still has $now messages, so it doesn't look cleared yet. Restoring now would create duplicates."
                    )
                    .setPositiveButton(if (cleared) "Restore" else "Show steps again") { _, _ ->
                        if (cleared) runRestore() else showClearStorageSteps(settings.backupCount)
                    }
                    .setNeutralButton("Discard backup") { _, _ -> confirmDiscardBackup() }
                    .setNegativeButton("Later", null)
                    .show()
            }
        }
    }

    private fun confirmDiscardBackup() {
        AlertDialog.Builder(this)
            .setMessage("Delete the backup of ${settings.backupCount} personal messages? Do this only if you didn't clear the SMS store, or saved a copy.")
            .setPositiveButton("Discard") { _, _ -> SmsRepo.discardBackup(this, settings) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun runRestore() {
        val total = settings.backupCount
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = total; progress = settings.restoredUpTo }
        val label = TextView(this).apply { text = "Restoring…"; setPadding(0, pad() / 2, 0, 0) }
        val view = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad(), pad(), pad(), pad() / 2)
            addView(bar); addView(label)
        }
        val cancel = AtomicBoolean(false)
        val dialog = AlertDialog.Builder(this).setTitle("Restoring messages").setView(view).setCancelable(false)
            .setNegativeButton("Pause", null).show()
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
            cancel.set(true); dialog.dismiss(); toast("Paused. Restore continues from here next time.")
        }
        deleting = true // same reason: avoid reloading the inbox after every chunk
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        SmsRepo.bulk.execute {
            val n = try {
                SmsRepo.restoreBackup(this, settings, { done, t ->
                    runOnUiThread { if (dialog.isShowing) { bar.progress = done; label.text = "Restored $done of $t" } }
                }, { cancel.get() })
            } catch (e: Exception) { Diag.error("restore", e); -1 }
            runOnUiThread {
                deleting = false
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                if (dialog.isShowing && !isFinishing) dialog.dismiss()
                if (n < 0) toast("Restore stopped by an error. Open ⋮ → Fresh start to continue.")
                else if (!cancel.get()) toast("Restored $n messages")
                load()
            }
        }
    }

    /** One-time offer to clear the backlog that already matches the retention rules. */
    private fun maybeOfferInitialCleanup() {
        if (settings.initialCleanupDone || cleanupCheckRunning || !SmsRepo.isDefault(this) || OvernightDeleteService.running) return
        cleanupCheckRunning = true
        settings.initialCleanupDone = true
        val personal = if (settings.personalDays == 0) "kept" else "older than ${settings.personalDays} days"
        AlertDialog.Builder(this)
            .setTitle("Clear the backlog?")
            .setMessage(
                "Delete old messages that already match your auto-delete rules (business older than " +
                    "${settings.businessDays} days, OTPs older than ${settings.otpHours} hours, personal $personal)? " +
                    "You'll see the count first."
            )
            .setPositiveButton("Check") { _, _ -> applyCleanupNow() }
            .setNegativeButton("Not now", null)
            .setOnDismissListener { cleanupCheckRunning = false }
            .show()
    }

    private fun applyCleanupNow() =
        planThenConfirm("Apply cleanup rules", planner = { SmsRepo.planCleanup(this, settings) }, isCleanup = true,
            overnightJob = SmsRepo.JOB_CLEANUP)

    // ---- bulk delete ----

    private fun bulkDeleteMenu() {
        if (!requireDefault()) return
        val kinds = SmsRepo.Bulk.values()
        val labels = kinds.map { it.label(settings) } + "Suspected spam and blocked senders"
        AlertDialog.Builder(this)
            .setTitle("Delete in bulk")
            .setItems(labels.toTypedArray()) { _, i ->
                if (i < kinds.size) planThenConfirm(labels[i], planner = { SmsRepo.planBulk(this, settings, kinds[i]) },
                    overnightJob = SmsRepo.bulkJob(kinds[i]))
                else deleteSpam()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun deleteSpam() = planThenConfirm(
        "Delete spam",
        "Spam is guessed from phrases and links (Settings → Spam), never OTPs or saved contacts. " +
            "Check the Spam tab first. Kept senders are skipped. This cannot be undone.",
        { SmsRepo.planSpam(this, settings) },
        overnightJob = SmsRepo.JOB_SPAM,
    )

    // ---- overnight delete (background service, screen off) ----

    /** True (with a hint) when an overnight run owns the write thread, so another long job would just queue for hours. */
    private fun overnightBusy(): Boolean {
        if (!OvernightDeleteService.running) return false
        toast("An overnight delete is running. ⋮ → Overnight delete to see it or stop it.")
        return true
    }

    private fun overnightMenu() {
        if (OvernightDeleteService.running) { overnightStatus(); return }
        if (!requireDefault()) return
        val jobs = SmsRepo.Bulk.values().map { SmsRepo.bulkJob(it) }.toMutableList()
        jobs += listOf(SmsRepo.JOB_SPAM, SmsRepo.JOB_SILENCED, SmsRepo.JOB_CLEANUP)
        val labels = jobs.map { SmsRepo.labelFor(settings, it) }.toMutableList()
        val resume = settings.overnightJob
        if (resume.isNotEmpty()) {
            jobs.add(0, resume)
            labels.add(0, "Resume: ${SmsRepo.labelFor(settings, resume)}")
        }
        AlertDialog.Builder(this)
            .setTitle("Overnight delete")
            .setItems(labels.toTypedArray()) { _, i -> confirmOvernight(jobs[i]) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmOvernight(job: String) {
        if (!requireDefault() || overnightBusy()) return
        AlertDialog.Builder(this)
            .setTitle("Run overnight?")
            .setMessage(
                "${SmsRepo.labelFor(settings, job)}.\n\n" +
                    "Deletes in the background with the screen off, with progress in a notification. " +
                    "It counts first, which can take a couple of minutes.\n\n" +
                    "• Leave the phone on the charger. It pauses when you unplug it " +
                    "(if started off the charger, it pauses at 25% battery).\n" +
                    "• New messages still arrive and are saved as usual.\n" +
                    "• Stop any time from the notification. ⋮ → Overnight delete → Resume continues.\n\n" +
                    "Kept senders and locked messages are skipped. Deleted messages can't be recovered."
            )
            .setPositiveButton("Start") { _, _ ->
                if (overnightBusy()) return@setPositiveButton
                OvernightDeleteService.start(this, job)
                toast("Started. Progress is in the notification; you can close the app.")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Live status while a run is going, with Stop. */
    private fun overnightStatus() {
        val text = TextView(this).apply { setPadding(pad(), pad() / 2, pad(), 0) }
        fun refresh() {
            val d = OvernightDeleteService.done
            val t = OvernightDeleteService.total
            val rate = OvernightDeleteService.ratePerSec()
            val left = if (rate > 0) ((t - d) / rate).toLong() else -1L
            text.text = when {
                !OvernightDeleteService.running -> "Finished. The notification shows the result."
                t == 0 -> "${SmsRepo.labelFor(settings, OvernightDeleteService.job)}\n\nCounting messages…"
                else -> "${SmsRepo.labelFor(settings, OvernightDeleteService.job)}\n\nDeleted $d of $t\n" +
                    "${"%.1f".format(rate)} per second · ${eta(left)} left"
            }
        }
        refresh()
        val dialog = AlertDialog.Builder(this)
            .setTitle("Overnight delete")
            .setView(text)
            .setPositiveButton("Close", null)
            .setNegativeButton("Stop") { _, _ ->
                if (OvernightDeleteService.running) {
                    OvernightDeleteService.stopRequested = true
                    toast("Stopping after the current batch. ⋮ → Overnight delete → Resume continues later.")
                }
            }
            .show()
        val tick = object : Runnable {
            override fun run() {
                if (!dialog.isShowing || isFinishing) return
                refresh()
                handler.postDelayed(this, 2000)
            }
        }
        handler.postDelayed(tick, 2000)
    }

    // ---- multi-select (long-press) ----

    private inner class SelectionMode : AbsListView.MultiChoiceModeListener {
        override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
            menu.add(0, 6, 0, "Select all")
            menu.add(0, 5, 0, "Delete").setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
            menu.add(0, 1, 0, "Mute")
            menu.add(0, 2, 0, "Unmute")
            menu.add(0, 3, 0, "Keep forever")
            menu.add(0, 4, 0, "Stop keeping")
            menu.add(0, 7, 0, "Block…")
            menu.add(0, 8, 0, "Unblock")
            return true
        }

        override fun onPrepareActionMode(mode: ActionMode, menu: Menu) = false

        override fun onItemCheckedStateChanged(mode: ActionMode, position: Int, id: Long, checked: Boolean) {
            mode.title = "${list.checkedItemCount} selected"
        }

        override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
            if (item.itemId == 6) {
                for (i in 0 until adapter.count) list.setItemChecked(i, true)
                return true
            }
            val sel = selected()
            when (item.itemId) {
                1 -> sel.forEach { settings.setSilenced(it.address, true) }
                2 -> sel.forEach { settings.setSilenced(it.address, false) }
                3 -> sel.forEach { settings.setKept(it.address, true) }
                4 -> sel.forEach { settings.setKept(it.address, false) }
                5 -> confirmDelete(sel)
                7 -> blockAndDelete(sel)
                8 -> { sel.forEach { settings.setBlocked(it.address, false) }; toast("Unblocked ${sel.size}") }
            }
            mode.finish()
            load()
            return true
        }

        override fun onDestroyActionMode(mode: ActionMode) = Unit

        private fun selected(): List<Conversation> {
            val checked = list.checkedItemPositions
            return (0 until checked.size()).filter { checked.valueAt(it) }.map { adapter.getItem(checked.keyAt(it)) }
        }
    }

    private fun confirmDelete(sel: List<Conversation>) {
        if (sel.isEmpty()) return
        val ids = sel.flatMap { it.threadIds }.toLongArray()
        planThenConfirm("Delete ${sel.size} conversation(s)", "This cannot be undone.", { SmsRepo.planThreads(this, ids) })
    }

    private fun blockAndDelete(sel: List<Conversation>) {
        if (sel.isEmpty() || !requireDefault()) return
        AlertDialog.Builder(this)
            .setTitle("Block ${sel.size} sender(s)?")
            .setMessage("New messages from them will be discarded without a notification. You can unblock from the Spam tab.")
            .setPositiveButton("Block") { _, _ ->
                sel.forEach { settings.setBlocked(it.address, true) }
                val ids = sel.flatMap { it.threadIds }.toLongArray()
                planThenConfirm("Delete their messages too?", "This cannot be undone.", { SmsRepo.planThreads(this, ids) })
                render()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---- overflow menu ----

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, 16, 0, "Overnight delete…")
        menu.add(0, 10, 0, "Delete in bulk…")
        menu.add(0, 15, 0, "Fresh start (fast cleanup)…")
        menu.add(0, 11, 0, "Apply cleanup rules now")
        menu.add(0, 12, 0, "Delete all from muted senders")
        menu.add(0, 17, 0, "Encrypted backup…")
        menu.add(0, 13, 0, "Export to file")
        menu.add(0, 14, 0, "Settings")
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            16 -> overnightMenu()
            10 -> bulkDeleteMenu()
            15 -> if (!overnightBusy()) freshStartIntro()
            11 -> applyCleanupNow()
            12 -> planThenConfirm("Delete all from muted senders", planner = { SmsRepo.planSilenced(this, settings) },
                overnightJob = SmsRepo.JOB_SILENCED)
            13 -> startExport()
            17 -> vaultMenu()
            14 -> startActivity(Intent(this, SettingsActivity::class.java))
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    // ---- export (Storage Access Framework: no storage permission) ----

    private fun startExport() {
        AlertDialog.Builder(this)
            .setTitle("Export messages to a text file")
            .setItems(arrayOf("Kept senders only", "All messages")) { _, which ->
                exportAll = which == 1
                if (!exportAll && settings.keptKeys.isEmpty()) {
                    toast("No kept senders yet. Long-press a conversation → Keep forever.")
                    return@setItems
                }
                startActivityForResult(
                    Intent(Intent.ACTION_CREATE_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE)
                        .setType("text/plain")
                        .putExtra(Intent.EXTRA_TITLE, "quiet-sms-export.txt"),
                    REQ_EXPORT
                )
            }
            .show()
    }

    // ---- encrypted backup (password-protected file; nothing stored about the password) ----

    private fun vaultMenu() {
        AlertDialog.Builder(this)
            .setTitle("Encrypted backup")
            .setItems(arrayOf("Create encrypted backup", "Restore from encrypted backup")) { _, which ->
                if (which == 0) {
                    startActivityForResult(
                        Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                            .setType("application/octet-stream")
                            .putExtra(Intent.EXTRA_TITLE, "quiet-sms-${SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())}.qsms"),
                        REQ_VAULT_SAVE
                    )
                } else {
                    if (!requireDefault()) return@setItems
                    startActivityForResult(
                        Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"),
                        REQ_VAULT_OPEN
                    )
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun passwordField(hint: String) = EditText(this).apply {
        this.hint = hint
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
    }

    /** Ask for a new password (twice), then encrypt personal + kept messages into [uri]. */
    private fun createVault(uri: Uri) {
        val p1 = passwordField("Password (at least ${Vault.MIN_PASSWORD} characters)")
        val p2 = passwordField("Repeat password")
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad(), pad() / 2, pad(), 0)
            addView(p1); addView(p2)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Set a backup password")
            .setMessage("Backs up personal chats and kept senders. Without this password the file can't be opened, and there's no way to recover it.")
            .setView(box)
            .setPositiveButton("Encrypt", null)
            .setNegativeButton("Cancel") { _, _ -> discardDocument(uri) }
            .show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val a = p1.text.toString()
            when {
                a.length < Vault.MIN_PASSWORD -> { p1.error = "At least ${Vault.MIN_PASSWORD} characters"; return@setOnClickListener }
                a != p2.text.toString() -> { p2.error = "Passwords don't match"; return@setOnClickListener }
            }
            val pw = a.toCharArray()
            p1.text.clear(); p2.text.clear()
            dialog.dismiss()
            toast("Encrypting…")
            Thread {
                val n = try {
                    val (plain, count) = SmsRepo.personalJsonl(this, settings)
                    val sealed = Vault.encrypt(plain, pw)
                    plain.fill(0)
                    contentResolver.openOutputStream(uri, "wt")?.use { it.write(sealed) } ?: throw IllegalStateException("Can't write file")
                    count
                } catch (e: Exception) { Diag.error("encrypted backup", e); -1 } finally { pw.fill('\u0000') }
                Diag.log("encrypted backup: ${if (n >= 0) "$n messages" else "failed"}")
                runOnUiThread {
                    toast(if (n >= 0) "Encrypted backup saved: $n messages" else "Backup failed. Settings → Diagnostics has details.")
                }
            }.start()
        }
    }

    /** A cancelled "save" leaves an empty file behind; remove it. */
    private fun discardDocument(uri: Uri) {
        try { android.provider.DocumentsContract.deleteDocument(contentResolver, uri) } catch (e: Exception) { /* not deletable */ }
    }

    /** Ask for the password, decrypt [uri] and add any messages not already on the phone. */
    private fun restoreVault(uri: Uri) {
        val p = passwordField("Backup password")
        val box = FrameLayout(this).apply { setPadding(pad(), pad() / 2, pad(), 0); addView(p) }
        AlertDialog.Builder(this)
            .setTitle("Restore encrypted backup")
            .setMessage("Messages already on the phone are skipped, so restoring twice is safe.")
            .setView(box)
            .setPositiveButton("Restore") { _, _ ->
                val pw = p.text.toString().toCharArray()
                p.text.clear()
                toast("Decrypting…")
                Thread {
                    val result: String = try {
                        // Capped read: a huge or wrong file fails fast instead of exhausting memory.
                        val bytes = contentResolver.openInputStream(uri)?.use { input ->
                            val out = java.io.ByteArrayOutputStream()
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                if (out.size() > 100 * 1024 * 1024) throw Vault.BadFileException("File is too large to be a Quiet SMS backup")
                            }
                            out.toByteArray()
                        } ?: throw IllegalStateException("Can't read file")
                        val plain = Vault.decrypt(bytes, pw)
                        val (added, skipped) = SmsRepo.importJsonl(this, plain)
                        plain.fill(0)
                        "Restored $added messages ($skipped were already on the phone)"
                    } catch (e: Vault.BadFileException) {
                        e.message ?: "Couldn't open the backup"
                    } catch (e: Exception) {
                        Diag.error("encrypted restore", e); "Restore failed. Settings → Diagnostics has details."
                    } finally { pw.fill('\u0000') }
                    runOnUiThread { toast(result); load() }
                }.start()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val i = permissions.indexOf(Manifest.permission.READ_CONTACTS)
        if (i >= 0 && grantResults.getOrNull(i) == PackageManager.PERMISSION_GRANTED) {
            Contacts.clear()
            load() // show names now
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        when (requestCode) {
            REQ_BACKUP_COPY -> {
                val uri = data?.data
                // Plain thread: only reads our own file, so it shouldn't wait behind a long delete.
                if (resultCode == RESULT_OK && uri != null) Thread {
                    val ok = try {
                        contentResolver.openOutputStream(uri)?.use { out -> SmsRepo.backupFile(this).inputStream().use { it.copyTo(out) } } != null
                    } catch (e: Exception) { Diag.error("save backup copy", e); false }
                    runOnUiThread {
                        toast(if (ok) "Backup copy saved. It isn't encrypted; store it carefully." else "Couldn't save the copy")
                        showClearStorageSteps(settings.backupCount)
                    }
                }.start()
                return
            }
            REQ_VAULT_SAVE -> { data?.data?.let { if (resultCode == RESULT_OK) createVault(it) }; return }
            REQ_VAULT_OPEN -> { data?.data?.let { if (resultCode == RESULT_OK) restoreVault(it) }; return }
            REQ_EXPORT -> {
                val uri = data?.data
                if (resultCode == RESULT_OK && uri != null) {
                    val keys = if (exportAll) null else settings.keptKeys
                    toast("Exporting…")
                    // Read-only, so its own thread: it shouldn't wait hours behind an overnight delete.
                    Thread {
                        val n = try { contentResolver.openOutputStream(uri)?.use { SmsRepo.export(this, it, keys) } ?: 0 } catch (e: Exception) { Diag.error("export", e); -1 }
                        runOnUiThread { toast(if (n < 0) "Export failed" else "Exported $n messages. The file is not encrypted; store it carefully.") }
                    }.start()
                }
                return
            }
        }
        super.onActivityResult(requestCode, resultCode, data)
    }

    inner class ConversationAdapter : BaseAdapter() {
        private var items: List<Conversation> = emptyList()
        fun set(v: List<Conversation>) { items = v; notifyDataSetChanged() }
        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val v = convertView ?: layoutInflater.inflate(R.layout.item_conversation, parent, false).also { it.tag = Holder(it) }
            val h = v.tag as Holder
            val c = items[position]
            val unread = c.unread > 0
            Avatar.bind(h.avatar, c.key, c.displayName)
            h.title.text = c.displayName
            h.snippet.text = c.snippet
            // Unread: accent-coloured time, darker preview and a dot. Read: grey, no dot.
            h.snippet.setTextColor(if (unread) h.primaryColors else h.secondaryColors)
            if (unread) h.date.setTextColor(getColor(R.color.accent_text)) else h.date.setTextColor(h.secondaryColors)
            h.date.typeface = if (unread) Holder.medium else Typeface.DEFAULT
            // Latest message has a code: one tap copies it without opening the chat.
            val code = Otp.find(c.snippet)
            h.otp.visibility = if (code != null) View.VISIBLE else View.GONE
            if (code != null) {
                h.otp.text = "Copy $code"
                h.otp.contentDescription = "Copy code"
                h.otp.setOnClickListener {
                    Clip.copy(this@MainActivity, code, sensitive = true)
                    // "Delete after copying" needs the message id; the row only has the thread.
                    if (settings.deleteCopiedOtp) {
                        val threads = c.threadIds.toList()
                        SmsRepo.reader.execute { OtpAutoDelete.copied(this@MainActivity, SmsRepo.latestIncomingId(this@MainActivity, threads)) }
                    }
                }
            } else h.otp.setOnClickListener(null)
            h.date.text = Fmt.date(this@MainActivity, c.date)
            // Read mute/keep/block live from settings so toggles show immediately, even on a cached list.
            h.scam.show(Scam.warning(c.address, c.snippet, c.known) != null)
            h.blocked.show(settings.isBlocked(c.address))
            h.kept.show(settings.isKept(c.address))
            h.muted.show(settings.isSilenced(c.address, c.known))
            h.unreadDot.show(unread)
            return v
        }
    }

    private fun View.show(visible: Boolean) { visibility = if (visible) View.VISIBLE else View.GONE }

    private class Holder(v: View) {
        val avatar: TextView = v.findViewById(R.id.avatar)
        val title: TextView = v.findViewById(R.id.title)
        val snippet: TextView = v.findViewById(R.id.snippet)
        val date: TextView = v.findViewById(R.id.date)
        val otp: TextView = v.findViewById(R.id.otp_copy)
        val scam: View = v.findViewById(R.id.icon_scam)
        val blocked: View = v.findViewById(R.id.icon_blocked)
        val kept: View = v.findViewById(R.id.icon_kept)
        val muted: View = v.findViewById(R.id.icon_muted)
        val unreadDot: View = v.findViewById(R.id.unread_dot)
        // Theme text colours as laid out, so read rows go back to exactly the same grey.
        val primaryColors: android.content.res.ColorStateList = title.textColors
        val secondaryColors: android.content.res.ColorStateList = snippet.textColors

        companion object {
            val medium: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
    }

    companion object {
        private const val REQ_NOTIF = 2
        private const val REQ_EXPORT = 3
        private const val REQ_BACKUP_COPY = 4
        private const val REQ_VAULT_SAVE = 5
        private const val REQ_VAULT_OPEN = 6
    }
}
