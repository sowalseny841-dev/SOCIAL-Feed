package com.socialfeed.app.ui.feed

import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView

/** Une seule ligne fixe en tête d'une liste (en-tête du fil, du profil…), à combiner avec ConcatAdapter. */
class SingleViewAdapter(private val view: View, private val type: Int) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
    override fun getItemCount() = 1
    override fun getItemViewType(position: Int) = type
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        object : RecyclerView.ViewHolder(view.also { (it.parent as? ViewGroup)?.removeView(it) }) {}
    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {}
}
