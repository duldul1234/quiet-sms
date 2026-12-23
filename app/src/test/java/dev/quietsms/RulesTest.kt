package dev.quietsms

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Synthetic samples modelled on common Indian bank / broker / app SMS formats.
 * Add your own (with numbers changed) whenever a code is missed or mis-detected.
 */
class OtpTest {
    private fun otp(s: String) = Otp.find(s)

    @Test fun codeFirst() = assertEquals("482913", otp("482913 is your OTP for login to XYZ app. Do not share it with anyone."))
    @Test fun codeAfterKeyword() = assertEquals("7731", otp("Your one time password is 7731. Valid for 5 mins."))
    @Test fun googleStyle() = assertEquals("482913", otp("G-482913 is your Google verification code."))
    @Test fun splitCode() = assertEquals("123456", otp("Your verification code is 123 456"))
    @Test fun dashedCode() = assertEquals("123456", otp("Use code 123-456 to verify your number"))

    @Test fun skipsAmountAccountAndDate() = assertEquals(
        "482913",
        otp("Rs 5000 debited from A/c XX1234 on 06-12-2026. OTP 482913 for txn. Do not share.")
    )

    @Test fun skipsAmountBeforeCode() = assertEquals("7731", otp("OTP for payment of Rs. 1499 at SHOP is 7731"))
    @Test fun skipsRupeeSymbol() = assertEquals("903311", otp("Use OTP 903311 to pay ₹2500 to MERCHANT"))

    @Test fun skipsCardEnding() = assertEquals("892341", otp("OTP for txn of Rs.1,500.00 on card ending 4321 is 892341"))
    @Test fun skipsMaskedAccountAndInr() = assertEquals("481920", otp("A/c XX1234 debited for INR 2500. Use OTP 481920 to confirm"))
    @Test fun fourDigitAlone() = assertEquals("4512", otp("Your verification code is 4512"))
    @Test fun prefersSixDigit() = assertEquals("663412", otp("Txn 4417 at STORE: your OTP is 663412"))
    @Test fun wordEndingInRsIsNotAmount() = assertEquals("551208", otp("Dear users, 551208 is your OTP"))

    @Test fun noKeywordNoOtp() = assertNull(otp("Your a/c XX9876 is credited with INR 2,500.00 on 06-Dec."))
    @Test fun loginAlertIsNotOtp() = assertNull(otp("Login alert: new login to your account on 06/12/2026 10:30"))
    @Test fun promoCodeWithoutDigits() = assertNull(otp("Use code SAVE20 to get 20% off today"))
    @Test fun numberTooFarFromKeyword() = assertNull(
        otp("Order 55667788 shipped. It will reach you soon, track it in the app anytime you like. Need help? Use code word HELP")
    )
}

class SenderTest {
    @Test fun dltVariantsShareKey() {
        assertEquals("HDFCBK", Sender.key("AX-HDFCBK"))
        assertEquals("HDFCBK", Sender.key("VM-HDFCBK"))
        assertEquals("HDFCBK", Sender.key("JD-HDFCBK-S"))
    }

    @Test fun phoneNumbersNormalise() {
        assertEquals("9876543210", Sender.key("+919876543210"))
        assertEquals("9876543210", Sender.key("09876543210"))
        assertEquals("9876543210", Sender.key("98765 43210"))
    }

    @Test fun businessDetection() {
        assertTrue(Sender.isBusiness("AX-HDFCBK"))
        assertTrue(Sender.isBusiness("57575"))
        assertFalse(Sender.isBusiness("+919876543210"))
        assertFalse(Sender.isBusiness(""))
    }

    @Test fun categorySuffix() {
        assertEquals('P', Sender.category("JD-BRAND-P"))
        assertEquals('S', Sender.category("AX-HDFCBK-S"))
        assertNull(Sender.category("AX-HDFCBK"))
        assertNull(Sender.category("+919876543210"))
    }

    @Test fun displayForms() {
        assertEquals("HDFCBK", Sender.display("AX-HDFCBK-T"))
        assertEquals("+919876543210", Sender.display("+919876543210"))
    }
}

class RulesTest {
    @Test fun keywordList() {
        assertEquals(listOf("debited", "failed"), Settings.words(" Debited , failed,, "))
        assertTrue(Settings.containsAny("Rs 500 DEBITED from card", "debited, failed"))
        assertFalse(Settings.containsAny("Rs 500 credited", "debited, failed"))
        assertFalse(Settings.containsAny("anything", ""))
    }
}

class SpamTest {
    private val w = Spam.DEFAULT_WORDS
    private fun spam(a: String, b: String, known: Boolean? = null) = Spam.suspected(a, b, w, known)

    @Test fun lotteryPhrase() = assertTrue(spam("+919800000001", "Congrats! You have won Rs 25 lakh in lucky draw. Call now"))
    @Test fun kycScamFromHeader() = assertTrue(spam("VM-ABCDEF", "Dear user update your KYC today or account will be blocked"))
    @Test fun linkFromUnknownNumber() = assertTrue(spam("+919800000002", "Your parcel is held, pay here http://example.test/x", known = false))
    @Test fun linkFromUnknownWhenContactsUnknown() = assertFalse(spam("+919800000002", "see http://example.test/x", known = null))
    @Test fun linkFromContact() = assertFalse(spam("+919800000003", "see http://example.test/x", known = true))
    @Test fun bankLinkNotSpam() = assertFalse(spam("AX-HDFCBK", "Your statement is ready: https://example.test/s"))
    @Test fun otpNeverSpam() = assertFalse(spam("AX-ABCDEF", "123456 is your OTP. Claim now to verify"))
    @Test fun normalTransaction() = assertFalse(spam("JD-HDFCBK-S", "Rs 500 debited from a/c XX1234 on 06-12-26"))
}

class AlertsTest {
    // Defaults: business silenced, contacts notify, unknown numbers quiet.
    private fun silenced(mode: String? = null, business: Boolean = false, known: Boolean? = null, quietUnknown: Boolean = true) =
        Alerts.silenced(mode, business, known, silenceBusiness = true, silencePersonal = false, quietUnknown = quietUnknown)

    @Test fun contactNotifies() = assertFalse(silenced(known = true))
    @Test fun unknownNumberIsQuiet() = assertTrue(silenced(known = false))
    @Test fun unknownNumberNotifiesWhenSettingOff() = assertFalse(silenced(known = false, quietUnknown = false))
    @Test fun noContactsAccessNeverSilences() = assertFalse(silenced(known = null))
    @Test fun businessFollowsBusinessSetting() = assertTrue(silenced(business = true))
    @Test fun unmutedUnknownNumberNotifies() = assertFalse(silenced(mode = "notify", known = false))
    @Test fun mutedContactIsQuiet() = assertTrue(silenced(mode = "mute", known = true))

    @Test fun otpFromUnknownStillNotifies() =
        assertTrue(Alerts.notifies(silenced = true, otp = true, notifyOtp = true, forced = false, spam = false))
    @Test fun otpQuietWhenOtpAlertsOff() =
        assertFalse(Alerts.notifies(silenced = true, otp = true, notifyOtp = false, forced = false, spam = false))
    @Test fun alwaysNotifyWordWins() =
        assertTrue(Alerts.notifies(silenced = true, otp = false, notifyOtp = true, forced = true, spam = false))
    @Test fun spamNeverNotifies() =
        assertFalse(Alerts.notifies(silenced = false, otp = false, notifyOtp = true, forced = true, spam = true))
    @Test fun silencedPlainMessageIsQuiet() =
        assertFalse(Alerts.notifies(silenced = true, otp = false, notifyOtp = true, forced = false, spam = false))
}

/** Synthetic examples only (made-up senders, numbers and links). */
class ScamTest {
    private val stranger = "+919800000001"
    private val bank = "AX-EXMBNK-S"

    @Test fun strangerAsksForOtp() =
        assertEquals(Scam.ASKS_CODE, Scam.warning(stranger, "Hi, I sent a code to your phone by mistake, please send me the OTP", false))
    @Test fun normalOtpWordingIsNotAScam() =
        assertNull(Scam.warning(stranger, "123456 is your login code. Do not share this OTP with anyone.", false))
    @Test fun neverShareIsNotAScam() =
        assertNull(Scam.warning(stranger, "Never share your PIN or code with anyone", null))
    @Test fun linkWithPressure() =
        assertEquals(Scam.LINK_PRESSURE, Scam.warning(stranger, "Your KYC is expiring today. Update at http://example.xyz/k", false))
    @Test fun linkWithoutPressureIsFine() =
        assertNull(Scam.warning(stranger, "Photos from the trip: https://example.com/album", false))
    @Test fun apkFromAnyone() =
        assertEquals(Scam.INSTALL, Scam.warning(bank, "Install our app: example.com/app.apk", null))
    @Test fun savedContactNeverWarned() =
        assertNull(Scam.warning(stranger, "please send me the OTP, urgent kyc http://x.xyz/a.apk", true))
    @Test fun businessLinksNotFlagged() =
        assertNull(Scam.warning(bank, "Your card is blocked. Unblock at https://example.com/help", null))
}

class TopicsTest {
    private val bank = "AX-EXMBNK-S"
    private val shop = "VM-EXSHOP-P"

    @Test fun otpWins() = assertEquals(Topic.OTP, Topics.of(bank, "482913 is your OTP for a txn of Rs 500. Do not share."))
    @Test fun debit() = assertEquals(Topic.TRANSACTION, Topics.of(bank, "Rs.1,250.00 debited from A/c XX0000 via UPI. Avl bal Rs 9,000"))
    @Test fun credit() = assertEquals(Topic.TRANSACTION, Topics.of(bank, "INR 5,000 credited to your account by NEFT"))
    @Test fun delivered() = assertEquals(Topic.DELIVERY, Topics.of(bank, "Your order #A123 has been delivered. Rate us!"))
    @Test fun outForDelivery() = assertEquals(Topic.DELIVERY, Topics.of(bank, "Your parcel is out for delivery today"))
    @Test fun offer() = assertEquals(Topic.OFFER, Topics.of(bank, "Flat 50% off on shoes! Shop now, limited time"))
    @Test fun promoCategory() = assertEquals(Topic.OFFER, Topics.of(shop, "New arrivals are here"))
    @Test fun offerWithMoneyWordsIsOffer() = assertEquals(Topic.OFFER, Topics.of(bank, "Get cashback up to Rs 500 on your next payment. T&C apply"))
    @Test fun personalIsOther() = assertEquals(Topic.OTHER, Topics.of("+919800000001", "Paid you Rs 200 for lunch"))
    @Test fun plainIsOther() = assertEquals(Topic.OTHER, Topics.of(bank, "Your statement is ready"))
}

class QuickRepliesTest {
    @Test fun defaultsParse() = assertEquals(5, QuickReplies.parse(QuickReplies.DEFAULT).size)
    @Test fun trimsBlanksAndDuplicates() =
        assertEquals(listOf("Ok", "Later"), QuickReplies.parse("  Ok \n\n Later\nOk\n   "))
    @Test fun capped() = assertEquals(QuickReplies.MAX, QuickReplies.parse((1..20).joinToString("\n") { "r$it" }).size)
    @Test fun empty() = assertTrue(QuickReplies.parse(null).isEmpty())
}

class VaultTest {
    private val plain = "{\"a\":\"+919800000001\",\"b\":\"hello\"}\n".repeat(50).toByteArray()
    private fun pw(s: String = "correct horse") = s.toCharArray()

    @Test fun roundTrip() {
        val sealed = Vault.encrypt(plain, pw(), rounds = 10_000)
        assertTrue(Vault.decrypt(sealed, pw()).contentEquals(plain))
    }

    @Test fun ciphertextIsNotPlaintext() {
        val sealed = Vault.encrypt(plain, pw(), rounds = 10_000)
        assertFalse(String(sealed, Charsets.ISO_8859_1).contains("hello"))
    }

    @Test(expected = Vault.BadFileException::class)
    fun wrongPassword() { Vault.decrypt(Vault.encrypt(plain, pw(), rounds = 10_000), pw("wrong password")) }

    @Test(expected = Vault.BadFileException::class)
    fun tampered() {
        val sealed = Vault.encrypt(plain, pw(), rounds = 10_000)
        sealed[sealed.size - 5] = (sealed[sealed.size - 5].toInt() xor 1).toByte()
        Vault.decrypt(sealed, pw())
    }

    @Test(expected = Vault.BadFileException::class)
    fun tamperedHeader() {
        val sealed = Vault.encrypt(plain, pw(), rounds = 10_000)
        sealed[15] = (sealed[15].toInt() xor 1).toByte() // inside the salt: authenticated as header
        Vault.decrypt(sealed, pw())
    }

    @Test(expected = Vault.BadFileException::class)
    fun notABackup() { Vault.decrypt("just some text file, not a backup at all....".toByteArray(), pw()) }
}

class SmsLinkTest {
    @Test fun plain() = assertEquals("+919800000001", SmsLink.number("+919800000001"))
    @Test fun formatted() = assertEquals("+919800000001", SmsLink.number("(+91) 98000-00001"))
    @Test fun slashes() = assertEquals("+919800000001", SmsLink.number("//+919800000001"))
    @Test fun query() = assertEquals("9800000001", SmsLink.number("9800000001?body=hi 123"))
    @Test fun firstOfMany() = assertEquals("9800000001", SmsLink.number("9800000001,9800000002"))
    @Test fun shortCode() = assertEquals("57575", SmsLink.number("57575"))
    /** Another app must not be able to open a bank's chat, or any chat, by name. */
    @Test fun senderNameRejected() = assertEquals("", SmsLink.number("VM-EXMBNK"))
    @Test fun emptyAndJunk() {
        assertEquals("", SmsLink.number(null))
        assertEquals("", SmsLink.number("+"))
        assertEquals("", SmsLink.number("1".repeat(50)))
    }
    @Test fun draftIsCapped() {
        assertEquals("", SmsLink.draft(null))
        assertEquals(1600, SmsLink.draft("x".repeat(5000)).length)
    }
}
