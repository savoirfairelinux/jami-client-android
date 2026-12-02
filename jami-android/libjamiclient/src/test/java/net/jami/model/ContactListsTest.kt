package net.jami.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ContactListsTest {
    @Test
    fun listNamesRoundTripWithoutUsingTextDelimiters() {
        val listNames = listOf(" friends ", "friends", "", "family, work", "caf\u00e9 \ud83c\udfe0", "a\"b")
        val encoded = ContactLists.encode(listNames)
        assertEquals(setOf("friends", "family, work", "caf\u00e9 \ud83c\udfe0", "a\"b"), ContactLists.decode(encoded))
        assertEquals("[]", ContactLists.encode(emptySet()).decodeToString())
        assertEquals(emptySet<String>(), ContactLists.decode(null))
        assertEquals(emptySet<String>(), ContactLists.decode(byteArrayOf()))
    }

    @Test
    fun malformedSnapshotsAreRejectedRatherThanClearingLists() {
        for (invalid in listOf("null", "{}", "\"friends\"", "[1]", "[null]", "[true]", "[")) {
            assertThrows(RuntimeException::class.java) { ContactLists.decode(invalid.encodeToByteArray()) }
        }
        assertThrows(IllegalArgumentException::class.java) { ContactLists.encode(setOf("a\u0000b")) }
    }

    @Test
    fun metadataLimitIsMeasuredInUtf8BytesIncludingJson() {
        assertEquals(65536, ContactLists.encode(setOf("a".repeat(65532))).size)
        assertEquals(65536, ContactLists.encode(setOf("\u00e9".repeat(32766))).size)
        assertThrows(IllegalArgumentException::class.java) { ContactLists.encode(setOf("a".repeat(65533))) }
        assertThrows(IllegalArgumentException::class.java) { ContactLists.encode(setOf("\u00e9".repeat(32767))) }
    }
}
