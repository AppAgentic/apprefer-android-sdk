package com.apprefer.sdk.support

import com.apprefer.sdk.internal.JsonCodec

/**
 * Unread team replies as the server last confirmed them for the current Support session, so a
 * badge survives an outage or a restart. Conversation ids and counts only, never any text.
 * Cleared whenever that session ends (reset, clearIdentity, account switch, a replaced session).
 *
 * [SupportAPI] records answers while it holds its request lock, so they arrive in the order the
 * requests ran and a slow list can't undo a later read.
 */
internal class SupportUnread(private val load: () -> String?, private val save: (String?) -> Unit) {
    private val lock = Any()
    private var loaded = false
    private var counts: Map<String, Int>? = null

    /** Called after every change, from any thread and possibly under a lock: post, then read [total]. */
    @Volatile var onChange: (() -> Unit)? = null

    /** null until the server has answered once for this session. */
    val total: Int? get() = synchronized(lock) { current()?.values?.sum() }

    fun recordList(unread: Map<String, Int>) = update { unread.filterValues { it > 0 } }

    /** The customer opened this conversation; [unread] is what the server left. */
    fun recordRead(id: String, unread: Int) = update { before ->
        // Before the first list the total stays unknown rather than guessed.
        before?.let { if (unread > 0) it + (id to unread) else it - id }
    }

    fun clear() = update { null }

    private fun current(): Map<String, Int>? {
        if (!loaded) {
            loaded = true
            val saved = runCatching { load() }.getOrNull()
            counts = (JsonCodec.decodeObject(saved)["counts"] as? Map<*, *>)
                ?.mapNotNull { (id, n) -> (n as? Number)?.toInt()?.takeIf { it > 0 }?.let { id.toString() to it } }?.toMap()
        }
        return counts
    }

    private fun update(change: (Map<String, Int>?) -> Map<String, Int>?) {
        val changed = synchronized(lock) {
            val before = current()
            val next = change(before)
            if (next == before) false else {
                counts = next
                runCatching { save(next?.let { JsonCodec.encode(mapOf("counts" to it)) }) }
                true
            }
        }
        if (changed) onChange?.invoke()
    }
}

/**
 * Whether unread replies can also be emailed, for this customer's Support session only. The
 * address itself is never returned.
 */
data class AppReferSupportReplyEmail(
    /** AppRefer can send these emails for this session now. */
    val available: Boolean,
    /** The customer confirmed an address and hasn't turned it off. */
    val enabled: Boolean,
    /** A code was sent and not confirmed yet. */
    val pending: Boolean,
) {
    /** Replies really go to an address they confirmed. */
    internal val sends: Boolean get() = available && enabled
    internal companion object {
        val none = AppReferSupportReplyEmail(available = false, enabled = false, pending = false)
        /** Anything the server leaves out reads as off. */
        fun from(m: Map<String, Any?>) = AppReferSupportReplyEmail(m["available"] == true, m["enabled"] == true, m["pending"] == true)
    }
}

/** What the chat shows about emailed replies. Pure, tested on the JVM. */
internal enum class SupportEmailStep {
    /** Nothing: the server doesn't offer it and there is nothing to turn off. */
    HIDDEN,
    OFFER, CODE,
    ON;

    companion object {
        fun of(state: AppReferSupportReplyEmail?): SupportEmailStep = when {
            state == null -> HIDDEN
            // Turning it off always stays possible, also while sending is switched off.
            state.enabled -> ON
            !state.available -> HIDDEN
            state.pending -> CODE
            else -> OFFER
        }
    }
}

/** Light checks before a request; the server decides. */
internal object SupportEmailInput {
    fun address(value: String): String? = value.trim().takeIf { it.length <= 254 && it.matches(Regex("[^\\s@]+@[^\\s@]+\\.[^\\s@]+")) }
    /** Six digits, also when pasted with spaces or typed with another script's digits. */
    fun code(value: String): String? {
        val digits = value.filterNot { it.isWhitespace() || it == '-' }.map { Character.digit(it, 10) }
        return if (digits.size == 6 && digits.none { it < 0 }) digits.joinToString("") else null
    }
}

/**
 * Text for the emailed-replies choice. English fallbacks for the native reply table.
 */
internal object SupportEmailText {
    val english: Map<String, String> = mapOf(
        "support.email.offer" to "Email me if I miss a reply",
        "support.email.on" to "Email reminders are on",
        "support.email.unsure" to "Replies may not reach your email right now",
        "support.email.turnOff" to "Turn off",
        "support.email.enterCode" to "Enter the code we emailed you",
        "support.email.title" to "Replies by email",
        "support.email.address.body" to "We'll email you a 6-digit code to check the address is yours.",
        "support.email.address.hint" to "Your email address",
        "support.email.address.send" to "Send code",
        "support.email.code.body" to "Enter the 6-digit code we emailed you. It lasts 10 minutes.",
        "support.email.code.hint" to "6-digit code",
        "support.email.code.confirm" to "Confirm",
        "support.email.code.otherAddress" to "Use a different address",
        "support.email.cancel" to "Cancel",
        "support.email.error.address" to "Check the email address.",
        "support.email.error.refused" to "We can't email that address.",
        "support.email.error.code" to "That code didn't work. Check it and try again.",
        "support.email.error.expired" to "That code no longer works. Ask for a new one.",
    )

    /**
     * What to show after a change failed with [error], given what the server says now ([state],
     * null when it couldn't be read). Null when the change took effect after all, e.g. the
     * answer was lost on the way back.
     */
    fun failure(action: String, error: Throwable, state: AppReferSupportReplyEmail?): String? {
        val done = when (action) {
            "request" -> state?.pending == true || state?.enabled == true
            "confirm" -> state?.enabled == true
            else -> state != null && !state.enabled && !state.pending
        }
        if (done) return null
        val status = (error as? AppReferSupportException)?.status
        return when {
            action == "confirm" && state != null && !state.pending -> SupportStrings.text("support.email.error.expired")
            action == "confirm" && status == 400 -> SupportStrings.text("support.email.error.code")
            action == "request" && status == 403 -> SupportStrings.text("support.email.error.refused")
            else -> SupportStrings.errorText(error)
        }
    }
}

/** Reads a Support reply notification. Pure, so an app can recognise one before routing it. */
internal object SupportNotification {
    private val id = Regex("[A-Za-z0-9_-]{1,200}")
    fun conversationId(data: Map<String, String?>): String? =
        if (data["type"] != "support_reply") null else data["conversationId"]?.takeIf { it.matches(id) }
}
