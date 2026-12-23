package dev.quietsms

import android.app.Activity
import android.app.KeyguardManager
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.SystemClock
import android.view.View
import android.view.Window
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Toolbar

/** Process-wide unlock state. Relocks after the app has been in the background for [GRACE_MS]. */
object AppLock {
    private const val GRACE_MS = 60_000L
    private var started = 0
    private var backgroundAt = 0L
    var unlocked = false
        private set

    fun unlock() { unlocked = true }

    /** Ask again on the next screen, even within the grace period. */
    fun lock() { unlocked = false }

    fun onStart() {
        if (started == 0 && backgroundAt > 0 && SystemClock.elapsedRealtime() - backgroundAt > GRACE_MS) unlocked = false
        started++
    }

    fun onStop() {
        started = maxOf(0, started - 1)
        if (started == 0) backgroundAt = SystemClock.elapsedRealtime()
    }
}

/** Edge-to-edge drawing with explicit insets (works on Android 15+ without the deprecated opt-out). */
object EdgeToEdge {
    @Suppress("DEPRECATION")
    fun enable(window: Window, night: Boolean) {
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
        } else {
            var flags = window.decorView.systemUiVisibility or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            if (!night) flags = flags or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
            if (!night && Build.VERSION.SDK_INT >= 29) flags = flags or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            window.decorView.systemUiVisibility = flags
        }
        window.statusBarColor = Color.TRANSPARENT
        // Below API 29 there is no automatic nav-bar contrast scrim, so keep the default opaque bar there.
        if (Build.VERSION.SDK_INT >= 29) window.navigationBarColor = Color.TRANSPARENT
    }

    /** Dark status/nav icons on the light theme (API 30+; call after setContentView). */
    fun lightBars(window: Window, night: Boolean) {
        if (Build.VERSION.SDK_INT < 30 || night) return
        val both = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        window.insetsController?.setSystemBarsAppearance(both, both)
    }

    /** Pads [top] by the status bar, and each of [bottoms] by the navigation bar or keyboard, whichever is taller. */
    @Suppress("DEPRECATION")
    fun apply(root: View, top: View, bottoms: List<View>) {
        val top0 = top.paddingTop
        val bottom0 = bottoms.map { it.paddingBottom }
        root.setOnApplyWindowInsetsListener { _, insets ->
            val t: Int
            val b: Int
            if (Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars())
                val ime = insets.getInsets(WindowInsets.Type.ime())
                t = bars.top
                b = maxOf(bars.bottom, ime.bottom)
            } else {
                t = insets.systemWindowInsetTop
                b = insets.systemWindowInsetBottom
            }
            top.setPadding(top.paddingLeft, top0 + t, top.paddingRight, top.paddingBottom)
            bottoms.forEachIndexed { i, v -> v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, bottom0[i] + b) }
            insets
        }
        root.requestApplyInsets()
    }
}

/** Base for all screens: screenshot blocking, app lock, toolbar and insets. */
abstract class BaseActivity : Activity() {
    protected lateinit var settings: Settings
    private var authInFlight = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = Settings(this)
        if (settings.secureScreen) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        EdgeToEdge.enable(window, isNight())
    }

    protected fun isNight() =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    /** Call after setContentView. Layouts include @layout/toolbar and have a root with id "root". */
    protected fun setupChrome(vararg bottomViewIds: Int) {
        val toolbar = findViewById<Toolbar>(R.id.toolbar)
        setActionBar(toolbar)
        EdgeToEdge.lightBars(window, isNight())
        EdgeToEdge.apply(findViewById(R.id.root), toolbar, bottomViewIds.map { findViewById<View>(it) })
    }

    override fun onStart() {
        super.onStart()
        AppLock.onStart()
    }

    override fun onStop() {
        super.onStop()
        AppLock.onStop()
    }

    override fun onResume() {
        super.onResume()
        if (locked) requireAuth() else showContent(true)
    }

    /** True while the app lock is on and hasn't been passed: screens must not act on messages yet. */
    protected val locked get() = settings.appLock && !AppLock.unlocked

    /** Called when the app lock is passed on this screen. May be followed by onResume. */
    protected open fun onUnlocked() = Unit

    private fun showContent(visible: Boolean) {
        findViewById<View>(android.R.id.content)?.visibility = if (visible) View.VISIBLE else View.INVISIBLE
    }

    private fun unlocked() {
        authInFlight = false
        AppLock.unlock()
        showContent(true)
        onUnlocked()
    }

    private fun requireAuth() {
        showContent(false)
        if (authInFlight) return
        val km = getSystemService(KeyguardManager::class.java)
        if (!km.isDeviceSecure) { unlocked(); return } // no screen lock configured: nothing to verify against
        authInFlight = true
        if (Build.VERSION.SDK_INT >= 30) {
            BiometricPrompt.Builder(this)
                .setTitle("Unlock Quiet SMS")
                .setAllowedAuthenticators(
                    BiometricManager.Authenticators.BIOMETRIC_WEAK or BiometricManager.Authenticators.DEVICE_CREDENTIAL
                )
                .build()
                .authenticate(CancellationSignal(), mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) = unlocked()
                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                        authInFlight = false
                        finishAffinity()
                    }
                })
        } else {
            @Suppress("DEPRECATION")
            val intent = km.createConfirmDeviceCredentialIntent("Unlock Quiet SMS", null)
            if (intent == null) unlocked() else startActivityForResult(intent, REQ_AUTH)
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == REQ_AUTH) {
            if (resultCode == RESULT_OK) unlocked() else { authInFlight = false; finishAffinity() }
            return
        }
        super.onActivityResult(requestCode, resultCode, data)
    }

    companion object {
        private const val REQ_AUTH = 9001
    }
}
