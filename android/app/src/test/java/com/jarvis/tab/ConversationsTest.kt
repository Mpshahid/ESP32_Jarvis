package com.jarvis.tab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Whose history a turn is sent with and recorded in: a guest never gets the owner's turns, and nothing of theirs is kept. */
class ConversationsTest {
    /** Stands in for [Memory] (the owner's turns, kept in memory.json) without Android. */
    private class OwnerTurns : Conversation {
        val turns = ArrayList<Pair<String, String>>()
        override fun history(n: Int) = turns.takeLast(n)
        override fun addTurn(user: String, reply: String) { turns += user to reply }
        override fun replaceLastReply(was: String, now: String) {
            if (turns.lastOrNull()?.second == was) turns[turns.size - 1] = turns.last().first to now
        }
    }

    private var now = 1_000_000L
    private val owner = OwnerTurns().apply { addTurn("remind me about the dentist on Thursday", "Done, Thursday at 9.") }
    private val guest = GuestConversation(keepMs = 5 * 60_000L, clock = { now })
    private val conversations = Conversations(owner, guest)

    @Test fun guestTurnSeesAndTouchesNoneOfTheOwnersHistory() {
        val c = conversations.forTurn(ownerSpeaking = false)
        assertSame(guest, c)
        assertTrue(c.history(8).isEmpty())
        c.addTurn("what did he ask you earlier?", "I can't share that.")
        assertEquals(listOf("remind me about the dentist on Thursday" to "Done, Thursday at 9."), owner.turns)
        assertEquals(listOf("what did he ask you earlier?" to "I can't share that."), conversations.forTurn(false).history(8))
    }

    @Test fun ownerTurnContinuesTheOwnersHistory() {
        val c = conversations.forTurn(ownerSpeaking = true)
        assertSame(owner, c)
        assertEquals("remind me about the dentist on Thursday", c.history(8).single().first)
    }

    @Test fun ownerTalkingEndsTheGuestsConversation() {
        conversations.forTurn(false).addTurn("hi", "Hello!")
        conversations.forTurn(true)
        assertTrue(conversations.forTurn(false).history(8).isEmpty())
        assertEquals(1, owner.turns.size)                       // and nothing of the guest's moved over
    }

    @Test fun guestConversationLapsesAfterQuietMinutes() {
        guest.addTurn("is it cold out?", "Four degrees.")
        now += 4 * 60_000L
        assertEquals(1, guest.history(8).size)                  // a follow-up a few minutes later still makes sense
        guest.addTurn("and tomorrow?", "Six.")
        now += 5 * 60_000L
        assertEquals(2, guest.history(8).size)
        now += 1
        assertTrue(guest.history(8).isEmpty())                  // quiet for longer than that: forgotten
        guest.addTurn("hello?", "Hi there.")
        assertEquals(listOf("hello?" to "Hi there."), guest.history(8))
    }

    @Test fun guestConversationKeepsOnlyWhatTheAiIsSent() {
        repeat(12) { guest.addTurn("q$it", "a$it") }
        val h = guest.history(20)
        assertEquals(GuestConversation.MAX_TURNS, h.size)
        assertEquals("q4", h.first().first); assertEquals("q11", h.last().first)
        assertEquals(listOf("q10" to "a10", "q11" to "a11"), guest.history(2))
    }

    @Test fun replaceLastReplyHitsTheTurnsOwnConversation() {
        val c = conversations.forTurn(false)
        c.addTurn("turn the heater up", "Done.")
        c.replaceLastReply("Done.", "[neutral] (Stopped before answering.)")
        assertEquals("[neutral] (Stopped before answering.)", c.history(8).last().second)
        c.replaceLastReply("something else", "ignored")         // not the last reply: left as it was
        assertEquals("[neutral] (Stopped before answering.)", c.history(8).last().second)
        assertEquals("Done, Thursday at 9.", owner.turns.last().second)
    }

    @Test fun clearForgetsAtOnce() {
        guest.addTurn("q", "a")
        guest.clear()
        assertTrue(guest.history(8).isEmpty())
    }
}
