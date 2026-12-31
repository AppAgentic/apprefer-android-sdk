package com.apprefer.sdk.support

import java.io.*
import org.junit.Assert.*
import org.junit.Test

class SupportStateTest {
    @Test fun interruptedAndFailedSendsRestoreTextPhotosAndIdentity() {
        listOf(null, "conversation").forEach { conversation ->
            listOf(false, true).forEach { failed ->
                val original = SupportPending(conversation, "Hello 🌍", listOf(byteArrayOf(1, 2, 3)), failed)
                val file = File.createTempFile("support-test", ".draft")
                try {
                    DataOutputStream(file.outputStream()).use { original.write(it) }
                    val restored = DataInputStream(file.inputStream()).use { SupportPending.read(it) }
                    assertEquals(original.conversationId, restored.conversationId)
                    assertEquals(original.clientMessageId, restored.clientMessageId)
                    assertEquals(original.text, restored.text)
                    assertArrayEquals(original.images.single(), restored.images.single())
                    assertTrue(restored.failed)
                } finally { file.delete() }
            }
        }
    }
    @Test fun unsentTextAndPhotosStayWithTheirConversation() {
        val drafts = SupportThreadDrafts()
        drafts.keep("a", "for a", listOf(byteArrayOf(1, 2)))
        drafts.keep("b", "for b", emptyList())
        drafts.keep("empty", " ", emptyList()); drafts.keep(null, "nowhere", emptyList())
        val bytes = ByteArrayOutputStream().also { out -> DataOutputStream(out).use { drafts.write(it) } }.toByteArray()
        val restored = SupportThreadDrafts().also { it.read(DataInputStream(bytes.inputStream())) }
        for (kept in listOf(drafts, restored)) {
            assertNull(kept.take("empty")); assertNull(kept.take(null)); assertNull(kept.take("c"))
            val a = kept.take("a")!!
            assertEquals("for a", a.text); assertArrayEquals(byteArrayOf(1, 2), a.images.single())
            assertNull("handed back once", kept.take("a"))
            assertEquals("for b", kept.take("b")?.text)
        }
        // Sent or deleted since: the older draft doesn't come back.
        drafts.keep("a", "first", emptyList()); drafts.keep("a", "", emptyList())
        assertNull(drafts.take("a"))
        repeat(SupportThreadDrafts.MAX + 1) { drafts.keep("c$it", "text", emptyList()) }
        assertNull("the oldest goes first", drafts.take("c0")); assertNotNull(drafts.take("c1"))
        drafts.clear(); assertNull(drafts.take("c2"))
    }
    @Test fun sendCannotSkipEarlierTeamReplyAndMergeDeduplicates() {
        fun message(id: String, at: String) = AppReferSupportMessage(id, "customer", null, id, at, emptyList())
        val timeline = SupportTimeline { it.toLong() }
        timeline.merge(listOf(message("old", "1")), true)
        timeline.merge(listOf(message("sent", "3")))
        assertEquals("1", timeline.cursor)
        timeline.merge(listOf(message("team", "2"), message("sent", "3"), message("sent", "3")), true)
        assertEquals(listOf("old", "team", "sent"), timeline.messages.map { it.id })
        assertEquals("3", timeline.cursor)
        timeline.merge(listOf(message("old", "1")), true)
        assertEquals("3", timeline.cursor)
    }
}
