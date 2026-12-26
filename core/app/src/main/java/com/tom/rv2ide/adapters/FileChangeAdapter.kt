package com.tom.rv2ide.adapters

import android.graphics.Typeface
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.cardview.widget.CardView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.tom.rv2ide.R
import com.tom.rv2ide.activities.ModificationData
import java.io.File

class FileChangeAdapter(
    private val modifications: List<ModificationData>,
    private val onItemClick: (Int) -> Unit
) : RecyclerView.Adapter<FileChangeAdapter.ViewHolder>() {

    private var selectedPosition = 0

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val card: CardView = view.findViewById(R.id.fileChangeCard)
        val fileIcon: ImageView = view.findViewById(R.id.fileIcon)
        val fileName: TextView = view.findViewById(R.id.fileName)
        val fileStatus: TextView = view.findViewById(R.id.fileStatus)
        val filePath: TextView = view.findViewById(R.id.filePath)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_ai_file_change, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val modification = modifications[position]
        val file = File(modification.filePath)

        holder.fileName.text = file.name
        holder.filePath.text = modification.filePath

        val ctx = holder.itemView.context
        if (modification.isNewFile) {
            holder.fileStatus.text = "New File"
            holder.fileStatus.setTextColor(com.tom.rv2ide.ui.design.DesignTokens.success(ctx))
            holder.fileIcon.setImageResource(com.tom.rv2ide.resources.R.drawable.ic_lucide_file_plus)
            holder.fileIcon.imageTintList = android.content.res.ColorStateList.valueOf(com.tom.rv2ide.ui.design.DesignTokens.success(ctx))
        } else {
            holder.fileStatus.text = "Modified"
            holder.fileStatus.setTextColor(com.tom.rv2ide.ui.design.DesignTokens.warning(ctx))
            holder.fileIcon.setImageResource(com.tom.rv2ide.resources.R.drawable.ic_lucide_pencil)
            holder.fileIcon.imageTintList = android.content.res.ColorStateList.valueOf(com.tom.rv2ide.ui.design.DesignTokens.warning(ctx))
        }

        if (position == selectedPosition) {
            holder.card.setCardBackgroundColor(com.tom.rv2ide.ui.design.DesignTokens.accentTint(ctx))
            holder.fileName.typeface = com.tom.rv2ide.ui.design.DesignTokens.figtreeSemibold(ctx)
        } else {
            holder.card.setCardBackgroundColor(com.tom.rv2ide.ui.design.DesignTokens.surface(ctx))
            holder.fileName.typeface = com.tom.rv2ide.ui.design.DesignTokens.figtreeRegular(ctx)
        }
        holder.fileName.setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textPrimary(ctx))
        holder.filePath.setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textSecondary(ctx))

        holder.card.setOnClickListener {
            val previousPosition = selectedPosition
            selectedPosition = holder.adapterPosition
            notifyItemChanged(previousPosition)
            notifyItemChanged(selectedPosition)
            onItemClick(position)
        }
    }

    override fun getItemCount() = modifications.size

    fun setSelected(position: Int) {
        val previousPosition = selectedPosition
        selectedPosition = position
        notifyItemChanged(previousPosition)
        notifyItemChanged(selectedPosition)
    }
}