package dev.quietsms

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.os.Handler
import android.os.Looper
import android.provider.Telephony
import android.provider.Telephony.Sms
import android.text.Editable
import android.text.TextWatcher
import android.telephony.SubscriptionInfo
import android.view.ContextMenu
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.AutoCompleteTextView
import android.widget.BaseAdapter
import android.widget.SimpleCursorAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast

class ThreadActivity : BaseActivity() {
    private lateinit var list: ListView
    private lateinit var input: EditText
    private lateinit var simButton: Button
    private lateinit var recipient: AutoCompleteTextView
    private lateinit var empty: TextView
    private var pickedName: String? = null
    private var reading = false
    @Volatile private var threadIds = LongArray(0)
    @Volatile private var address = ""
    @Volatile private var known: Boolean? = null // saved in contacts; unknown numbers are quiet by default
    private var subs: List<SubscriptionInfo> = emptyList()
    private val adapter = MsgAdapter()
    private val handler = Handler(Looper.getMainLooper())
    private val reload = Runnable { load() }
    private val observer = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
            handler.removeCallbacks(reload); handler.postDelayed(reload, 300)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_thread)
        list = findViewById(R.id.list)
        input = findViewById(R.id.input)
        simButton = findViewById(R.id.sim)
        recipient = findViewById(R.id.recipient)

        address = intent.getStringExtra("address").orEmpty()
        threadIds = intent.getLongArrayExtra("thread_ids") ?: LongArray(0)
        // Text from an sms: link, passed on by ComposeActivity. Never sent without a tap on Send.
        intent.getStringExtra("draft")?.let { input.setText(it) }

        // Alphanumeric senders can't receive replies, so hide the composer for them.
        val business = address.isNotEmpty() && Sender.isBusiness(address)
        findViewById<View>(R.id.composer).visibility = if (business) View.GONE else View.VISIBLE
        setupChrome(if (business) R.id.list else R.id.composer)
        actionBar?.setDisplayHomeAsUpEnabled(true)
        if (address.isEmpty()) {
            // "Start chat": ask for the number first.
            title = "New message"
            recipient.visibility = View.VISIBLE
            recipient.requestFocus()
            if (checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED) attachContactSearch()
            else requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS), REQ_CONTACTS)
        } else {
            title = Sender.display(address)
            SmsRepo.chat.execute {
                val name = Contacts.label(this, address)
                known = Contacts.isKnown(this, address)
                // Re-render so scam warnings reflect whether this is a saved contact.
                runOnUiThread { title = name; invalidateOptionsMenu(); adapter.notifyDataSetChanged() }
            }
        }

        empty = findViewById(R.id.empty)
        if (address.isEmpty() && threadIds.isEmpty()) empty.text = ""
        list.emptyView = empty
        list.adapter = adapter
        registerForContextMenu(list)
        // Replying is the usual next step for a person: put the cursor in the message box (keyboard opens on tap).
        if (!business && address.isNotEmpty()) input.requestFocus()

        if (!business) setupQuickReplies()

        subs = Sims.active(this)
        simButton.visibility = if (subs.size > 1 && !business) View.VISIBLE else View.GONE
        updateSimButton()
        simButton.setOnClickListener { cycleSim() }

        findViewById<View>(R.id.send).setOnClickListener {
            val text = input.text.toString().trim()
            if (text.isEmpty()) return@setOnClickListener
            if (!SmsRepo.isDefault(this)) { toast("Set Quiet SMS as the default SMS app first"); return@setOnClickListener }
            if (address.isEmpty()) {
                val to = recipient.text.toString().filter { it.isDigit() || it == '+' }
                if (to.count { it.isDigit() } < 3) { toast("Pick a contact or enter a phone number"); return@setOnClickListener }
                address = to
                recipient.visibility = View.GONE
                title = pickedName ?: Sender.display(address)
                invalidateOptionsMenu()
            }
            input.setText("")
            val subId = settings.sendSubId
            SmsRepo.io.execute {
                SmsRepo.send(this, address, text, subId)
                if (threadIds.isEmpty()) threadIds = SmsRepo.threadIdsFor(this, address)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (!locked) startReading()
    }

    override fun onUnlocked() = startReading()

    /** Loads the chat, which also marks it read and clears its notification. Only once the app lock is passed. */
    private fun startReading() {
        if (reading) return
        reading = true
        Notifier.cancel(this, address)
        contentResolver.registerContentObserver(Telephony.Sms.CONTENT_URI, true, observer)
        load()
    }

    override fun onPause() {
        super.onPause()
        reading = false
        contentResolver.unregisterContentObserver(observer)
        handler.removeCallbacks(reload)
    }

    private fun load() {
        if (checkSelfPermission(Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) return
        if (address.isEmpty() && threadIds.isEmpty()) return
        SmsRepo.chat.execute {
            if (threadIds.isEmpty() && address.isNotEmpty()) threadIds = SmsRepo.threadIdsFor(this, address)
            val msgs = try {
                Diag.timed("chat load (${threadIds.size} thread(s))") { SmsRepo.messages(this, threadIds) }
            } catch (e: Exception) { Diag.error("chat load", e); emptyList() }
            // Self-limiting: once marked read, the next reload finds nothing unread and writes nothing.
            if (msgs.any { !it.read && it.type == Sms.MESSAGE_TYPE_INBOX }) SmsRepo.markRead(this, threadIds)
            runOnUiThread {
                empty.text = "No SMS stored for this conversation.\n\nChats sent with Google Messages' chat features (RCS) " +
                    "are kept inside Google Messages and can't be read by other apps. New texts you send from here go as SMS."
                adapter.set(msgs)
                actionBar?.subtitle = if (msgs.size >= SmsRepo.THREAD_LIMIT) "Latest ${SmsRepo.THREAD_LIMIT} messages" else null
                if (msgs.isNotEmpty()) list.setSelection(msgs.size - 1)
            }
        }
    }

    /** Saved replies above the message box: tap one to put it in the box, then edit or send. Hidden while typing. */
    private fun setupQuickReplies() {
        val replies = QuickReplies.parse(settings.quickReplies)
        if (replies.isEmpty()) return
        val scroll = findViewById<View>(R.id.quick_scroll)
        val row = findViewById<LinearLayout>(R.id.quick_replies)
        val dp = resources.displayMetrics.density
        for (r in replies) {
            row.addView(TextView(this).apply {
                text = r
                textSize = 14f
                setBackgroundResource(R.drawable.chip_bg)
                setPadding((14 * dp).toInt(), (6 * dp).toInt(), (14 * dp).toInt(), (6 * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = (8 * dp).toInt() }
                setOnClickListener {
                    input.setText(r)
                    input.setSelection(input.text.length)
                    input.requestFocus()
                }
            })
        }
        val sync = { scroll.visibility = if (input.text.isNullOrEmpty()) View.VISIBLE else View.GONE }
        sync()
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = sync()
        })
    }

    /** Suggests contacts by name or number as you type in "To:". Matching runs off the main thread. */
    private fun attachContactSearch() {
        val adapter = SimpleCursorAdapter(
            this, android.R.layout.simple_list_item_2, null,
            arrayOf(Phone.DISPLAY_NAME, Phone.NUMBER), intArrayOf(android.R.id.text1, android.R.id.text2), 0
        )
        adapter.setFilterQueryProvider { q ->
            if (q.isNullOrBlank()) null else try {
                contentResolver.query(
                    Uri.withAppendedPath(Phone.CONTENT_FILTER_URI, Uri.encode(q.toString().trim())),
                    arrayOf(Phone._ID, Phone.DISPLAY_NAME, Phone.NUMBER), null, null, null
                )
            } catch (e: Exception) { null }
        }
        adapter.setCursorToStringConverter { c -> c.getString(c.getColumnIndexOrThrow(Phone.NUMBER)) }
        recipient.setAdapter(adapter)
        recipient.setOnItemClickListener { _, _, pos, _ ->
            val c = adapter.getItem(pos) as? Cursor
            pickedName = c?.getString(c.getColumnIndexOrThrow(Phone.DISPLAY_NAME))
            input.requestFocus()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CONTACTS && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) attachContactSearch()
    }

    private fun updateSimButton() {
        simButton.text = Sims.label(subs, settings.sendSubId) ?: "Default SIM"
    }

    private fun cycleSim() {
        val ids = listOf(-1) + subs.map { it.subscriptionId }
        settings.sendSubId = ids[(ids.indexOf(settings.sendSubId) + 1) % ids.size]
        updateSimButton()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    /** Opened from a notification or another app: going back lands on the inbox instead of leaving the app. */
    private fun close() {
        if (isTaskRoot) startActivity(Intent(this, MainActivity::class.java))
        finish()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() = close()

    // ---- long-press on a message ----

    override fun onCreateContextMenu(menu: ContextMenu, v: View, info: ContextMenu.ContextMenuInfo?) {
        val m = adapter.getItem((info as AdapterView.AdapterContextMenuInfo).position)
        menu.add(0, 1, 0, "Copy text")
        Otp.find(m.body)?.let { menu.add(0, 2, 0, "Copy code $it") }
        menu.add(0, 3, 0, "Delete message")
    }

    override fun onContextItemSelected(item: MenuItem): Boolean {
        val m = adapter.getItem((item.menuInfo as AdapterView.AdapterContextMenuInfo).position)
        when (item.itemId) {
            1 -> Clip.copy(this, m.body, sensitive = false)
            2 -> Otp.find(m.body)?.let { Clip.copy(this, it, sensitive = true); OtpAutoDelete.copied(this, m.id) }
            3 -> if (SmsRepo.isDefault(this)) SmsRepo.io.execute { SmsRepo.deleteMessage(this, m.id) }
                 else toast("Set Quiet SMS as the default SMS app first")
        }
        return true
    }

    // ---- top menu ----

    private fun muteTitle() = if (settings.isSilenced(address, known)) "Unmute (notify me)" else "Mute (no notifications)"
    private fun keepTitle() = if (settings.isKept(address)) "Stop keeping" else "Keep forever (never auto-delete)"

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, 10, 0, muteTitle())
        menu.add(0, 12, 0, keepTitle())
        menu.add(0, 13, 0, blockTitle())
        menu.add(0, 11, 0, "Delete conversation")
        return true
    }

    private fun blockTitle() = if (settings.isBlocked(address)) "Unblock" else "Block & delete…"

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        val hasSender = address.isNotEmpty()
        menu.findItem(10)?.apply { title = muteTitle(); isVisible = hasSender }
        menu.findItem(12)?.apply { title = keepTitle(); isVisible = hasSender }
        menu.findItem(13)?.apply { title = blockTitle(); isVisible = hasSender }
        menu.findItem(11)?.isVisible = hasSender
        return true
    }

    /** Deletes this conversation in batches on the write thread (big business threads can hold many thousands). */
    private fun deleteConversationInBackground() {
        val ids = threadIds
        val addr = address
        val app = applicationContext
        val work = Runnable {
            try {
                // Opened from a notification, ids may not be resolved yet: look them up here instead of deleting nothing.
                val targetIds = if (ids.isNotEmpty()) ids else SmsRepo.threadIdsFor(app, addr)
                val n = SmsRepo.execute(app, SmsRepo.planThreads(app, targetIds))
                Settings(app).recordDeleted(n)
            } catch (e: Exception) {
                Diag.error("delete conversation", e)
            }
            SmsRepo.cache = null
        }
        // During an overnight run the write thread is busy for hours: interleave with its batches instead of waiting.
        if (OvernightDeleteService.running) Thread(work).start() else SmsRepo.bulk.execute(work)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            android.R.id.home -> close()
            10 -> {
                val nowSilenced = !settings.isSilenced(address, known)
                settings.setSilenced(address, nowSilenced)
                toast(if (nowSilenced) "Muted" else "Notifications on")
            }
            12 -> {
                val nowKept = !settings.isKept(address)
                settings.setKept(address, nowKept)
                toast(if (nowKept) "Kept: never auto-deleted" else "No longer kept")
            }
            11 -> AlertDialog.Builder(this)
                .setMessage("Delete this whole conversation? This cannot be undone.")
                .setPositiveButton("Delete") { _, _ ->
                    if (!SmsRepo.isDefault(this)) { toast("Set Quiet SMS as the default SMS app first"); return@setPositiveButton }
                    deleteConversationInBackground()
                    finish()
                }
                .setNegativeButton("Cancel", null).show()
            13 -> if (settings.isBlocked(address)) {
                settings.setBlocked(address, false)
                toast("Unblocked")
            } else AlertDialog.Builder(this)
                .setTitle("Block ${title}?")
                .setMessage("New messages from this sender will be discarded without a notification, and this conversation will be deleted. This cannot be undone.")
                .setPositiveButton("Block & delete") { _, _ ->
                    if (!SmsRepo.isDefault(this)) { toast("Set Quiet SMS as the default SMS app first"); return@setPositiveButton }
                    settings.setBlocked(address, true)
                    deleteConversationInBackground()
                    finish()
                }
                .setNegativeButton("Cancel", null).show()
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    inner class MsgAdapter : BaseAdapter() {
        private var items: List<Msg> = emptyList()
        fun set(v: List<Msg>) { items = v; notifyDataSetChanged() }
        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = items[position].id
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val v = (convertView ?: layoutInflater.inflate(R.layout.item_message, parent, false)) as LinearLayout
            val m = items[position]
            val incoming = m.type == Sms.MESSAGE_TYPE_INBOX
            v.gravity = if (incoming) Gravity.START else Gravity.END
            val day = v.findViewById<TextView>(R.id.day)
            val newDay = position == 0 || !Fmt.sameDay(items[position - 1].date, m.date)
            day.visibility = if (newDay) View.VISIBLE else View.GONE
            if (newDay) day.text = Fmt.day(this@ThreadActivity, m.date)
            val body = v.findViewById<TextView>(R.id.body)
            body.text = m.body
            body.setBackgroundResource(if (incoming) R.drawable.bubble_in else R.drawable.bubble_out)
            // Incoming message with a code: tap the chip under the bubble to copy it.
            val chip = v.findViewById<TextView>(R.id.otp_copy)
            val code = if (incoming) Otp.find(m.body) else null
            chip.visibility = if (code != null) View.VISIBLE else View.GONE
            if (code != null) {
                chip.text = "Copy $code"
                chip.contentDescription = "Copy code"
                chip.setOnClickListener {
                    Clip.copy(this@ThreadActivity, code, sensitive = true)
                    OtpAutoDelete.copied(this@ThreadActivity, m.id)
                }
            } else chip.setOnClickListener(null)
            // Scam shield: advisory note under a suspicious incoming message.
            val scam = v.findViewById<TextView>(R.id.scam)
            val warn = if (incoming) Scam.warning(address, m.body, known) else null
            scam.visibility = if (warn != null) View.VISIBLE else View.GONE
            if (warn != null) scam.text = "⚠ $warn"
            val sim =if (subs.size > 1) Sims.label(subs, m.subId)?.let { "  ·  $it" } ?: "" else ""
            val status = when (m.type) {
                Sms.MESSAGE_TYPE_FAILED -> "  ·  Failed"
                Sms.MESSAGE_TYPE_OUTBOX, Sms.MESSAGE_TYPE_QUEUED -> "  ·  Sending…"
                else -> ""
            }
            v.findViewById<TextView>(R.id.meta).text = Fmt.time(this@ThreadActivity, m.date) + sim + status
            return v
        }
    }

    companion object {
        private const val REQ_CONTACTS = 30
    }
}
