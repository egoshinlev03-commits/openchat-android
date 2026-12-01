package com.opencchat.app

import java.util.UUID

/** Single chat message (text, file attachment or voice message). Mirrors OpenChat/Models.cs. */
data class Message(
    var id: String = UUID.randomUUID().toString().replace("-", ""),
    var chatId: String = "",
    var sender: String = "",
    var senderId: String = "",
    var senderDescription: String? = null,
    var text: String = "",
    var time: Long = System.currentTimeMillis(),
    var outgoing: Boolean = false,
    var kind: String = "text",
    var fileName: String? = null,
    var filePath: String? = null,
    var mime: String? = null,
    var fileSize: Long = 0L,
    var voiceSeconds: Double = 0.0,
    var downloaded: Boolean = false,
    var pendingDataBase64: String? = null,
    var replyToId: String? = null,
    var replyToSender: String? = null,
    var replyToText: String? = null,
    var forwardedFrom: String? = null,
    var forwardedFromChat: String? = null
)

/** A conversation keyed by the peer's @username. */
class ChatData {
    var peer: String = ""
    var title: String = ""
    var description: String = ""
    var online: Boolean = false
    var unread: Int = 0
    var messages: MutableList<Message> = mutableListOf()
}
