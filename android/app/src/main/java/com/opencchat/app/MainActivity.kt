package com.opencchat.app

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Vibrator
import android.util.Log
import android.view.*;
import android.widget.*
import androidx.appcompat.app.*
import androidx.compose.ui.platform.setContent
import androidx.lifecycle.viewmodel.compose.viewModel
import com.squareup.okhttp3.*
import kotlin.random.Random

// ---------- Data models (mirror OpenChat.Models.cs) ----------
data class Message(
    val id: String = UUID.randomUUID().toString(),
    var chatId: String = "",
    var sender: String = "",
    var senderId: String = "",
    var text: String = "",
    var time: Long = System.currentTimeMillis(),
    var outgoing: Boolean = false,
    var kind: String = "text",
    var fileName: String? = null,
    var filePath: String? = null,
    var fileSize: Long = 0,
    var voiceSeconds: Double = 0.0,
    var downloaded: Boolean = false,
    var pendingDataBase64: String? = null,
    var replyToId: String? = null,
    var replyToSender: String? = null,
    var replyToText: String? = null,
    var forwardedFrom: String? = null,
    var forwardedFromChat: String? = null
)

data class Chat(
    val id: String = "",
    var title: String = "",
    var subtitle: String = "",
    var isPeer: Boolean = false,
    var isBot: Boolean = false,
    var isSaved: Boolean = false,
    var peerId: String? = null,
    var peerIp: String? = null,
    var peerPort: Int = 0,
    var peerUsername: String? = null,
    var peerViaServer: Boolean = false,
    var unread: Int = 0,
    var lastMessageTime: Long = 0,
    var messages: List<Message> = emptyList()
)

data class SaveState(
    var name: String = "",
    var selfId: String = UUID.randomUUID().toString(),
    var theme: String = "dark",
    var sound: String = "default",
    var firstName: String = "",
    var lastName: String = "",
    var description: String = "",
    var username: String = "",
    var profileCompleted: Boolean = false,
    var useServer: Boolean = true,
    var serverHost: String = "openchat-server-r369.onrender.com",
    var serverPort: Int = 45680,
    var wsServerUrl: String = "wss://openchat-server-r369.onrender.com",
    var chats: List<Chat> = emptyList(),
    var deletedChats: List<String> = emptyList()
)

// ---------- Network/WebSocket class (mirrors WebSocketNetwork.cs) ----------
class WebSocketNetwork(
    private var url: String = "wss://openchat-server-r369.onrender.com"
) {
    private var ws: WebSocket? = null
    private var running = false
    private val sendLock = Any()
    private val gson = com.google.gson.Gson()

    // Callbacks (mirroring Network events)
    var onMessage: ((Message) -> Unit)? = null
    var onPeerDiscovered: ((String) -> Unit)? = null
    var onServerLog: ((String) -> Unit)? = null
    var onUserChecked: ((String, Boolean, Boolean) -> Unit)? = null

    fun setUrl(newUrl: String) { url = newUrl }

    fun connect() {
        running = true
        ws = OkHttpClient().newWebSocket(
            Request.Builder().url(url).build(),
            object : WebSocketListener() {
                override fun onOpen(ws: WebSocket, response: okhttp3.Response) {
                    register()
                    WebSocketNetwork.this.ws = ws
                    onServerLog?.invoke("Подключено к серверу")
                }

                override fun onMessage(ws: WebSocket, text: String) {
                    dispatchIncoming(text)
                }

                override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                    ws.close(1000, "bye")
                }

                override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                    running = false
                    onServerLog?.invoke("Соединение закрыто")
                }

                override fun onFailure(ws: WebSocket, t: Throwable) {
                    onServerLog?.invoke("WS ошибка: ${t.message}")
                }
            }
        )
        // Receive loop
        Thread { receiveLoop() }.isDaemon = true.start()
    }

    fun disconnect() {
        running = false
        ws?.cancel()
        ws = null
    }

    private fun receiveLoop() {
        while (running) {
            try { Thread.sleep(100) } catch (_) { break }
        }
    }

    private fun dispatchIncoming(text: String) {
        try {
            val obj: Map<String, Any?> = gson.fromJson(text) ?: return()
            val typ = obj["type"] as? String ?: ""

            when (typ) {
                "message" -> {
                    val m = parseMessage(obj)
                    onMessage?.invoke(m)
                }
                "file" -> {
                    val m = parseMessage(obj)
                    m.kind = "file"
                    onMessage?.invoke(m)
                }
                "voice" -> {
                    val m = parseMessage(obj)
                    m.kind = "voice"
                    onMessage?.invoke(m)
                }
                "delete" -> {
                    val mid = obj["messageId"] as? String ?: ""
                    onServerLog?.invoke("delete:$mid")
                }
                "registered" -> {
                    onServerLog?.invoke("registered @" + (obj["username"] ?? ""))
                }
                "error" -> {
                    onServerLog?.invoke("error:" + (obj["message"]?.toString() ?: ""))
                }
                "user_status" -> {
                    val u = obj["username"] as? String ?: ""
                    val exists = obj["exists"] as? Boolean ?: false
                    val online = obj["online"] as? Boolean ?: false
                    onUserChecked?.invoke(u, exists, online)
                }
            }
        } catch (e: Exception) {
            onServerLog?.invoke("parse error: ${e.message}")
        }
    }

    private fun parseMessage(obj: Map<String, Any?>): Message {
        val id = obj["id"]?.toString() ?: ""
        val chatId = obj["chatId"]?.toString() ?: ""
        val sender = obj["from"]?.toString() ?: obj["fromUsername"]?.toString() ?: ""
        val senderId = obj["fromId"]?.toString() ?: ""
        val text = obj["text"]?.toString() ?: ""
        val time = obj["time"]?.toString()?.toLong() ?: System.currentTimeMillis()
        val kind = obj["kind"]?.toString() ?: "text"
        val fileName = obj["filename"]?.toString()
        val fileSize = obj["size"]?.toLong() ?: 0
        val voiceSeconds = obj["seconds"]?.toDouble() ?: 0.0
        val outgoing = obj["outgoing"] as? Boolean ?: false
        val replyToId = obj["replyToId"]?.toString()
        val replyToSender = obj["replyToSender"]?.toString()
        val replyToText = obj["replyToText"]?.toString()
        val forwardedFrom = obj["forwardedFrom"]?.toString()
        val forwardedFromChat = obj["forwardedFromChat"]?.toString()

        return Message(
            id = id, chatId = chatId, sender = sender, senderId = senderId,
            text = text, time = time, outgoing = outgoing, kind = kind,
            fileName = fileName, filePath = obj["filePath"]?.toString(),
            fileSize = fileSize, voiceSeconds = voiceSeconds,
            downloaded = obj["downloaded"] as? Boolean ?: false,
            pendingDataBase64 = obj["pendingDataBase64"]?.toString(),
            replyToId = replyToId, replyToSender = replyToSender,
            replyToText = replyToText, forwardedFrom = forwardedFrom,
            forwardedFromChat = forwardedFromChat
        )
    }

    // ---------- Outgoing ----------
    fun sendMessage(chatId: String, text: String) {
        val m = mapOf(
            "type" to "message", "chatId" to chatId, "from" to getSelfUsername(),
            "text" to text, "outgoing" to true, "time" to System.currentTimeMillis(),
            "kind" to "text"
        )
        sendJson(m)
    }

    fun sendFile(chatId: String, path: String) {
        val bytes = java.io.File(path).readBytes()
        val b64 = android.util.Base64.encodeToString(bytes, android.util.Base64.DEFAULT)
        val m = mapOf(
            "type" to "file", "from" to getSelfUsername(),
            "filename" to java.io.File(path).name, "mime" to guessMime(path),
            "size" to bytes.size, "data" to b64,
            "outgoing" to true, "time" to System.currentTimeMillis(), "kind" to "file"
        )
        sendJson(m)
    }

    fun sendVoice(chatId: String, wavPath: String, seconds: Double) {
        val bytes = java.io.File(wavPath).readBytes()
        val b64 = android.util.Base64.encodeToString(bytes, android.util.Base64.DEFAULT)
        val m = mapOf(
            "type" to "voice", "from" to getSelfUsername(),
            "filename" to "voice.wav", "mime" to "audio/wav",
            "size" to bytes.size, "data" to b64,
            "seconds" to seconds, "outgoing" to true,
            "time" to System.currentTimeMillis(), "kind" to "voice"
        )
        sendJson(m)
    }

    fun sendDelete(chatId: String, messageId: String) {
        val m = mapOf("type" to "delete", "chatId" to chatId,
            "messageId" to messageId, "from" to getSelfUsername())
        sendJson(m)
    }

    private fun sendJson(obj: Map<String, Any?>) {
        synchronized(sendLock) { ws?.send(gson.toJson(obj)) }
    }

    private fun getSelfUsername(): String = ""

    private fun guessMime(path: String): String {
        val ext = java.io.File(path).name.substring(java.io.File(path).name.lastIndexOf(".") + 1).toLowerCase()
        return when (ext) {
            "png", "jpg", "jpeg", "gif", "webp", "bmp", "ico" -> "image/$ext"
            "mp3", "wav", "ogg", "m4a" -> "audio/$ext"
            "pdf" -> "application/pdf"
            else -> "application/octet-stream"
        }
    }

    fun checkUser(username: String) {
        val m = mapOf("type" to "check_user", "username" to username.toLowerCase())
        sendJson(m)
    }
}

// ---------- Animations helper (mirrors Animations.cs) ----------
object Animations {
    // Button hover/press/press-release
    fun animateButton(btn: Button) {
        btn.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> { v.scaleX = 0.95f; v.scaleY = 0.95f }
                MotionEvent.ACTION_UP -> { v.scaleX = 1f; v.scaleY = 1f }
                MotionEvent.ACTION_CANCEL -> { v.scaleX = 1f; v.scaleY = 1f }
            }
            false
        }
    }

    // Message entrance animation
    fun messageIn(view: View, outgoing: Boolean) {
        val x = if (outgoing) 40f else -40f
        view.translationX = x
        view.alpha = 0f
        view.animate().translationX(0f).alpha(1f).setDuration(250).start()
    }
}

// ---------- Theme management ----------
val ThemePreference = "theme_pref"
val SoundPreference = "sound_pref"

// ---------- MainActivity ----------
class MainActivity : AppCompatActivity() {

    private var network: WebSocketNetwork? = null
    private var sharedPrefs: SharedPreferences? = null
    private var etMessage: EditText? = null
    private var lvChat: ListView? = null
    private var messages: List<Message> = emptyList()
    private var adapter: ArrayAdapter<Message>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Apply saved theme before setContent
        val themeKey = sharedPrefs?.getString(ThemePreference, "dark") ?: "dark"
        setTheme(when (themeKey) {
            "light" -> R.style.Theme_OpenChat_Light
            "midnight" -> R.style.Theme_OpenChat_Midnight
            "graphite" -> R.style.Theme_OpenChat_Graphite
            else -> R.style.Theme_OpenChat_Dark
        })

        setContentView(R.layout.activity_main)

        sharedPrefs = getSharedPreferences("opencchat", Context.MODE_PRIVATE)
        val serverUrl = sharedPrefs.getString("ws_url", "wss://openchat-server-r369.onrender.com")

        // Initialize network
        network = WebSocketNetwork(serverUrl)
        network?.onMessage { msg -> runOnUiThread { handleIncoming(msg) } }
        network?.onServerLog { log -> runOnUiThread { tvServerStatus.text = log } }
        network?.onUserChecked { user, exists, online ->
            runOnUiThread {
                if (exists) Toast.makeText(this, "Пользователь @$user онлайн!", Toast.LENGTH_SHORT).show()
                else Toast.makeText(this, "Пользователь @$user не найден", Toast.LENGTH_SHORT).show()
            }
        }

        network?.connect()

        // UI references
        tvServerStatus = findViewById(R.id.tv_server_status)
        btnCheckServer = findViewById(R.id.btn_check_server)
        btnConnect = findViewById(R.id.btn_connect)
        etMessage = findViewById(R.id.et_message)
        lvChat = findViewById(R.id.chat_list)

        adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, messages)
        lvChat?.adapter = adapter

        // Buttons with animations
        Animations.animateButton(btnConnect)
        Animations.animateButton(findViewById(R.id.btn_send))
        Animations.animateButton(findViewById(R.id.btn_add))

        // Send button click
        findViewById(R.id.btn_send).setOnClickListener {
            sendMessage()
        }

        // Enter key to send
        etMessage?.setOnKeyListener { _, key, event ->
            if (event?.action == KeyEvent.ACTION_DOWN && key == KeyEvent.KEYCODE_ENTER) {
                sendMessage()
                true
            } else false
        }

        // Check server button
        btnCheckServer?.setOnClickListener { checkServer() }

        // Connect button
        btnConnect?.setOnClickListener { connectToServer() }

        // Add friend
        findViewById(R.id.btn_add).setOnClickListener { onAddFriend() }

        // Initial status
        updateServerStatus("Ожидание соединения...")
    }

    // ---------- Message sending ----------
    private fun sendMessage() {
        val text = etMessage?.text?.toString().trim() ?: return
        if (text.isEmpty()) return
        etMessage?.text?.clear()
        network?.sendMessage("main", text)
        val m = Message(outgoing = true, text = text, time = System.currentTimeMillis())
        messages += m
        adapter?.notifyDataSetChanged()
        // Scroll to bottom
        lvChat?.smoothScrollToPosition(lvChat?.countVisible() ?: 0)
        Animations.messageIn(findViewById(android.R.id.content), true)
    }

    private fun checkServer() {
        val url = etMessage?.text?.toString() ?: serverUrl
        network?.setUrl(url)
        network?.checkUser(url) // simplified - just shows connectivity
        Toast.makeText(this, "Проверка сервера: $url", Toast.LENGTH_SHORT).show()
    }

    private fun connectToServer() {
        val url = etMessage?.text?.toString() ?: serverUrl
        network?.setUrl(url)
        network?.connect()
        Toast.makeText(this, "Подключение к $url", Toast.LENGTH_SHORT).show()
        updateServerStatus("Подключение...")
    }

    private fun onAddFriend() {
        val dlg = AlertDialog.Builder(this)
            .setTitle("Добавить по @username")
            .setView(MaterialEditText(this).apply { setHint("username") })
            .setPositiveButton("OK") { _, _ ->
                val u = ((MaterialEditText)(dlg.findViewById(android.R.id.message))?.text?.toString() ?: "").trim()
                if (u.isEmpty()) return
                network?.checkUser(u)
            }
            .setNegativeButton("Отмена", null)
            .create()
        dlg.show()
    }

    private fun handleIncoming(msg: Message) {
        runOnUiThread {
            messages += msg
            adapter?.notifyDataSetChanged()
            // Simple vibration on new message
            vibrateShort()
            Animations.messageIn(lvChat?.getChildAt(lvChat?.countVisible() ?: 0) ?: findViewById(android.R.id.content), msg.outgoing)
            Toast.makeText(this, "${msg.sender}: ${msg.text?.take(30) ?: "файл/голосово\"}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun vibrateShort() {
        val vib = getSystemService(VIBRATOR_SERVICE) as Vibrator?
        vib?.vibrate(200)
    }

    private fun updateServerStatus(msg: String) {
        runOnUiThread { tvServerStatus?.text = msg }
    }

    // ---------- Theme apply ----------
    fun setTheme(name: String) {
        sharedPrefs?.edit()?.putString(ThemePreference, name)?.apply()
        // Recreate with new theme
        val intent = Intent(this, MainActivity::class.java)
        intent.flags = Intent.FLAG_ACTIVITY_NO_ANIMATION
        startActivity(intent)
        finish()
        overridePendingTransition(0, 0)
    }

    // ---------- Sound ----------
    fun setSound(name: String) {
        sharedPrefs?.edit()?.putString(SoundPreference, name)?.apply()
    }

    // Menu: theme chooser
    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.main_menu, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.menu_theme_dark -> { setTheme("dark"); true }
            R.id.menu_theme_light -> { setTheme("light"); true }
            R.id.menu_theme_system -> { setTheme("как в системе"); true }
            R.id.menu_sound_default -> { setSound("default"); true }
            R.id.menu_sound_none -> { setSound("none"); true }
            else -> super.onOptionsItemSelected(item)
        }
    }
}

// Simple MaterialEditText
class MaterialEditText(ctx: Context) : EditText(ctx) {
    constructor(ctx: Context, attrs: AttributeSet?) : super(ctx, attrs)
    constructor(ctx: Context, attrs: AttributeSet?, defStyle: Int) : super(ctx, attrs, defStyle)
}