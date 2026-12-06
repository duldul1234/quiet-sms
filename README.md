# Quiet SMS

A minimal, zero-dependency Android SMS app for people whose inbox is mostly transactional SMS and OTPs.
No internet permission, no background service, no analytics.

## Features

**Notifications**
- Business senders (`AX-HDFCBK`, short codes) are silent by default and stored as already-read. Operator-prefix variants (`AX-`, `VM-`, `JD-…-S`) are merged into one conversation.
- OTPs always notify, with the code in the title plus **Copy** and **Copy & delete** buttons. Auto-dismissed after 15 min.
- Other notifications have **Mark read** and **Mute sender** buttons, so you can mute straight from the notification.
- Optional auto-copy of OTPs (flagged sensitive so keyboards and clipboard previews hide them).
- Lock-screen privacy: shows only "OTP received" / "New message" when locked.
- Optional "silence personal numbers too" mode.

**Rules**
- Always notify if a message contains words you choose (e.g. `debited, failed`).
- Discard on arrival (never stored) if it contains words you choose, or if the sender is promotional (`-P`). OTPs are never discarded.

**Inbox**
- Personal / OTP / Business / Spam / All filter.
- Start a chat by typing a contact's name or number (suggestions from your address book).
- Spam: phrase list plus links from unknown numbers (never OTPs or saved contacts). Suspected spam arrives silently in the Spam tab, or can be discarded on arrival. Block a sender to discard everything from them.
- Long-press to multi-select (or Select all), then Mute, Unmute, Keep forever, Stop keeping, Block, Unblock, or Delete.
- Search across all messages.
- Contact names for personal numbers (optional permission).
- Dual SIM: SIM label per message, and choose the sending SIM (optional permission).
- Quick Settings tile: **Latest OTP** copies the newest code from the last 15 minutes.

**Cleanup**
- Business > 7 days, OTPs > 24 h, personal never (all configurable).
- Runs once a day while the phone is idle (screen off, unused), in small interruptible batches. Kept senders and locked messages are never deleted.
- On first launch as default app, offers to clear the existing backlog.
- Delete in bulk (old business, all business, everything > 30 days, spam). Large deletes run in batches of 2,000 with a progress bar and Stop; running again continues.
- Settings shows the last cleanup and running totals.
- Export (kept senders or everything) to a plain-text file via the system file picker.

**Security & UI**
- Optional app lock (fingerprint / face / screen lock), relocks 60 s after leaving the app.
- Screenshot blocking and blank Recents preview (on by default).
- Edge-to-edge layout with proper insets (ready for Android 16 targets), Material You colours on Android 12+, dark mode.

## Build
- **Android Studio:** open this folder, let it sync, then *Build → Build APK(s)*.
- **GitHub Actions:** push to a **private** repo; the workflow runs unit tests and uploads `QuietSMS-apk` under the run's Artifacts.
- **Command line** (JDK 17, Android SDK 35, Gradle 8.9+): `gradle testDebugUnitTest assembleRelease`

Output: `app/build/outputs/apk/release/app-release.apk`, signed with the local debug key (fine for sideloading on your own phone).

## Install
1. Copy the APK to your phone and open it (allow "install unknown apps" for your file manager once).
2. Open Quiet SMS → tap **Make Quiet SMS your default SMS app** → allow notifications.
3. Accept the one-time backlog cleanup if offered.
4. Optional: add the **Latest OTP** tile from the Quick Settings edit screen.

## Things to know
- Only the **default** SMS app can delete messages or control notifications.
- **MMS is ignored.** RCS stays in Google Messages and stops while it isn't the default.
- OTP detection is a heuristic, covered by unit tests in `app/src/test`. When a code is missed, add the format (numbers changed) as a test.
- The `-P` promotional suffix rule follows the reported TRAI convention. Check it against the senders you actually receive before enabling it.
- The Quick Settings tile requires the phone to be unlocked, but it does not ask for the in-app lock.
- Not built: swipe-to-delete (multi-select covers it) and a home-screen widget (the Quick Settings tile covers it).
- Switching back: Settings → Apps → Default apps → SMS app → Google Messages. Messages live in the system store and stay put.
