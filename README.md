# Quiet SMS

A small Android SMS app for inboxes full of bank alerts, OTPs and promos. Business messages stay quiet, codes are one tap away, and real conversations still notify you.

- No internet permission, no analytics, no third-party libraries (about 135 KB).
- Nothing runs in the background except a once-a-day cleanup job and an overnight delete you start yourself.
- Android 8.0 or newer. It must be the default SMS app, which is the only way Android lets an app control SMS notifications and delete messages.

## Features

### Quiet by default
- **Business senders are silent.** This covers headers like `AX-HDFCBK` and short codes. Their messages are saved as already read, so there are no badges to clear. Operator-prefix variants (`AX-`, `VM-`, `JD-…-S`) are merged into one conversation.
- **Unknown numbers are silent.** Personal numbers not in your contacts arrive without a notification. This needs contacts access.
- **Mute or unmute any sender** from the chat menu, the inbox (long-press), or the notification.
- **Anything that doesn't notify is marked read.**
- **Rules:**
  - always notify when a message contains words you choose (for example `debited, failed`);
  - discard on arrival when it contains words you choose, or when the sender is promotional (`-P`).

  OTPs are never discarded.

### OTPs
- **OTPs always notify,** even from muted senders (you can turn this off). The notification has **Copy** and **Copy & delete** buttons and disappears after 15 minutes.
- **Copy chips** appear on inbox rows and under chat bubbles that contain a code.
- **Optional auto-copy on arrival.** Codes are flagged as sensitive, so keyboards and clipboard previews hide them.
- **Optional: delete an OTP message 10 minutes after its code is copied.** Kept senders are never deleted.
- **Latest OTP widget and Quick Settings tile:** tap to copy the newest code from the last 15 minutes.

### Inbox and chats
- **Tabs:** All, Personal, OTP, Transactions, Deliveries, Offers, Business and Spam. Transactions, Deliveries and Offers sort business messages by what the latest one says.
- **Unread at a glance:** unread chats show an accent-coloured time, a darker preview and a dot. Muted, kept, blocked and possible-scam chats get small line icons.
- **Contact names** for saved numbers (in the inbox and in search results), full chat history, and replies from the app or the notification.
- **Quick replies** above the message box and as one-tap choices on notification replies. You can edit them in Settings.
- **Scam shield:** a warning under suspicious messages, a warning icon in the inbox and "Possible scam" on the notification. It flags:
  - `.apk` links;
  - unsaved numbers asking for an OTP, PIN or CVV;
  - links combined with pressure words such as KYC, blocked or refund.

  Saved contacts are never flagged. It's pattern matching, so expect some misses and false alarms.
- **Spam:**
  - **Detection:** a phrase list, plus links from unknown numbers (never OTPs or saved contacts).
  - **Handling:** suspected spam is stored silently in the Spam tab, or optionally discarded. Blocked senders are always discarded.
- **Multi-select:** long-press, then Mute, Keep forever, Block or Delete.
- **Search** matches message text across all chats.
- **Dual SIM:** SIM labels and a choice of sending SIM (optional permission).
- **Android Auto:** the car shows only what Quiet SMS notifies, with Reply and Mark read. Business senders can't be replied to, so their alerts may not appear in the car.

### Cleanup
- **Auto-delete:** business messages after 7 days and OTPs after 24 hours. Personal messages are never deleted. All three limits can be changed.
- **When it runs:** once a day while the phone is idle and charging, in small batches. Kept senders and locked messages are never deleted.
- **Delete in bulk, Delete all from muted senders, and Overnight delete.** Overnight delete is a background run on the charger, with progress in a notification.
- **Fresh start** for very large backlogs, where deleting one message at a time is too slow:
  1. The app backs up personal chats and kept senders.
  2. You clear Android's "Phone and Messaging Storage", either in Settings or with `adb shell pm clear com.android.providers.telephony`.
  3. The app restores the backup.

  Business messages, OTPs and MMS are not kept.

### Backup, privacy and security
- **Encrypted backup:** personal chats and kept senders are saved to a password-protected `.qsms` file (AES-256-GCM, key derived with PBKDF2-HMAC-SHA256 at 600,000 iterations). Restoring skips messages already on the phone. A forgotten password can't be recovered.
- **Export** to a plain-text file through the system file picker.
- **App lock** with fingerprint, face or screen lock. It locks again 60 seconds after you leave the app. Other apps can't open your chats: they can only ask for a new message to a number, and that always asks for the lock.
- **Screens:** screenshot blocking and a blank Recents preview are on by default.
- **Lock screen:** OTP codes never show while the phone is locked. Other message text is hidden too, as long as the phone's own setting hides sensitive content.
- **Diagnostics** in Settings record timings, counts and errors only, never message text, numbers or sender IDs. Nothing leaves the phone unless you share it.

## Install

1. Download `QuietSMS-apk` from the latest successful run under **Actions**, unzip it, and open `app-release.apk` on the phone. The first time, allow "install unknown apps" for your file manager.
2. Open Quiet SMS and tap **Set as default** on the welcome screen. The inbox opens once it's the default SMS app.
3. Allow notifications and contacts when asked.
4. Optional: add the **Latest OTP** widget or the Quick Settings tile.

Updates install over the existing app and keep your settings, because every release is signed with the same key (see below).

**Switching back:** Settings → Apps → Default apps → SMS app. Your messages live in Android's shared SMS store, so they stay put.

## Build

CI (`.github/workflows/build-apk.yml`) runs the unit tests and builds a signed release APK on every push to `main`. It also prints the signing certificate's SHA-256 fingerprint so you can check it never changes.

### Signing key
Release builds are signed with a fixed key supplied through two repository secrets:

| Secret | Contents |
| --- | --- |
| `QS_KEYSTORE_B64` | PKCS12 keystore, base64-encoded. The key alias must be `quietsms`. |
| `QS_KEYSTORE_PASSWORD` | Password for the keystore and the key (both the same). |

CI stops if they are missing, so it never publishes an APK that can't update an existing install. The keystore and password are never committed. Keep an offline backup, because losing the key means the next install needs an uninstall, which erases the app's settings.

To create a key with OpenSSL (no JDK needed), set a strong password in `PW` first:

```sh
openssl req -x509 -newkey rsa:4096 -sha256 -days 10000 -subj "/CN=Quiet SMS" \
  -keyout key.pem -out cert.pem -passout env:PW
openssl pkcs12 -export -inkey key.pem -passin env:PW -in cert.pem -name quietsms \
  -out release.p12 -passout env:PW
rm key.pem
base64 -w0 release.p12 | gh secret set QS_KEYSTORE_B64
printf '%s' "$PW" | gh secret set QS_KEYSTORE_PASSWORD
```

### Local builds
With JDK 17, Android SDK 35 and Gradle 8.9 or newer:

```sh
gradle testDebugUnitTest assembleRelease
```

Without the signing environment variables, a local release build falls back to the debug key. That APK can't update a CI-built install.

### Tests
Unit tests in `app/src/test` cover:
- OTP detection
- sender parsing
- notification rules
- spam
- scam warnings
- smart tabs
- quick replies
- the encrypted backup format

OTP detection is a heuristic. When a code is missed, add a test with the message format, changing the numbers first.

## Limits

- **MMS** isn't shown or sent. **RCS** chats stay in Google Messages, and stop while it isn't the default app.
- **The `-P` promotional rule** follows the reported TRAI header convention. Check it against the senders you actually receive before turning on "Discard promotional senders".
- **Scam warnings and smart tabs** use keyword patterns, not a service, so treat them as hints.
- **The Quick Settings tile** needs the phone unlocked, but it doesn't ask for the in-app lock.
- **The widget** shows "Locked" while the app lock is on. It asks to be kept off lock screens (Android 16 and later).
