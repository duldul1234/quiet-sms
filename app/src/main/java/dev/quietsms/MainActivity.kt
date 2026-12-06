package dev.quietsms

import android.Manifest
import android.app.AlertDialog
import android.app.role.RoleManager
import android.content.Intent
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Telephony
import android.view.ActionMode
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast

class MainActivity : BaseActivity() {
    private lateinit var list: ListView
    private lateinit var banner: Button
    private lateinit var empty: TextView
    private var all: List<Conversation> = emptyList()
    private var loaded = false
    private var loadSeq = 0
    private val adapter = ConversationAdapter()
    private val handler = Handler(Looper.getMainLooper())
    private val reload = Runnable { load() }
    private val observer = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
            handler.removeCallbacks(reload)
            handler.postDelayed(reload, 600) // debounce bulk deletes
        }
    }
    private val chipIds = intArrayOf(R.id.filter_all, R.id.filter_personal, R.id.filter_otp, R.id.filter_business)
    private var cleanupCheckRunning = false
    private var exportAll = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        setupChrome(R.id.list, R.id.fab_holder)
        title = "Messages"
        list = findViewById(R.id.list)
        banner = findViewById(R.id.banner)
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
        banner.setOnClickListener { requestDefaultRole() }
        Notifier.ensureChannels(this)
        CleanupJob.schedule(this)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)

        // Show the last list immediately; a fresh load replaces it.
        SmsRepo.cache?.let { all = it; loaded = true; render() }
    }

    override fun onResume() {
        super.onResume()
        refreshBanner()
        contentResolver.registerContentObserver(Telephony.Sms.CONTENT_URI, true, observer)
        load()
        maybeOfferInitialCleanup()
    }

    override fun onPause() {
        super.onPause()
        contentResolver.unregisterContentObserver(observer)
        handler.removeCallbacks(reload)
    }

    private fun refreshBanner() {
        banner.visibility = if (SmsRepo.isDefault(this)) View.GONE else View.VISIBLE
    }

    private fun load() {
        if (checkSelfPermission(Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) {
            loaded = true; all = emptyList(); render(); return
        }
        val seq = ++loadSeq
        SmsRepo.reader.execute {
            val data = SmsRepo.conversations(this, settings)
            if (Contacts.enabled(this)) data.forEach { if (!Sender.isBusiness(it.address)) it.name = Contacts.label(this, it.address) }
            runOnUiThread {
                if (seq != loadSeq) return@runOnUiThread
                loaded = true
                all = data
                render()
            }
        }
    }

    private fun render() {
        val shown = when (settings.filter) {
            1 -> all.filter { !Sender.isBusiness(it.address) }
            2 -> all.filter { Otp.find(it.snippet) != null }
            3 -> all.filter { Sender.isBusiness(it.address) }
            else -> all
        }
        empty.text = when {
            !loaded -> "Loading conversations…"
            settings.filter == 1 -> "No personal messages"
            settings.filter == 2 -> "No conversations whose latest message is an OTP"
            settings.filter == 3 -> "No business messages"
            else -> "No messages"
        }
        adapter.set(shown)
    }

    private fun open(c: Conversation) = startActivity(
        Intent(this, ThreadActivity::class.java)
            .putExtra("thread_ids", c.threadIds.toLongArray())
            .putExtra("address", c.address)
    )

    private fun requestDefaultRole() {
        if (Build.VERSION.SDK_INT >= 29) {
            startActivityForResult(getSystemService(RoleManager::class.java).createRequestRoleIntent(RoleManager.ROLE_SMS), REQ_ROLE)
        } else {
            startActivity(Intent(Telephony.Sms.Intents.ACTION_CHANGE_DEFAULT).putExtra(Telephony.Sms.Intents.EXTRA_PACKAGE_NAME, packageName))
        }
    }

    private fun requireDefault(): Boolean {
        if (SmsRepo.isDefault(this)) return true
        Toast.makeText(this, "Set Quiet SMS as the default SMS app first", Toast.LENGTH_LONG).show()
        return false
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    /** Runs [work] on the write thread behind a small progress dialog, then hands the result to [done]. */
    private fun runBusy(message: String, work: () -> Int, done: (Int) -> Unit) {
        val pad = (24 * resources.displayMetrics.density).toInt()
        val view = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(ProgressBar(this@MainActivity))
            addView(TextView(this@MainActivity).apply { text = message; setPadding(pad, 0, 0, 0) })
        }
        val dialog = AlertDialog.Builder(this).setView(view).setCancelable(false).show()
        SmsRepo.io.execute {
            val n = try { work() } catch (e: Exception) { -1 }
            runOnUiThread {
                if (!isFinishing) dialog.dismiss()
                done(n)
            }
        }
    }

    /** One-time offer to clear the backlog that already matches the retention rules. */
    private fun maybeOfferInitialCleanup() {
        if (settings.initialCleanupDone || cleanupCheckRunning || !SmsRepo.isDefault(this)) return
        cleanupCheckRunning = true
        SmsRepo.io.execute {
            val n = try { SmsRepo.cleanupCount(this, settings) } catch (e: Exception) { 0 }
            runOnUiThread {
                cleanupCheckRunning = false
                settings.initialCleanupDone = true
                if (n == 0 || isFinishing) return@runOnUiThread
                val personal = if (settings.personalDays == 0) "kept" else "older than ${settings.personalDays} days"
                AlertDialog.Builder(this)
                    .setTitle("Clear the backlog?")
                    .setMessage(
                        "$n messages already match your auto-delete rules: business older than " +
                            "${settings.businessDays} days, OTPs older than ${settings.otpHours} hours, personal $personal. " +
                            "Kept senders and locked messages are skipped. This cannot be undone."
                    )
                    .setPositiveButton("Delete $n") { _, _ ->
                        runBusy("Deleting $n messages…", { SmsRepo.cleanup(this, settings) }) { d ->
                            toast(if (d < 0) "Delete failed" else "Deleted $d messages")
                        }
                    }
                    .setNegativeButton("Not now", null)
                    .show()
            }
        }
    }

    // ---- bulk delete ----

    private fun bulkDeleteMenu() {
        if (!requireDefault()) return
        val kinds = SmsRepo.Bulk.values()
        AlertDialog.Builder(this)
            .setTitle("Delete in bulk")
            .setItems(kinds.map { it.label(settings) }.toTypedArray()) { _, i -> confirmBulk(kinds[i]) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmBulk(kind: SmsRepo.Bulk) {
        runBusy("Counting…", { SmsRepo.bulkCount(this, settings, kind) }) { n ->
            if (n <= 0) {
                toast(if (n == 0) "Nothing to delete" else "Couldn't count messages")
                return@runBusy
            }
            AlertDialog.Builder(this)
                .setTitle(kind.label(settings))
                .setMessage("Delete $n messages? Kept senders and locked messages are skipped. This cannot be undone.")
                .setPositiveButton("Delete $n") { _, _ ->
                    runBusy("Deleting $n messages…", { SmsRepo.bulkDelete(this, settings, kind) }) { d ->
                        toast(if (d < 0) "Delete failed" else "Deleted $d messages")
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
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
        if (sel.isEmpty() || !requireDefault()) return
        val total = sel.sumOf { it.count }
        AlertDialog.Builder(this)
            .setMessage("Delete ${sel.size} conversation(s), $total message(s)? This cannot be undone.")
            .setPositiveButton("Delete") { _, _ ->
                runBusy("Deleting $total messages…", {
                    val ids = sel.flatMap { it.threadIds }.toLongArray()
                    SmsRepo.deleteThreads(this, ids).also { settings.recordDeleted(it) }
                }) { d -> toast(if (d < 0) "Delete failed" else "Deleted $d messages") }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---- overflow menu ----

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, 10, 0, "Delete in bulk…")
        menu.add(0, 11, 0, "Apply cleanup rules now")
        menu.add(0, 12, 0, "Delete all from muted senders")
        menu.add(0, 13, 0, "Export to file")
        menu.add(0, 14, 0, "Settings")
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            10 -> bulkDeleteMenu()
            11 -> if (requireDefault()) runBusy("Cleaning up…", { SmsRepo.cleanup(this, settings) }) { n ->
                toast(if (n < 0) "Cleanup failed" else "Deleted $n old message(s)")
            }
            12 -> if (requireDefault()) AlertDialog.Builder(this)
                .setMessage("Delete every message from muted senders? Kept senders and locked messages are skipped. This cannot be undone.")
                .setPositiveButton("Delete") { _, _ ->
                    runBusy("Deleting…", { SmsRepo.deleteSilenced(this, settings) }) { n ->
                        toast(if (n < 0) "Delete failed" else "Deleted $n message(s)")
                    }
                }
                .setNegativeButton("Cancel", null).show()
            13 -> startExport()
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

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        when (requestCode) {
            REQ_ROLE -> { refreshBanner(); load(); return }
            REQ_EXPORT -> {
                val uri = data?.data
                if (resultCode == RESULT_OK && uri != null) {
                    val keys = if (exportAll) null else settings.keptKeys
                    runBusy("Exporting…", {
                        contentResolver.openOutputStream(uri)?.use { SmsRepo.export(this, it, keys) } ?: 0
                    }) { n -> toast(if (n < 0) "Export failed" else "Exported $n messages. The file is not encrypted; store it carefully.") }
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
            val v = convertView ?: layoutInflater.inflate(R.layout.item_conversation, parent, false)
            val c = items[position]
            val unread = c.unread > 0
            Avatar.bind(v.findViewById(R.id.avatar), c.key, c.displayName)
            val title = v.findViewById<TextView>(R.id.title)
            title.text = c.displayName
            title.setTypeface(null, if (unread) Typeface.BOLD else Typeface.NORMAL)
            val snippet = v.findViewById<TextView>(R.id.snippet)
            snippet.text = c.snippet
            snippet.setTypeface(null, if (unread) Typeface.BOLD else Typeface.NORMAL)
            v.findViewById<TextView>(R.id.date).text = Fmt.date(this@MainActivity, c.date)
            v.findViewById<TextView>(R.id.muted).text = (if (c.kept) "🔒" else "") + (if (c.silenced) "🔕" else "")
            v.findViewById<View>(R.id.unread_dot).visibility = if (unread) View.VISIBLE else View.GONE
            return v
        }
    }

    companion object {
        private const val REQ_ROLE = 1
        private const val REQ_NOTIF = 2
        private const val REQ_EXPORT = 3
    }
}
