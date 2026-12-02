package com.nova.assistant

import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView

data class ChatMessage(val text: String, val fromUser: Boolean)

class ChatAdapter : RecyclerView.Adapter<ChatAdapter.VH>() {

    private val items = mutableListOf<ChatMessage>()

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val container: LinearLayout = view.findViewById(R.id.bubbleContainer)
        val text: TextView = view.findViewById(R.id.bubbleText)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(LayoutInflater.from(parent.context).inflate(R.layout.item_message, parent, false))

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val msg = items[position]
        val ctx = holder.itemView.context
        holder.text.text = msg.text
        holder.container.gravity = if (msg.fromUser) Gravity.END else Gravity.START
        holder.text.setBackgroundResource(if (msg.fromUser) R.drawable.bubble_user else R.drawable.bubble_bot)
        holder.text.setTextColor(
            ContextCompat.getColor(ctx, if (msg.fromUser) R.color.bubble_user_text else R.color.bubble_bot_text)
        )
    }

    fun add(message: ChatMessage): Int {
        items.add(message)
        notifyItemInserted(items.size - 1)
        return items.size - 1
    }

    fun clear() {
        val count = items.size
        items.clear()
        notifyItemRangeRemoved(0, count)
    }
}
