package com.opencchat.app

import android.util.Base64
import com.google.gson.Gson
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

/** Optional reply/forward metadata, mirrors MessageMeta in the PC build. */
data class MessageMeta(
    val replyToId: String? = null,
    val replyToSender: String? = null,
    val replyToText: String? = null,
    val forwardedFrom: String? = null,
    val forwardedFromChat: String? = null
)

/**
 * WebSocket relay client. Mirrors OpenChat/WebSocketNetwork.cs:
 * register by @username, then send/receive message/file/voice/delete/user_status.
 */
class WebSocketNetwork(url: String) {

    companion object {
        const val DEFAULT_SERVER = "wss://openchat-server-r369.onrender.com"
    }

    var selfId: String = ""
    var selfUsername: String = ""
    var selfName: String = ""
    var selfFirst: String = ""
    var selfLast: String = ""
    var selfDesc: String = ""

    var onLog: ((String) -> Unit)? = null
    var onConnected: (() -> Unit)? = null
    var onDisconnected: (() -> Unit)? = null
    var onMessage: ((Message) -> Unit)? = null
    var onUserChecked: ((String, Boolean, Boolean) -> Unit)? = null
    var onDeleted: ((String) -> Unit)? = null
    var onError: ((String) -> Unit)? = null

    private var serverUrl: String = sanitize(url)
    private var ws: WebSocket? = null
    private var closing = false
    private val gson = Gson()

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .build()

    fun setUrl(newUrl: String) {
        serverUrl = sanitize(newUrl)
    }

    fun currentUrl(): String = serverUrl

    fun connect() {
        disconnect()
        closing = false
        if (selfId.isBlank()) selfId = UUID.randomUUID().toString().replace("-", "")
        if (selfUsername.isBlank()) {
            onLog?.invoke("Сначала задайте @username в настройках")
            return
        }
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
    }

    fun register() {
        if (selfUsername.isBlank()) return
        val o = JsonObject().apply {
            addProperty("type", "register")
            addProperty("id", selfId)
            addProperty("username", selfUsername)
            addProperty("name", selfName.ifBlank { selfUsername })
            addProperty("first", selfFirst)
            addProperty("last", selfLast)
            addProperty("desc", selfDesc)
        }
        sendJson(o)
    }

    // ------------------------------------------------------------------
    //  outgoing
    // ------------------------------------------------------------------

    fun sendMessage(
        to: String,
        text: String,
        meta: MessageMeta? = null,
        messageId: String? = null
    ): Boolean {
        if (to.isBlank()) return false
        val o = plane("message", to, meta, messageId)
        o.addProperty("text", text)
        return sendJson(o)
    }

    fun sendFile(
        to: String,
        file: File,
        meta: MessageMeta? = null,
        messageId: String? = null
    ): Boolean {
        return try {
            val bytes = file.readBytes()
            val o = plane("file", to, meta, messageId)
            o.addProperty("filename", file.name)
            o.addProperty("mime", guessMime(file.name))
            o.addProperty("size", bytes.size.toLong())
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
            addProperty("from", selfUsername)
            addProperty("messageId", messageId)
        }
        return sendJson(o)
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
            addProperty("to", to)
            addProperty("from", selfUsername)
            addProperty("id", id)
        }
        if (meta != null) {
            if (!meta.replyToId.isNullOrBlank()) o.addProperty("replyToId", meta.replyToId)
            if (!meta.replyToSender.isNullOrBlank()) o.addProperty("replyToSender", meta.replyToSender)
            if (!meta.replyToText.isNullOrBlank()) o.addProperty("replyToText", meta.replyToText)
            if (!meta.forwardedFrom.isNullOrBlank()) o.addProperty("forwardedFrom", meta.forwardedFrom)
            if (!meta.forwardedFromChat.isNullOrBlank()) o.addProperty("forwardedFromChat", meta.forwardedFromChat)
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
            ws = webSocket
            onLog?.invoke("Подключено: $serverUrl")
            register()
            onConnected?.invoke()
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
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
            if (!closing) onLog?.invoke("Соединение закрыто ($code)")
            onDisconnected?.invoke()
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (!closing) onLog?.invoke("Ошибка соединения: ${t.message ?: t.javaClass.simpleName}")
            onDisconnected?.invoke()
        }
    }

    private fun dispatch(text: String) {
        val root = JsonParser.parseString(text)
        if (!root.isJsonObject) return
        val o = root.asJsonObject
        when (o.str("type")) {
            "registered" -> onLog?.invoke("Зарегистрирован как @$selfUsername")
            "error" -> {
                val code = o.str("error").ifBlank { o.str("message") }
                onError?.invoke(code)
                onLog?.invoke("Сервер: " + code.ifBlank { o.toString() })
            }
            "user_status" -> onUserChecked?.invoke(
                normUsername(o.str("username")),
                o.bool("exists"),
                o.bool("online")
            )
            "message" -> onMessage?.invoke(parseMessage(o, "text"))
            "file" -> onMessage?.invoke(parseMessage(o, "file"))
            "voice" -> onMessage?.invoke(parseMessage(o, "voice"))
            "delete" -> onDeleted?.invoke(o.str("messageId"))
            "peer_list", "peers" -> {
                val users = o.get("users") ?: o.get("peers")
                if (users != null && users.isJsonArray) {
                    onLog?.invoke("Пользователей онлайн: ${users.asJsonArray.size()}")
                }
            }
        }
    }

    private fun parseMessage(o: JsonObject, kind: String): Message {
        val fromUser = normUsername(
            o.str("fromUsername").ifBlank { o.str("from") }.ifBlank { o.str("username") }
        )
        val composed = listOf(o.str("first"), o.str("last"))
            .filter { it.isNotBlank() }
            .joinToString(" ")
        val display = o.str("fromName").ifBlank { composed }.ifBlank { fromUser }

        return Message(
            id = o.str("id").ifBlank { UUID.randomUUID().toString().replace("-", "") },
            chatId = fromUser,
            sender = display,
            senderId = fromUser,
            senderDescription = o.str("desc").ifBlank { null },
            text = o.str("text"),
            time = System.currentTimeMillis(),
            outgoing = false,
            kind = kind,
            fileName = o.str("filename").ifBlank { null },
            mime = o.str("mime").ifBlank { null },
            fileSize = o.long("size"),
            voiceSeconds = o.dbl("seconds"),
            pendingDataBase64 = o.str("data").ifBlank { null },
            replyToId = o.str("replyToId").ifBlank { null },
            replyToSender = o.str("replyToSender").ifBlank { null },
            replyToText = o.str("replyToText").ifBlank { null },
            forwardedFrom = o.str("forwardedFrom").ifBlank { null },
            forwardedFromChat = o.str("forwardedFromChat").ifBlank { null }
        )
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
