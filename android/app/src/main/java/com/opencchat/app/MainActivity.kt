package com.opencchat.app

import android.Manifest
import android.content.Context
import android.content.SharedPreferences
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * OpenChat Android client (native Kotlin).
 * Same WebSocket JSON protocol as WebSocketNetwork.cs / server.js:
 *   register, message, file, voice, delete, peers (+ registered, from, forwarded*, reply*).
 */
class MainActivity : AppCompatActivity() {

    companion object {
        const val DEFAULT_SERVER = "wss://openchat-server-r369.onrender.com"
        const val PREFS = "opencchat"
    }

    data class Chat(
        val id: String,                 // @username (peer) or "saved"
        var title: String,
        var lastText: String = "",
        var unread: Int = 0,
        var selected: Boolean = false
    )

    data class Msg(
        val id: String,
        val chatId: String,
        val sender: String,
        val text: String,
        val outgoing: Boolean,
        val kind: String,               // text | file | voice
        val fileName: String? = null,
        val fileBytes: ByteArray? = null,
        val forwardedFrom: String? = null
    )

    private val chats = mutableListOf<Chat>()
    private val messages = mutableMapOf<String, MutableList<Msg>>()
    private var selectedChatId: String = "saved"

    private lateinit var prefs: SharedPreferences
    private lateinit var adapter: ChatAdapter

    private lateinit var chatList: RecyclerView
    private lateinit var inputText: EditText
    private lateinit var titleText: TextView

    private var selfUsername: String = ""
    private var serverUrl: String = DEFAULT_SERVER

    private var webSocket: WebSocket? = null
    private val http = OkHttpClient.Builder()
        .connectTimeout(60, TimeUnit.SECONDS)   // wait for free Render server to wake up
        .readTimeout(0, TimeUnit.SECONDS)       // long-lived stream; no read timeout
        .pingInterval(20, TimeUnit.SECONDS)     // keep-alive
        .protocols(listOf(okhttp3.Protocol.HTTP_1_1))  // force HTTP/1.1; Render proxy needs it for WS upgrade
        .build()

    // voice recording
    private var recorder: MediaRecorder? = null
    private var voiceFile: File? = null
    private var recording = false
    private var voiceButton: Button? = null

    // ---------------- lifecycle ----------------
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        selfUsername = prefs.getString("username", "") ?: ""
        serverUrl = sanitizeServer(prefs.getString("server", DEFAULT_SERVER) ?: DEFAULT_SERVER)

        chatList = findViewById(R.id.chatList)
        inputText = findViewById(R.id.inputText)
        titleText = findViewById(R.id.titleText)
        voiceButton = findViewById(R.id.voiceButton)

        adapter = ChatAdapter()
        chatList.layoutManager = LinearLayoutManager(this)
        chatList.adapter = adapter

        chats.add(Chat("saved", "Избранное"))
        messages["saved"] = mutableListOf()

        findViewById<Button>(R.id.sendButton).setOnClickListener { sendText() }
        findViewById<Button>(R.id.attachButton).setOnClickListener { pickFile.launch(arrayOf("*/*")) }
        voiceButton?.setOnClickListener { toggleVoice() }
        findViewById<Button>(R.id.addFriendButton).setOnClickListener { showAddFriend() }
        findViewById<Button>(R.id.settingsButton).setOnClickListener { showSettings() }

        if (selfUsername.isEmpty()) showOnboarding() else connectWs()
        renderChats()
    }

    override fun onDestroy() {
        super.onDestroy()
        try { webSocket?.close(1000, "bye") } catch (_: Exception) {}
        try { recorder?.release() } catch (_: Exception) {}
    }

    // ---------------- onboarding / settings ----------------
    private fun showOnboarding() {
        val input = EditText(this).apply { hint = "@username"; setText("@") }
        AlertDialog.Builder(this)
            .setTitle("Добро пожаловать в OpenChat")
            .setMessage("Выберите свой @username (латиница/цифры/_, с 5 до 32, с буквы).")
            .setView(input)
            .setCancelable(false)
            .setPositiveButton("Продолжить") { _, _ ->
                val u = normUsername(input.text.toString())
                if (isValidUsername(u)) {
                    selfUsername = u
                    prefs.edit().putString("username", u).apply()
                    connectWs()
                    renderChats()
                } else {
                    toast("Некорректный @username")
                    showOnboarding()
                }
            }
            .show()
    }

    private fun showAddFriend() {
        val input = EditText(this).apply { hint = "@username"; setText("@") }
        AlertDialog.Builder(this)
            .setTitle("Добавить по @username")
            .setView(input)
            .setPositiveButton("Добавить") { _, _ ->
                val u = normUsername(input.text.toString())
                if (u.isNotEmpty()) {
                    addFriend(u)
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun showSettings() {
        val container = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.VERTICAL; setPadding(40, 24, 40, 8) }
        val server = EditText(this).apply { hint = "wss://...onrender.com"; setText(serverUrl) }
        val user = EditText(this).apply { hint = "@username"; setText("@" + selfUsername) }
        container.addView(android.widget.TextView(this).apply { text = "WebSocket-сервер" })
        container.addView(server)
        // show current server URL to verify
        container.addView(android.widget.TextView(this).apply {
            text = "Текущий адрес: " + okHttpWsUrl(serverUrl) + "\n(подключение к корню /, без лишних путей)"
            setTextColor(0xFF8E9AA6.toInt()); textSize = 12f; setPadding(0, 12, 0, 4)
        })
        container.addView(android.widget.TextView(this).apply { text = "Ваш @username" })
        container.addView(user)

        AlertDialog.Builder(this)
            .setTitle("Настройки")
            .setView(container)
            .setPositiveButton("Сохранить") { _, _ ->
                serverUrl = sanitizeServer(server.text.toString())
                val u = normUsername(user.text.toString())
                prefs.edit().putString("server", serverUrl).apply()
                if (isValidUsername(u) && u != selfUsername) {
                    selfUsername = u
                    prefs.edit().putString("username", u).apply()
                }
                // reconnect
                try { webSocket?.close(1000, "reconnect") } catch (_: Exception) {}
                connectWs()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    // ---------------- friends / chats ----------------
    /** Verify existence on the server before adding. */
    private fun addFriend(username: String) {
        val u = normUsername(username)
        if (u.isEmpty()) return
        // ask server; don't add until user_status confirms
        sendJson(JSONObject().apply { put("type", "check_user"); put("username", u) })
    }

    private fun addFriendConfirmed(u: String, online: Boolean) {
        if (u.isEmpty() || u == selfUsername) return
        if (chats.none { it.id == u }) { chats.add(Chat(u, "@$u")); messages.getOrPut(u) { mutableListOf() } }
        renderChats()
    }

    /** addFriend without server check (e.g. from server `peers`). */
    private fun addFriendKnown(username: String) {
        val u = normUsername(username); if (u.isEmpty() || u == selfUsername) return
        if (chats.none { it.id == u }) { chats.add(Chat(u, "@$u")); messages.getOrPut(u) { mutableListOf() }; renderChats() }
    }

    private fun selectChat(id: String) {
        selectedChatId = id
        chats.forEach { it.selected = it.id == id }
        val c = chats.firstOrNull { it.id == id }
        c?.unread = 0
        titleText.text = c?.title ?: "OpenChat"
        renderChats()
        renderMessages(id)
    }

    private fun renderMessages(chatId: String) {
        chatList.adapter = MsgAdapter(messages[chatId] ?: emptyList())
        chatList.scrollToPosition((messages[chatId]?.size ?: 1) - 1)
    }

    // ---------------- sending ----------------
    private fun sendText() {
        val text = inputText.text.toString().trim()
        if (text.isEmpty()) return
        val chatId = selectedChatId
        if (chatId == "saved") { addLocal(chatId, text, "text", null, null); inputText.setText(""); return }

        val id = UUID.randomUUID().toString().replace("-", "")
        sendJson(JSONObject().apply {
            put("type", "message"); put("to", chatId); put("id", id); put("text", text)
        })
        addLocal(chatId, text, "text", null, null, outgoing = true, id = id)
        inputText.setText("")
    }

    private val pickFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) sendFile(uri)
    }

    private fun sendFile(uri: Uri) {
        val chatId = selectedChatId
        val name = uri.lastPathSegment ?: "file"
        val bytes = try { contentResolver.openInputStream(uri)?.use { it.readBytes() } } catch (_: Exception) { null } ?: return

        if (chatId == "saved") { addLocal(chatId, name, "file", name, bytes); return }

        val id = UUID.randomUUID().toString().replace("-", "")
        sendJson(JSONObject().apply {
            put("type", "file"); put("to", chatId); put("id", id)
            put("filename", name); put("mime", contentResolver.getType(uri) ?: "application/octet-stream")
            put("size", bytes.size); put("data", Base64.encodeToString(bytes, Base64.NO_WRAP))
        })
        addLocal(chatId, name, "file", name, bytes, outgoing = true, id = id)
    }

    private fun toggleVoice() {
        if (!recording) startVoice() else stopVoiceAndSend()
    }

    private fun startVoice() {
        requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
        try {
            val f = File(cacheDir, "voice_${System.currentTimeMillis()}.wav")
            voiceFile = f
            recorder = MediaRecorder().apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setOutputFile(f.absolutePath)
                prepare(); start()
            }
            recording = true
            voiceButton?.text = "⏹"
        } catch (e: Exception) { toast("Микрофон недоступен: ${e.message}") }
    }

    private fun stopVoiceAndSend() {
        try { recorder?.stop(); recorder?.release() } catch (_: Exception) {}
        recorder = null; recording = false; voiceButton?.text = "🎤"

        val f = voiceFile ?: return
        val bytes = try { f.readBytes() } catch (_: Exception) { null } ?: return
        val chatId = selectedChatId
        if (chatId == "saved") { addLocal(chatId, "voice", "voice", f.name, bytes); return }

        val id = UUID.randomUUID().toString().replace("-", "")
        sendJson(JSONObject().apply {
            put("type", "voice"); put("to", chatId); put("id", id)
            put("filename", f.name); put("mime", "audio/wav"); put("size", bytes.size); put("seconds", 0)
            put("data", Base64.encodeToString(bytes, Base64.NO_WRAP))
        })
        addLocal(chatId, "🎤", "voice", f.name, bytes, outgoing = true, id = id)
    }

    // ---------------- WebSocket ----------------
    private fun connectWs() {
        if (selfUsername.isEmpty()) return
        val req = Request.Builder()
            .url(okHttpWsUrl(serverUrl))
            .header("User-Agent", "OpenChat-Android/1.0")
            .build()
        webSocket = http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                ws.send(JSONObject().apply {
                    put("type", "register"); put("username", selfUsername); put("name", "@" + selfUsername)
                }.toString())
            }
            override fun onMessage(ws: WebSocket, text: String) { onWsMessage(text) }
            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) { runOnUiThread { toast("WS: ${t.message}") } }
        })
    }

    private fun sendJson(obj: JSONObject) { webSocket?.send(obj.toString()) }

    private fun onWsMessage(text: String) {
        val obj = try { JSONObject(text) } catch (_: Exception) { return }
        when (obj.optString("type")) {
            "peers" -> runOnUiThread { onPeers(obj.optJSONArray("users") ?: JSONArray()) }
            "message" -> onIncoming(obj, "text")
            "file" -> onIncoming(obj, "file")
            "voice" -> onIncoming(obj, "voice")
            "delete" -> runOnUiThread { onRemoteDelete(obj.optString("messageId")) }
            "user_status" -> runOnUiThread { onUserStatus(obj) }
            // registered / error ignored
        }
    }

    private fun onPeers(arr: JSONArray) {
        for (i in 0 until arr.length()) {
            val u = normUsername(arr.optString(i))
            if (u.isNotEmpty() && u != selfUsername) addFriendKnown(u)
        }
    }

    private fun onIncoming(obj: JSONObject, kind: String) {
        val from = normUsername(obj.optString("fromUsername", obj.optString("from")))
        val id = obj.optString("id").ifEmpty { UUID.randomUUID().toString().replace("-", "") }
        val bytes = if (kind != "text") {
            try { Base64.decode(obj.optString("data"), Base64.NO_WRAP) } catch (_: Exception) { null }
        } else null

        runOnUiThread {
            if (from.isNotEmpty()) addFriendKnown(from)
            val chatId = from.ifEmpty { "unknown" }
            addLocal(
                chatId,
                if (kind == "text") obj.optString("text") else obj.optString("filename", kind),
                kind,
                obj.optString("filename").ifEmpty { null },
                bytes,
                outgoing = false,
                id = id,
                forwardedFrom = obj.optString("forwardedFrom").ifEmpty { null }
            )
            if (chatId != selectedChatId) {
                chats.firstOrNull { it.id == chatId }?.let { it.unread++; renderChats() }
            }
        }

        // simple voice playback
        if (kind == "voice" && bytes != null) {
            try {
                val tmp = File(cacheDir, "play_${System.currentTimeMillis()}.wav")
                tmp.writeBytes(bytes)
                MediaPlayer().apply { setDataSource(tmp.absolutePath); prepare(); start() }
            } catch (_: Exception) {}
        }
    }

    private fun onUserStatus(obj: JSONObject) {
        val u = normUsername(obj.optString("username"))
        if (u.isEmpty() || u == selfUsername) return
        if (obj.optBoolean("exists")) addFriendConfirmed(u, obj.optBoolean("online"))
        else toast("Пользователь @$u не найден")
    }

    private fun onRemoteDelete(messageId: String) {
        messages.values.forEach { list -> list.removeAll { it.id == messageId } }
        renderChats(); renderMessages(selectedChatId)
    }

    // ---------------- local model ----------------
    private fun addLocal(
        chatId: String, text: String, kind: String, fileName: String?, bytes: ByteArray?,
        outgoing: Boolean = true, id: String = UUID.randomUUID().toString().replace("-", ""), forwardedFrom: String? = null
    ) {
        if (chats.none { it.id == chatId }) { chats.add(Chat(chatId, chatId)); }
        val list = messages.getOrPut(chatId) { mutableListOf() }
        list.add(Msg(id, chatId, if (outgoing) "@" + selfUsername else chatId, text, outgoing, kind, fileName, bytes, forwardedFrom))
        chats.firstOrNull { it.id == chatId }?.lastText = text
        renderChats(); renderMessages(selectedChatId)
    }

    // ---------------- rendering ----------------
    private fun renderChats() { chatList.adapter = adapter; adapter.notifyDataSetChanged() }

    inner class ChatAdapter : RecyclerView.Adapter<ChatAdapter.VH>() {
        inner class VH(v: View) : RecyclerView.ViewHolder(v)
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(android.R.layout.simple_list_item_2, parent, false)
            return VH(v)
        }
        override fun getItemCount() = chats.size
        override fun onBindViewHolder(holder: VH, position: Int) {
            val c = chats[position]
            val t1 = holder.itemView.findViewById<TextView>(android.R.id.text1)
            val t2 = holder.itemView.findViewById<TextView>(android.R.id.text2)
            t1.text = c.title + if (c.unread > 0) "  (${c.unread})" else ""
            t2.text = c.lastText
            t1.setTextColor(if (c.selected) 0xFFFFFFFF.toInt() else 0xFFF5F5F5.toInt())
            holder.itemView.setBackgroundColor(if (c.selected) 0xFF2B5278.toInt() else 0xFF17212B.toInt())
            holder.itemView.setOnClickListener { selectChat(c.id) }
        }
    }

    inner class MsgAdapter(private val list: List<Msg>) : RecyclerView.Adapter<MsgAdapter.VH>() {
        inner class VH(v: View) : RecyclerView.ViewHolder(v)
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
            VH(LayoutInflater.from(parent.context).inflate(android.R.layout.simple_list_item_1, parent, false))
        override fun getItemCount() = list.size
        override fun onBindViewHolder(holder: VH, position: Int) {
            val m = list[position]
            val t = holder.itemView.findViewById<TextView>(android.R.id.text1)
            val prefix = (if (m.outgoing) "➡ " else "") + (m.forwardedFrom?.let { "[переслано от $it] " } ?: "")
            val body = when (m.kind) { "file" -> "📎 ${m.fileName ?: m.text}"; "voice" -> "🎤 Голосовое"; else -> m.text }
            t.text = prefix + body
            t.setTextColor(if (m.outgoing) 0xFFFFFFFF.toInt() else 0xFFF5F5F5.toInt())
        }
    }

    // ---------------- helpers ----------------
    private fun toast(s: String) = runOnUiThread { Toast.makeText(this, s, Toast.LENGTH_SHORT).show() }

    private fun normUsername(u: String?): String {
        var s = (u ?: "").trim()
        if (s.startsWith("@")) s = s.substring(1)
        return s.lowercase()
    }

    private fun isValidUsername(u: String) = Regex("^[a-zA-Z][a-zA-Z0-9_]{4,31}$").matches(u)

    /** Normalize to a clean OkHttp WebSocket base URL: https scheme, host+port, root, no spaces/path. */
    private fun okHttpWsUrl(raw: String?): String {
        var s = (raw ?: DEFAULT_SERVER).trim().replace(" ", "")
        if (s.isEmpty()) s = DEFAULT_SERVER
        // fix accidental invalid `wss://://` / `https://://`
        s = s.replace("wss://://", "wss://").replace("https://://", "https://").replace("ws://://", "ws://").replace("http://://", "http://")
        // OkHttp recommends http/https scheme for newWebSocket
        when {
            s.startsWith("wss://") -> s = "https://" + s.removePrefix("wss://")
            s.startsWith("ws://") -> s = "http://" + s.removePrefix("ws://")
            !s.startsWith("http://") && !s.startsWith("https://") -> s = "https://" + s
        }
        // strip trailing slash + any path/query -> root
        try {
            val u = Uri.parse(s)
            val scheme = if (u.scheme == "http") "http" else "https"
            val host = u.host ?: return s.trimEnd('/')
            val port = if (u.port > 0) ":" + u.port else ""
            return scheme + "://" + host + port
        } catch (_: Exception) {
            return s.trimEnd('/')
        }
    }

    private fun sanitizeServer(url: String?): String {
        var s = (url ?: DEFAULT_SERVER).trim()
        if (s.isEmpty()) s = DEFAULT_SERVER
        if (s.contains("wss://://")) s = s.replace("wss://://", "wss://")   // fix invalid `wss://://`
        if (s.contains("openchat-relay") || s.contains("wss://://") || s.contains("openchat-server-r300")) s = DEFAULT_SERVER
        return s
    }
}
