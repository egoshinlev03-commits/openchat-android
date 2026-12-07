package com.opencchat.app

import java.util.UUID

/**
 * OpenGraph / link preview payload. Mirrors OpenChat/LinkPreviewService.cs.
 * Carried inside the SAME message packet (`linkPreview`), never as a second message.
 */
data class LinkPreviewData(
    var url: String = "",
    var siteName: String = "",
    var title: String = "",
    var description: String = "",
    var imageUrl: String = ""
) {
    val hasContent: Boolean
        get() = title.isNotBlank() || description.isNotBlank()
}

/**
 * Single chat message (text, file attachment, voice message or system notice).
 * Mirrors OpenChat/Models.cs plus the new Android fields (reactions, groups, preview).
 */
data class Message(
    var id: String = UUID.randomUUID().toString().replace("-", ""),
    var chatId: String = "",
    var sender: String = "",
    var senderId: String = "",
    var senderUsername: String = "",
    var senderDescription: String? = null,
    var text: String = "",
    var time: Long = System.currentTimeMillis(),
    var outgoing: Boolean = false,
    var kind: String = "text",              // "text", "file", "voice", "system", "group_create"
    var fileName: String? = null,
    var filePath: String? = null,
    var mime: String? = null,
    var mediaType: String? = null,          // "image" / "file"
    var fileSize: Long = 0L,
    var voiceSeconds: Double = 0.0,
    var waveform: MutableList<Float> = mutableListOf(),
    var downloaded: Boolean = false,
    var pendingDataBase64: String? = null,
    var replyToId: String? = null,
    var replyToSender: String? = null,
    var replyToText: String? = null,
    var forwardedFrom: String? = null,
    var forwardedFromChat: String? = null,

    // ---- link preview inside the same bubble ----
    var linkPreview: LinkPreviewData? = null,
    var linkPreviewDismissed: Boolean = false,

    // ---- reactions: emoji -> list of @usernames (max one reaction per user) ----
    var reactions: MutableMap<String, MutableList<String>> = linkedMapOf(),

    // ---- group metadata (message may arrive from a group) ----
    var groupId: String = "",
    var groupName: String = "",
    var groupOwner: String = "",
    var groupMembersCsv: String = ""
)

/**
 * A conversation: built-in «Избранное», demo bot, 1:1 peer (keyed by @username)
 * or a group (keyed by "group:<groupId>").
 */
class ChatData {
    var peer: String = ""
    var title: String = ""
    var description: String = ""
    var online: Boolean = false
    var lastSeenUtc: Long? = null
    var unread: Int = 0
    var messages: MutableList<Message> = mutableListOf()

    // ---- group ----
    var isGroup: Boolean = false
    var groupId: String = ""
    var ownerUsername: String = ""
    var members: MutableList<String> = mutableListOf()

    val isSaved: Boolean get() = peer == "saved"
    val isBot: Boolean get() = peer == "bot"

    /** Human-readable live status (no hardcoded strings in the UI). */
    fun statusText(): String {
        if (isGroup) {
            val n = members.size
            return if (n > 0) "$n участник(ов)" else description
        }
        return LastSeen.format(online, lastSeenUtc)
    }
}

/** Presence snapshot from the relay server: isOnline + lastSeenUtc (UTC millis). */
data class UserPresence(
    val username: String,
    val exists: Boolean = true,
    val isOnline: Boolean = false,
    val lastSeenUtc: Long? = null
)

/** AUTH_SUCCESS payload. */
data class AuthResult(
    val username: String = "",
    val firstName: String = "",
    val lastName: String = "",
    val bio: String = "",
    val authToken: String = ""
)

/** Incoming MESSAGE_REACTION update. */
data class ReactionUpdate(
    val messageId: String = "",
    val emoji: String = "",
    val username: String = "",
    val action: String = "add",
    val to: String = "",
    val groupId: String = "",
    val reactions: Map<String, List<String>> = emptyMap()
)
