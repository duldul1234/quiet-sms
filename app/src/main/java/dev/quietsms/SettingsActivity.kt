package dev.quietsms

import android.Manifest
import android.app.AlertDialog
import android.app.KeyguardManager
import android.app.role.RoleManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Telephony
import android.text.format.DateUtils
import android.view.MenuItem
import android.widget.Button
import android.widget.EditText
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import kotlin.reflect.KMutableProperty0

class SettingsActivity : BaseActivity() {
    private val numbers = mutableListOf<Pair<EditText, KMutableProperty0<Int>>>()
    private val texts = mutableListOf<Pair<EditText, KMutableProperty0<String>>>()
    private lateinit var contactNames: Switch

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        setupChrome(R.id.content)
        actionBar?.setDisplayHomeAsUpEnabled(true)
        title = "Settings"

        bindSwitch(R.id.silence_business, settings::silenceBusiness)
        bindSwitch(R.id.silence_personal, settings::silencePersonal)
        // Telling unknown numbers apart needs the contact list.
        findViewById<Switch>(R.id.quiet_unknown).apply {
            isChecked = settings.quietUnknown
            setOnCheckedChangeListener { _, on ->
                settings.quietUnknown = on
                if (on && !hasPermission(Manifest.permission.READ_CONTACTS)) {
                    requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS), REQ_CONTACTS_QUIET)
                }
            }
        }
        bindSwitch(R.id.notify_otp, settings::notifyOtp)
        bindSwitch(R.id.auto_copy_otp, settings::autoCopyOtp)
        bindSwitch(R.id.delete_copied_otp, settings::deleteCopiedOtp)
        bindSwitch(R.id.hide_on_lock, settings::hideOnLockScreen)
        bindSwitch(R.id.discard_promo, settings::discardPromo)
        bindSwitch(R.id.secure_screen, settings::secureScreen)
        bindSwitch(R.id.discard_spam, settings::discardSpam)
        bindText(R.id.spam_words, settings::spamWords)

        bindText(R.id.quick_replies, settings::quickReplies)
        bindText(R.id.notify_words, settings::notifyWords)
        bindText(R.id.discard_words, settings::discardWords)
        bindNumber(R.id.business_days, settings::businessDays)
        bindNumber(R.id.otp_hours, settings::otpHours)
        bindNumber(R.id.personal_days, settings::personalDays)

        // App lock needs a device screen lock to verify against.
        val appLock = findViewById<Switch>(R.id.app_lock)
        appLock.isChecked = settings.appLock
        appLock.setOnCheckedChangeListener { s, on ->
            if (on && !getSystemService(KeyguardManager::class.java).isDeviceSecure) {
                Toast.makeText(this, "Set a phone screen lock first", Toast.LENGTH_LONG).show()
                s.isChecked = false
                return@setOnCheckedChangeListener
            }
            settings.appLock = on
            if (on) AppLock.unlocked = true
        }

        contactNames = findViewById(R.id.contact_names)
        contactNames.isChecked = settings.contactNames && hasPermission(Manifest.permission.READ_CONTACTS)
        contactNames.setOnCheckedChangeListener { _, on ->
            settings.contactNames = on
            Contacts.clear()
            if (on && !hasPermission(Manifest.permission.READ_CONTACTS)) {
                requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS), REQ_CONTACTS)
            }
        }

        val dualSim = findViewById<Button>(R.id.dual_sim)
        if (hasPermission(Manifest.permission.READ_PHONE_STATE)) dualSim.text = "Dual-SIM support enabled"
        dualSim.setOnClickListener {
            if (!hasPermission(Manifest.permission.READ_PHONE_STATE)) {
                requestPermissions(arrayOf(Manifest.permission.READ_PHONE_STATE), REQ_PHONE)
            }
        }

        showStats()
        showDiagnostics()

        findViewById<Button>(R.id.share_diag).setOnClickListener {
            Toast.makeText(this, "Preparing diagnostics…", Toast.LENGTH_SHORT).show()
            // Its own thread: the report waits (max 8 s) on the database, and must not queue behind a delete.
            Thread {
                val text = Diag.report(this).takeLast(150_000)
                runOnUiThread {
                    startActivity(
                        Intent.createChooser(
                            Intent(Intent.ACTION_SEND).setType("text/plain")
                                .putExtra(Intent.EXTRA_SUBJECT, "Quiet SMS diagnostics")
                                .putExtra(Intent.EXTRA_TEXT, text),
                            "Share diagnostics"
                        )
                    )
                }
            }.start()
        }
        val analyze = findViewById<Button>(R.id.analyze)
        analyze.setOnClickListener {
            analyze.isEnabled = false
            analyze.text = "Analyzing…"
            Toast.makeText(this, "Reading all messages. This can take a few minutes; you can leave this screen.", Toast.LENGTH_LONG).show()
            val app = applicationContext
            Thread {
                val result = try {
                    SmsRepo.profile(app) { n -> runOnUiThread { analyze.text = "Analyzing… $n" } }
                } catch (e: Exception) { Diag.error("analyze storage", e); null }
                result?.let { Diag.log(it.trimEnd()) }
                runOnUiThread {
                    analyze.isEnabled = true
                    analyze.text = "Analyze storage"
                    if (!isFinishing) AlertDialog.Builder(this)
                        .setTitle("Storage analysis")
                        .setMessage((result ?: "Analysis failed; see the log.") + "\nIt's also in Share diagnostics.")
                        .setPositiveButton("OK", null).show()
                }
            }.start()
        }
        findViewById<Button>(R.id.clear_diag).setOnClickListener {
            Diag.clear()
            Toast.makeText(this, "Log cleared", Toast.LENGTH_SHORT).show()
        }
    }

    /** Facts to share when something misbehaves (no message content). */
    private fun showDiagnostics() {
        val roleHeld = if (Build.VERSION.SDK_INT >= 29) {
            val rm = getSystemService(RoleManager::class.java)
            if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_SMS)) rm.isRoleHeld(RoleManager.ROLE_SMS).toString() else "role unavailable"
        } else "n/a (Android < 10)"
        val legacy = Telephony.Sms.getDefaultSmsPackage(this) ?: "none"
        val load = "${SmsRepo.cache?.size ?: 0} conversations in ${SmsRepo.lastLoadMs} ms via ${SmsRepo.lastLoadPath}"
        val diag = findViewById<TextView>(R.id.diag)
        diag.text = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}\n" +
            "SMS role held: $roleHeld\nSystem default SMS app: $legacy\nTreated as default: ${SmsRepo.isDefault(this)}\n" +
            "Last inbox load: $load\nMessages stored: counting…"
        Thread {
            val total = try { SmsRepo.totalCount(this).toString() } catch (e: Exception) { "unknown" }
            runOnUiThread { diag.text = diag.text.toString().replace("counting…", total) }
        }.start()
    }

    private fun hasPermission(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private fun bindSwitch(id: Int, prop: KMutableProperty0<Boolean>) {
        val s = findViewById<Switch>(id)
        s.isChecked = prop.get()
        s.setOnCheckedChangeListener { _, v -> prop.set(v) }
    }

    private fun bindNumber(id: Int, prop: KMutableProperty0<Int>) {
        val e = findViewById<EditText>(id)
        e.setText(prop.get().toString())
        numbers += e to prop
    }

    private fun bindText(id: Int, prop: KMutableProperty0<String>) {
        val e = findViewById<EditText>(id)
        e.setText(prop.get())
        texts += e to prop
    }

    private fun showStats() {
        val last = if (settings.lastCleanupAt == 0L) "never"
        else DateUtils.getRelativeTimeSpanString(settings.lastCleanupAt).toString() + " (${settings.lastCleanupCount} deleted)"
        findViewById<TextView>(R.id.stats).text =
            "Last cleanup: $last\nDeleted by Quiet SMS so far: ${settings.totalDeleted}\nDiscarded on arrival: ${settings.totalDiscarded}"
    }

    override fun onPause() {
        super.onPause()
        numbers.forEach { (e, p) -> p.set(e.text.toString().trim().toIntOrNull()?.coerceIn(0, 3650) ?: p.get()) }
        texts.forEach { (e, p) -> p.set(e.text.toString().trim()) }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        when (requestCode) {
            REQ_CONTACTS -> if (!granted) { contactNames.isChecked = false; settings.contactNames = false }
            REQ_CONTACTS_QUIET -> if (granted) Contacts.clear() else Toast.makeText(
                this, "Without contacts access, unknown numbers can't be spotted, so they still notify.", Toast.LENGTH_LONG
            ).show()
            REQ_PHONE -> if (granted) findViewById<Button>(R.id.dual_sim).text = "Dual-SIM support enabled"
        }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) { finish(); return true }
        return super.onOptionsItemSelected(item)
    }

    companion object {
        private const val REQ_CONTACTS = 20
        private const val REQ_PHONE = 21
        private const val REQ_CONTACTS_QUIET = 22
    }
}
