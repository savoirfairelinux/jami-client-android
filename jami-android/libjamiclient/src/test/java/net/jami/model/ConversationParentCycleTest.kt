/*
 * Copyright (C) 2027 Savoir-faire Linux Inc.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */
package net.jami.model

import io.reactivex.rxjava3.subjects.BehaviorSubject
import net.jami.model.Uri.Companion.fromString
import net.jami.model.interaction.TextMessage
import net.jami.services.LogService
import net.jami.utils.Log
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class ConversationParentCycleTest {
    @Before
    fun setUp() {
        Log.injectLogService(object : LogService {
            override fun d(tag: String, message: String) {}
            override fun d(tag: String, message: String, e: Throwable) {}
            override fun w(tag: String, message: String) {}
            override fun w(tag: String, message: String, e: Throwable) {}
            override fun e(tag: String, message: String) {}
            override fun e(tag: String, message: String, e: Throwable) {}
            override fun i(tag: String, message: String) {}
            override fun i(tag: String, message: String, e: Throwable) {}
        })
    }

    private fun createSwarmConversation(id: String): Conversation {
        val peer = Contact(fromString("jami://peer"))
        return Conversation(
            "acc",
            fromString("swarm:$id"),
            mutableListOf(peer),
            BehaviorSubject.createDefault(Conversation.Mode.OneToOne)
        )
    }

    @Test(timeout = 2000L)
    fun setLastMessageDisplayed_handlesParentIdCycle() {
        val conv = createSwarmConversation("conv1")
        val msgPrev = TextMessage("prev", "acc", "msgPrev", conv, "peer").apply {
            setSwarmInfo("conv1", "msgPrev", null)
        }
        val msgA = TextMessage("a", "acc", "msgA", conv, "peer").apply {
            setSwarmInfo("conv1", "msgA", "msgB")
        }
        val msgB = TextMessage("b", "acc", "msgB", conv, "peer").apply {
            setSwarmInfo("conv1", "msgB", "msgA")
        }
        conv.addSwarmElement(msgPrev, false)
        conv.addSwarmElement(msgA, false)
        conv.addSwarmElement(msgB, false)

        conv.setLastMessageDisplayed("peer", "msgPrev")
        conv.setLastMessageDisplayed("peer", "msgB")
        conv.setLastMessageSent("msgPrev")
        conv.setLastMessageSent("msgB")

        assertEquals("msgPrev", conv.lastDisplayedMessages["peer"])
        assertEquals("msgPrev", conv.lastSent)
    }

    @Test(timeout = 2000L)
    fun setLastMessageDisplayed_handlesSelfParentAndLinearChain() {
        val conv = createSwarmConversation("conv2")
        val msg1 = TextMessage("1", "acc", "m1", conv, "peer").apply {
            setSwarmInfo("conv2", "m1", "m1")
        }
        val msg2 = TextMessage("2", "acc", "m2", conv, "peer").apply {
            setSwarmInfo("conv2", "m2", "m1")
        }
        conv.addSwarmElement(msg1, false)
        conv.addSwarmElement(msg2, false)

        conv.setLastMessageDisplayed("peer", "m1")
        assertEquals("m1", conv.lastDisplayedMessages["peer"])
        conv.setLastMessageDisplayed("peer", "m2")
        assertEquals("m2", conv.lastDisplayedMessages["peer"])
        conv.setLastMessageDisplayed("peer", "m1")
        assertEquals("m2", conv.lastDisplayedMessages["peer"])
    }

    @Test(timeout = 2000L)
    fun setLastMessageDisplayed_updateWalkHandlesCycleAfterIsAfter() {
        val conv = createSwarmConversation("conv3")
        val msg1 = TextMessage("1", "acc", "m1", conv, "peer").apply {
            setSwarmInfo("conv3", "m1", null)
        }
        val msg2 = TextMessage("2", "acc", "m2", conv, "peer").apply {
            setSwarmInfo("conv3", "m2", "m1")
        }
        val msg3 = TextMessage("3", "acc", "m3", conv, "peer").apply {
            setSwarmInfo("conv3", "m3", "m2")
        }
        conv.addSwarmElement(msg1, false)
        conv.addSwarmElement(msg2, false)
        conv.addSwarmElement(msg3, false)

        conv.setLastMessageDisplayed("peer", "m1")
        var injected = false
        val sub = conv.updatedElements.subscribe { (interaction, status) ->
            if (!injected && interaction.messageId == "m3" && status == Conversation.ElementStatus.UPDATE) {
                injected = true
                // Create cycle m3 -> m2 -> m3 after isAfter(m1, m3) has already returned true
                msg2.updateParent("m3")
            }
        }
        try {
            conv.setLastMessageDisplayed("peer", "m3")
        } finally {
            sub.dispose()
        }
        assertEquals(true, injected)
        assertEquals("m3", conv.lastDisplayedMessages["peer"])
    }
}
