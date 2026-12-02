package cx.ring.client

import android.app.Application
import android.os.Looper
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.children
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.textfield.TextInputLayout
import cx.ring.R
import io.reactivex.rxjava3.core.Completable
import net.jami.services.LogService
import net.jami.utils.Log
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28, 34])
class ContactListsDialogTest {
    private lateinit var controller: ActivityController<AppCompatActivity>
    private lateinit var dialog: AlertDialog
    private val saved = mutableListOf<Set<String>>()

    @Before
    fun setUp() {
        Log.injectLogService(mock(LogService::class.java))
        controller = Robolectric.buildActivity(AppCompatActivity::class.java)
        controller.get().setTheme(R.style.AppTheme)
        controller.setup()
    }

    @After
    fun tearDown() {
        if (::dialog.isInitialized) dialog.dismiss()
        controller.pause().stop().destroy()
    }

    @Test
    fun reusesListsAndIncludesUnsubmittedInputWhenSaving() {
        show()
        assertTrue("List chips should not reserve leading icon/text space",
            abs(chip("family").paddingStart - chip("family").paddingEnd) <= 1)
        chip("family").performClick()
        assertTrue(abs(chip("family").paddingStart - chip("family").paddingEnd) <= 1)
        dialog.findViewById<EditText>(R.id.list_name)!!.setText(" work ")
        save()
        assertEquals(listOf(setOf("friends", "family", "work")), saved)
        assertFalse(dialog.isShowing)
    }

    @Test
    fun deselectingEveryListSavesAnEmptySet() {
        show()
        chip("friends").performClick()
        save()
        assertEquals(listOf(emptySet<String>()), saved)
    }

    @Test
    fun cancellationDoesNotSave() {
        show()
        chip("family").performClick()
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        assertTrue(saved.isEmpty())
    }

    @Test
    fun failureKeepsEditsAndAllowsRetry() {
        var attempts = 0
        dialog = showContactListsDialog(controller.get(), setOf("friends"), listOf("friends")) { listNames ->
            attempts++
            if (attempts == 1) Completable.error(IllegalStateException("write failed"))
            else Completable.fromAction { saved.add(listNames) }
        }
        save()
        assertTrue(dialog.isShowing)
        assertNotNull(dialog.findViewById<TextInputLayout>(R.id.list_name_box)!!.error)
        assertTrue(chip("friends").isChecked)
        save()
        assertEquals(listOf(setOf("friends")), saved)
        assertFalse(dialog.isShowing)
    }

    @Test
    fun oversizedListsStayEditableAndAreNotSaved() {
        dialog = showContactListsDialog(controller.get(), setOf("x".repeat(64000)), emptyList()) {
            Completable.fromAction { saved.add(it) }
        }
        dialog.findViewById<EditText>(R.id.list_name)!!.setText("y".repeat(2000))
        save()
        assertTrue(saved.isEmpty())
        assertTrue(dialog.isShowing)
        assertNotNull(dialog.findViewById<TextInputLayout>(R.id.list_name_box)!!.error)
    }

    @Test
    fun creatingAListRequiresANameBeforeChoosingContacts() {
        val names = mutableListOf<String>()
        dialog = showCreateContactListDialog(controller.get(), names::add)
        assertEquals(controller.get().getString(R.string.contact_lists_description),
            dialog.findViewById<TextView>(R.id.list_description)!!.text.toString())
        dialog.findViewById<EditText>(R.id.list_name)!!.setText("  ")
        save()
        assertTrue(names.isEmpty())
        assertTrue(dialog.isShowing)
        assertNotNull(dialog.findViewById<TextInputLayout>(R.id.list_name_box)!!.error)
        dialog.findViewById<EditText>(R.id.list_name)!!.setText(" friends ")
        save()
        assertEquals(listOf("friends"), names)
        assertFalse(dialog.isShowing)
    }

    @Test
    fun cancellingListCreationDoesNotChooseContacts() {
        val names = mutableListOf<String>()
        dialog = showCreateContactListDialog(controller.get(), names::add)
        dialog.findViewById<EditText>(R.id.list_name)!!.setText("friends")
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        assertTrue(names.isEmpty())
    }

    private fun show() {
        dialog = showContactListsDialog(controller.get(), setOf("friends"), listOf("friends", "family")) {
            Completable.fromAction { saved.add(it) }
        }
    }

    private fun chip(listName: String) = dialog.findViewById<ChipGroup>(R.id.list_choices)!!
        .children.filterIsInstance<Chip>().first { it.text.toString() == listName }

    private fun save() {
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
    }
}
