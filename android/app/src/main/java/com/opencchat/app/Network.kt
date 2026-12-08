package com.opencchat.app

import android.util.Base64
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Optional reply / forward / caption / group / link-preview metadata.
 * Mirrors MessageMeta in the PC build.
 */
data class MessageMeta(
    val replyToId: String? = null,
    val replyToSender: String? = null,
    val replyToText: String? = null,
    val forwardedFrom: String? = null,
    val forwardedFromChat: String? = null,
    val caption: String? = null,
    val linkPreview: LinkPreviewData? = null,
    val groupId: String? = null,
    val groupName: String? = null,
    val groupOwner: String? = null,
    val groupMembersCsv: String? = null
)

/**
 * WebSocket relay client. Mirrors OpenChat/WebSocketNetwork.cs:
 * accounts (AUTH_REGISTER / AUTH_LOGIN / AUTH_TOKEN / AUTH_LOGOUT),
 * heartbeat, watch/presence, messages, files, voice, groups, reactions, linkPreview.
 */
class WebSocketNetwork(url: String) {

    companion object {
        const val DEFAULT_SERVER = "wss://openchat-server-r369.onrender.com"
        const val HEARTBEAT_MS = 15000L
    }

    // ---- profile ----
    var selfId: String = ""
    var selfUsername: String = ""
    var selfName: String = ""
    var selfFirst: String = ""
    var selfLast: String = ""
    var selfDesc: String = ""
    var authToken: String = ""

    // ---- callbacks ----
    var onLog: ((String) -> Unit)? = null
    var onConnected: (() -> Unit)? = null
    var onDisconnected: (() -> Unit)? = null
    var onRegistered: (() -> Unit)? = null
    var onMessage: ((Message) -> Unit)? = null
    var onUserStatus: ((UserPresence) -> Unit)? = null
    var onUserChecked: ((String, Boolean, Boolean, Long?) -> Unit)? = null
    var onPeers: ((List<UserPresence>) -> Unit)? = null
    var onDeleted: ((String) -> Unit)? = null
    var onReaction: ((ReactionUpdate) -> Unit)? = null
    var onQueued: ((String) -> Unit)? = null
    var onError: ((String) -> Unit)? = null
    var onAuthSuccess: ((AuthResult) -> Unit)? = null
    var onAuthError: ((String, String) -> Unit)? = null
    var onLoggedOut: (() -> Unit)? = null

    private var serverUrl: String = sanitize(url)
    private var ws: WebSocket? = null
    private var closing = false
    private var authorized = false
    private val gson = Gson()
    private val watchList = LinkedHashSet<String>()

    private var heartbeatThread: Thread? = null
    @Volatile private var heartbeatRunning = false
    private var reconnectThread: Thread? = null

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .build()

    fun setUrl(newUrl: String) {
        serverUrl = sanitize(newUrl)
    }

    fun currentUrl(): String = serverUrl

    fun isAuthorized(): Boolean = authorized

    // ------------------------------------------------------------------
    //  connection
    // ------------------------------------------------------------------

    fun connect() {
        disconnect()
        closing = false
        authorized = false
        if (selfId.isBlank()) selfId = UUID.randomUUID().toString().replace("-", "")
        val target = sanitize(serverUrl)
        serverUrl = target
        onLog?.invoke("Подключение к $target…")
        try {
            val request = Request.Builder().url(target).build()
            ws = http.newWebSocket(request, listener)
        } catch (e: Exception) {
            onLog?.invoke("Некорректный адрес сервера: ${e.message}")
            onDisconnected?.invoke()
        }
    }

    fun disconnect() {
        closing = true
        stopHeartbeat()
        val socket = ws
        ws = null
        try {
            socket?.close(1000, "bye")
        } catch (_: Exception) {
        }
        try {
            socket?.cancel()
        } catch (_: Exception) {
        }
        authorized = false
    }

    /**
     * Multi-device: after a network blip (mobile data <-> Wi-Fi, sleep) silently
     * reconnect with backoff and re-auth with THIS device's token. A real logout
     * clears authToken, which stops the loop.
     */
    private fun scheduleReconnect() {
        if (closing || authToken.isBlank() || selfUsername.isBlank()) return
        val running = reconnectThread
        if (running != null && running.isAlive) return
        val t = Thread {
            var delay = 3000L
            while (!closing && authToken.isNotBlank() && selfUsername.isNotBlank()) {
                try {
                    Thread.sleep(delay)
                } catch (_: InterruptedException) {
                    break
                }
                if (closing || authToken.isBlank()) break
                if (ws != null) return@Thread
                connect()
                try {
                    Thread.sleep(2500)
                } catch (_: InterruptedException) {
                    break
                }
                if (ws != null && authorized) return@Thread
                delay = (delay * 2).coerceAtMost(30000L)
            }
        }
        t.isDaemon = true
        t.name = "opencchat-reconnect"
        t.start()
        reconnectThread = t
    }

    private fun startHeartbeat() {
        stopHeartbeat()
        heartbeatRunning = true
        val t = Thread {
            while (heartbeatRunning) {
                try {
                    Thread.sleep(HEARTBEAT_MS)
                } catch (_: InterruptedException) {
                    break
                }
                if (heartbeatRunning) sendHeartbeat()
            }
        }
        t.isDaemon = true
        t.name = "opencchat-heartbeat"
        heartbeatThread = t
        t.start()
    }

    private fun stopHeartbeat() {
        heartbeatRunning = false
        heartbeatThread?.interrupt()
        heartbeatThread = null
    }

    private fun sendHeartbeat() {
        if (!authorized) return
        sendJson(JsonObject().apply { addProperty("type", "heartbeat") })
    }

    // ------------------------------------------------------------------
    //  account authorization
    // ------------------------------------------------------------------

    fun authRegister(username: String, password: String, first: String, last: String, bio: String): Boolean {
        val o = JsonObject().apply {
            addProperty("type", "AUTH_REGISTER")
            addProperty("username", normUsername(username))
            addProperty("password", password)
            addProperty("firstName", first)
            addProperty("lastName", last)
            addProperty("bio", bio)
            addProperty("device", deviceLabel())
        }
        return sendJson(o)
    }

    fun authLogin(username: String, password: String): Boolean {
        val o = JsonObject().apply {
            addProperty("type", "AUTH_LOGIN")
            addProperty("username", normUsername(username))
            addProperty("password", password)
            addProperty("device", deviceLabel())
        }
        return sendJson(o)
    }

    fun authWithToken(username: String, token: String): Boolean {
        val o = JsonObject().apply {
            addProperty("type", "AUTH_TOKEN")
            addProperty("username", normUsername(username))
            addProperty("authToken", token)
        }
        return sendJson(o)
    }

    fun authLogout() {
        val o = JsonObject().apply {
            addProperty("type", "AUTH_LOGOUT")
            addProperty("username", normUsername(selfUsername))
            addProperty("authToken", authToken)
        }
        sendJson(o)
        authToken = ""
        authorized = false
    }

    /** Legacy `register` packet, used to refresh the profile after editing. */
    fun register() {
        if (!authorized && authToken.isBlank()) return
        val o = JsonObject().apply {
            addProperty("type", "register")
            addProperty("id", selfId)
            addProperty("username", normUsername(selfUsername))
            addProperty("name", selfName.ifBlank { selfUsername })
            addProperty("first", selfFirst)
            addProperty("last", selfLast)
            addProperty("desc", selfDesc)
        }
        sendJson(o)
    }

    // ------------------------------------------------------------------
    //  presence
    // ------------------------------------------------------------------

    fun watchUsers(usernames: Collection<String>) {
        watchList.clear()
        for (raw in usernames) {
            val u = normUsername(raw)
            if (u.isBlank() || u == selfUsername) continue
            if (u == "saved" || u == "bot" || u.startsWith("group:")) continue
            watchList.add(u)
            if (watchList.size >= 500) break
        }
        sendWatch()
    }

    fun addWatch(username: String) {
        val u = normUsername(username)
        if (u.isBlank() || u == selfUsername) return
        if (u == "saved" || u == "bot" || u.startsWith("group:")) return
        if (watchList.add(u)) sendWatch()
    }

    private fun sendWatch() {
        if (!authorized) return
        val arr = JsonArray()
        for (u in watchList) arr.add(u)
        val o = JsonObject().apply {
            addProperty("type", "watch")
            add("usernames", arr)
        }
        sendJson(o)
    }

    fun checkUser(username: String) {
        val u = normUsername(username)
        if (u.isBlank()) return
        val o = JsonObject().apply {
            addProperty("type", "check_user")
            addProperty("username", u)
        }
        sendJson(o)
    }

    // ------------------------------------------------------------------
    //  outgoing messages
    // ------------------------------------------------------------------

    fun sendMessage(
        to: String,
        text: String,
        meta: MessageMeta? = null,
        messageId: String? = null,
        linkPreview: LinkPreviewData? = null
    ): Boolean {
        if (to.isBlank()) return false
        val o = plane("message", to, meta, messageId)
        o.addProperty("text", text)
        val preview = linkPreview ?: meta?.linkPreview
        if (preview != null && preview.hasContent) o.add("linkPreview", gson.toJsonTree(preview))
        return sendJson(o)
    }

    fun sendFile(
        to: String,
        file: File,
        meta: MessageMeta? = null,
        messageId: String? = null,
        mimeOverride: String? = null
    ): Boolean {
        return try {
            val bytes = file.readBytes()
            val realMime = mimeOverride?.takeIf { it.isNotBlank() } ?: guessMime(file.name)
            val o = plane("file", to, meta, messageId)
            o.addProperty("filename", file.name)
            o.addProperty("mime", realMime)
            o.addProperty("size", bytes.size.toLong())
            o.addProperty("mediaType", if (realMime.startsWith("image/", true)) "image" else "file")
            if (!meta?.caption.isNullOrBlank()) {
                o.addProperty("text", meta!!.caption)
                o.addProperty("caption", meta.caption)
            }
            o.addProperty("data", Base64.encodeToString(bytes, Base64.NO_WRAP))
            sendJson(o)
        } catch (e: Exception) {
            onLog?.invoke("Не удалось отправить файл: ${e.message}")
            false
        }
    }

    fun sendVoice(
        to: String,
        file: File,
        seconds: Double,
        waveform: List<Float>? = null,
        meta: MessageMeta? = null,
        messageId: String? = null
    ): Boolean {
        return try {
            val bytes = file.readBytes()
            val o = plane("voice", to, meta, messageId)
            o.addProperty("filename", file.name)
            o.addProperty("mime", "audio/mp4")
            o.addProperty("size", bytes.size.toLong())
            o.addProperty("seconds", seconds)
            if (waveform != null && waveform.isNotEmpty()) {
                val arr = JsonArray()
                for (v in waveform) arr.add(v)
                o.add("waveform", arr)
            }
            if (!meta?.caption.isNullOrBlank()) o.addProperty("text", meta!!.caption)
            o.addProperty("data", Base64.encodeToString(bytes, Base64.NO_WRAP))
            sendJson(o)
        } catch (e: Exception) {
            onLog?.invoke("Не удалось отправить голосовое: ${e.message}")
            false
        }
    }

    fun sendDelete(to: String, messageId: String): Boolean {
        if (to.isBlank() || messageId.isBlank()) return false
        val o = JsonObject().apply {
            addProperty("type", "delete")
            addProperty("to", to)
            addProperty("messageId", messageId)
        }
        return sendJson(o)
    }

    /** Group creation control packet for ONE member (call per member). */
    fun sendGroupCreate(
        to: String,
        groupId: String,
        groupName: String,
        groupOwner: String,
        groupMembersCsv: String,
        messageId: String? = null
    ): Boolean {
        if (to.isBlank() || groupId.isBlank()) return false
        val meta = MessageMeta(
            groupId = groupId,
            groupName = groupName,
            groupOwner = groupOwner,
            groupMembersCsv = groupMembersCsv
        )
        val o = plane("group_create", to, meta, messageId)
        o.addProperty("text", groupName)
        return sendJson(o)
    }

    /** MESSAGE_REACTION { messageId, emoji, username, action, to / groupId }. */
    fun sendReaction(
        messageId: String,
        emoji: String,
        username: String,
        action: String,
        to: String? = null,
        groupId: String? = null
    ): Boolean {
        if (messageId.isBlank() || emoji.isBlank()) return false
        val o = JsonObject().apply {
            addProperty("type", "MESSAGE_REACTION")
            addProperty("messageId", messageId)
            addProperty("emoji", emoji)
            addProperty("username", normUsername(username.ifBlank { selfUsername }))
            addProperty("action", if (action == "remove") "remove" else "add")
            if (!to.isNullOrBlank()) addProperty("to", normUsername(to))
            if (!groupId.isNullOrBlank()) addProperty("groupId", groupId)
        }
        return sendJson(o)
    }

    private fun plane(
        type: String,
        to: String,
        meta: MessageMeta?,
        messageId: String? = null
    ): JsonObject {
        val id = messageId?.takeIf { it.isNotBlank() }
            ?: UUID.randomUUID().toString().replace("-", "")
        val o = JsonObject().apply {
            addProperty("type", type)
            addProperty("to", normUsername(to))
            addProperty("id", id)
        }
        if (meta != null) {
            if (!meta.replyToId.isNullOrBlank()) o.addProperty("replyToId", meta.replyToId)
            if (!meta.replyToSender.isNullOrBlank()) o.addProperty("replyToSender", meta.replyToSender)
            if (!meta.replyToText.isNullOrBlank()) o.addProperty("replyToText", meta.replyToText)
            if (!meta.forwardedFrom.isNullOrBlank()) o.addProperty("forwardedFrom", meta.forwardedFrom)
            if (!meta.forwardedFromChat.isNullOrBlank()) o.addProperty("forwardedFromChat", meta.forwardedFromChat)
            if (!meta.groupId.isNullOrBlank()) {
                o.addProperty("groupId", meta.groupId)
                o.addProperty("groupName", meta.groupName ?: "")
                o.addProperty("groupOwner", meta.groupOwner ?: "")
                o.addProperty("groupMembers", meta.groupMembersCsv ?: "")
            }
        }
        return o
    }

    private fun sendJson(o: JsonObject): Boolean {
        val socket = ws
        if (socket == null) {
            onLog?.invoke("Нет соединения с сервером")
            return false
        }
        return try {
            socket.send(o.toString())
        } catch (e: Exception) {
            onLog?.invoke("Ошибка отправки: ${e.message}")
            false
        }
    }

    // ------------------------------------------------------------------
    //  incoming
    // ------------------------------------------------------------------

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (closing) {
                try {
                    webSocket.close(1000, "bye")
                } catch (_: Exception) {
                }
                return
            }
            ws = webSocket
            onLog?.invoke("Подключено: $serverUrl")
            startHeartbeat()
            if (authToken.isNotBlank() && selfUsername.isNotBlank()) {
                authWithToken(selfUsername, authToken)
            }
            onConnected?.invoke()
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (ws !== webSocket) return
            try {
                dispatch(text)
            } catch (e: Exception) {
                onLog?.invoke("Ошибка разбора сообщения: ${e.message}")
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            try {
                webSocket.close(1000, "bye")
            } catch (_: Exception) {
            }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (ws !== webSocket) return
            stopHeartbeat()
            authorized = false
            ws = null
            if (!closing) onLog?.invoke("Соединение закрыто ($code)")
            if (!closing) onDisconnected?.invoke()
            if (!closing) scheduleReconnect()
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (ws !== webSocket) return
            stopHeartbeat()
            authorized = false
            ws = null
            if (!closing) onLog?.invoke("Ошибка соединения: ${t.message ?: t.javaClass.simpleName}")
            if (!closing) onDisconnected?.invoke()
            if (!closing) scheduleReconnect()
        }
    }

    private fun dispatch(text: String) {
        val root = JsonParser.parseString(text)
        if (!root.isJsonObject) return
        val o = root.asJsonObject
        when (o.str("type")) {
            "AUTH_SUCCESS" -> {
                authorized = true
                authToken = o.str("authToken")
                val userEl = o.get("user")
                val user = if (userEl != null && userEl.isJsonObject) userEl.asJsonObject else null
                val result = AuthResult(
                    username = normUsername(user?.str("username") ?: selfUsername),
                    firstName = user?.str("firstName") ?: selfFirst,
                    lastName = user?.str("lastName") ?: selfLast,
                    bio = user?.str("bio") ?: selfDesc,
                    authToken = authToken
                )
                if (result.username.isNotBlank()) selfUsername = result.username
                selfFirst = result.firstName
                selfLast = result.lastName
                selfDesc = result.bio
                selfName = listOf(selfFirst, selfLast).filter { it.isNotBlank() }.joinToString(" ")
                    .ifBlank { result.username }
                sendWatch()
                onAuthSuccess?.invoke(result)
            }
            "AUTH_ERROR" -> {
                val code = o.str("code").ifBlank { "AUTH_ERROR" }
                val message = o.str("message")
                authorized = false
                if (code == "INVALID_TOKEN") authToken = ""   // stop auto-reconnect until re-login
                onAuthError?.invoke(code, message)
            }
            "AUTH_LOGGED_OUT" -> {
                authorized = false
                authToken = ""
                onLoggedOut?.invoke()
            }
            "registered" -> {
                authorized = true
                sendWatch()
                onRegistered?.invoke()
            }
            "error" -> {
                val code = o.str("error").ifBlank { o.str("message") }
                onError?.invoke(code)
                onLog?.invoke("Сервер: " + code.ifBlank { o.toString() })
            }
            "queued" -> {
                onQueued?.invoke(normUsername(o.str("to")))
                onLog?.invoke("Получатель не в сети — файл будет доставлен позже")
            }
            "heartbeat_ack" -> Unit
            "user_status" -> {
                val p = parsePresence(o)
                if (p.username.isBlank()) return
                onUserStatus?.invoke(p)
                val request = o.str("request")
                if (request == "check_user") {
                    onUserChecked?.invoke(p.username, p.exists, p.isOnline, p.lastSeenUtc)
                }
            }
            "peers", "peer_list" -> {
                val list = ArrayList<UserPresence>()
                val profiles = o.get("profiles")
                if (profiles != null && profiles.isJsonArray) {
                    for (el in profiles.asJsonArray) {
                        if (!el.isJsonObject) continue
                        val p = parsePresence(el.asJsonObject, defaultOnline = true)
                        if (p.username.isNotBlank()) list.add(p)
                    }
                } else {
                    val users = o.get("users") ?: o.get("peers")
                    if (users != null && users.isJsonArray) {
                        for (el in users.asJsonArray) {
                            val u = normUsername(el.asString)
                            if (u.isNotBlank()) {
                                list.add(UserPresence(u, exists = true, isOnline = true, lastSeenUtc = null))
                            }
                        }
                    }
                }
                onPeers?.invoke(list)
            }
            "message", "MESSAGE" -> onMessage?.invoke(parseMessage(o, "text"))
            "file", "FILE_MESSAGE", "file_message", "image" -> onMessage?.invoke(parseMessage(o, "file"))
            "voice" -> onMessage?.invoke(parseMessage(o, "voice"))
            "group_create", "GROUP_CREATE" -> onMessage?.invoke(parseMessage(o, "group_create"))
            "delete" -> {
                val id = o.str("messageId").ifBlank { o.str("id") }
                if (id.isNotBlank()) onDeleted?.invoke(id)
            }
            "MESSAGE_REACTION", "message_reaction" -> {
                val reactions = LinkedHashMap<String, List<String>>()
                val r = o.get("reactions")
                if (r != null && r.isJsonObject) {
                    for ((emoji, usersEl) in r.asJsonObject.entrySet()) {
                        val users = ArrayList<String>()
                        if (usersEl.isJsonArray) {
                            for (u in usersEl.asJsonArray) users.add(normUsername(u.asString))
                        }
                        reactions[emoji] = users
                    }
                }
                onReaction?.invoke(
                    ReactionUpdate(
                        messageId = o.str("messageId"),
                        emoji = o.str("emoji"),
                        username = normUsername(
                            o.str("username").ifBlank { o.str("from") }
                        ),
                        action = o.str("action").ifBlank { "add" },
                        to = o.str("to"),
                        groupId = o.str("groupId"),
                        reactions = reactions
                    )
                )
            }
        }
    }

    private fun parsePresence(o: JsonObject, defaultOnline: Boolean = false): UserPresence {
        val username = normUsername(
            o.str("username").ifBlank { o.str("from") }
        )
        val online = if (o.has("isOnline")) o.bool("isOnline")
        else if (o.has("online")) o.bool("online")
        else defaultOnline
        val lastSeen = parseLastSeen(o.get("lastSeenUtc"))
        return UserPresence(
            username = username,
            exists = if (o.has("exists")) o.bool("exists") else true,
            isOnline = online,
            lastSeenUtc = lastSeen
        )
    }

    private fun parseMessage(o: JsonObject, kind: String): Message {
        val fromUser = normUsername(
            o.str("fromUsername").ifBlank { o.str("from") }.ifBlank { o.str("username") }
        )
        val composed = listOf(o.str("first"), o.str("last"))
            .filter { it.isNotBlank() }
            .joinToString(" ")
        val display = o.str("fromName").ifBlank { composed }.ifBlank { fromUser }
        val groupId = o.str("groupId")
        // Multi-device echo: the server copies my own outgoing packet to my OTHER
        // sessions (phone <-> PC). It carries `toUser`, so the echo is routed to the
        // recipient's chat and rendered as an outgoing bubble.
        val toUser = normUsername(o.str("toUser"))
        val selfU = normUsername(selfUsername)
        val selfEcho = selfU.isNotBlank() && fromUser == selfU &&
            (o.has("selfEcho") || toUser.isNotBlank())
        val chatId = when {
            groupId.isNotBlank() -> "group:$groupId"
            selfEcho && toUser.isNotBlank() -> toUser
            else -> fromUser
        }

        val linkPreview = try {
            val el = o.get("linkPreview")
            if (el != null && el.isJsonObject) gson.fromJson(el, LinkPreviewData::class.java) else null
        } catch (_: Exception) {
            null
        }

        val waveform = ArrayList<Float>()
        val wf = o.get("waveform")
        if (wf != null && wf.isJsonArray) {
            for (el in wf.asJsonArray) {
                try {
                    waveform.add(el.asFloat.coerceIn(0f, 1f))
                } catch (_: Exception) {
                }
            }
        }

        val reactions = linkedMapOf<String, MutableList<String>>()
        val r = o.get("reactions")
        if (r != null && r.isJsonObject) {
            for ((emoji, usersEl) in r.asJsonObject.entrySet()) {
                val users = mutableListOf<String>()
                if (usersEl.isJsonArray) {
                    for (u in usersEl.asJsonArray) users.add(normUsername(u.asString))
                }
                reactions[emoji] = users
            }
        }

        return Message(
            id = o.str("id").ifBlank { UUID.randomUUID().toString().replace("-", "") },
            chatId = chatId,
            sender = display,
            senderId = fromUser,
            senderUsername = fromUser,
            senderDescription = o.str("desc").ifBlank { null },
            text = o.str("text").ifBlank { o.str("caption") },
            time = System.currentTimeMillis(),
            outgoing = selfEcho,
            kind = kind,
            fileName = o.str("filename").ifBlank { null },
            mime = o.str("mime").ifBlank { null },
            mediaType = o.str("mediaType").ifBlank { null },
            fileSize = o.long("size"),
            voiceSeconds = o.dbl("seconds"),
            waveform = waveform,
            pendingDataBase64 = o.str("data").ifBlank { o.str("dataBase64") }.ifBlank { null },
            replyToId = o.str("replyToId").ifBlank { null },
            replyToSender = o.str("replyToSender").ifBlank { null },
            replyToText = o.str("replyToText").ifBlank { null },
            forwardedFrom = o.str("forwardedFrom").ifBlank { null },
            forwardedFromChat = o.str("forwardedFromChat").ifBlank { null },
            linkPreview = linkPreview,
            reactions = reactions,
            groupId = groupId,
            groupName = o.str("groupName"),
            groupOwner = o.str("groupOwner"),
            groupMembersCsv = o.str("groupMembers")
        )
    }

    private fun parseLastSeen(el: JsonElement?): Long? {
        if (el == null || el.isJsonNull) return null
        return try {
            if (el.isJsonPrimitive) {
                val p = el.asJsonPrimitive
                if (p.isNumber) {
                    val ms = p.asLong
                    if (ms > 0L) ms else null
                } else {
                    LastSeen.isoToMillis(p.asString)
                }
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    // ------------------------------------------------------------------
    //  helpers
    // ------------------------------------------------------------------

    private fun sanitize(input: String): String {
        var s = input.trim()
        if (s.isEmpty()) s = DEFAULT_SERVER
        s = s.replace("wss://://", "wss://").replace("ws://://", "ws://")
        if (!s.startsWith("ws://") && !s.startsWith("wss://")) s = "wss://$s"
        return s
    }

    private fun guessMime(name: String): String {
        val ext = if (name.contains('.')) name.substringAfterLast('.').lowercase() else ""
        return when (ext) {
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "bmp" -> "image/bmp"
            "mp3" -> "audio/mpeg"
            "wav" -> "audio/wav"
            "ogg" -> "audio/ogg"
            "m4a", "mp4" -> "audio/mp4"
            "pdf" -> "application/pdf"
            "txt" -> "text/plain"
            "zip" -> "application/zip"
            else -> "application/octet-stream"
        }
    }

    fun normUsername(u: String): String =
        u.trim().removePrefix("@").lowercase()

    /** Human-readable device name stored with this device's auth token. */
    fun deviceLabel(): String {
        val model = (android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL).trim()
        return if (model.isBlank()) "Android" else model
    }
}

// ---------------------------------------------------------------------------
//  Lightweight reachability / ping check for the settings screen.
// ---------------------------------------------------------------------------

object ServerCheck {
    fun check(url: String, callback: (reachable: Boolean, millis: Long, detail: String) -> Unit) {
        Thread {
            val started = System.currentTimeMillis()
            try {
                var http = url.trim()
                http = http.replaceFirst("wss://", "https://").replaceFirst("ws://", "http://")
                if (!http.startsWith("http://") && !http.startsWith("https://")) http = "https://$http"
                val conn = (java.net.URL(http).openConnection() as java.net.HttpURLConnection).apply {
                    connectTimeout = 7000
                    readTimeout = 7000
                    requestMethod = "GET"
                    instanceFollowRedirects = true
                }
                val code = conn.responseCode
                conn.disconnect()
                callback(code in 100..599, System.currentTimeMillis() - started, "HTTP $code")
            } catch (e: Exception) {
                callback(false, System.currentTimeMillis() - started, e.message ?: "нет связи")
            }
        }.start()
    }
}

// ---------------------------------------------------------------------------
//  JsonObject helpers
// ---------------------------------------------------------------------------

private fun JsonObject.str(key: String): String {
    val e = get(key) ?: return ""
    return if (e.isJsonNull) "" else try {
        e.asString
    } catch (_: Exception) {
        e.toString()
    }
}

private fun JsonObject.bool(key: String): Boolean {
    val e = get(key) ?: return false
    return try {
        !e.isJsonNull && e.asBoolean
    } catch (_: Exception) {
        false
    }
}

private fun JsonObject.long(key: String): Long {
    val e = get(key) ?: return 0L
    return try {
        if (e.isJsonNull) 0L else e.asLong
    } catch (_: Exception) {
        0L
    }
}

private fun JsonObject.dbl(key: String): Double {
    val e = get(key) ?: return 0.0
    return try {
        if (e.isJsonNull) 0.0 else e.asDouble
    } catch (_: Exception) {
        0.0
    }
}
