package cx.ring.views

import android.app.Application
import android.view.LayoutInflater
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.children
import androidx.core.view.isVisible
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import cx.ring.R
import net.jami.smartlist.ConversationFilter
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28, 34])
class ConversationFilterChipsTest {
    private lateinit var controller: ActivityController<AppCompatActivity>
    private lateinit var group: ChipGroup
    private lateinit var filters: ConversationFilterChips
    private val selections = mutableListOf<ConversationFilter>()
    private var creations = 0

    @Before
    fun setUp() {
        controller = Robolectric.buildActivity(AppCompatActivity::class.java)
        controller.get().setTheme(R.style.AppTheme)
        controller.setup()
        val view = LayoutInflater.from(controller.get()).inflate(R.layout.view_conversation_filters, null)
        controller.get().setContentView(view)
        group = view.findViewById(R.id.conversation_filters)
        filters = ConversationFilterChips(group, { selections.add(it) }, { creations++ })
    }

    @After
    fun tearDown() {
        controller.pause().stop().destroy()
    }

    @Test
    fun listsShareOneSingleSelectionRowWithTypesAndTheAddButtonStaysLast() {
        filters.render(listOf("family", "friends"), ConversationFilter.All)
        assertTrue(group.isSingleLine)
        assertTrue(group.isSingleSelection)
        assertEquals(
            listOf(ConversationFilter.All, ConversationFilter.Contacts, ConversationFilter.Groups, ConversationFilter.Feeds,
                ConversationFilter.ContactList("family"), ConversationFilter.ContactList("friends")),
            group.children.mapNotNull { it.tag as? ConversationFilter }.toList()
        )
        assertEquals(R.id.add_contact_list, group.getChildAt(group.childCount - 1).id)
        chip(ConversationFilter.ContactList("friends")).performClick()
        assertEquals(listOf(ConversationFilter.ContactList("friends")), selections)
        assertFalse(chip(ConversationFilter.All).isChecked)
        chip(ConversationFilter.Groups).performClick()
        assertEquals(ConversationFilter.Groups, selections.last())
        assertFalse(chip(ConversationFilter.ContactList("friends")).isChecked)
        assertEquals(listOf(R.id.filter_groups), group.checkedChipIds)
    }

    @Test
    fun addButtonCreatesWithoutChangingTheSelectedFilterEvenWithNoLists() {
        filters.render(emptyList(), ConversationFilter.Contacts)
        group.findViewById<View>(R.id.add_contact_list).performClick()
        assertEquals(1, creations)
        assertTrue(selections.isEmpty())
        assertTrue(chip(ConversationFilter.Contacts).isChecked)
    }

    @Test
    fun liveListUpdatesRetainTheSelectionAndRemovingItSelectsAll() {
        val selected = ConversationFilter.ContactList("All")
        filters.render(listOf("All", "friends"), selected)
        assertTrue(chip(selected).isChecked)
        filters.render(listOf("All", "family", "friends"), selected)
        assertTrue(chip(selected).isChecked)
        assertTrue(selections.isEmpty())
        filters.render(listOf("family", "friends"), selected)
        assertEquals(listOf(ConversationFilter.All), selections)
        assertTrue(chip(ConversationFilter.All).isChecked)
    }

    @Test
    fun listActionsStayHiddenInPendingViewsAndCreationIsUnavailableForSip() {
        filters.showListActions(false)
        filters.render(listOf("friends"), ConversationFilter.All)
        assertFalse(chip(ConversationFilter.ContactList("friends")).isVisible)
        assertFalse(group.findViewById<View>(R.id.add_contact_list).isVisible)
        filters.showListActions(true)
        assertTrue(chip(ConversationFilter.ContactList("friends")).isVisible)
        filters.render(emptyList(), ConversationFilter.All, canCreate = false)
        assertFalse(group.findViewById<View>(R.id.add_contact_list).isVisible)
    }

    @Test
    fun listTextMatchesExistingChipColorsInBothSelectionStates() = assertMatchingTextColors()

    @Test
    @Config(qualifiers = "night")
    fun listTextMatchesExistingChipColorsAtNight() = assertMatchingTextColors()

    @Test
    fun textOnlyListChipsHaveBalancedPaddingWithoutRemovingTypeIcons() {
        filters.render(listOf("friends"), ConversationFilter.All)
        val listChip = chip(ConversationFilter.ContactList("friends"))
        for (checked in listOf(false, true)) {
            listChip.isChecked = checked
            assertTrue("Text-only chip padding should be balanced",
                abs(listChip.paddingStart - listChip.paddingEnd) <= 1)
        }
        val contacts = chip(ConversationFilter.Contacts)
        assertTrue(contacts.isChipIconVisible)
        assertNotNull(contacts.chipIcon)
    }

    private fun assertMatchingTextColors() {
        filters.render(listOf("friends"), ConversationFilter.All)
        val existing = chip(ConversationFilter.Contacts)
        val listChip = chip(ConversationFilter.ContactList("friends"))
        assertEquals(existing.currentTextColor, listChip.currentTextColor)
        existing.isChecked = true
        val checkedColor = existing.currentTextColor
        listChip.isChecked = true
        assertEquals(checkedColor, listChip.currentTextColor)
        chip(ConversationFilter.All).isChecked = true
        assertEquals(existing.currentTextColor, listChip.currentTextColor)
    }

    private fun chip(filter: ConversationFilter) = group.children.filterIsInstance<Chip>().first { it.tag == filter }
}
