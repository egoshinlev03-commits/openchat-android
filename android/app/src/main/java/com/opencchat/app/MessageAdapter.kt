package com.opencchat.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.text.method.LinkMovementMethod
import android.text.util.Linkify
import android.util.Base64
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/** Message bubbles. Mirrors the PC BuildBubble() layout: sender, reply quote, file/voice, time. */
class MessageAdapter(private val ctx: Context) : BaseAdapter() {

    var palette: Palette = Theme.dark
    var animateId: String? = null
    var selfUsername: String = ""

    var items: List<Message> = emptyList()
        set(value) {
            field = value
            notifyDataSetChanged()
        }

    var onAction: ((Message) -> Unit)? = null
    var onOpenAttachment: ((Message) -> Unit)? = null
    var onReaction: ((Message, String) -> Unit)? = null
    var onPlayVoice: ((Message, WaveformView) -> Unit)? = null
    var onOpenLink: ((String) -> Unit)? = null

    var playingVoiceId: String? = null
    var voiceProgress: Float = 0f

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
            if (m.groupId.isNotBlank()) {
                val color = senderColor(m.senderUsername.ifBlank { m.sender })
                val avatar = ctx.avatarDrawable(m.senderUsername.ifBlank { m.sender }, 13f)
                val avatarSize = ctx.dp(13f)
                avatar.setBounds(0, 0, avatarSize, avatarSize)
                sender.setCompoundDrawables(avatar, null, null, null)
                sender.compoundDrawablePadding = ctx.dp(4f)
                val span = android.text.SpannableString(m.sender)
                span.setSpan(
                    android.text.style.ForegroundColorSpan(color),
                    0,
                    span.length,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                sender.text = span
            } else {
                sender.setCompoundDrawables(null, null, null, null)
                sender.setTextColor(palette.accent)
                sender.text = m.sender
            }
        } else {
            sender.visibility = View.GONE
            sender.setCompoundDrawables(null, null, null, null)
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

        val bodyText = row.findViewById<TextView>(R.id.msg_text)
        val file = row.findViewById<TextView>(R.id.msg_file)
        val voice = row.findViewById<TextView>(R.id.msg_voice)
        bodyText.visibility = View.GONE
        file.visibility = View.GONE
        voice.visibility = View.GONE
        bodyText.movementMethod = null

        // Old waveform / image block must go before fresh ones are added.
        for (i in bubble.childCount - 1 downTo 0) {
            val tag = bubble.getChildAt(i).tag
            if (tag == "wave" || tag == "imageblock") bubble.removeViewAt(i)
        }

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

                if (isImage(m)) {
                    val bitmap = bitmapFor(m)
                    if (bitmap != null) {
                        val preview = ImageView(ctx).apply {
                            tag = "imageblock"
                            scaleType = ImageView.ScaleType.CENTER_CROP
                            setImageBitmap(bitmap)
                            background = ctx.rounded(
                                if (outgoing) Color.argb(28, 255, 255, 255) else palette.fieldBg,
                                8f
                            )
                            setPadding(ctx.dp(1f), ctx.dp(1f), ctx.dp(1f), ctx.dp(1f))
                            setOnClickListener { onOpenAttachment?.invoke(m) }
                        }
                        val lp = LinearLayout.LayoutParams(ctx.dp(230f), ctx.dp(170f))
                        lp.bottomMargin = ctx.dp(4f)
                        preview.layoutParams = lp
                        val fileIndex = bubble.indexOfChild(file)
                        bubble.addView(preview, if (fileIndex >= 0) fileIndex else bubble.childCount)
                    }
                }
            }
            "voice" -> {
                voice.visibility = View.VISIBLE
                voice.setTextColor(palette.accent)
                val length = formatDuration(m.voiceSeconds)
                val hint = when {
                    !m.filePath.isNullOrBlank() -> "прослушать"
                    !m.pendingDataBase64.isNullOrBlank() -> "загрузить"
                    else -> "недоступно"
                }
                voice.text = "▶  $length · $hint"

                val wave = WaveformView(ctx).apply {
                    tag = "wave"
                    setValues(waveValues(m))
                    accent = if (outgoing) Color.WHITE else palette.accent
                    track = if (outgoing) Color.argb(90, 255, 255, 255) else Color.argb(80, 128, 128, 128)
                    progress = if (m.id == playingVoiceId) voiceProgress else 0f
                }
                val waveLp = LinearLayout.LayoutParams(ctx.dp(215f), ctx.dp(30f))
                waveLp.topMargin = ctx.dp(3f)
                wave.layoutParams = waveLp
                val voiceIndex = bubble.indexOfChild(voice)
                bubble.addView(wave, if (voiceIndex >= 0) voiceIndex else bubble.childCount)

                wave.setOnClickListener { onPlayVoice?.invoke(m, wave) }
                voice.setOnClickListener { onPlayVoice?.invoke(m, wave) }
            }
            else -> {
                bodyText.visibility = View.VISIBLE
                bodyText.setTextColor(palette.textMain)
                bodyText.setLinkTextColor(palette.accent)
                bodyText.text = m.text
                Linkify.addLinks(bodyText, Linkify.WEB_URLS)
                bodyText.movementMethod = LinkMovementMethod.getInstance()
            }
        }

        // ---- dynamic children (preview + reactions) are rebuilt on every bind ----
        for (i in bubble.childCount - 1 downTo 0) {
            val tag = bubble.getChildAt(i).tag
            if (tag == "preview" || tag == "reactions") bubble.removeViewAt(i)
        }

        val time = row.findViewById<TextView>(R.id.msg_time)

        if (m.linkPreview != null && !m.linkPreviewDismissed && m.kind != "voice") {
            val preview = m.linkPreview!!
            var index = bubble.indexOfChild(time)
            if (index < 0) index = bubble.childCount

            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                tag = "preview"
                background = ctx.rounded(
                    if (outgoing) Color.argb(38, 255, 255, 255) else palette.fieldBg,
                    8f
                )
                setPadding(ctx.dp(9f), ctx.dp(7f), ctx.dp(9f), ctx.dp(7f))
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.topMargin = ctx.dp(4f)
                layoutParams = lp
                isClickable = true
                setOnClickListener { onOpenLink?.invoke(preview.url) }
            }

            val site = preview.siteName.ifBlank { LinkPreviewService.domainOf(preview.url) }
            if (site.isNotBlank()) {
                card.addView(TextView(ctx).apply {
                    this.text = site.uppercase()
                    setTextColor(palette.accent)
                    textSize = 10f
                    setTypeface(null, Typeface.BOLD)
                    maxLines = 1
                })
            }
            if (preview.title.isNotBlank()) {
                card.addView(TextView(ctx).apply {
                    this.text = preview.title
                    setTextColor(palette.textMain)
                    textSize = 13f
                    setTypeface(null, Typeface.BOLD)
                    maxLines = 3
                })
            }
            if (preview.description.isNotBlank()) {
                card.addView(TextView(ctx).apply {
                    this.text = preview.description
                    setTextColor(palette.textDim)
                    textSize = 11f
                    maxLines = 4
                })
            }
            bubble.addView(card, index)
        }

        if (m.reactions.isNotEmpty()) {
            var index = bubble.indexOfChild(time)
            if (index < 0) index = bubble.childCount
            val rowChips = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                tag = "reactions"
                gravity = Gravity.CENTER_VERTICAL
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.topMargin = ctx.dp(4f)
                layoutParams = lp
            }
            for ((emoji, users) in m.reactions) {
                if (users.isEmpty()) continue
                val mine = selfUsername.isNotBlank() &&
                    users.any { it.equals(selfUsername, ignoreCase = true) }
                val chip = TextView(ctx).apply {
                    this.text = "$emoji ${users.size}"
                    textSize = 12f
                    setTextColor(if (mine) palette.accent else palette.textMain)
                    background = ctx.rounded(
                        if (mine) Color.argb(46, 51, 144, 236) else palette.fieldBg,
                        12f,
                        if (mine) palette.accent else null,
                        if (mine) 1f else 0f
                    )
                    setPadding(ctx.dp(7f), ctx.dp(3f), ctx.dp(7f), ctx.dp(3f))
                    setOnClickListener { onReaction?.invoke(m, emoji) }
                }
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.rightMargin = ctx.dp(4f)
                rowChips.addView(chip, lp)
            }
            bubble.addView(rowChips, index)
        }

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

    private fun isImage(m: Message): Boolean =
        m.mediaType?.equals("image", true) == true ||
            (m.mime?.startsWith("image/", true) == true)

    /** Decodes a bubble-sized preview from the saved file or the queued base64 payload. */
    private fun bitmapFor(m: Message): Bitmap? {
        val path = m.filePath
        if (!path.isNullOrBlank()) {
            return try {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(path, bounds)
                var sample = 1
                var width = bounds.outWidth
                while (width > 720 && sample < 8) {
                    sample *= 2
                    width /= 2
                }
                BitmapFactory.decodeFile(
                    path,
                    BitmapFactory.Options().apply { inSampleSize = sample }
                )
            } catch (_: Exception) {
                null
            }
        }
        val base64 = m.pendingDataBase64 ?: return null
        return try {
            val bytes = Base64.decode(base64, Base64.DEFAULT)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (_: Exception) {
            null
        }
    }

    /** Deterministic pseudo-waveform for messages that arrived without one. */
    private fun waveValues(m: Message): List<Float> {
        if (m.waveform.isNotEmpty()) return m.waveform
        val seed = (m.id.ifBlank { m.time.toString() }).hashCode().toLong()
        val random = java.util.Random(seed)
        return List(26) { 0.15f + random.nextFloat() * 0.85f }
    }
}
