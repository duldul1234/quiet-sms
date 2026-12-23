package dev.quietsms

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * The only door other apps have into chats: "send SMS to ..." links, which the default-SMS role requires.
 * It has no screen. It takes a phone number and optional draft text, ignores every other extra, re-locks the
 * app lock (no 60-second grace for requests from outside) and hands over to [ThreadActivity], which is private.
 */
class ComposeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLock.lock()
        val number = SmsLink.number(intent.data?.schemeSpecificPart)
        // Another app wrote these extras: a malformed bundle must not crash us.
        val draft = SmsLink.draft(runCatching { intent.getStringExtra("sms_body") }.getOrNull())
        startActivity(
            Intent(this, ThreadActivity::class.java)
                .putExtra("address", number)
                .putExtra("draft", draft)
        )
        finish() // required before onResume for a no-display activity
    }
}
