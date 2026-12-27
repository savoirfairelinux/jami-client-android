/*
 * Copyright (C) 2026 Savoir-faire Linux Inc.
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
import net.jami.model.interaction.Interaction
import org.junit.Assert.assertEquals
import org.junit.Test

class ConversationAncestryTest {
    private val peer = Contact(Uri.fromId("b".repeat(40)))

    private fun message(id: String, parent: String) = Interaction("").apply {
        type = Interaction.InteractionType.TEXT
        contact = peer
        setSwarmInfo("swarm", id, parent)
    }

    @Test(timeout = 5000)
    fun displayedStatusTerminatesWhenStaleParentsFormACycle() {
        val swarm = Conversation("", Uri(Uri.SWARM_SCHEME, "swarm"), mutableListOf(peer),
            BehaviorSubject.createDefault(Conversation.Mode.OneToOne))
        val displayed = Interaction.MessageStates.DISPLAYED
        swarm.addSwarmElement(message("root", ""), true)
        swarm.addSwarmElement(message("a", "root"), true)
        swarm.addSwarmElement(message("b", "a"), true)
        swarm.addSwarmElement(message("tip", "b"), true)

        // A merge moves b before a, then a history load taken before the merge arrives.
        swarm.updateSwarmMessage(message("b", "root"))
        swarm.updateSwarmMessage(message("a", "b"))
        swarm.updateSwarmMessage(message("tip", "a"))
        swarm.updateSwarmInteraction("root", peer.uri, displayed)
        swarm.updateSwarmInteraction("tip", peer.uri, displayed)
        assertEquals("tip", swarm.lastDisplayedMessages[peer.uri.host])
        swarm.addSwarmElement(message("b", "a"), false)

        swarm.updateSwarmInteraction("a", peer.uri, displayed)
        assertEquals("tip", swarm.lastDisplayedMessages[peer.uri.host])
    }
}
