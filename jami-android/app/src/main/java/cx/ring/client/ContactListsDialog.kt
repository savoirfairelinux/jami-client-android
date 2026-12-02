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
package cx.ring.client

import android.content.Context
import android.view.LayoutInflater
import android.view.inputmethod.EditorInfo
import androidx.appcompat.app.AlertDialog
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import cx.ring.R
import cx.ring.databinding.DialogContactListsBinding
import cx.ring.utils.DeviceUtils
import io.reactivex.rxjava3.core.Completable
import io.reactivex.rxjava3.disposables.CompositeDisposable
import net.jami.model.ContactLists
import net.jami.utils.Log

internal fun showCreateContactListDialog(context: Context, onCreate: (String) -> Unit): AlertDialog {
    val binding = DialogContactListsBinding.inflate(LayoutInflater.from(context))
    binding.listChoices.visibility = android.view.View.GONE
    binding.listNameBox.endIconMode = com.google.android.material.textfield.TextInputLayout.END_ICON_NONE
    val dialog = MaterialAlertDialogBuilder(context)
        .setTitle(R.string.contact_lists_add)
        .setView(binding.root)
        .setPositiveButton(R.string.wizard_next, null)
        .setNegativeButton(android.R.string.cancel, null)
        .show()
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        val listName = binding.listName.text.toString().trim()
        if (listName.isEmpty()) {
            binding.listNameBox.error = context.getString(R.string.contact_lists_name_required)
            return@setOnClickListener
        }
        try {
            ContactLists.encode(setOf(listName))
        } catch (e: IllegalArgumentException) {
            binding.listNameBox.error = context.getString(R.string.contact_lists_invalid)
            return@setOnClickListener
        }
        onCreate(listName)
        dialog.dismiss()
    }
    return dialog
}

internal fun showContactListsDialog(
    context: Context,
    currentListNames: Set<String>,
    availableListNames: List<String>,
    save: (Set<String>) -> Completable
): AlertDialog {
    val binding = DialogContactListsBinding.inflate(LayoutInflater.from(context))
    val selected = currentListNames.toMutableSet()
    val chips = mutableMapOf<String, Chip>()
    val disposables = CompositeDisposable()
    val dialog = MaterialAlertDialogBuilder(context)
        .setTitle(R.string.contact_lists)
        .setView(binding.root)
        .setPositiveButton(R.string.contact_lists_save, null)
        .setNegativeButton(android.R.string.cancel, null)
        .create()

    fun addChip(listName: String) {
        val chip = (LayoutInflater.from(context).inflate(R.layout.item_contact_list, binding.listChoices, false) as Chip).apply {
            text = listName
            isCheckable = true
            isChecked = listName in selected
            setOnCheckedChangeListener { _, checked ->
                if (checked) selected.add(listName) else selected.remove(listName)
            }
        }
        chips[listName] = chip
        binding.listChoices.addView(chip)
    }

    fun addInput(): Boolean {
        val input = binding.listName.text.toString().trim()
        if (input.isEmpty()) return true
        try {
            ContactLists.encode(selected + input)
        } catch (e: IllegalArgumentException) {
            binding.listNameBox.error = context.getString(R.string.contact_lists_invalid)
            return false
        }
        selected.add(input)
        chips[input]?.isChecked = true
        if (input !in chips) addChip(input)
        binding.listName.setText("")
        binding.listNameBox.error = null
        return true
    }

    (availableListNames + currentListNames).distinct().sorted().forEach(::addChip)
    fun setSaving(saving: Boolean) {
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = !saving
        binding.listName.isEnabled = !saving
        binding.listNameBox.isEndIconVisible = !saving
        chips.values.forEach { it.isEnabled = !saving }
    }

    binding.listNameBox.setEndIconOnClickListener { addInput() }
    binding.listName.setOnEditorActionListener { _, action, _ ->
        if (action == EditorInfo.IME_ACTION_DONE) {
            addInput()
            true
        } else false
    }
    dialog.setOnDismissListener { disposables.dispose() }
    dialog.show()
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        if (!addInput()) return@setOnClickListener
        val listNames = selected.toSet()
        setSaving(true)
        disposables.add(Completable.defer { save(listNames) }
            .observeOn(DeviceUtils.uiScheduler)
            .subscribe({ dialog.dismiss() }, { error ->
                Log.e("ContactListsDialog", "Cannot save contact lists", error)
                binding.listNameBox.error = context.getString(R.string.contact_lists_save_error)
                setSaving(false)
            }))
    }
    return dialog
}
