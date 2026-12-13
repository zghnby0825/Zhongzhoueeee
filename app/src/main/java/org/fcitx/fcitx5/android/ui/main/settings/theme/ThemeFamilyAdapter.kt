/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.ui.main.settings.theme

import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import org.fcitx.fcitx5.android.data.theme.ThemeFamily

class ThemeFamilyAdapter(
    private val horizontal: Boolean,
    private val onSelect: (ThemeFamily) -> Unit,
    private val onMore: (ThemeFamily, View) -> Unit,
    private val showMore: Boolean = true,
) : RecyclerView.Adapter<ThemeFamilyAdapter.ViewHolder>() {

    class ViewHolder(val ui: ThemeFamilyCardUi) : RecyclerView.ViewHolder(ui.root)

    private val items = mutableListOf<ThemeFamily>()
    private var activeFamilyId: String? = null
    private var deletionSelection: Set<String>? = null

    fun updateDeletionSelection(selection: Set<String>?) {
        val previous = deletionSelection
        if (previous == selection) return
        deletionSelection = selection
        if (previous == null || selection == null) {
            notifyItemRangeChanged(0, itemCount)
        } else {
            items.forEachIndexed { index, family ->
                if ((family.id in previous) != (family.id in selection)) notifyItemChanged(index)
            }
        }
    }

    fun submit(families: List<ThemeFamily>, activeId: String?) {
        val oldItems = items.toList()
        val oldActive = activeFamilyId
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize() = oldItems.size
            override fun getNewListSize() = families.size
            override fun areItemsTheSame(oldPos: Int, newPos: Int) =
                oldItems[oldPos].id == families[newPos].id
            override fun areContentsTheSame(oldPos: Int, newPos: Int): Boolean {
                val o = oldItems[oldPos]
                val n = families[newPos]
                return o == n && (o.id == oldActive) == (n.id == activeId)
            }
        })
        items.clear()
        items.addAll(families)
        activeFamilyId = activeId
        diff.dispatchUpdatesTo(this)
    }

    fun updateActive(activeId: String?) {
        if (activeFamilyId == activeId) return
        val oldPos = items.indexOfFirst { it.id == activeFamilyId }
        val newPos = items.indexOfFirst { it.id == activeId }
        activeFamilyId = activeId
        if (oldPos >= 0) notifyItemChanged(oldPos)
        if (newPos >= 0) notifyItemChanged(newPos)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder =
        ViewHolder(ThemeFamilyCardUi(parent.context, horizontal))

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val family = items[position]
        val selection = deletionSelection
        holder.ui.bind(
            family = family,
            selected = if (selection == null) family.id == activeFamilyId else family.id in selection,
            deletionMode = selection != null,
            showMore = showMore,
            onClick = { onSelect(family) },
            onMoreClick = { anchor -> onMore(family, anchor) },
        )
    }

    override fun onViewRecycled(holder: ViewHolder) {
        super.onViewRecycled(holder)
        holder.ui.cleanup()
    }
}
