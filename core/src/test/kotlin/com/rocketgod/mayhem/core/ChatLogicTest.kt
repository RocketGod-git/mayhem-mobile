package com.rocketgod.mayhem.core

import com.rocketgod.mayhem.core.chat.ChatConfig
import com.rocketgod.mayhem.core.chat.ChatLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Guards the pure chat rules and proves org.json resolves in the JVM core module. */
class ChatLogicTest {
    @Test
    fun emojiTableParsesFromJson() {
        val table = ChatLogic.parseEmojiTable(
            """{"cats":["smile"],"emoji":[{"e":"😀","n":"grin","c":3}]}""",
        )
        assertNotNull(table)
        assertEquals(listOf("smile"), table!!.cats)
        assertEquals("grin", table!!.emoji.single().n)
        assertEquals(3, table!!.emoji.single().c)
    }

    @Test
    fun reactionKeysAndNamesFollowTheRules() {
        assertTrue(ChatLogic.isReactionKey("u12"))
        assertTrue(ChatLogic.isReactionKey("u1a2b"))
        assertTrue(!ChatLogic.isReactionKey("rocketgod"))
        assertEquals(ChatLogic.NameCheck.OK, ChatLogic.checkName("valid_name"))
        assertEquals(ChatLogic.NameCheck.RESERVED, ChatLogic.checkName("admin"))
    }

    @Test
    fun chatConfigIsPlatformFree() {
        assertEquals("com.rocketgod.mayhem.web", ChatConfig.appleServicesId)
    }
}
