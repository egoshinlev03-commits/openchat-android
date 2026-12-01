package com.opencchat.app

import android.content.Context
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.LinearLayout
import android.widget.TextView

/** Message bubbles. Mirrors the PC BuildBubble() layout: sender, reply quote, file/voice, time. */
class MessageAdapter(private val ctx: Context) : BaseAdapter() {

    var palette: Palette = Theme.dark
    var animateId: String? = null

    var items: List<Message> = emptyList()
        set(value) {
            field = value
            notifyDataSetChanged()
        }

    var onAction: ((Message) -> Unit)? = null
    var onOpenAttachment: ((Message) -> Unit)? = null

    override fun getCount(): Int = items.size
    override fun getItem(position: Int): Message = items[position]
    override fun getItemId(position: Int): Long = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val row = (convertView
            ?: LayoutInflater.from(ctx).inflate(R.layout.item_message, parent, false)) as LinearLayout

        val m = items[position]
        val outgoing = m.outgoing

        row.gravity = Gravity.CENTER_VERTICAL
        row.setPadding(
            ctx.dp(if (outgoing) 54f else 8f),
            ctx.dp(2f),
            ctx.dp(if (outgoing) 8f else 54f),
            ctx.dp(2f)
        )

        val bubble = row.findViewById<LinearLayout>(R.id.message_bubble)
        val bubbleParams = bubble.layoutParams as? LinearLayout.LayoutParams
        if (bubbleParams != null) {
            bubbleParams.gravity = if (outgoing) Gravity.END else Gravity.START
            bubble.layoutParams = bubbleParams
        }
        bubble.background = ctx.bubble(if (outgoing) palette.outBubble else palette.inBubble, outgoing)

        val forward = row.findViewById<TextView>(R.id.msg_forward)
        if (!m.forwardedFrom.isNullOrBlank()) {
            forward.visibility = View.VISIBLE
            forward.setTextColor(palette.accent)
            val chat = m.forwardedFromChat
            forward.text = "➦ Переслано от ${m.forwardedFrom}" +
                if (!chat.isNullOrBlank()) " (из чата $chat)" else ""
        } else {
            forward.visibility = View.GONE
        }

        val sender = row.findViewById<TextView>(R.id.msg_sender)
        if (!outgoing && m.sender.isNotBlank()) {
            sender.visibility = View.VISIBLE
            sender.setTextColor(palette.accent)
            sender.text = m.sender
        } else {
            sender.visibility = View.GONE
        }

        val quote = row.findViewById<LinearLayout>(R.id.msg_quote)
        val quoteAuthor = row.findViewById<TextView>(R.id.msg_quote_author)
        val quoteText = row.findViewById<TextView>(R.id.msg_quote_text)
        if (!m.replyToSender.isNullOrBlank() || !m.replyToText.isNullOrBlank()) {
            quote.visibility = View.VISIBLE
            quote.background = ctx.rounded(palette.fieldBg, 6f)
            row.findViewById<View>(R.id.msg_quote_bar).setBackgroundColor(palette.accent)
            quoteAuthor.setTextColor(palette.accent)
            quoteAuthor.text = "↩ " + (m.replyToSender ?: "")
            quoteText.setTextColor(palette.textDim)
            quoteText.text = m.replyToText ?: ""
        } else {
            quote.visibility = View.GONE
        }

        val text = row.findViewById<TextView>(R.id.msg_text)
        val file = row.findViewById<TextView>(R.id.msg_file)
        val voice = row.findViewById<TextView>(R.id.msg_voice)
        text.visibility = View.GONE
        file.visibility = View.GONE
        voice.visibility = View.GONE

        when (m.kind) {
            "file" -> {
                file.visibility = View.VISIBLE
                file.setTextColor(palette.accent)
                val size = if (m.fileSize > 0) formatSize(m.fileSize) else ""
                val hint = when {
                    m.downloaded || !m.filePath.isNullOrBlank() -> "нажмите, чтобы открыть"
                    !m.pendingDataBase64.isNullOrBlank() -> "нажмите, чтобы скачать"
                    else -> "файл недоступен"
                }
                file.text = "📎  ${m.fileName ?: "Файл"}\n$size · $hint"
                file.setOnClickListener { onOpenAttachment?.invoke(m) }
            }
            "voice" -> {
                voice.visibility = View.VISIBLE
                voice.setTextColor(palette.accent)
                val length = formatDuration(m.voiceSeconds)
                val hint = when {
                    !m.filePath.isNullOrBlank() -> "нажмите, чтобы прослушать"
                    !m.pendingDataBase64.isNullOrBlank() -> "нажмите, чтобы загрузить"
                    else -> "недоступно"
                }
                voice.text = "🎤  Голосовое сообщение · $length\n$hint"
                voice.setOnClickListener { onOpenAttachment?.invoke(m) }
            }
            else -> {
                text.visibility = View.VISIBLE
                text.setTextColor(palette.textMain)
                text.text = m.text
            }
        }

        val time = row.findViewById<TextView>(R.id.msg_time)
        time.setTextColor(palette.textDim)
        time.text = formatTime(m.time) + if (outgoing) "  ✓✓" else ""

        row.setOnLongClickListener {
            onAction?.invoke(m)
            true
        }

        if (m.id == animateId) {
            animateId = null
            Animations.messageIn(row, outgoing)
        } else {
            row.alpha = 1f
            row.translationX = 0f
        }

        return row
    }
}
