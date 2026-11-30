package com.opencchat.app

import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import android.os.Vibrator
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import com.google.gson.Gson
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.File
import java.util.UUID

const val ThemePreference = "theme_pref"
const val SoundPreference = "sound_pref"
private const val PREF_USERNAME = "username"
private const val PREF_SELF_ID = "self_id"

// ---------- Data model (mirrors OpenChat.Models.cs Message) ----------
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

// ---------- Animations (mirrors Animations.cs) ----------
object Animations {
    fun animateButton(btn: Button) {
        btn.setOnTouchListener { v: View, event: MotionEvent ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> { v.scaleX = 0.95f; v.scaleY = 0.95f }
                MotionEvent.ACTION_UP -> { v.scaleX = 1f; v.scaleY = 1f }
                MotionEvent.ACTION_CANCEL -> { v.scaleX = 1f; v.scaleY = 1f }
            }
            false
        }
    }

    fun messageIn(view: View, outgoing: Boolean) {
        view.translationX = if (outgoing) 40f else -40f
        view.alpha = 0f
        view.animate().translationX(0f).alpha(1f).setDuration(250).start()
    }
}

// ---------- WebSocket relay client (mirrors WebSocketNetwork.cs) ----------
class WebSocketNetwork(private var url: String = DEFAULT_SERVER) {

    companion object {
        const val DEFAULT_SERVER = "wss://openchat-server-r369.onrender.com"
    }

    private var ws: WebSocket? = null
    private val gson = Gson()
    private val sendLock = Any()

    var selfId: String = ""
    var selfUsername: String = ""
    var selfName: String = ""
    var selfFirst: String = ""
    var selfLast: String = ""
    var selfDesc: String = ""

    var onMessage: ((Message) -> Unit)? = null
    var onServerLog: ((String) -> Unit)? = null
    var onUserChecked: ((String, Boolean, Boolean) -> Unit)? = null

    fun setUrl(newUrl: String) {
        url = sanitize(newUrl)
    }

    private fun sanitize(u: String): String {
        var s = u.trim()
        if (s.isEmpty()) s = DEFAULT_SERVER
        s = s.replace("wss://://", "wss://")
        if (!s.startsWith("ws://") && !s.startsWith("wss://")) s = "wss://$s"
        return s
    }

    fun connect() {
        disconnect()
        val client = OkHttpClient()
        val req = Request.Builder().url(url).build()
        ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                register(webSocket)
                onServerLog?.invoke("Подключено: $url")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                dispatchIncoming(text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, "bye")
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                onServerLog?.invoke("Соединение закрыто ($code)")
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                onServerLog?.invoke("WS ошибка: ${t.message}")
            }
        })
    }

    fun disconnect() {
        try { ws?.close(1000, "bye") } catch (_: Exception) { }
        try { ws?.cancel() } catch (_: Exception) { }
        ws = null
    }

    private fun register(socket: WebSocket) {
        val r = mapOf(
            "type" to "register",
            "id" to selfId,
            "username" to selfUsername,
            "name" to selfName,
            "first" to selfFirst,
            "last" to selfLast,
            "desc" to selfDesc
        )
        socket.send(gson.toJson(r))
        onServerLog?.invoke("Регистрация @$selfUsername")
    }

    private fun dispatchIncoming(text: String) {
        try {
            @Suppress("UNCHECKED_CAST")
            val obj = gson.fromJson(text, Map::class.java) as? Map<String, Any?> ?: return
            when (obj["type"] as? String ?: "") {
                "message" -> onMessage?.invoke(parseMessage(obj, "text"))
                "file" -> onMessage?.invoke(parseMessage(obj, "file"))
                "voice" -> onMessage?.invoke(parseMessage(obj, "voice"))
                "delete" -> onServerLog?.invoke("Удалено: " + (obj["messageId"] ?: ""))
                "registered" -> onServerLog?.invoke("Зарегистрирован")
                "error" -> onServerLog?.invoke("Ошибка сервера: " + (obj["message"] ?: ""))
                "user_status" -> onUserChecked?.invoke(
                    obj["username"]?.toString() ?: "",
                    obj["exists"] as? Boolean ?: false,
                    obj["online"] as? Boolean ?: false
                )
            }
        } catch (e: Exception) {
            onServerLog?.invoke("parse error: ${e.message}")
        }
    }

    private fun parseMessage(obj: Map<String, Any?>, kind: String): Message {
        return Message(
            id = obj["id"]?.toString() ?: UUID.randomUUID().toString(),
            chatId = obj["chatId"]?.toString() ?: "",
            sender = obj["from"]?.toString() ?: obj["fromUsername"]?.toString() ?: "",
            senderId = obj["fromId"]?.toString() ?: obj["fromUsername"]?.toString() ?: "",
            text = obj["text"]?.toString() ?: "",
            time = obj["time"]?.toString()?.toLongOrNull() ?: System.currentTimeMillis(),
            outgoing = false,
            kind = kind,
            fileName = obj["filename"]?.toString(),
            filePath = obj["filePath"]?.toString(),
            fileSize = obj["size"]?.toString()?.toLongOrNull() ?: 0L,
            voiceSeconds = obj["seconds"]?.toString()?.toDoubleOrNull() ?: 0.0,
            downloaded = obj["downloaded"] as? Boolean ?: false,
            pendingDataBase64 = obj["data"]?.toString(),
            replyToId = obj["replyToId"]?.toString(),
            replyToSender = obj["replyToSender"]?.toString(),
            replyToText = obj["replyToText"]?.toString(),
            forwardedFrom = obj["forwardedFrom"]?.toString(),
            forwardedFromChat = obj["forwardedFromChat"]?.toString()
        )
    }

    // ---------- outgoing ----------
    fun sendMessage(to: String, text: String) {
        val m = mapOf(
            "type" to "message",
            "to" to to,
            "from" to selfUsername,
            "text" to text,
            "id" to UUID.randomUUID().toString(),
            "time" to System.currentTimeMillis()
        )
        sendJson(m)
    }

    fun sendFile(to: String, path: String) {
        try {
            val bytes = File(path).readBytes()
            val b64 = android.util.Base64.encodeToString(bytes, android.util.Base64.DEFAULT)
            val m = mapOf(
                "type" to "file",
                "to" to to,
                "from" to selfUsername,
                "filename" to File(path).name,
                "mime" to guessMime(path),
                "size" to bytes.size,
                "data" to b64,
                "id" to UUID.randomUUID().toString(),
                "time" to System.currentTimeMillis()
            )
            sendJson(m)
        } catch (e: Exception) {
            onServerLog?.invoke("Не удалось отправить файл: ${e.message}")
        }
    }

    fun sendDelete(to: String, messageId: String) {
        sendJson(mapOf("type" to "delete", "to" to to, "from" to selfUsername, "messageId" to messageId))
    }

    fun checkUser(username: String) {
        val u = username.trim().removePrefix("@").lowercase()
        if (u.isEmpty()) return
        sendJson(mapOf("type" to "check_user", "username" to u))
    }

    private fun sendJson(obj: Map<String, Any?>) {
        val socket = ws ?: run { onServerLog?.invoke("Нет соединения с сервером"); return }
        synchronized(sendLock) { socket.send(gson.toJson(obj)) }
    }

    private fun guessMime(path: String): String {
        val name = File(path).name
        val ext = if (name.contains('.')) name.substringAfterLast('.').lowercase() else ""
        return when (ext) {
            "png", "jpg", "jpeg", "gif", "webp", "bmp", "ico" -> "image/$ext"
            "mp3", "wav", "ogg", "m4a" -> "audio/$ext"
            "pdf" -> "application/pdf"
            else -> "application/octet-stream"
        }
    }
}

// ---------- MainActivity ----------
class MainActivity : AppCompatActivity() {

    private var prefs: SharedPreferences? = null
    private var network: WebSocketNetwork? = null
    private val messages = mutableListOf<Message>()
    private var adapter: ArrayAdapter<String>? = null
    private var listView: ListView? = null
    private var etMessage: EditText? = null
    private var tvStatus: TextView? = null
    private var currentPeer: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        prefs = getSharedPreferences("opencchat", Context.MODE_PRIVATE)

        val themeKey = prefs?.getString(ThemePreference, "dark") ?: "dark"
        when (themeKey) {
            "light" -> setTheme(R.style.Theme_OpenChat_Light)
            "midnight" -> setTheme(R.style.Theme_OpenChat_Midnight)
            "graphite" -> setTheme(R.style.Theme_OpenChat_Graphite)
            "system" -> { AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM); setTheme(R.style.Theme_OpenChat) }
            else -> setTheme(R.style.Theme_OpenChat_Dark)
        }

        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tv_server_status)
        etMessage = findViewById(R.id.et_message)
        listView = findViewById(R.id.chat_list)

        adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, mutableListOf())
        listView?.adapter = adapter

        val btnSend = findViewById<Button>(R.id.btn_send)
        val btnAdd = findViewById<Button>(R.id.btn_add)
        val btnConnect = findViewById<Button>(R.id.btn_connect)
        val btnCheck = findViewById<Button>(R.id.btn_check_server)
        Animations.animateButton(btnSend)
        Animations.animateButton(btnAdd)
        Animations.animateButton(btnConnect)
        Animations.animateButton(btnCheck)

        btnSend.setOnClickListener { sendText() }
        btnAdd.setOnClickListener { showAddFriend() }
        btnConnect.setOnClickListener { connectServer() }
        btnCheck.setOnClickListener { checkServer() }

        etMessage?.setOnKeyListener { _, keyCode, event ->
            if (event?.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_ENTER) {
                sendText(); true
            } else false
        }

        // Build network
        val url = prefs?.getString("ws_url", WebSocketNetwork.DEFAULT_SERVER) ?: WebSocketNetwork.DEFAULT_SERVER
        network = WebSocketNetwork(url).apply {
            selfId = prefs?.getString(PREF_SELF_ID, "") ?: ""
            if (selfId.isEmpty()) {
                selfId = UUID.randomUUID().toString()
                prefs?.edit()?.putString(PREF_SELF_ID, selfId)?.apply()
            }
            selfUsername = prefs?.getString(PREF_USERNAME, "") ?: ""
            selfName = selfUsername
            onServerLog = { log -> runOnUiThread { tvStatus?.text = log } }
            onMessage = { msg -> runOnUiThread { handleIncoming(msg) } }
            onUserChecked = { user, exists, online -> runOnUiThread { onUserChecked(user, exists, online) } }
        }
        network?.connect()

        if ((prefs?.getString(PREF_USERNAME, "") ?: "").isEmpty()) {
            promptUsername()
        } else {
            tvStatus?.text = "Сервер: $url"
        }
    }

    // ---------- actions ----------
    private fun sendText() {
        val text = etMessage?.text?.toString()?.trim() ?: return
        if (text.isEmpty()) return
        if (currentPeer.isEmpty()) {
            Toast.makeText(this, "Сначала добавьте собеседника по @username", Toast.LENGTH_SHORT).show()
            return
        }
        etMessage?.text?.clear()
        network?.sendMessage(currentPeer, text)
        appendLocal(Message(chatId = currentPeer, sender = "Вы", text = text, outgoing = true))
        vibrateShort()
    }

    private fun appendLocal(m: Message) {
        messages.add(m)
        adapter?.add(format(m))
        adapter?.notifyDataSetChanged()
        listView?.smoothScrollToPosition(maxOf(0, (listView?.adapter?.count ?: 1) - 1))
        Animations.messageIn(listView ?: findViewById<View>(android.R.id.content), m.outgoing)
    }

    private fun handleIncoming(msg: Message) {
        if (currentPeer.isEmpty() && msg.senderId.isNotEmpty()) currentPeer = msg.senderId
        messages.add(msg)
        adapter?.add(format(msg))
        adapter?.notifyDataSetChanged()
        listView?.smoothScrollToPosition(maxOf(0, (listView?.adapter?.count ?: 1) - 1))
        vibrateShort()
        Toast.makeText(this, "${msg.sender}: ${msg.text.take(40)}", Toast.LENGTH_SHORT).show()
    }

    private fun format(m: Message): String {
        val who = if (m.outgoing) "Вы" else (m.sender.ifEmpty { "Собеседник" })
        val body = when (m.kind) {
            "file" -> "📎 ${m.fileName ?: "Файл"}"
            "voice" -> "🎤 Голосовое сообщение"
            else -> m.text
        }
        return "$who: $body"
    }

    private fun showAddFriend() {
        val input = EditText(this).apply { hint = "username" }
        AlertDialog.Builder(this)
            .setTitle("Добавить по @username")
            .setView(input)
            .setPositiveButton("Проверить") { _, _ ->
                val u = input.text.toString().trim().removePrefix("@").lowercase()
                if (u.isEmpty()) return@setPositiveButton
                if (u == network?.selfUsername) {
                    Toast.makeText(this, "Это ваш собственный @username", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                network?.checkUser(u)
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun onUserChecked(user: String, exists: Boolean, online: Boolean) {
        if (!exists) {
            Toast.makeText(this, "Пользователь @$user не найден на сервере", Toast.LENGTH_LONG).show()
            return
        }
        currentPeer = user
        tvStatus?.text = "Чат с @$user (${if (online) "в сети" else "не в сети"})"
        Toast.makeText(this, "Добавлен @$user", Toast.LENGTH_SHORT).show()
    }

    private fun connectServer() {
        val url = etMessage?.text?.toString()?.trim().orEmpty()
        if (url.isNotEmpty()) {
            network?.setUrl(url)
            prefs?.edit()?.putString("ws_url", url)?.apply()
            etMessage?.text?.clear()
        }
        network?.connect()
        tvStatus?.text = "Подключение…"
    }

    private fun checkServer() {
        // lightweight reachability hint via a register round-trip
        network?.connect()
        tvStatus?.text = "Проверка сервера…"
        Toast.makeText(this, "Сервер: $url", Toast.LENGTH_SHORT).show()
    }

    private fun promptUsername() {
        val input = EditText(this).apply { hint = "например, ivan_petrov" }
        AlertDialog.Builder(this)
            .setTitle("Ваш @username")
            .setMessage("5–32 символа: латиница, цифры и _. Начинается с буквы.")
            .setView(input)
            .setCancelable(false)
            .setPositiveButton("Сохранить") { _, _ ->
                val u = input.text.toString().trim().removePrefix("@").lowercase()
                if (!isValidUsername(u)) {
                    Toast.makeText(this, "Некорректный @username", Toast.LENGTH_LONG).show()
                    promptUsername()
                    return@setPositiveButton
                }
                prefs?.edit()?.putString(PREF_USERNAME, u)?.apply()
                network?.let { net ->
                    net.selfUsername = u
                    net.selfName = u
                    net.connect()
                }
            }
            .show()
    }

    private fun isValidUsername(u: String): Boolean {
        if (u.length !in 5..32) return false
        if (!u[0].isLetter()) return false
        return u.all { it.isLetterOrDigit() && it.code < 128 || it == '_' && it.code < 128 }
    }

    @Suppress("DEPRECATION")
    private fun vibrateShort() {
        try {
            val vib = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            vib?.vibrate(80)
        } catch (_: Exception) { }
    }

    private val url: String
        get() = prefs?.getString("ws_url", WebSocketNetwork.DEFAULT_SERVER) ?: WebSocketNetwork.DEFAULT_SERVER

    // ---------- menu: themes + sound ----------
    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.main_menu, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.menu_theme_dark -> applyTheme("dark")
            R.id.menu_theme_light -> applyTheme("light")
            R.id.menu_theme_system -> applyTheme("system")
            R.id.menu_theme_midnight -> applyTheme("midnight")
            R.id.menu_theme_graphite -> applyTheme("graphite")
            R.id.menu_sound_default -> setSound("default")
            R.id.menu_sound_none -> setSound("none")
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    private fun applyTheme(name: String) {
        prefs?.edit()?.putString(ThemePreference, name)?.apply()
        recreate()
    }

    private fun setSound(name: String) {
        prefs?.edit()?.putString(SoundPreference, name)?.apply()
        Toast.makeText(this, "Звук: $name", Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        super.onDestroy()
        network?.disconnect()
    }
}
