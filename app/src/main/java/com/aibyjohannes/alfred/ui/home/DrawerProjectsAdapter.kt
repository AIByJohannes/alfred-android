package com.aibyjohannes.alfred.ui.home

import android.content.res.ColorStateList
import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.AsyncDifferConfig
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.aibyjohannes.alfred.R
import com.aibyjohannes.alfred.databinding.ItemDrawerProjectBinding

class DrawerProjectsAdapter(
    private val onWorkspaceSelected: (UiWorkspace) -> Unit,
    private val onWorkspaceLongPressed: (UiWorkspace, View) -> Unit,
    differConfig: AsyncDifferConfig<ProjectRow> = AsyncDifferConfig.Builder(WorkspaceDiffCallback()).build()
) : ListAdapter<DrawerProjectsAdapter.ProjectRow, DrawerProjectsAdapter.ProjectViewHolder>(differConfig) {

    data class ProjectRow(val workspace: UiWorkspace, val isActive: Boolean)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ProjectViewHolder {
        val binding = ItemDrawerProjectBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return ProjectViewHolder(binding, onWorkspaceSelected, onWorkspaceLongPressed)
    }

    override fun onBindViewHolder(holder: ProjectViewHolder, position: Int) {
        val row = getItem(position)
        holder.bind(row.workspace, row.isActive)
    }

    fun submitData(list: List<UiWorkspace>, activeId: String?) {
        // A superseding diff can discard a commit callback. Keep selection in the
        // immutable rows so the winning diff always updates both old and new selections.
        submitList(list.map { ProjectRow(it, it.id == activeId) })
    }

    class ProjectViewHolder(
        private val binding: ItemDrawerProjectBinding,
        private val onWorkspaceSelected: (UiWorkspace) -> Unit,
        private val onWorkspaceLongPressed: (UiWorkspace, View) -> Unit
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(workspace: UiWorkspace, isActive: Boolean) {
            val context = binding.root.context
            binding.root.isSelected = isActive

            binding.projectName.text = workspace.name

            val colorIndex = Math.floorMod(workspace.id.hashCode(), COLORS.size)
            val iconRes = R.drawable.ic_folder
            val tintColor = COLORS[colorIndex]

            binding.projectIcon.setImageResource(iconRes)
            binding.projectIcon.imageTintList = ColorStateList.valueOf(tintColor)

            // Stylize based on active state
            if (isActive) {
                binding.projectName.textColor = Color.WHITE
                binding.projectName.alpha = 1.0f
                binding.projectItemRoot.setBackgroundColor(ACTIVE_ROW_BACKGROUND_COLOR)
            } else {
                binding.projectName.textColor = Color.parseColor("#dcdfe4")
                binding.projectName.alpha = 0.8f
                binding.projectItemRoot.background = ContextCompat.getDrawable(context, android.R.color.transparent)
            }

            binding.root.setOnClickListener {
                onWorkspaceSelected(workspace)
            }

            binding.root.setOnLongClickListener {
                onWorkspaceLongPressed(workspace, it)
                true
            }
        }

        // Helper property to set text color easily
        private var android.widget.TextView.textColor: Int
            get() = currentTextColor
            set(v) = setTextColor(v)
    }

    companion object {
        internal val ACTIVE_ROW_BACKGROUND_COLOR = Color.parseColor("#1b1b1f")

        private val COLORS = intArrayOf(
            Color.parseColor("#61afef"),
            Color.parseColor("#56b6c2"),
            Color.parseColor("#98c379"),
            Color.parseColor("#c678dd")
        )
    }

    class WorkspaceDiffCallback : DiffUtil.ItemCallback<ProjectRow>() {
        override fun areItemsTheSame(oldItem: ProjectRow, newItem: ProjectRow): Boolean {
            return oldItem.workspace.id == newItem.workspace.id
        }

        override fun areContentsTheSame(oldItem: ProjectRow, newItem: ProjectRow): Boolean {
            return oldItem == newItem
        }
    }
}
