package dev.quietsms

import android.app.Activity
import android.app.role.RoleManager
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.provider.Settings as AndroidSettings
import android.provider.Telephony
import android.view.View
import android.view.WindowInsets

/**
 * Full-screen first step: Quiet SMS can't receive, mute or delete texts unless it's the default SMS app,
 * so the inbox opens only once it is. Shows no messages, so it needs no app lock.
 */
class SetupActivity : Activity() {
    private lateinit var hint: View
    private lateinit var openSettings: View

    @Suppress("DEPRECATION") // pre-Android 11 inset API below
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        EdgeToEdge.enable(window, night)
        setContentView(R.layout.activity_setup)
        EdgeToEdge.lightBars(window, night)
        val root = findViewById<View>(R.id.setup_root)
        val (l, t, r, b) = listOf(root.paddingLeft, root.paddingTop, root.paddingRight, root.paddingBottom)
        root.setOnApplyWindowInsetsListener { v, insets ->
            val (top, bottom) = if (Build.VERSION.SDK_INT >= 30) {
                insets.getInsets(WindowInsets.Type.systemBars()).let { it.top to it.bottom }
            } else insets.systemWindowInsetTop to insets.systemWindowInsetBottom
            v.setPadding(l, t + top, r, b + bottom)
            insets
        }
        hint = findViewById(R.id.setup_hint)
        openSettings = findViewById(R.id.setup_settings)
        findViewById<View>(R.id.setup_default).setOnClickListener { requestRole() }
        openSettings.setOnClickListener {
            try { startActivity(Intent(AndroidSettings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)) }
            catch (e: Exception) { startActivity(Intent(AndroidSettings.ACTION_SETTINGS)) }
        }
    }

    override fun onResume() {
        super.onResume()
        // Also covers being made default from system settings.
        if (SmsRepo.isDefault(this)) openInbox()
    }

    private fun requestRole() {
        if (Build.VERSION.SDK_INT >= 29) {
            val rm = getSystemService(RoleManager::class.java)
            if (rm.isRoleAvailable(RoleManager.ROLE_SMS)) {
                startActivityForResult(rm.createRequestRoleIntent(RoleManager.ROLE_SMS), REQ_ROLE)
                return
            }
            showFallback()
        } else {
            startActivityForResult(
                Intent(Telephony.Sms.Intents.ACTION_CHANGE_DEFAULT).putExtra(Telephony.Sms.Intents.EXTRA_PACKAGE_NAME, packageName),
                REQ_ROLE
            )
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_ROLE) return
        // Declined, or Android stopped showing the prompt after earlier declines: offer the settings route.
        if (SmsRepo.isDefault(this)) openInbox() else showFallback()
    }

    private fun showFallback() {
        hint.visibility = View.VISIBLE
        openSettings.visibility = View.VISIBLE
    }

    private fun openInbox() {
        Diag.log("set as default SMS app from setup screen")
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }

    companion object {
        private const val REQ_ROLE = 31

        /** Should the inbox be replaced by this screen? */
        fun needed(activity: Activity): Boolean = !SmsRepo.isDefault(activity)
    }
}
