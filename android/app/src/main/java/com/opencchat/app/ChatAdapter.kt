package com.opencchat.app

import android.content.Context
import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.TextView

/** Sidebar chat list. Mirrors the PC chat row: avatar, title, preview, time, unread badge. */
class ChatAdapter(private val ctx: Context) : BaseAdapter() {

    var palette: Palette = Theme.dark
    var selectedPeer: String? = null

    var items: List<ChatData> = emptyList()
        set(value) {
            field = value
            notifyDataSetChanged()
        }

    override fun getCount(): Int = items.size
    override fun getItem(position: Int): ChatData = items[position]
    override fun getItemId(position: Int): Long = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val view = convertView
            ?: LayoutInflater.from(ctx).inflate(R.layout.item_chat, parent, false)

        val chat = items[position]
        val root = view.findViewById<View>(R.id.item_chat_root)
        root.background = ctx.rounded(
            if (chat.peer == selectedPeer) palette.selectedBg else Color.TRANSPARENT,
            10f
        )

        view.findViewById<FrameLayout>(R.id.item_avatar)
            .bindAvatar(
                chat.title.ifBlank { chat.peer },
                20f,
                when {
                    chat.isGroup -> palette.accent
                    chat.online -> Theme.ONLINE
                    else -> null
                }
            )

        val title = view.findViewById<TextView>(R.id.item_title)
        title.text = if (chat.isGroup) {
            "👥 " + chat.title.ifBlank { "Группа" }
        } else {
            chat.title.ifBlank { "@${chat.peer}" }
        }
        title.setTextColor(palette.textMain)

        val preview = view.findViewById<TextView>(R.id.item_preview)
        preview.setTextColor(palette.textDim)
        preview.text = previewFor(chat)

        val time = view.findViewById<TextView>(R.id.item_time)
        time.setTextColor(palette.textDim)
        val last = chat.messages.lastOrNull()
        time.text = if (last != null) formatTime(last.time) else ""

        val badge = view.findViewById<TextView>(R.id.item_badge)
        if (chat.unread > 0) {
            badge.visibility = View.VISIBLE
            badge.text = if (chat.unread > 99) "99+" else chat.unread.toString()
            badge.background = ctx.rounded(palette.badgeBg, 9f)
        } else {
            badge.visibility = View.GONE
        }

        return view
    }

    private fun previewFor(chat: ChatData): String {
        val last = chat.messages.lastOrNull()
            ?: return chat.statusText().ifBlank {
                if (chat.isGroup) "Группа" else "нет сообщений"
            }
        val prefix = when {
            last.outgoing -> "Вы: "
            chat.isGroup && last.sender.isNotBlank() -> "${last.sender}: "
            else -> ""
        }
        return when (last.kind) {
            "file" -> prefix + "📎 " + (last.fileName ?: "Файл")
            "voice" -> prefix + "🎤 Голосовое сообщение"
            "system" -> last.text.replace('\n', ' ').take(80)
            else -> prefix + last.text.replace('\n', ' ').take(60)
        }
    }
}
