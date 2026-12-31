package com.apprefer.sdk.support

import com.apprefer.sdk.internal.JsonCodec
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** Unread counts, ownership, session-aware status and emailed replies. Fixtures only, no network. */
class SupportRepliesTest {
    @Before fun strings() = SupportStringsFixture.install()
    @After fun resetStrings() = SupportStringsFixture.uninstall()

    private class Store : SupportStore {
        override var token: String? = null
        override var profile: String? = null
        override var pushToken: String? = null
        override var unread: String? = null
    }
    private data class Request(val method: String, val url: String, val headers: Map<String, String>, val body: Map<String, Any?>) {
        val session get() = headers["X-AppRefer-Support-Session"]
        val path get() = url.substringAfter("/api/support/v1").substringBefore('?')
    }
    private class Harness(val store: Store = Store()) {
        val requests = java.util.concurrent.CopyOnWriteArrayList<Request>()
        var user = "u1"
        var minted = 0
        var list = """{"conversations":[]}"""
        /** Answers a request; null uses the defaults below. An exception is a dropped connection. */
        var reply: (Request) -> SupportResponse? = { null }
        val api = SupportAPI({ "pk_test_key" }, store, { mapOf("appUserId" to user) }, { emptyMap() }, SupportTransport { method, url, headers, bytes ->
            val request = Request(method, url, headers.toMap(), JsonCodec.decodeObject(bytes?.toString(Charsets.UTF_8)))
            requests.add(request)
            reply(request) ?: when {
                request.path == "/session" && method == "POST" -> SupportResponse(200, """{"session":"s${++minted}"}""")
                request.path == "/conversations" -> SupportResponse(200, list)
                else -> SupportResponse(200, "{}")
            }
        })
        fun paths() = requests.map { "${it.method} ${it.path}" }
    }
    private fun conversations(vararg unread: Pair<String, Int>) =
        """{"conversations":[${unread.joinToString(",") { (id, n) -> """{"id":"$id","unread":$n}""" }}]}"""
    private fun thread(id: String, unread: Int = 0) = SupportResponse(200, """{"conversation":{"id":"$id","unread":$unread},"messages":[]}""")

    // MARK: - Unread

    @Test fun someoneWhoNeverOpenedSupportHasNothingUnreadAndNoSessionIsStarted() = runBlocking {
        val h = Harness()
        assertNull("unknown before the first answer", h.api.unread.total)
        assertEquals(0, h.api.refreshUnread())
        assertEquals(0, h.api.unread.total)
        assertFalse(h.api.ownsConversation("cv_1"))
        assertEquals(AppReferSupportReplyEmail.none, h.api.replyEmail())
        assertTrue("nothing went out", h.requests.isEmpty())
    }

    @Test fun lastTotalSurvivesAnOutageAndARestart() = runBlocking {
        val h = Harness(); h.list = conversations("a" to 2, "b" to 1, "c" to 0)
        h.api.conversations()
        assertEquals(3, h.api.unread.total)
        h.reply = { throw java.net.UnknownHostException("offline") }
        try { h.api.refreshUnread(); fail("must not report a guess") } catch (_: java.net.UnknownHostException) {}
        assertEquals("the last confirmed total stays", 3, h.api.unread.total)
        h.reply = { SupportResponse(503, """{"error":"down"}""") }
        try { h.api.refreshUnread(); fail() } catch (e: AppReferSupportException) { assertEquals(503, e.status) }
        assertEquals(3, h.api.unread.total)
        assertEquals("read back by the next process", 3, Harness(h.store).api.unread.total)
        assertFalse("ids and counts only", h.store.unread!!.contains("s1"))
    }

    @Test fun readingAThreadClearsOnlyThatThread() = runBlocking {
        val h = Harness(); h.list = conversations("a" to 2, "b" to 1)
        h.api.conversations()
        var changes = 0; h.api.unread.onChange = { changes++ }
        h.reply = { if (it.path == "/conversations/a") thread("a") else null }
        h.api.thread("a")
        assertEquals(1, h.api.unread.total); assertEquals(1, changes)
        h.api.thread("a")
        assertEquals("the 4 s poll changes nothing", 1, changes)
        // A reply that landed during the read is still unread.
        h.reply = { if (it.path == "/conversations/b") thread("b", unread = 1) else null }
        h.api.thread("b")
        assertEquals(1, h.api.unread.total)
        // A failed read never marks anything read here.
        h.reply = { SupportResponse(500, "{}") }
        try { h.api.thread("b"); fail() } catch (_: AppReferSupportException) {}
        assertEquals(1, h.api.unread.total)
    }

    @Test fun readingBeforeTheFirstListLeavesTheTotalUnknown() = runBlocking {
        val h = Harness(); h.reply = { if (it.path == "/conversations/a") thread("a") else null }
        h.api.thread("a")
        assertNull(h.api.unread.total)
    }

    @Test fun signingOutOrSwitchingAccountForgetsTheCount() = runBlocking {
        val h = Harness(); h.list = conversations("a" to 2); h.api.conversations()
        h.api.reset()
        assertNull(h.api.unread.total); assertNull("nothing left on the device", h.store.unread)

        val switched = Harness(); switched.list = conversations("a" to 2); switched.api.conversations()
        switched.user = "u2"
        switched.reply = { if (it.path == "/conversations") SupportResponse(503, "{}") else null }
        try { switched.api.refreshUnread(); fail() } catch (_: AppReferSupportException) {}
        assertEquals("s2", switched.store.token)
        assertNull("the first account's count is never shown to the second", switched.api.unread.total)

        val cleared = Harness(); cleared.list = conversations("a" to 2); cleared.api.conversations()
        cleared.api.clearIdentity()
        assertNull(cleared.api.unread.total)
    }

    @Test fun refreshingTheSameAccountsProfileKeepsTheCount() = runBlocking {
        val h = Harness(); h.list = conversations("a" to 2); h.api.conversations()
        h.store.profile = "older profile"
        h.reply = { if (it.path == "/session") SupportResponse(200, """{"session":"s1","created":false}""") else null }
        h.api.syncIdentity()
        assertEquals(2, h.api.unread.total)
    }

    @Test fun anAnswerFromBeforeAResetIsNotRecorded() = runBlocking {
        val h = Harness(); h.list = conversations("a" to 2); h.api.conversations()
        h.reply = { if (it.path == "/conversations") { runBlocking { h.api.reset() }; SupportResponse(200, conversations("a" to 9)) } else null }
        assertTrue(runCatching { h.api.conversations() }.isFailure)
        assertNull(h.api.unread.total)
    }

    @Test fun unreadableSavedCountsReadAsUnknown() {
        for (saved in listOf("", "{", "[]", "{}", """{"counts":3}""")) {
            assertNull(saved, SupportUnread({ saved }, {}).total)
        }
        assertNull(SupportUnread({ throw java.io.IOException("disk") }, {}).total)
    }

    // MARK: - Ownership and notification data

    @Test fun ownershipIsReadFromTheSessionsOwnListWithoutMarkingItRead() = runBlocking {
        val h = Harness(); h.store.token = "s0"; h.list = conversations("cv_mine" to 1)
        assertTrue(h.api.ownsConversation("cv_mine"))
        assertFalse(h.api.ownsConversation("cv_other"))
        assertTrue("reading a thread would clear its unread count", h.paths().none { it.startsWith("GET /conversations/") })
        assertEquals(1, h.api.unread.total)
    }

    @Test fun oneConversationsUnreadIgnoresTheOthers() = runBlocking {
        val h = Harness()
        assertEquals(0, h.api.unreadIn("cv_read")); assertTrue("no session is started", h.requests.isEmpty())
        h.store.token = "s0"; h.list = conversations("cv_read" to 0, "cv_waiting" to 2)
        assertEquals("already read, though another chat is waiting", 0, h.api.unreadIn("cv_read"))
        assertEquals(2, h.api.unreadIn("cv_waiting"))
        assertEquals("someone else's", 0, h.api.unreadIn("cv_other"))
        assertTrue(h.paths().none { it.startsWith("GET /conversations/") })
        h.reply = { throw java.net.UnknownHostException("offline") }
        try { h.api.unreadIn("cv_waiting"); fail("must not report a guess") } catch (_: java.net.UnknownHostException) {}
    }

    @Test fun notificationDataIsCheckedBeforeUse() {
        fun id(type: String?, value: String?) = SupportNotification.conversationId(mapOf("type" to type, "conversationId" to value))
        assertEquals("cv_ab-12", id("support_reply", "cv_ab-12"))
        assertNull(id("promo", "cv_ab-12")); assertNull(id(null, "cv_ab-12")); assertNull(id("support_reply", null))
        for (bad in listOf("", "a/b", "../x", "a b", "a?x=1", "é", "a".repeat(201))) assertNull(bad, id("support_reply", bad))
    }

    // MARK: - Status

    @Test fun statusNamesTheSessionButNeverStartsOne() = runBlocking {
        val h = Harness()
        h.api.help.status()
        assertEquals(listOf("GET /status"), h.paths()); assertNull(h.requests.last().session)
        h.api.conversations(); h.api.help.status()
        assertEquals("s1", h.requests.last().session); assertEquals("GET /status", h.paths().last())
        val count = h.requests.size; h.api.help.status()
        assertEquals("kept for this session", count, h.requests.size)
        h.user = "u2"; h.api.conversations(); h.api.help.status()
        assertEquals("another session asks for itself", "s2", h.requests.last().session)
    }

    @Test fun aTokenStillHeldByAnOldSessionIsNotRegistered() = runBlocking {
        val h = Harness(); h.api.register("fcm")
        assertTrue(h.api.pushRegistered)
        h.reply = { if (it.method == "DELETE") throw java.io.IOException("offline") else null }
        h.api.clearIdentity(); h.api.drainRevocations()
        assertTrue("kept to move later", h.api.hasPushToken)
        assertFalse("but no alert can arrive yet", h.api.pushRegistered)
        h.reply = { null }; h.api.drainRevocations()
        assertTrue(h.api.pushRegistered)
    }

    @Test fun aReplacedSessionNeedsThePushTokenAgain() = runBlocking {
        val h = Harness(); h.api.register("fcm")
        assertTrue(h.api.isPushRegistered("fcm")); assertFalse("another token", h.api.isPushRegistered("newer"))
        assertFalse("the session's token is never kept beside it", h.store.pushSession!!.contains("s1"))
        assertTrue("known again after a restart", Harness(h.store).api.pushRegistered)
        // The server no longer knows the session: the next call mints another one.
        h.reply = { if (it.path == "/conversations" && it.session == "s1") SupportResponse(401, """{"error":"Unknown support session"}""") else null }
        h.api.conversations()
        assertEquals("s2", h.store.token)
        assertTrue(h.api.hasPushToken); assertFalse("nothing can alert this device yet", h.api.pushRegistered)
        h.api.register("fcm")
        assertEquals("s2", h.requests.last { it.path == "/push-token" }.session)
        assertTrue(h.api.isPushRegistered("fcm"))
        // Another account on the same device.
        h.user = "u2"; h.api.conversations()
        assertEquals("s3", h.store.token); assertFalse(h.api.pushRegistered)
        h.api.reset(); assertNull(h.store.pushSession)
    }

    @Test fun aRegistrationThatReplacedTheSessionCountsForTheNewOne() = runBlocking {
        val h = Harness(); h.api.conversations()
        h.reply = { if (it.path == "/push-token" && it.session == "s1") SupportResponse(401, """{"error":"Unknown support session"}""") else null }
        h.api.register("fcm")
        assertEquals("s2", h.store.token); assertTrue(h.api.pushRegistered)
        h.api.remove("fcm")
        assertFalse(h.api.hasPushToken); assertNull(h.store.pushSession)
    }

    @Test fun aRefusedRegistrationIsNotCounted() = runBlocking {
        val h = Harness(); h.reply = { if (it.path == "/push-token") SupportResponse(403, """{"error":"Reply alerts unavailable"}""") else null }
        assertTrue(runCatching { h.api.register("fcm") }.isFailure)
        assertFalse(h.api.pushRegistered)
    }

    @Test fun aTokenSavedByAnOlderSdkIsRegisteredAgain() {
        val h = Harness(); h.store.token = "s0"; h.store.pushToken = "fcm"
        assertFalse(h.api.pushRegistered)
    }

    // MARK: - Emailed replies

    private fun state(available: Boolean, enabled: Boolean = false, pending: Boolean = false) =
        SupportResponse(200, """{"available":$available,"enabled":$enabled,"pending":$pending}""")

    @Test fun emailRequestsMatchTheContract() = runBlocking {
        val h = Harness(); h.store.token = "s0"
        h.reply = { if (it.path == "/reply-email") state(available = true, pending = it.body["action"] == "request", enabled = it.body["action"] == "confirm") else null }
        assertEquals(AppReferSupportReplyEmail(true, false, false), h.api.replyEmail())
        assertTrue(h.api.changeReplyEmail(mapOf("action" to "request", "email" to "a@example.com")).pending)
        assertTrue(h.api.changeReplyEmail(mapOf("action" to "confirm", "code" to "012345")).enabled)
        h.api.changeReplyEmail(mapOf("action" to "disable"))
        val sent = h.requests.filter { it.path == "/reply-email" }
        assertEquals(listOf("GET", "POST", "POST", "POST"), sent.map { it.method })
        assertEquals(listOf(emptyMap<String, String>(), mapOf("action" to "request", "email" to "a@example.com"), mapOf("action" to "confirm", "code" to "012345"), mapOf("action" to "disable")), sent.map { it.body })
        assertEquals(1, sent.map { it.session }.distinct().size); assertNotNull(sent.first().session)
    }

    @Test fun aFailedChangeIsSentOnce() = runBlocking {
        val h = Harness(); h.api.conversations()
        h.reply = { if (it.path == "/reply-email") throw java.net.SocketTimeoutException() else null }
        try { h.api.changeReplyEmail(mapOf("action" to "request", "email" to "a@example.com")); fail() } catch (_: java.net.SocketTimeoutException) {}
        assertEquals(1, h.requests.count { it.path == "/reply-email" })
        // Nor for the next account when they signed out meanwhile.
        val epoch = h.api.actionGeneration; h.api.reset(); h.reply = { null }
        assertTrue(runCatching { h.api.changeReplyEmail(mapOf("action" to "confirm", "code" to "123456"), epoch) }.isFailure)
        assertEquals(1, h.requests.count { it.path == "/reply-email" })
    }

    @Test fun missingFieldsReadAsOff() {
        assertEquals(AppReferSupportReplyEmail.none, AppReferSupportReplyEmail.from(emptyMap()))
        assertEquals(AppReferSupportReplyEmail.none, AppReferSupportReplyEmail.from(mapOf("available" to "true", "enabled" to 1)))
    }

    @Test fun theChatOffersEmailOnlyWhenTheServerDoesAndCanAlwaysTurnItOff() {
        fun step(available: Boolean, enabled: Boolean = false, pending: Boolean = false) = SupportEmailStep.of(AppReferSupportReplyEmail(available, enabled, pending))
        assertEquals(SupportEmailStep.HIDDEN, SupportEmailStep.of(null))
        assertEquals(SupportEmailStep.HIDDEN, step(false))
        assertEquals(SupportEmailStep.HIDDEN, step(false, pending = true))
        assertEquals(SupportEmailStep.OFFER, step(true))
        assertEquals(SupportEmailStep.CODE, step(true, pending = true))
        assertEquals(SupportEmailStep.ON, step(true, enabled = true))
        assertEquals("sending is off, turning it off still works", SupportEmailStep.ON, step(false, enabled = true))
    }

    @Test fun typedValuesAreCheckedLightly() {
        assertEquals("a@example.com", SupportEmailInput.address("  a@example.com "))
        for (bad in listOf("", "a", "a@b", "a b@example.com", "a@@example.com", "a".repeat(250) + "@example.com")) assertNull(bad, SupportEmailInput.address(bad))
        assertEquals("012345", SupportEmailInput.code(" 012 345 ")); assertEquals("123456", SupportEmailInput.code("123-456"))
        assertEquals("Arabic digits", "123456", SupportEmailInput.code("١٢٣٤٥٦"))
        for (bad in listOf("", "12345", "1234567", "12345a")) assertNull(bad, SupportEmailInput.code(bad))
    }

    @Test fun aLostAnswerIsSettledByTheServersState() {
        val offline = java.net.SocketTimeoutException()
        val off = AppReferSupportReplyEmail(true, false, false); val waiting = off.copy(pending = true); val on = off.copy(enabled = true)
        assertNull("the code was sent", SupportEmailText.failure("request", offline, waiting))
        assertNull("it was confirmed", SupportEmailText.failure("confirm", offline, on))
        assertNull("it was turned off", SupportEmailText.failure("disable", offline, off))
        val offlineText = SupportStrings.text("support.error.offline")
        assertEquals(offlineText, SupportEmailText.failure("request", offline, null))
        assertEquals(offlineText, SupportEmailText.failure("disable", offline, on))
        assertEquals("That code didn't work. Check it and try again.", SupportEmailText.failure("confirm", AppReferSupportException(400, "Invalid"), waiting))
        assertEquals("That code no longer works. Ask for a new one.", SupportEmailText.failure("confirm", AppReferSupportException(400, "Invalid"), off))
        assertEquals("We can't email that address.", SupportEmailText.failure("request", AppReferSupportException(403, "Unavailable"), off))
        assertEquals(SupportStrings.text("support.error.rateLimited"), SupportEmailText.failure("request", AppReferSupportException(429, "Try again later"), off))
    }

    @Test fun everyEmailTextShowsAndAnAppCanTranslateIt() {
        for ((key, english) in SupportEmailText.english) {
            assertEquals(english, SupportStrings.text(key))
            assertFalse("$key has an em dash", english.contains('\u2014'))
        }
        AppReferSupport.strings = mapOf("support.email.offer" to "Antworten auch per E-Mail")
        assertEquals("Antworten auch per E-Mail", SupportStrings.text("support.email.offer"))
    }
}
