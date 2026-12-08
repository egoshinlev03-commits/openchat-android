package com.opencchat.app

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.LayerDrawable
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Vibrator
import android.provider.OpenableColumns
import android.text.InputType
import android.util.Base64
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.tabs.TabLayout
import com.google.android.material.tabs.TabLayoutMediator
import com.google.gson.Gson
import java.io.File
import java.util.UUID

/** Built-in "Saved Messages" chat, same as the PC build's «Избранное». */
private const val SAVED_ID = "saved"

/** Built-in demo bot chat, same as the PC build's «OpenChat Бот». */
private const val BOT_ID = "bot"
private const val BOT_NAME = "OpenChat Бот"

/** One selectable contact for the group-creation sheet. */
private data class GroupContact(val username: String, val displayName: String)

/** Tabs of the chat/group profile sheet. */
private val PROFILE_TITLES = arrayOf("Медиа", "Файлы", "Голос", "Ссылки")

/** View holder for one profile pager page (scroll container + item list). */
private class ProfilePageHolder(
    val scroll: ScrollView,
    val list: LinearLayout
) : RecyclerView.ViewHolder(scroll)

class MainActivity : AppCompatActivity() {

    // ---------------------------------------------------------------------
    //  state
    // ---------------------------------------------------------------------

    private lateinit var prefs: SharedPreferences
    private lateinit var securePrefs: SharedPreferences
    private val gson = Gson()

    private var palette: Palette = Theme.dark
    private var themeKey = "dark"
    private var soundName = Sounds.DEFAULT
    private var mood: Mood = Mood.AVAILABLE

    private var username = ""
    private var firstName = ""
    private var lastName = ""
    private var description = ""
    private var selfId = ""
    private var authToken = ""

    private var wsUrl = WebSocketNetwork.DEFAULT_SERVER

    private val chats = LinkedHashMap<String, ChatData>()
    private val deletedChats = LinkedHashSet<String>()
    private var currentPeer: String? = null
    private var currentSection = "chats"
    private var replyTarget: Message? = null
    private var searchQuery = ""

    private var network: WebSocketNetwork? = null
    private var connected = false
    private var serverStatusText = "Не подключено"
    private var pendingCheckUser: String? = null

    // ---- LAN radar ----
    private var lan: LanNetwork? = null
    private val lanPeers = LinkedHashMap<String, LanPeer>()
    private val serverOnline = HashSet<String>()
    private var lanSignature = ""
    private var radarSheet: BottomSheetDialog? = null
    private var radarContainer: LinearLayout? = null
    private var radarStatus: TextView? = null
    private var groupSheet: BottomSheetDialog? = null

    // ---- auth screen ----
    private var authMode = "register"          // "register" | "login"
    private var authBusy = false
    private var pendingAuth: (() -> Unit)? = null

    private val statusHandler = Handler(Looper.getMainLooper())
    private val statusTicker = object : Runnable {
        override fun run() {
            if (currentSection == "conversation") updateConversationHeader()
            if (currentSection == "chats") chatAdapter?.notifyDataSetChanged()
            statusHandler.postDelayed(this, 30000L)
        }
    }

    private var currentScreen: View? = null
    private var chatAdapter: ChatAdapter? = null
    private var messageAdapter: MessageAdapter? = null
    private var messageList: ListView? = null
    private var inputBox: EditText? = null
    private var convTitle: TextView? = null
    private var convSubtitle: TextView? = null
    private var convAvatar: FrameLayout? = null

    private var recorder: MediaRecorder? = null
    private var recording = false
    private var recordStarted = 0L
    private var recordFile: File? = null
    private var player: MediaPlayer? = null
    private var voiceWave: WaveformView? = null
    private var voiceMessageId: String? = null
    private var voiceTicker: Runnable? = null

    private val pickFileLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
            if (uri != null) sendPickedFile(uri)
        }

    private val audioPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startRecording() else toast("Нет разрешения на микрофон")
        }

    // ---------------------------------------------------------------------
    //  lifecycle
    // ---------------------------------------------------------------------

    override fun onCreate(savedInstanceState: Bundle?) {
        prefs = getSharedPreferences("opencchat", Context.MODE_PRIVATE)
        securePrefs = SecurePrefs.open(this)
        loadSettings()

        palette = Theme.resolve(this, themeKey)
        setTheme(
            when (themeKey) {
                "light" -> R.style.Theme_OpenChat_Light
                "midnight" -> R.style.Theme_OpenChat_Midnight
                "graphite" -> R.style.Theme_OpenChat_Graphite
                "system" -> if (palette.isDark) R.style.Theme_OpenChat_Dark else R.style.Theme_OpenChat_Light
                else -> R.style.Theme_OpenChat_Dark
            }
        )

        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        applyWindowColors()

        findViewById<TextView>(R.id.nav_chats).setOnClickListener {
            showChats()
        }
        findViewById<TextView>(R.id.nav_settings).setOnClickListener {
            showSettings()
        }

        val authed = authToken.isNotBlank() && username.isNotBlank()
        if (!authed) {
            bottomNavVisible(false)
            showAuth(false)
        } else {
            showChats(false)
            val restoredSection = savedInstanceState?.getString("section")
            val restoredPeer = savedInstanceState?.getString("peer")
            if (restoredSection == "settings") {
                showSettings(false)
            } else if (restoredSection == "conversation" && restoredPeer != null && restoredPeer.isNotBlank()) {
                openConversation(restoredPeer)
            }
            initNetwork()
        }
        statusHandler.postDelayed(statusTicker, 30000L)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("section", currentSection)
        outState.putString("peer", currentPeer)
    }

    override fun onDestroy() {
        super.onDestroy()
        statusHandler.removeCallbacks(statusTicker)
        stopVoiceTicker()
        cancelRecording()
        try {
            player?.release()
        } catch (_: Exception) {
        }
        player = null
        voiceWave = null
        voiceMessageId = null
        network?.disconnect()
        stopLan()
    }

    override fun onPause() {
        super.onPause()
        if (recording) cancelRecording()
        stopVoicePlayback()
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        when (currentSection) {
            "conversation" -> showChats()
            "settings" -> showChats()
            "auth" -> super.onBackPressed()
            else -> super.onBackPressed()
        }
    }

    // ---------------------------------------------------------------------
    //  settings / persistence
    // ---------------------------------------------------------------------

    private fun loadSettings() {
        themeKey = prefs.getString("theme", "dark") ?: "dark"
        soundName = prefs.getString("sound", Sounds.DEFAULT) ?: Sounds.DEFAULT
        mood = Mood.fromKey(prefs.getString("mood", Mood.AVAILABLE.key))
        username = prefs.getString("username", "") ?: ""
        firstName = prefs.getString("first", "") ?: ""
        lastName = prefs.getString("last", "") ?: ""
        description = prefs.getString("desc", "") ?: ""
        selfId = prefs.getString("self_id", "") ?: ""
        authToken = securePrefs.getString("auth_token", "") ?: ""
        if (username.isBlank()) {
            username = securePrefs.getString("auth_username", "") ?: ""
        }
        wsUrl = prefs.getString("ws_url", WebSocketNetwork.DEFAULT_SERVER)
            ?: WebSocketNetwork.DEFAULT_SERVER
        if (wsUrl.isBlank() || wsUrl.contains("openchat-server-r369", ignoreCase = true)) {
            wsUrl = WebSocketNetwork.DEFAULT_SERVER
            prefs.edit().putString("ws_url", wsUrl).apply()
        }

        if (selfId.isBlank()) {
            selfId = UUID.randomUUID().toString().replace("-", "")
            prefs.edit().putString("self_id", selfId).apply()
        }
        loadChats()
    }

    @Suppress("SENSELESS_COMPARISON")
    private fun loadChats() {
        chats.clear()
        deletedChats.clear()
        deletedChats.addAll(prefs.getStringSet("deleted_chats", emptySet()) ?: emptySet())
        val json = prefs.getString("chats", "") ?: ""
        if (json.isNotBlank()) {
            try {
                val list = gson.fromJson(json, Array<ChatData>::class.java)
                if (list != null) {
                    for (chat in list) {
                        // Gson bypasses Kotlin constructors: fields added in a newer app
                        // version are null when an older JSON is restored.
                        if (chat.peer == null) chat.peer = ""
                        if (chat.title == null) chat.title = ""
                        if (chat.description == null) chat.description = ""
                        if (chat.groupId == null) chat.groupId = ""
                        if (chat.ownerUsername == null) chat.ownerUsername = ""
                        if (chat.peer.isBlank()) continue
                        if (chat.messages == null) chat.messages = mutableListOf()
                        if (chat.members == null) chat.members = mutableListOf()
                        for (m in chat.messages) {
                            if (m.reactions == null) m.reactions = linkedMapOf()
                            if (m.waveform == null) m.waveform = mutableListOf()
                            if (m.text == null) m.text = ""
                            if (m.sender == null) m.sender = ""
                            if (m.senderId == null) m.senderId = ""
                            if (m.senderUsername == null) m.senderUsername = m.senderId
                            if (m.chatId == null) m.chatId = chat.peer
                            if (m.kind == null) m.kind = "text"
                            if (m.groupId == null) m.groupId = ""
                            if (m.groupName == null) m.groupName = ""
                            if (m.groupOwner == null) m.groupOwner = ""
                            if (m.groupMembersCsv == null) m.groupMembersCsv = ""
                        }
                        chat.online = false
                        chats[chat.peer] = chat
                    }
                }
            } catch (_: Exception) {
            }
        }
        currentPeer = prefs.getString("current_peer", "")?.takeIf { it.isNotBlank() }
        ensureBuiltInChats()
    }

    /** Always keep the built-in chats («Избранное» + demo bot), like the PC version. */
    private fun ensureBuiltInChats() {
        val existing = chats[SAVED_ID]
        if (existing == null) {
            chats[SAVED_ID] = ChatData().apply {
                peer = SAVED_ID
                title = "Избранное"
                description = "Заметки для себя"
            }
        } else {
            existing.peer = SAVED_ID
            if (existing.title.isBlank()) existing.title = "Избранное"
            if (existing.description.isBlank()) existing.description = "Заметки для себя"
        }
        if (chats[BOT_ID] == null && !deletedChats.contains(BOT_ID)) {
            chats[BOT_ID] = ChatData().apply {
                peer = BOT_ID
                title = BOT_NAME
                description = "Демо-бот · отвечает автоматически"
            }
        }
    }

    private fun persistChats() {
        try {
            val plain = chats.values.map { chat ->
                ChatData().also { copy ->
                    copy.peer = chat.peer
                    copy.title = chat.title
                    copy.description = chat.description
                    copy.online = chat.online
                    copy.lastSeenUtc = chat.lastSeenUtc
                    copy.unread = chat.unread
                    copy.isGroup = chat.isGroup
                    copy.groupId = chat.groupId
                    copy.ownerUsername = chat.ownerUsername
                    copy.members = chat.members.toMutableList()
                    copy.messages = chat.messages.map { it.copy(pendingDataBase64 = null) }.toMutableList()
                }
            }
            prefs.edit()
                .putString("chats", gson.toJson(plain))
                .putString("current_peer", currentPeer ?: "")
                .putStringSet("deleted_chats", deletedChats.toSet())
                .apply()
        } catch (_: Exception) {
        }
    }

    private fun selfName(): String {
        val composed = listOf(firstName, lastName).filter { it.isNotBlank() }.joinToString(" ")
        if (composed.isNotBlank()) return composed
        if (username.isNotBlank()) return "@$username"
        return "Пользователь"
    }

    private fun applyProfileTo(net: WebSocketNetwork) {
        net.selfId = selfId
        net.selfUsername = username
        net.selfName = selfName()
        net.selfFirst = firstName
        net.selfLast = lastName
        net.selfDesc = description
        net.authToken = authToken
        lan?.updateProfile(selfName(), firstName, lastName, description, username)
    }

    private fun ensureNetwork(): WebSocketNetwork {
        val existing = network
        if (existing != null) return existing
        val net = WebSocketNetwork(wsUrl)
        net.authToken = authToken
        net.onLog = { log -> runOnUiThread { setServerStatus(log) } }
        net.onConnected = {
            runOnUiThread {
                connected = true
                setServerStatus("Подключено: ${net.currentUrl()}")
                updateConversationHeader()
                pendingAuth?.let { action ->
                    pendingAuth = null
                    action()
                }
                pendingCheckUser?.let { user ->
                    pendingCheckUser = null
                    net.checkUser(user)
                }
            }
        }
        net.onDisconnected = {
            runOnUiThread {
                connected = false
                for (chat in chats.values) {
                    if (!chat.isGroup && !chat.isSaved && !chat.isBot) {
                        chat.online = false
                    }
                }
                setServerStatus("Не подключено")
                updateConversationHeader()
                if (currentSection == "chats") chatAdapter?.notifyDataSetChanged()
                if (currentSection == "auth") {
                    authBusy = false
                    currentScreen?.let { screen ->
                        setAuthStatus(screen, "Нет связи с сервером. Проверьте адрес и Интернет.", true)
                        screen.findViewById<TextView>(R.id.auth_submit)?.text =
                            if (authMode == "register") "Создать аккаунт" else "Войти"
                    }
                }
            }
        }
        net.onAuthSuccess = { result -> runOnUiThread { onAuthSuccess(result) } }
        net.onAuthError = { code, message -> runOnUiThread { onAuthError(code, message) } }
        net.onLoggedOut = { runOnUiThread { clearSession("Вы вышли из аккаунта") } }
        net.onMessage = { message -> runOnUiThread { onIncoming(message) } }
        net.onUserStatus = { presence -> runOnUiThread { applyPresence(presence) } }
        net.onPeers = { list -> runOnUiThread { applyPeers(list) } }
        net.onUserChecked = { user, exists, online, lastSeen ->
            runOnUiThread { onUserChecked(user, exists, online, lastSeen) }
        }
        net.onDeleted = { id -> runOnUiThread { onRemoteDelete(id) } }
        net.onReaction = { update -> runOnUiThread { applyReactionUpdate(update) } }
        net.onQueued = { user ->
            runOnUiThread { toast("Получатель @$user не в сети — файл будет доставлен позже") }
        }
        net.onError = { code ->
            runOnUiThread {
                toast(
                    when (code) {
                        "recipient_offline" -> "Собеседник не в сети — сообщение не доставлено"
                        "invalid_username" -> "Некорректный @username"
                        "INVALID_CREDENTIALS" -> "Неверный логин или пароль"
                        "USERNAME_TAKEN" -> "Этот @username уже занят"
                        "WEAK_PASSWORD" -> "Пароль должен быть не короче 4 символов"
                        "INVALID_TOKEN" -> "Сессия истекла, войдите снова"
                        "" -> "Ошибка сервера"
                        else -> "Сервер: $code"
                    }
                )
            }
        }
        network = net
        return net
    }

    private fun initNetwork() {
        if (username.isBlank() && authToken.isBlank()) return
        val net = ensureNetwork()
        applyProfileTo(net)
        net.setUrl(wsUrl)
        net.watchUsers(watchedUsers())
        net.connect()
        startLan()
    }

    /** Contacts whose presence the relay should push (1:1 chats only). */
    private fun watchedUsers(): List<String> =
        chats.values
            .filter { !it.isGroup && !it.isSaved && !it.isBot }
            .map { it.peer }
            .filter { it.isNotBlank() }
            .distinct()

    // ---------------------------------------------------------------------
    //  LAN radar (UDP presence + direct TCP messaging, desktop-compatible)
    // ---------------------------------------------------------------------

    private fun startLan() {
        val current = lan
        if (current == null) {
            val created = LanNetwork(this, selfId, selfName(), username, firstName, lastName, description)
            created.onPeers = { list -> runOnUiThread { applyLanPeers(list) } }
            created.onMessage = { message -> runOnUiThread { onIncoming(message) } }
            created.onDeleted = { id -> runOnUiThread { onRemoteDelete(id) } }
            created.onLog = { text -> android.util.Log.w("OpenChatLan", text) }
            lan = created
            created.start()
        } else {
            current.updateProfile(selfName(), firstName, lastName, description, username)
            if (!current.isRunning()) current.start()
        }
    }

    private fun stopLan() {
        try {
            lan?.stop()
        } catch (_: Exception) {
        }
        lan = null
        lanPeers.clear()
        lanSignature = ""
    }

    private fun lanPeerFor(peer: String): LanPeer? = lan?.peerByName(peer)

    private fun applyLanPeers(list: List<LanPeer>) {
        lanPeers.clear()
        for (peer in list) {
            val u = peer.username.trim().removePrefix("@").lowercase()
            if (u.isNotBlank()) lanPeers[u] = peer
        }
        val signature = lanPeers.entries
            .sortedBy { it.key }
            .joinToString(",") { "${it.key}:${it.value.port}" }
        if (signature == lanSignature) return
        lanSignature = signature

        val now = System.currentTimeMillis()
        var changed = false
        for (chat in chats.values) {
            if (chat.isGroup || chat.isSaved || chat.isBot) continue
            val key = chat.peer.lowercase()
            val online = serverOnline.contains(key) || lanPeers.containsKey(key)
            if (chat.online != online) {
                chat.online = online
                chat.lastSeenUtc = if (online) null else now
                changed = true
            }
        }
        if (changed) persistChats()
        if (currentSection == "chats") refreshChatList()
        if (currentSection == "conversation") updateConversationHeader()
        updateLanChips()
        rebuildRadarRows()
    }

    /** Keeps the "Рядом" chips in sync while the radar discovers devices. */
    private fun updateLanChips() {
        val count = lanPeers.size
        val radar = currentScreen?.findViewById<TextView>(R.id.btn_lan_radar)
        if (radar != null) {
            radar.text = if (count > 0) "📡 Рядом · $count" else "📡 Рядом"
            radar.setTextColor(if (count > 0) palette.accent else palette.textMain)
        }
        val settingsChip = currentScreen?.findViewById<TextView>(R.id.btn_lan_settings)
        if (settingsChip != null) {
            settingsChip.text = if (count > 0) {
                "📡 Устройства рядом · $count"
            } else {
                "📡 Устройства рядом (LAN)"
            }
        }
    }

    private fun setServerStatus(text: String) {
        serverStatusText = text
        currentScreen?.findViewById<TextView>(R.id.server_status)?.text = text
    }

    // ---------------------------------------------------------------------
    //  screens
    // ---------------------------------------------------------------------

    private fun inflateScreen(layout: Int): View {
        val container = findViewById<FrameLayout>(R.id.screen_container)
        container.removeAllViews()
        val view = layoutInflater.inflate(layout, container, false)
        container.addView(view)
        currentScreen = view
        return view
    }

    private fun bottomNavVisible(visible: Boolean) {
        findViewById<View>(R.id.bottom_nav)?.visibility =
            if (visible) View.VISIBLE else View.GONE
    }

    private fun showChats(animate: Boolean = true) {
        if (recording) cancelRecording()
        stopVoicePlayback()
        currentSection = "chats"
        replyTarget = null
        bottomNavVisible(true)

        val view = inflateScreen(R.layout.screen_chats)
        view.setBackgroundColor(palette.sidebarBg)
        view.findViewById<View>(R.id.chats_header).setBackgroundColor(palette.sidebarBg)

        view.findViewById<FrameLayout>(R.id.self_avatar).bindAvatar(selfName(), 20f, mood.color)
        view.findViewById<FrameLayout>(R.id.self_avatar).setOnClickListener { showMoodPicker() }

        val name = view.findViewById<TextView>(R.id.self_name)
        name.text = selfName()
        name.setTextColor(palette.textMain)
        name.setOnClickListener { showSettings() }

        val handle = view.findViewById<TextView>(R.id.self_handle)
        handle.text = if (username.isNotBlank()) {
            "@$username  ·  ${mood.emoji} ${mood.label}"
        } else {
            "профиль не заполнен"
        }
        handle.setTextColor(palette.accent)
        handle.setOnClickListener { showMoodPicker() }

        val myProfile = view.findViewById<TextView>(R.id.btn_my_profile)
        myProfile.setTextColor(palette.accent)
        Animations.attachPress(myProfile)
        myProfile.setOnClickListener { showSettings() }

        val addPeer = view.findViewById<TextView>(R.id.btn_add_peer)
        addPeer.setTextColor(palette.accent)
        Animations.attachPress(addPeer)
        addPeer.setOnClickListener { showAddPeerDialog() }

        // ---- group creation + LAN radar chips ----
        val createGroup = view.findViewById<TextView>(R.id.btn_create_group)
        createGroup.text = "＋ Группа"
        styleChip(createGroup, palette.accent)

        val radar = view.findViewById<TextView>(R.id.btn_lan_radar)
        radar.text = if (lanPeers.isNotEmpty()) "📡 Рядом · ${lanPeers.size}" else "📡 Рядом"
        styleChip(radar, if (lanPeers.isNotEmpty()) palette.accent else palette.textMain)

        createGroup.setOnClickListener { showCreateGroupSheet() }
        radar.setOnClickListener { showLanRadar() }

        val search = view.findViewById<EditText>(R.id.search_box)
        search.background = rounded(palette.fieldBg, 8f)
        search.setTextColor(palette.textMain)
        search.setHintTextColor(palette.textDim)
        search.hint = "Поиск"
        search.setText(searchQuery)
        search.setSelection(searchQuery.length)
        search.doAfterTextChanged { text ->
            searchQuery = text?.toString() ?: ""
            refreshChatList()
        }

        val empty = view.findViewById<TextView>(R.id.chat_empty)
        empty.setTextColor(palette.textDim)

        val list = view.findViewById<ListView>(R.id.chat_list)
        list.setBackgroundColor(palette.sidebarBg)
        list.emptyView = empty

        chatAdapter = ChatAdapter(this).apply {
            palette = this@MainActivity.palette
            selectedPeer = null
        }
        val chatListAdapter = chatAdapter ?: return
        list.adapter = chatListAdapter
        list.setOnItemClickListener { _, _, position, _ ->
            val chat = chatListAdapter.items.getOrNull(position) ?: return@setOnItemClickListener
            openConversation(chat.peer)
        }

        refreshChatList()
        updateNav()
        if (animate) Animations.screenIn(view, false)
    }

    private fun showSettings(animate: Boolean = true) {
        if (recording) cancelRecording()
        currentSection = "settings"
        replyTarget = null
        bottomNavVisible(true)

        val view = inflateScreen(R.layout.screen_settings)
        bindSettings(view)
        updateNav()
        if (animate) Animations.screenIn(view, true)
    }

    private fun refreshChatList() {
        val query = searchQuery.trim().lowercase()
        val all = chats.values.filter { chat ->
            if (query.isEmpty()) return@filter true
            chat.title.lowercase().contains(query) ||
                chat.peer.contains(query) ||
                chat.messages.any { it.text.lowercase().contains(query) }
        }.sortedWith(
            compareByDescending<ChatData> { it.peer == SAVED_ID }
                .thenByDescending { it.peer == BOT_ID }
                .thenByDescending { it.messages.lastOrNull()?.time ?: 0L }
        )

        chatAdapter?.items = all
        chatAdapter?.selectedPeer = currentPeer
    }

    private fun updateNav() {
        val p = palette
        val chatsSelected = currentSection != "settings"
        val navChats = findViewById<TextView>(R.id.nav_chats)
        val navSettings = findViewById<TextView>(R.id.nav_settings)
        val selectedText = if (p.isDark) Color.WHITE else p.textMain

        navChats.background =
            if (chatsSelected) rounded(p.selectedBg, 8f) else null
        navChats.setTextColor(if (chatsSelected) selectedText else p.textDim)
        navChats.setTypeface(null, if (chatsSelected) Typeface.BOLD else Typeface.NORMAL)

        navSettings.background =
            if (!chatsSelected) rounded(p.selectedBg, 8f) else null
        navSettings.setTextColor(if (!chatsSelected) selectedText else p.textDim)
        navSettings.setTypeface(null, if (!chatsSelected) Typeface.BOLD else Typeface.NORMAL)

        findViewById<View>(R.id.bottom_nav)?.setBackgroundColor(p.sidebarBg)
        findViewById<View>(R.id.nav_divider)?.setBackgroundColor(p.divider)
    }

    // ---------------------------------------------------------------------
    //  settings screen
    // ---------------------------------------------------------------------

    private fun bindSettings(root: View) {
        val p = palette
        root.setBackgroundColor(p.chatBg)
        root.findViewById<ScrollView>(R.id.settings_scroll)?.setBackgroundColor(p.chatBg)
        root.findViewById<View>(R.id.settings_root)?.setBackgroundColor(p.chatBg)

        recolorTextViews(root, p)

        val title = root.findViewById<TextView>(R.id.settings_title)
        title.setTextColor(p.textMain)
        title.textSize = 24f
        title.setTypeface(null, Typeface.BOLD)

        for (id in listOf(
            R.id.lbl_profile, R.id.lbl_theme, R.id.lbl_notif, R.id.lbl_server, R.id.lbl_about
        )) {
            val label = root.findViewById<TextView>(id)
            label.setTextColor(p.textMain)
            label.textSize = 15f
            label.setTypeface(null, Typeface.BOLD)
        }

        for (id in listOf(
            R.id.profile_card, R.id.theme_card, R.id.sound_card, R.id.server_card, R.id.about_card
        )) {
            root.findViewById<View>(id).background = rounded(p.fieldBg, 10f)
        }

        // ---- profile ----
        root.findViewById<FrameLayout>(R.id.profile_avatar).bindAvatar(selfName(), 20f, mood.color)
        root.findViewById<FrameLayout>(R.id.profile_avatar).setOnClickListener { showMoodPicker() }
        val profileName = root.findViewById<TextView>(R.id.profile_name)
        profileName.text = selfName()
        profileName.setTextColor(p.textMain)
        val profileHandle = root.findViewById<TextView>(R.id.profile_handle)
        profileHandle.text = if (username.isNotBlank()) {
            "@$username  ·  ${mood.emoji} ${mood.label}"
        } else {
            "@username"
        }
        profileHandle.setTextColor(p.accent)
        profileHandle.setOnClickListener { showMoodPicker() }

        val first = root.findViewById<EditText>(R.id.field_first)
        val last = root.findViewById<EditText>(R.id.field_last)
        val user = root.findViewById<EditText>(R.id.field_username)
        val desc = root.findViewById<EditText>(R.id.field_desc)
        first.setText(firstName)
        last.setText(lastName)
        user.setText(username)
        user.isEnabled = false
        user.alpha = 0.7f
        desc.setText(description)
        for (field in listOf(first, last, user, desc)) styleField(field)

        // ---- mood picker ----
        val moodRow = root.findViewById<TextView>(R.id.btn_mood)
        if (moodRow != null) {
            styleAction(moodRow, p.fieldBg, p.textMain)
            moodRow.text = "${mood.emoji}  ${mood.label}"
            moodRow.setOnClickListener { showMoodPicker() }
        }

        val save = root.findViewById<TextView>(R.id.btn_save_profile)
        save.text = "Сохранить профиль"
        styleAction(save, p.accent, Color.WHITE)
        save.setTypeface(null, Typeface.BOLD)
        save.setOnClickListener {
            saveProfile(
                first.text.toString(),
                last.text.toString(),
                desc.text.toString(),
                user.text.toString()
            )
        }

        val logout = root.findViewById<TextView>(R.id.btn_logout)
        logout.setTextColor(Theme.DANGER)
        logout.background = rounded(p.fieldBg, 8f)
        logout.gravity = Gravity.CENTER
        logout.setPadding(dp(10f), dp(10f), dp(10f), dp(10f))
        logout.textSize = 13f
        logout.setTypeface(null, Typeface.BOLD)
        Animations.attachPress(logout)
        logout.setOnClickListener { confirmLogout() }

        // ---- theme picker ----
        for (key in Theme.keys) bindThemeRow(root, key)

        // ---- sound ----
        val spinner = root.findViewById<Spinner>(R.id.sound_spinner)
        val soundAdapter = object : ArrayAdapter<String>(
            this,
            android.R.layout.simple_spinner_item,
            Sounds.names
        ) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = super.getView(position, convertView, parent) as TextView
                v.setTextColor(p.textMain)
                v.textSize = 14f
                return v
            }

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = super.getDropDownView(position, convertView, parent) as TextView
                v.setTextColor(p.textMain)
                v.textSize = 14f
                return v
            }
        }
        soundAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spinner.adapter = soundAdapter
        spinner.background = rounded(p.fieldBg, 8f)
        spinner.setPadding(dp(10f), dp(6f), dp(10f), dp(6f))
        spinner.setSelection(Sounds.names.indexOf(soundName).coerceAtLeast(0), false)
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: AdapterView<*>?,
                view: View?,
                position: Int,
                id: Long
            ) {
                soundName = Sounds.names[position]
                prefs.edit().putString("sound", soundName).apply()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {
            }
        }

        val testSound = root.findViewById<TextView>(R.id.btn_test_sound)
        testSound.text = "▶ Прослушать"
        styleAction(testSound, p.fieldBg, p.textMain)
        testSound.setOnClickListener { Sounds.play(this, soundName) }

        // ---- server ----
        val ws = root.findViewById<EditText>(R.id.field_ws_url)
        ws.setText(wsUrl)
        styleField(ws)

        val serverHint = root.findViewById<TextView>(R.id.server_hint)
        serverHint.setTextColor(p.textDim)
        serverHint.textSize = 11f

        val status = root.findViewById<TextView>(R.id.server_status)
        status.setTextColor(p.textDim)
        status.textSize = 11f
        status.text = serverStatusText

        val connect = root.findViewById<TextView>(R.id.btn_connect)
        styleAction(connect, p.accent, Color.WHITE)
        connect.setTypeface(null, Typeface.BOLD)
        connect.setOnClickListener { connectToServer(ws) }

        val disconnect = root.findViewById<TextView>(R.id.btn_disconnect)
        styleAction(disconnect, p.fieldBg, p.textMain)
        disconnect.setOnClickListener {
            network?.disconnect()
            connected = false
            setServerStatus("Отключено")
        }

        val check = root.findViewById<TextView>(R.id.btn_check_server)
        styleAction(check, p.fieldBg, p.textMain)
        check.setOnClickListener { checkServerReachable() }

        val lanButton = root.findViewById<TextView>(R.id.btn_lan_settings)
        styleAction(lanButton, p.fieldBg, p.accent)
        lanButton.text = if (lanPeers.isNotEmpty()) {
            "📡 Устройства рядом · ${lanPeers.size}"
        } else {
            "📡 Устройства рядом (LAN)"
        }
        lanButton.setOnClickListener { showLanRadar() }

        val about = root.findViewById<TextView>(R.id.about_text)
        about.setTextColor(p.textDim)
        about.textSize = 12f
    }

    private fun bindThemeRow(root: View, key: String) {
        val p = palette
        val resolved = Theme.resolve(this, key)
        val (rowId, swatchId, checkId) = when (key) {
            "system" -> Triple(R.id.row_system, R.id.swatch_system, R.id.check_system)
            "light" -> Triple(R.id.row_light, R.id.swatch_light, R.id.check_light)
            "midnight" -> Triple(R.id.row_midnight, R.id.swatch_midnight, R.id.check_midnight)
            "graphite" -> Triple(R.id.row_graphite, R.id.swatch_graphite, R.id.check_graphite)
            else -> Triple(R.id.row_dark, R.id.swatch_dark, R.id.check_dark)
        }

        val row = root.findViewById<LinearLayout>(rowId)
        val selected = themeKey == key
        row.background = if (selected) {
            rounded(p.fieldBg, 8f, p.accent, 2f)
        } else {
            rounded(Color.TRANSPARENT, 8f, p.divider, 1f)
        }

        bindSwatch(root.findViewById<FrameLayout>(swatchId), resolved)

        val check = root.findViewById<TextView>(checkId)
        check.setTextColor(p.accent)
        check.visibility = if (selected) View.VISIBLE else View.GONE

        row.setOnClickListener { applyTheme(key) }
    }

    private fun bindSwatch(frame: FrameLayout, target: Palette) {
        frame.removeAllViews()
        frame.background = rounded(target.chatBg, 6f, target.divider, 1f)

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        frame.addView(
            row,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        val incoming = View(this).apply { background = rounded(target.inBubble, 3f) }
        val outgoing = View(this).apply { background = rounded(target.outBubble, 3f) }
        row.addView(
            incoming,
            LinearLayout.LayoutParams(0, dp(14f), 1f).apply {
                setMargins(dp(6f), 0, dp(3f), 0)
            }
        )
        row.addView(
            outgoing,
            LinearLayout.LayoutParams(0, dp(14f), 1f).apply {
                setMargins(dp(3f), 0, dp(6f), 0)
            }
        )
    }

    private fun recolorTextViews(root: View, p: Palette) {
        val dimThreshold = 12f * resources.displayMetrics.scaledDensity
        walk(root) { view ->
            when (view) {
                is EditText -> {
                    view.setTextColor(p.textMain)
                    view.setHintTextColor(p.textDim)
                }
                is TextView -> {
                    view.setTextColor(if (view.textSize <= dimThreshold) p.textDim else p.textMain)
                }
            }
        }
    }

    private fun walk(view: View, action: (View) -> Unit) {
        action(view)
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) walk(view.getChildAt(i), action)
        }
    }

    private fun styleField(field: EditText) {
        field.background = rounded(palette.inputBg, 8f, palette.divider, 1f)
        field.setTextColor(palette.textMain)
        field.setHintTextColor(palette.textDim)
        field.setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
        field.textSize = 14f
    }

    private fun styleAction(view: TextView, background: Int, foreground: Int) {
        view.setTextColor(foreground)
        view.background = rounded(background, 8f)
        view.gravity = Gravity.CENTER
        view.setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
        view.textSize = 13f
        Animations.attachPress(view)
    }

    /** Compact pill used for the "＋ Группа" / "📡 Рядом" chips on the chat list. */
    private fun styleChip(view: TextView, textColor: Int) {
        view.setTextColor(textColor)
        view.background = rounded(palette.fieldBg, 8f)
        view.setPadding(dp(10f), dp(5f), dp(10f), dp(5f))
        view.textSize = 12f
        view.setTypeface(null, Typeface.BOLD)
        Animations.attachPress(view)
    }

    private fun applyTheme(key: String) {
        themeKey = key
        prefs.edit().putString("theme", key).apply()
        recreate()
    }

    private fun applyWindowColors() {
        window.statusBarColor = palette.headerBg
        window.navigationBarColor = palette.sidebarBg
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.isAppearanceLightStatusBars = !palette.isDark
        controller.isAppearanceLightNavigationBars = !palette.isDark
    }

    // ---------------------------------------------------------------------
    //  conversation screen
    // ---------------------------------------------------------------------

    private fun openConversation(peer: String) {
        val chat = chats.getOrPut(peer) {
            ChatData().also { created ->
                created.peer = peer
                when (peer) {
                    SAVED_ID -> {
                        created.title = "Избранное"
                        created.description = "Заметки для себя"
                    }
                    BOT_ID -> {
                        created.title = BOT_NAME
                        created.description = "Демо-бот · отвечает автоматически"
                    }
                    else -> created.title = "@$peer"
                }
            }
        }
        if (chat.title.isBlank()) {
            chat.title = when (peer) {
                SAVED_ID -> "Избранное"
                BOT_ID -> BOT_NAME
                else -> "@$peer"
            }
        }
        if (peer == SAVED_ID && chat.description.isBlank()) chat.description = "Заметки для себя"
        if (peer == BOT_ID && chat.description.isBlank()) chat.description = "Демо-бот · отвечает автоматически"
        chat.unread = 0
        stopVoicePlayback()
        currentPeer = peer
        currentSection = "conversation"
        replyTarget = null
        if (peer != SAVED_ID && peer != BOT_ID && !chat.isGroup && peer.isNotBlank()) {
            network?.addWatch(peer)
        }
        persistChats()
        bottomNavVisible(false)

        val view = inflateScreen(R.layout.screen_conversation)
        val layer = LayerDrawable(
            arrayOf(rounded(palette.chatBg, 0f), catPattern(palette.accent))
        )
        view.background = layer
        view.findViewById<View>(R.id.conv_header).setBackgroundColor(palette.headerBg)

        val back = view.findViewById<TextView>(R.id.btn_back)
        back.setTextColor(palette.textMain)
        back.textSize = 30f
        Animations.attachPress(back)
        back.setOnClickListener { showChats() }

        convAvatar = view.findViewById<FrameLayout>(R.id.conv_avatar)
        convTitle = view.findViewById<TextView>(R.id.conv_title)
        convSubtitle = view.findViewById<TextView>(R.id.conv_subtitle)
        convTitle?.setTextColor(palette.textMain)
        convSubtitle?.setTextColor(palette.textDim)
        val profileTap = View.OnClickListener { showPeerProfile() }
        convAvatar?.setOnClickListener(profileTap)
        convTitle?.setOnClickListener(profileTap)
        convSubtitle?.setOnClickListener(profileTap)

        val more = view.findViewById<TextView>(R.id.btn_more)
        more.setTextColor(palette.textMain)
        Animations.attachPress(more)
        more.setOnClickListener { showConversationMenu(more) }

        val empty = view.findViewById<TextView>(R.id.conv_empty)
        empty.setTextColor(palette.textDim)
        empty.text = when (peer) {
            SAVED_ID -> "Заметки для себя.\n\nСообщения здесь видны только вам."
            BOT_ID -> "Демо-бот OpenChat.\n\nНапишите сообщение — бот ответит автоматически."
            else -> "Сообщений пока нет.\nНапишите первым."
        }

        messageList = view.findViewById<ListView>(R.id.message_list).apply {
            setBackgroundColor(Color.TRANSPARENT)
            divider = null
            emptyView = empty
        }

        val messageListAdapter = MessageAdapter(this).apply {
            palette = this@MainActivity.palette
            selfUsername = username
            onAction = { m -> showMessageMenu(m) }
            onOpenAttachment = { m -> openAttachment(m) }
            onReaction = { m, emoji -> toggleReaction(m, emoji) }
            onPlayVoice = { m, wave -> playVoice(m, wave) }
            onOpenLink = { url -> openUrl(url) }
        }
        messageAdapter = messageListAdapter
        messageList?.adapter = messageListAdapter
        val replyBar = view.findViewById<View>(R.id.reply_bar)
        replyBar.background = rounded(palette.fieldBg, 8f)
        replyBar.visibility = View.GONE
        val replyLabel = view.findViewById<TextView>(R.id.reply_label)
        replyLabel.setTextColor(palette.textDim)
        replyLabel.textSize = 12f
        val replyCancel = view.findViewById<TextView>(R.id.reply_cancel)
        replyCancel.setTextColor(palette.textDim)
        Animations.attachPress(replyCancel)
        replyCancel.setOnClickListener { clearReply() }

        val inputBar = view.findViewById<View>(R.id.input_bar)
        inputBar.setBackgroundColor(palette.inputBg)

        val attach = view.findViewById<TextView>(R.id.btn_attach)
        attach.setTextColor(palette.textMain)
        attach.text = "📎"
        attach.textSize = 20f
        Animations.attachPress(attach)
        attach.setOnClickListener { pickFileLauncher.launch("*/*") }

        val voice = view.findViewById<TextView>(R.id.btn_voice)
        voice.setTextColor(palette.textMain)
        voice.text = "🎤"
        voice.textSize = 20f
        Animations.attachPress(voice)
        voice.setOnClickListener { toggleVoice() }

        inputBox = view.findViewById<EditText>(R.id.input_box).apply {
            styleField(this)
            hint = "Сообщение…"
            setOnKeyListener { _, keyCode, event ->
                if (event != null && event.action == KeyEvent.ACTION_DOWN &&
                    keyCode == KeyEvent.KEYCODE_ENTER
                ) {
                    sendText()
                    true
                } else {
                    false
                }
            }
        }

        val send = view.findViewById<TextView>(R.id.btn_send)
        send.text = "➤"
        send.textSize = 20f
        send.setTextColor(Color.WHITE)
        send.background = oval(palette.accent)
        send.gravity = Gravity.CENTER
        Animations.attachPress(send)
        send.setOnClickListener { sendText() }

        refreshMessages(false)
        messageList?.post {
            val count = messageList?.adapter?.count ?: 0
            if (count > 0) messageList?.setSelection(count - 1)
        }
        updateConversationHeader()
        Animations.screenIn(view, true)
    }

    private fun updateConversationHeader() {
        val peer = currentPeer ?: return
        val chat = chats[peer] ?: return
        convTitle?.text = chat.title.ifBlank {
            when (peer) {
                SAVED_ID -> "Избранное"
                BOT_ID -> BOT_NAME
                else -> "@$peer"
            }
        }
        if (peer == SAVED_ID) {
            convSubtitle?.text = "Заметки для себя"
            convAvatar?.bindAvatar("Избранное", 16f)
            return
        }
        if (peer == BOT_ID) {
            convSubtitle?.text = "Демо-бот · отвечает автоматически"
            convAvatar?.bindAvatar(BOT_NAME, 16f)
            return
        }
        if (chat.isGroup) {
            val count = chat.members.size
            val owner = if (chat.ownerUsername.equals(username, ignoreCase = true)) " · вы владелец" else ""
            convSubtitle?.text = if (count > 0) "$count участник(ов)$owner" else "Группа$owner"
            convAvatar?.bindAvatar(chat.title.ifBlank { "Группа" }, 16f, palette.accent)
            return
        }

        val presence = LastSeen.format(chat.online, chat.lastSeenUtc)
        convSubtitle?.text = if (chat.description.isNotBlank()) {
            chat.description + " · " + presence
        } else {
            presence
        }
        convAvatar?.bindAvatar(
            chat.title.ifBlank { peer },
            16f,
            if (chat.online) Theme.ONLINE else null
        )
    }

    private fun refreshMessages(animateLast: Boolean) {
        val peer = currentPeer ?: return
        val chat = chats[peer] ?: return
        val lastVisible = messageList?.lastVisiblePosition ?: -1
        val nearBottom = lastVisible >= 0 && lastVisible >= ((messageAdapter?.count ?: 0) - 2)
        if (animateLast) messageAdapter?.animateId = chat.messages.lastOrNull()?.id
        messageAdapter?.items = chat.messages.toList()
        if (animateLast || nearBottom) {
            messageList?.post {
                val count = messageList?.adapter?.count ?: 0
                if (count > 0) messageList?.setSelection(count - 1)
            }
        }
    }

    private fun addOutgoing(message: Message) {
        val chat = chats.getOrPut(message.chatId) {
            ChatData().apply {
                peer = message.chatId
                title = "@${message.chatId}"
            }
        }
        if (chat.title.isBlank()) chat.title = "@${message.chatId}"
        chat.messages.add(message)
        chat.online = true
        chat.unread = 0
        persistChats()
        if (currentSection == "conversation" && currentPeer == message.chatId) {
            refreshMessages(true)
        }
        if (currentSection == "chats") refreshChatList()
    }

    private fun sendText() {
        val peer = currentPeer
        if (peer == null) {
            toast("Сначала выберите чат")
            return
        }
        val text = inputBox?.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return

        val baseMeta = currentReplyMeta() ?: MessageMeta()
        val message = Message(
            chatId = peer,
            sender = selfName(),
            senderId = username,
            senderUsername = username,
            text = text,
            outgoing = true
        )
        appendReply(message)

        inputBox?.setText("")
        addOutgoing(message)
        clearReply()

        val chat = chats[peer]
        if (peer == SAVED_ID) return
        if (peer == BOT_ID) {
            scheduleBotReply(text)
            return
        }

        // Link preview: fetch once, then attach it inside the SAME bubble/packet.
        val firstUrl = LinkPreviewService.firstUrl(text)
        if (firstUrl != null) {
            LinkPreviewService.getPreview(firstUrl) { preview ->
                runOnUiThread { deliverText(peer, chat, text, baseMeta, message, preview) }
            }
        } else {
            deliverText(peer, chat, text, baseMeta, message, null)
        }
    }

    /** Sends one text packet (to a peer or to every group member) after the preview resolved. */
    private fun deliverText(
        peer: String,
        chat: ChatData?,
        text: String,
        baseMeta: MessageMeta,
        message: Message,
        preview: LinkPreviewData?
    ) {
        if (preview != null && preview.hasContent) {
            message.linkPreview = preview
            persistChats()
            if (currentSection == "conversation" && currentPeer == peer) refreshMessages(false)
            if (currentSection == "chats") refreshChatList()
        }
        if (chat?.isGroup == true) {
            sendGroupText(chat, text, baseMeta, message.id, preview)
            return
        }
        val lanPeer = lanPeerFor(peer)
        val sent = if (lanPeer != null) {
            lan?.sendText(lanPeer, text, baseMeta, message.id, preview) ?: false
        } else {
            network?.sendMessage(peer, text, baseMeta, message.id, preview) ?: false
        }
        if (!sent) toast("Нет соединения — сообщение сохранено локально")
    }

    /** One packet per member; each carries groupId/groupName/groupOwner/groupMembers. */
    private fun sendGroupText(
        chat: ChatData,
        text: String,
        baseMeta: MessageMeta,
        messageId: String,
        preview: LinkPreviewData?
    ) {
        val net = network
        val meta = groupMeta(chat, baseMeta, preview)
        var any = false
        for (raw in chat.members) {
            val u = raw.trim().removePrefix("@").lowercase()
            if (u.isBlank() || u == username) continue
            val lanPeer = lanPeerFor(u)
            val sent = if (lanPeer != null) {
                lan?.sendText(lanPeer, text, meta, messageId, preview) ?: false
            } else {
                net?.sendMessage(u, text, meta, messageId, preview) ?: false
            }
            if (sent) any = true
        }
        if (!any) toast("В группе пока нет других участников")
    }

    private fun currentReplyMeta(): MessageMeta? {
        val target = replyTarget ?: return null
        return MessageMeta(
            replyToId = target.id,
            replyToSender = if (target.outgoing) selfName() else target.sender,
            replyToText = messageSnippet(target)
        )
    }

    private fun appendReply(message: Message) {
        val target = replyTarget ?: return
        message.replyToId = target.id
        message.replyToSender = if (target.outgoing) selfName() else target.sender
        message.replyToText = messageSnippet(target)
    }

    private fun clearReply() {
        replyTarget = null
        currentScreen?.findViewById<View>(R.id.reply_bar)?.visibility = View.GONE
    }

    private fun startReply(message: Message) {
        replyTarget = message
        val bar = currentScreen?.findViewById<View>(R.id.reply_bar) ?: return
        bar.visibility = View.VISIBLE
        val label = currentScreen?.findViewById<TextView>(R.id.reply_label)
        val who = if (message.outgoing) "себя" else message.sender.ifBlank { "собеседник" }
        label?.text = "Отвечаете на $who: ${messageSnippet(message)}"
        inputBox?.requestFocus()
    }

    // ---------------------------------------------------------------------
    //  incoming / message actions
    // ---------------------------------------------------------------------

    private fun onIncoming(message: Message) {
        if (message.groupId.isNotBlank()) {
            val peer = "group:" + message.groupId
            val created = !chats.containsKey(peer)
            val chat = chats.getOrPut(peer) {
                ChatData().also { createdChat ->
                    createdChat.peer = peer
                    createdChat.groupId = message.groupId
                    createdChat.isGroup = true
                    createdChat.title = message.groupName.ifBlank { "Группа" }
                }
            }
            chat.isGroup = true
            chat.groupId = message.groupId
            if (message.groupName.isNotBlank()) chat.title = message.groupName
            if (message.groupOwner.isNotBlank()) chat.ownerUsername = message.groupOwner
            val members = parseMembersCsv(message.groupMembersCsv)
            if (members.isNotEmpty()) chat.members = members
            if (username.isNotBlank() && !chat.members.contains(username)) chat.members.add(username)
            chat.description = "${chat.members.size} участник(ов)"

            // Group creation control packet: show one system notice, no bubble.
            if (message.kind == "group_create") {
                if (created && chat.messages.none { it.kind == "system" }) {
                    val creator = message.sender.ifBlank { "@" + message.senderUsername }
                    chat.messages.add(
                        Message(
                            chatId = peer,
                            sender = creator,
                            senderId = message.senderUsername,
                            senderUsername = message.senderUsername,
                            text = "$creator создал(а) группу «${chat.title}»",
                            kind = "system",
                            outgoing = false
                        )
                    )
                }
                persistChats()
                if (currentSection == "chats") refreshChatList()
                if (currentSection == "conversation" && currentPeer == peer) refreshMessages(true)
                updateConversationHeader()
                return
            }

            message.chatId = peer
            if (message.sender.isBlank()) message.sender = "@" + message.senderUsername
            if (chat.messages.any { it.id == message.id }) return

            materializeIncoming(message)
            chat.messages.add(message)
            val isCurrent = currentSection == "conversation" && currentPeer == peer
            if (!isCurrent && !message.outgoing) chat.unread += 1

            if (!message.outgoing) {
                Sounds.play(this, soundName)
                vibrate()
            }

            persistChats()
            if (isCurrent) refreshMessages(true) else if (currentSection == "chats") refreshChatList()
            updateConversationHeader()
            return
        }

        val peer = message.senderUsername.ifBlank { message.senderId }.ifBlank { message.sender }
        if (peer.isBlank() || peer == SAVED_ID || peer == BOT_ID) return

        // ---- own message echoed from another device (multi-device sync) ----
        if (message.outgoing) {
            val target = message.chatId.ifBlank { return }
            if (target.isBlank() || target == SAVED_ID || target == BOT_ID) return
            message.senderId = username
            message.senderUsername = username
            message.chatId = target
            val chat = chats.getOrPut(target) {
                ChatData().also { created ->
                    created.peer = target
                    created.title = "@$target"
                }
            }
            network?.addWatch(target)
            if (chat.messages.any { it.id == message.id }) return
            materializeIncoming(message)
            chat.messages.add(message)
            persistChats()
            if (currentSection == "conversation" && currentPeer == target) refreshMessages(true)
            else if (currentSection == "chats") refreshChatList()
            updateConversationHeader()
            return
        }

        if (peer.equals(username, ignoreCase = true)) return
        message.senderId = peer
        message.senderUsername = peer
        message.chatId = peer

        val chat = chats.getOrPut(peer) {
            ChatData().also { created ->
                created.peer = peer
                created.title = "@$peer"
            }
        }
        if (message.sender.isNotBlank()) chat.title = message.sender
        if (!message.senderDescription.isNullOrBlank()) chat.description = message.senderDescription!!
        chat.online = true
        chat.lastSeenUtc = null
        network?.addWatch(peer)
        if (chat.messages.any { it.id == message.id }) return
        materializeIncoming(message)
        chat.messages.add(message)

        val isCurrent = currentSection == "conversation" && currentPeer == peer
        if (!isCurrent) chat.unread += 1

        Sounds.play(this, soundName)
        vibrate()

        persistChats()
        if (isCurrent) refreshMessages(true) else if (currentSection == "chats") refreshChatList()
        updateConversationHeader()
    }

    private fun parseMembersCsv(csv: String?): MutableList<String> {
        val result = mutableListOf<String>()
        if (csv.isNullOrBlank()) return result
        for (raw in csv.split(',')) {
            val u = raw.trim().removePrefix("@").lowercase()
            if (u.isNotBlank() && !result.contains(u)) result.add(u)
        }
        return result
    }

    /** Group metadata carried inside every packet (one packet per member). */
    private fun groupMeta(
        chat: ChatData,
        base: MessageMeta?,
        preview: LinkPreviewData? = null
    ): MessageMeta {
        val gid = chat.groupId.ifBlank { chat.peer.removePrefix("group:") }
        return (base ?: MessageMeta()).copy(
            groupId = gid,
            groupName = chat.title,
            groupOwner = chat.ownerUsername,
            groupMembersCsv = chat.members.joinToString(","),
            linkPreview = preview
        )
    }

    private fun onRemoteDelete(messageId: String) {
        if (messageId.isBlank()) return
        var changed = false
        for (chat in chats.values) {
            if (chat.messages.removeAll { it.id == messageId }) changed = true
        }
        if (changed) {
            persistChats()
            if (currentSection == "conversation") refreshMessages(false)
            if (currentSection == "chats") refreshChatList()
        }
    }

    private fun showMessageMenu(message: Message) {
        val localOnly = currentPeer == SAVED_ID || currentPeer == BOT_ID
        val items = if (localOnly) {
            arrayOf(
                "↩  Ответить",
                "➦  Переслать",
                "📋  Копировать",
                "😀  Реакция",
                "🗑  Удалить"
            )
        } else {
            arrayOf(
                "↩  Ответить",
                "➦  Переслать",
                "📋  Копировать",
                "😀  Реакция",
                "🗑  Удалить у себя",
                "🗑  Удалить у всех"
            )
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Сообщение")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> startReply(message)
                    1 -> showForwardPicker(message)
                    2 -> copyMessage(message)
                    3 -> showReactionPicker(message)
                    4 -> {
                        if (localOnly) deleteMessage(message, remote = false)
                        else confirmDeleteMessage(message, remote = false)
                    }
                    5 -> confirmDeleteMessage(message, remote = true)
                }
            }
            .show()
        styleDialog(dialog)
    }

    private fun showReactionPicker(message: Message) {
        val emojis = arrayOf("❤️", "👍", "😂", "😮", "😢", "🔥", "🎉", "👎")
        val dialog = AlertDialog.Builder(this)
            .setTitle("Реакция")
            .setItems(emojis) { _, which ->
                val emoji = emojis[which]
                toggleReaction(message, emoji)
                Animations.emojiBurst(this, messageList, emoji)
            }
            .setNegativeButton("Отмена", null)
            .show()
        styleDialog(dialog)
    }

    private fun copyMessage(message: Message) {
        val text = when (message.kind) {
            "file" -> message.fileName ?: "Файл"
            "voice" -> "Голосовое сообщение"
            else -> message.text
        }
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboard?.setPrimaryClip(ClipData.newPlainText("OpenChat", text))
        toast("Скопировано")
    }

    private fun confirmDeleteMessage(message: Message, remote: Boolean) {
        val dialog = AlertDialog.Builder(this)
            .setTitle(if (remote) "Удалить у всех" else "Удалить у себя")
            .setMessage(
                if (remote) "Удалить сообщение у всех?\n(собеседник тоже удалит его у себя)"
                else "Удалить сообщение у себя?"
            )
            .setPositiveButton("Да") { _, _ -> deleteMessage(message, remote) }
            .setNegativeButton("Нет", null)
            .show()
        styleDialog(dialog)
    }

    private fun deleteMessage(message: Message, remote: Boolean) {
        val peer = currentPeer ?: message.chatId
        val chat = chats[peer]
        chats[peer]?.messages?.removeAll { it.id == message.id }
        if (remote && peer.isNotBlank() && peer != SAVED_ID && peer != BOT_ID) {
            if (chat?.isGroup == true) {
                for (member in chat.members) {
                    val u = member.trim().removePrefix("@").lowercase()
                    if (u.isBlank() || u == username) continue
                    val lanPeer = lanPeerFor(u)
                    if (lanPeer != null) lan?.sendDelete(lanPeer, message.id)
                    else network?.sendDelete(u, message.id)
                }
            } else {
                val lanPeer = lanPeerFor(peer)
                if (lanPeer != null) lan?.sendDelete(lanPeer, message.id)
                else network?.sendDelete(peer, message.id)
            }
        }
        persistChats()
        refreshMessages(false)
        refreshChatList()
    }

    private fun showForwardPicker(source: Message) {
        val peers = chats.keys.filter { it != currentPeer }
        if (peers.isEmpty()) {
            toast("Нет других чатов для пересылки")
            return
        }
        val titles = peers.map { chats[it]?.title?.ifBlank { "@$it" } ?: "@$it" }.toTypedArray()
        val dialog = AlertDialog.Builder(this)
            .setTitle("Переслать в…")
            .setItems(titles) { _, which ->
                forwardTo(source, peers[which])
            }
            .show()
        styleDialog(dialog)
    }

    private fun forwardTo(source: Message, target: String) {
        val sourceChatTitle = chats[currentPeer]?.title ?: currentPeer ?: ""
        val forwardedFrom = if (source.outgoing) selfName() else source.sender
        val meta = MessageMeta(
            forwardedFrom = forwardedFrom,
            forwardedFromChat = sourceChatTitle
        )

        val copy = Message(
            chatId = target,
            sender = selfName(),
            senderId = username,
            senderUsername = username,
            outgoing = true,
            kind = source.kind,
            fileName = source.fileName,
            fileSize = source.fileSize,
            voiceSeconds = source.voiceSeconds,
            forwardedFrom = forwardedFrom,
            forwardedFromChat = sourceChatTitle
        )

        val targetChat = chats[target]
        val group = targetChat?.isGroup == true

        fun sendOne(member: String, groupMeta: MessageMeta?) {
            val m = groupMeta ?: meta
            val lanPeer = lanPeerFor(member)
            when (source.kind) {
                "file" -> {
                    val file = ensureLocalFile(source) ?: return
                    if (lanPeer != null) lan?.sendFile(lanPeer, file, m, copy.id, source.mime)
                    else network?.sendFile(member, file, m, copy.id, source.mime)
                }
                "voice" -> {
                    val file = ensureLocalFile(source) ?: return
                    if (lanPeer != null) lan?.sendVoice(lanPeer, file, source.voiceSeconds, m, copy.id)
                    else network?.sendVoice(member, file, source.voiceSeconds, null, m, copy.id)
                }
                else -> {
                    if (lanPeer != null) lan?.sendText(lanPeer, source.text, m, copy.id, source.linkPreview)
                    else network?.sendMessage(member, source.text, m, copy.id, source.linkPreview)
                }
            }
        }

        when (source.kind) {
            "file" -> {
                val file = ensureLocalFile(source)
                if (file == null) {
                    toast("Файл уже недоступен")
                    return
                }
                copy.filePath = file.absolutePath
                copy.fileName = source.fileName ?: file.name
                copy.downloaded = true
            }
            "voice" -> {
                val file = ensureLocalFile(source)
                if (file == null) {
                    toast("Голосовое уже недоступно")
                    return
                }
                copy.filePath = file.absolutePath
                copy.fileName = source.fileName ?: file.name
                copy.downloaded = true
            }
            else -> {
                copy.text = source.text
                copy.linkPreview = source.linkPreview
            }
        }

        if (target != SAVED_ID && target != BOT_ID) {
            if (group && targetChat != null) {
                val groupBase = groupMeta(targetChat, meta, source.linkPreview)
                for (raw in targetChat.members) {
                    val u = raw.trim().removePrefix("@").lowercase()
                    if (u.isBlank() || u == username) continue
                    sendOne(u, groupBase)
                }
            } else {
                sendOne(target, null)
            }
        }

        addOutgoing(copy)
        toast("Переслано в ${chats[target]?.title ?: "@$target"}")
        if (target == BOT_ID) scheduleBotText("Получена пересылка.")
    }

    private fun showConversationMenu(anchor: View) {
        val popup = PopupMenu(this, anchor)
        popup.menu.add(0, 1, 0, "Профиль")
        popup.menu.add(0, 2, 1, "Очистить историю")
        popup.menu.add(0, 3, 2, "Удалить чат")
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> {
                    showPeerProfile()
                    true
                }
                2 -> {
                    confirmClearHistory()
                    true
                }
                3 -> {
                    confirmDeleteChat()
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    private fun showPeerProfile() {
        val peer = currentPeer ?: return
        val chat = chats[peer] ?: return
        if (peer == SAVED_ID) {
            val dialog = AlertDialog.Builder(this)
                .setTitle("Избранное")
                .setMessage("Заметки для себя.\n\nСообщения здесь хранятся только на этом устройстве.")
                .setPositiveButton("Закрыть", null)
                .show()
            styleDialog(dialog)
            return
        }
        if (peer == BOT_ID) {
            val dialog = AlertDialog.Builder(this)
                .setTitle(BOT_NAME)
                .setMessage("Демо-бот · отвечает автоматически\n\nСообщения этому боту остаются на устройстве; это не настоящий собеседник.")
                .setPositiveButton("Закрыть", null)
                .show()
            styleDialog(dialog)
            return
        }
        showChatProfile(peer, chat)
    }

    /**
     * Chat / group profile sheet with the PC-style tabs:
     * Медиа · Файлы · Голос · Ссылки (TabLayout + ViewPager2).
     */
    private fun showChatProfile(peer: String, chat: ChatData) {
        val p = palette
        val sheet = BottomSheetDialog(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16f), dp(14f), dp(16f), dp(16f))
            setBackgroundColor(p.chatBg)
        }

        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val avatar = FrameLayout(this)
        avatar.bindAvatar(
            chat.title.ifBlank { peer },
            24f,
            when {
                chat.isGroup -> p.accent
                chat.online -> Theme.ONLINE
                else -> null
            }
        )
        head.addView(avatar, LinearLayout.LayoutParams(dp(64f), dp(64f)))

        val info = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14f), 0, 0, 0)
        }
        val name = TextView(this).apply {
            text = chat.title.ifBlank { "@$peer" }
            textSize = 19f
            setTypeface(null, Typeface.BOLD)
            setTextColor(p.textMain)
            maxLines = 1
        }
        val subtitle = TextView(this).apply {
            textSize = 12f
            setTextColor(if (chat.online) Theme.ONLINE else p.textDim)
            if (chat.isGroup) {
                text = "${chat.members.size} участник(ов)"
            } else {
                text = "@$peer · " + LastSeen.format(chat.online, chat.lastSeenUtc)
            }
            maxLines = 2
        }
        info.addView(name)
        info.addView(subtitle)
        head.addView(
            info,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        root.addView(head)

        if (chat.description.isNotBlank()) {
            val desc = TextView(this).apply {
                text = chat.description
                textSize = 13f
                setTextColor(p.textMain)
                setPadding(0, dp(10f), 0, 0)
                maxLines = 4
            }
            root.addView(desc)
        }

        if (chat.isGroup && chat.members.isNotEmpty()) {
            val members = TextView(this).apply {
                text = "Участники: " + chat.members.joinToString(", ") { "@$it" }
                textSize = 11f
                setTextColor(p.textDim)
                setPadding(0, dp(8f), 0, 0)
                maxLines = 3
            }
            root.addView(members)
        }

        val tabs = TabLayout(this).apply {
            setBackgroundColor(p.chatBg)
            setSelectedTabIndicatorColor(p.accent)
            setTabTextColors(p.textDim, p.textMain)
        }
        root.addView(
            tabs,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        val pager = ViewPager2(this).apply {
            adapter = ProfilePagerAdapter(chat)
            offscreenPageLimit = 1
            setBackgroundColor(p.chatBg)
        }
        val pagerLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(360f)
        )
        pagerLp.topMargin = dp(2f)
        root.addView(pager, pagerLp)

        TabLayoutMediator(tabs, pager) { tab, position ->
            tab.text = PROFILE_TITLES[position]
        }.attach()

        val close = TextView(this).apply {
            text = "Закрыть"
            gravity = Gravity.CENTER
            setTextColor(p.textMain)
            background = rounded(p.fieldBg, 10f)
            setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
        }
        Animations.attachPress(close)
        close.setOnClickListener { sheet.dismiss() }
        val closeLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
        closeLp.topMargin = dp(10f)
        root.addView(close, closeLp)

        sheet.setContentView(
            ScrollView(this).apply {
                isFillViewport = true
                setBackgroundColor(p.chatBg)
                addView(
                    root,
                    ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                )
            }
        )
        sheet.show()
    }

    /** One page of the profile pager: a scrollable list of items for a tab. */
    private inner class ProfilePagerAdapter(
        private val chat: ChatData
    ) : RecyclerView.Adapter<ProfilePageHolder>() {

        override fun getItemCount(): Int = PROFILE_TITLES.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ProfilePageHolder {
            val scroll = ScrollView(parent.context).apply { isFillViewport = true }
            scroll.layoutParams = RecyclerView.LayoutParams(
                RecyclerView.LayoutParams.MATCH_PARENT,
                RecyclerView.LayoutParams.MATCH_PARENT
            )
            val list = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(2f), dp(6f), dp(2f), dp(6f))
            }
            scroll.addView(
                list,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            return ProfilePageHolder(scroll, list)
        }

        override fun onBindViewHolder(holder: ProfilePageHolder, position: Int) {
            holder.list.removeAllViews()
            val messages = chat.messages.sortedByDescending { it.time }
            when (position) {
                0 -> bindMedia(holder.list, messages)
                1 -> bindFiles(holder.list, messages)
                2 -> bindVoice(holder.list, messages)
                else -> bindLinks(holder.list, messages)
            }
        }

        private fun bindMedia(list: LinearLayout, messages: List<Message>) {
            val images = messages.filter {
                it.kind == "file" &&
                    (it.mediaType?.equals("image", true) == true ||
                        (it.mime?.startsWith("image/", true) == true))
            }
            if (images.isEmpty()) {
                emptyPage(list, "Нет изображений")
                return
            }
            var row: LinearLayout? = null
            images.forEachIndexed { index, message ->
                if (index % 3 == 0) {
                    val fresh = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        setPadding(0, dp(3f), 0, dp(3f))
                    }
                    list.addView(
                        fresh,
                        LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        )
                    )
                    row = fresh
                }
                val target = row ?: return@forEachIndexed
                val image = ImageView(this@MainActivity).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    background = rounded(palette.fieldBg, 8f)
                    setPadding(dp(1f), dp(1f), dp(1f), dp(1f))
                    contentDescription = message.fileName ?: "Изображение"
                }
                val bitmap = thumbFor(message)
                if (bitmap != null) image.setImageBitmap(bitmap)
                image.setOnClickListener { openAttachment(message) }
                val lp = LinearLayout.LayoutParams(dp(96f), dp(96f))
                lp.rightMargin = dp(6f)
                target.addView(image, lp)
            }
        }

        private fun bindFiles(list: LinearLayout, messages: List<Message>) {
            val files = messages.filter {
                it.kind == "file" &&
                    !(it.mediaType?.equals("image", true) == true ||
                        (it.mime?.startsWith("image/", true) == true))
            }
            if (files.isEmpty()) {
                emptyPage(list, "Нет файлов")
                return
            }
            for (message in files) {
                val size = if (message.fileSize > 0) formatSize(message.fileSize) else ""
                pageRow(
                    list,
                    "📎 " + (message.fileName ?: "Файл"),
                    size + if (size.isNotBlank()) " · нажмите, чтобы открыть" else "нажмите, чтобы открыть"
                ) { openAttachment(message) }
            }
        }

        private fun bindVoice(list: LinearLayout, messages: List<Message>) {
            val voices = messages.filter { it.kind == "voice" }
            if (voices.isEmpty()) {
                emptyPage(list, "Нет голосовых")
                return
            }
            for (message in voices) {
                pageRow(
                    list,
                    "🎤 " + formatDuration(message.voiceSeconds),
                    "Голосовое сообщение · нажмите, чтобы прослушать"
                ) { playVoice(message) }
            }
        }

        private fun bindLinks(list: LinearLayout, messages: List<Message>) {
            val seen = HashSet<String>()
            val links = ArrayList<Pair<String, String>>()
            for (message in messages) {
                val preview = message.linkPreview
                val url = preview?.url?.takeIf { it.isNotBlank() }
                    ?: LinkPreviewService.firstUrl(message.text)
                if (url.isNullOrBlank() || !seen.add(url)) continue
                val title = preview?.title?.takeIf { it.isNotBlank() } ?: url
                links.add(title to url)
            }
            if (links.isEmpty()) {
                emptyPage(list, "Нет ссылок")
                return
            }
            for ((title, url) in links) {
                pageRow(list, title, url) { openUrl(url) }
            }
        }

        private fun emptyPage(list: LinearLayout, text: String) {
            val hint = TextView(this@MainActivity).apply {
                this.text = text
                textSize = 13f
                setTextColor(palette.textDim)
                gravity = Gravity.CENTER
                setPadding(dp(8f), dp(40f), dp(8f), dp(40f))
            }
            list.addView(
                hint,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }

        private fun pageRow(
            list: LinearLayout,
            title: String,
            subtitle: String,
            onClick: () -> Unit
        ) {
            val row = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(palette.fieldBg, 9f)
                setPadding(dp(10f), dp(9f), dp(10f), dp(9f))
            }
            val titleView = TextView(this@MainActivity).apply {
                text = title
                textSize = 14f
                setTextColor(palette.textMain)
                setTypeface(null, Typeface.BOLD)
                maxLines = 2
            }
            val subtitleView = TextView(this@MainActivity).apply {
                text = subtitle
                textSize = 11f
                setTextColor(palette.textDim)
                maxLines = 1
                setPadding(0, dp(2f), 0, 0)
            }
            row.addView(titleView)
            row.addView(subtitleView)
            Animations.attachPress(row)
            row.setOnClickListener { onClick() }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.bottomMargin = dp(6f)
            list.addView(row, lp)
        }
    }

    /** Decodes a small preview bitmap for the media tab. */
    private fun thumbFor(message: Message): Bitmap? {
        val file = ensureLocalFile(message) ?: return null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            var sample = 1
            var width = bounds.outWidth
            while (width > 384 && sample < 8) {
                sample *= 2
                width /= 2
            }
            BitmapFactory.decodeFile(
                file.absolutePath,
                BitmapFactory.Options().apply { inSampleSize = sample }
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun confirmClearHistory() {
        val peer = currentPeer ?: return
        val title = chats[peer]?.title?.ifBlank { "@$peer" } ?: "@$peer"
        val dialog = AlertDialog.Builder(this)
            .setTitle("Очистить историю")
            .setMessage("Очистить историю чата «$title»?\nСообщения будут удалены.")
            .setPositiveButton("Да") { _, _ ->
                chats[peer]?.messages?.clear()
                persistChats()
                refreshMessages(false)
                refreshChatList()
            }
            .setNegativeButton("Нет", null)
            .show()
        styleDialog(dialog)
    }

    private fun confirmDeleteChat() {
        val peer = currentPeer ?: return
        if (peer == SAVED_ID) {
            val dialog = AlertDialog.Builder(this)
                .setTitle("Удаление")
                .setMessage("«Избранное» нельзя удалить. Можно только очистить историю.")
                .setPositiveButton("Понятно", null)
                .show()
            styleDialog(dialog)
            return
        }
        val title = chats[peer]?.title ?: "@$peer"
        val dialog = AlertDialog.Builder(this)
            .setTitle("Удалить чат")
            .setMessage("Удалить чат «$title»?\nИстория сообщений будет удалена.")
            .setPositiveButton("Да") { _, _ ->
                chats.remove(peer)
                if (peer == BOT_ID) deletedChats.add(BOT_ID)
                currentPeer = null
                persistChats()
                showChats()
            }
            .setNegativeButton("Нет", null)
            .show()
        styleDialog(dialog)
    }

    // ---------------------------------------------------------------------
    //  demo bot (mirrors PC ScheduleBotText / BotReply)
    // ---------------------------------------------------------------------

    private fun scheduleBotReply(userText: String) = scheduleBotText(botReply(userText))

    private fun scheduleBotText(reply: String) {
        val chat = chats[BOT_ID] ?: return
        Handler(Looper.getMainLooper()).postDelayed({
            val m = Message(
                chatId = BOT_ID,
                sender = BOT_NAME,
                senderId = BOT_ID,
                text = reply,
                outgoing = false,
                kind = "text"
            )
            chat.messages.add(m)
            persistChats()
            if (currentSection == "conversation" && currentPeer == BOT_ID) refreshMessages(true)
            if (currentSection == "chats") refreshChatList()
            updateConversationHeader()
            Sounds.play(this, soundName)
            vibrate()
        }, 600L)
    }

    private fun botReply(userText: String): String {
        val t = userText.trim().lowercase()
        if (t.contains("привет") || t.contains("здравств") || t.contains("hello") || t.contains("hi"))
            return "Привет! Я демо-бот OpenChat. Напишите что угодно — я отвечу."
        if (t.contains("как дела") || t.contains("как ты")) return "У меня всё хорошо, спасибо! А у вас?"
        if (t.contains("помощь") || t.contains("help")) return "Можно писать текстом, прикреплять файлы (📎) и отправлять голосовые (🎤). Для чата с человеком запустите вторую копию в сети."
        if (t.contains("имя") || t.contains("кто ты")) return "Я OpenChat Бот — простой демо-бот."
        return "Вы написали: «$userText». Это демо-ответ бота."
    }

    // ---------------------------------------------------------------------
    //  attachments
    // ---------------------------------------------------------------------

    private fun sendPickedFile(uri: Uri) {
        val peer = currentPeer
        if (peer == null) {
            toast("Сначала выберите чат")
            return
        }
        try {
            val prepared = MediaUtils.prepare(this, uri)
            if (prepared == null) {
                toast("Не удалось прочитать файл (или он больше 20 МБ)")
                return
            }
            val file = prepared.file
            val meta = currentReplyMeta()
            val message = Message(
                chatId = peer,
                sender = selfName(),
                senderId = username,
                senderUsername = username,
                outgoing = true,
                kind = "file",
                fileName = prepared.displayName,
                filePath = file.absolutePath,
                mime = prepared.mime,
                mediaType = if (prepared.isImage) "image" else "file",
                fileSize = file.length(),
                downloaded = true
            )
            appendReply(message)

            if (peer != SAVED_ID && peer != BOT_ID) {
                val chat = chats[peer]
                if (chat?.isGroup == true) {
                    val metaGroup = groupMeta(chat, meta)
                    for (raw in chat.members) {
                        val u = raw.trim().removePrefix("@").lowercase()
                        if (u.isBlank() || u == username) continue
                        val lanPeer = lanPeerFor(u)
                        if (lanPeer != null) {
                            lan?.sendFile(lanPeer, file, metaGroup, message.id, prepared.mime)
                        } else {
                            network?.sendFile(u, file, metaGroup, message.id, prepared.mime)
                        }
                    }
                } else {
                    val lanPeer = lanPeerFor(peer)
                    if (lanPeer != null) {
                        lan?.sendFile(lanPeer, file, meta, message.id, prepared.mime)
                    } else {
                        network?.sendFile(peer, file, meta, message.id, prepared.mime)
                    }
                }
            }
            addOutgoing(message)
            clearReply()
            if (peer == BOT_ID) scheduleBotText("Получил файл: ${prepared.displayName}")
        } catch (e: Exception) {
            toast("Ошибка отправки файла: ${e.message}")
        }
    }

    /** Saves base64 payload from the relay to app storage so files survive restarts. */
    private fun materializeIncoming(message: Message) {
        val base64 = message.pendingDataBase64 ?: return
        try {
            val bytes = Base64.decode(base64, Base64.DEFAULT)
            val dir = File(filesDir, "downloads").apply { mkdirs() }
            val fallback = if (message.kind == "voice") "voice.m4a" else "file"
            val rawName = message.fileName ?: fallback
            val safeName = rawName.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val file = File(dir, "${message.id}_$safeName")
            file.writeBytes(bytes)
            message.filePath = file.absolutePath
            if (message.fileSize <= 0) message.fileSize = bytes.size.toLong()
            message.downloaded = true
            message.pendingDataBase64 = null
        } catch (_: Exception) {
            // keep base64 for a later manual download attempt
        }
    }

    private fun ensureLocalFile(message: Message): File? {
        val path = message.filePath
        if (!path.isNullOrBlank()) {
            val existing = File(path)
            if (existing.exists()) return existing
        }
        val base64 = message.pendingDataBase64 ?: return null
        return try {
            val bytes = Base64.decode(base64, Base64.DEFAULT)
            val dir = File(filesDir, "downloads").apply { mkdirs() }
            val fallback = if (message.kind == "voice") "voice.m4a" else "file"
            val rawName = message.fileName ?: fallback
            val safeName = rawName.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val file = File(dir, "${message.id}_$safeName")
            file.writeBytes(bytes)
            message.filePath = file.absolutePath
            message.downloaded = true
            message.pendingDataBase64 = null
            persistChats()
            file
        } catch (_: Exception) {
            null
        }
    }

    private fun openAttachment(message: Message) {
        if (message.kind == "voice") {
            playVoice(message)
            return
        }
        val file = ensureLocalFile(message)
        if (file == null) {
            toast("Файл недоступен")
            return
        }
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, message.mime ?: "*/*")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            toast("Нет приложения для открытия этого файла")
        } catch (e: Exception) {
            toast("Не удалось открыть файл: ${e.message}")
        }
    }

    /** Opens http(s) links from a preview card or the links tab in the system browser. */
    private fun openUrl(url: String) {
        val value = url.trim()
        if (value.isBlank()) return
        val target = if (value.startsWith("http://", true) || value.startsWith("https://", true)) {
            value
        } else {
            "https://$value"
        }
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(target)))
        } catch (e: Exception) {
            toast("Не удалось открыть ссылку: ${e.message}")
        }
    }

    private fun playVoice(message: Message, wave: WaveformView? = null) {
        val previousWave = voiceWave
        if (wave != null) voiceWave = wave

        val current = player
        if (current != null && voiceMessageId == message.id) {
            try {
                if (current.isPlaying) {
                    current.pause()
                    stopVoiceTicker()
                } else {
                    current.start()
                    startVoiceTicker()
                }
            } catch (_: Exception) {
            }
            return
        }

        val file = ensureLocalFile(message)
        if (file == null) {
            toast("Голосовое недоступно")
            return
        }

        stopVoiceTicker()
        try {
            player?.release()
        } catch (_: Exception) {
        }
        player = null
        voiceMessageId = null
        if (previousWave !== wave) previousWave?.progress = 0f

        try {
            val mp = MediaPlayer()
            mp.setDataSource(file.absolutePath)
            mp.prepare()
            mp.setOnCompletionListener { completed ->
                try {
                    completed.release()
                } catch (_: Exception) {
                }
                if (player === completed) player = null
                voiceMessageId = null
                voiceWave?.progress = 0f
                messageAdapter?.playingVoiceId = null
                messageAdapter?.voiceProgress = 0f
                stopVoiceTicker()
            }
            mp.start()
            player = mp
            voiceMessageId = message.id
            voiceWave?.progress = 0f
            messageAdapter?.playingVoiceId = message.id
            messageAdapter?.voiceProgress = 0f
            startVoiceTicker()
        } catch (e: Exception) {
            toast("Не удалось воспроизвести: ${e.message}")
        }
    }

    private fun startVoiceTicker() {
        stopVoiceTicker()
        val ticker = object : Runnable {
            override fun run() {
                val mp = player ?: return
                try {
                    val total = mp.duration.toFloat().coerceAtLeast(1f)
                    val fraction = (mp.currentPosition / total).coerceIn(0f, 1f)
                    voiceWave?.progress = fraction
                    messageAdapter?.voiceProgress = fraction
                } catch (_: Exception) {
                }
                statusHandler.postDelayed(this, 90L)
            }
        }
        voiceTicker = ticker
        statusHandler.post(ticker)
    }

    private fun stopVoiceTicker() {
        voiceTicker?.let { statusHandler.removeCallbacks(it) }
        voiceTicker = null
    }

    private fun stopVoicePlayback() {
        stopVoiceTicker()
        try {
            player?.release()
        } catch (_: Exception) {
        }
        player = null
        voiceWave = null
        voiceMessageId = null
        messageAdapter?.playingVoiceId = null
        messageAdapter?.voiceProgress = 0f
    }

    private fun queryName(uri: Uri): String? {
        var name: String? = null
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (index >= 0) name = cursor.getString(index)
                    }
                }
        } catch (_: Exception) {
        }
        return name
    }

    // ---------------------------------------------------------------------
    //  voice recording
    // ---------------------------------------------------------------------

    private fun toggleVoice() {
        if (recording) {
            stopRecording()
        } else if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            startRecording()
        }
    }

    private fun startRecording() {
        if (currentPeer == null) {
            toast("Сначала выберите чат")
            return
        }
        try {
            val dir = File(filesDir, "voice").apply { mkdirs() }
            val file = File(dir, "voice_${System.currentTimeMillis()}.m4a")
            val rec = MediaRecorder()
            rec.setAudioSource(MediaRecorder.AudioSource.MIC)
            rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            rec.setAudioEncodingBitRate(64000)
            rec.setAudioSamplingRate(44100)
            rec.setOutputFile(file.absolutePath)
            rec.prepare()
            rec.start()
            recorder = rec
            recordFile = file
            recordStarted = System.currentTimeMillis()
            recording = true
            currentScreen?.findViewById<TextView>(R.id.btn_voice)?.text = "⏹"
            toast("Идёт запись… нажмите ⏹, чтобы отправить")
        } catch (e: Exception) {
            try {
                recorder?.release()
            } catch (_: Exception) {
            }
            recorder = null
            recording = false
            currentScreen?.findViewById<TextView>(R.id.btn_voice)?.text = "🎤"
            toast("Не удалось начать запись: ${e.message}")
        }
    }

    private fun stopRecording() {
        val peer = currentPeer
        val file = recordFile
        val seconds = (System.currentTimeMillis() - recordStarted) / 1000.0
        recording = false
        currentScreen?.findViewById<TextView>(R.id.btn_voice)?.text = "🎤"
        try {
            recorder?.stop()
        } catch (_: Exception) {
        }
        try {
            recorder?.release()
        } catch (_: Exception) {
        }
        recorder = null
        recordFile = null

        if (peer == null || file == null || !file.exists() || file.length() == 0L) {
            toast("Запись пустая")
            return
        }

        val meta = currentReplyMeta()
        val message = Message(
            chatId = peer,
            sender = selfName(),
            senderId = username,
            senderUsername = username,
            outgoing = true,
            kind = "voice",
            fileName = file.name,
            filePath = file.absolutePath,
            mime = "audio/mp4",
            fileSize = file.length(),
            voiceSeconds = seconds,
            downloaded = true
        )
        appendReply(message)
        if (peer != SAVED_ID && peer != BOT_ID) {
            val chat = chats[peer]
            if (chat?.isGroup == true) {
                val metaGroup = groupMeta(chat, meta)
                for (raw in chat.members) {
                    val u = raw.trim().removePrefix("@").lowercase()
                    if (u.isBlank() || u == username) continue
                    val lanPeer = lanPeerFor(u)
                    if (lanPeer != null) {
                        lan?.sendVoice(lanPeer, file, seconds, metaGroup, message.id)
                    } else {
                        network?.sendVoice(u, file, seconds, null, metaGroup, message.id)
                    }
                }
            } else {
                val lanPeer = lanPeerFor(peer)
                if (lanPeer != null) {
                    lan?.sendVoice(lanPeer, file, seconds, meta, message.id)
                } else {
                    network?.sendVoice(peer, file, seconds, null, meta, message.id)
                }
            }
        }
        addOutgoing(message)
        clearReply()
        if (peer == BOT_ID) scheduleBotText("Получил голосовое сообщение (${formatDuration(seconds)}).")
    }

    private fun cancelRecording() {
        if (!recording) return
        recording = false
        try {
            recorder?.stop()
        } catch (_: Exception) {
        }
        try {
            recorder?.release()
        } catch (_: Exception) {
        }
        recorder = null
        try {
            recordFile?.delete()
        } catch (_: Exception) {
        }
        recordFile = null
        currentScreen?.findViewById<TextView>(R.id.btn_voice)?.text = "🎤"
    }

    // ---------------------------------------------------------------------
    //  profile / server dialogs
    // ---------------------------------------------------------------------

    private fun showAddPeerDialog() {
        val input = EditText(this).apply {
            hint = "username"
            setSingleLine()
            inputType = android.text.InputType.TYPE_CLASS_TEXT
        }
        styleField(input)
        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20f), dp(4f), dp(20f), 0)
            addView(input, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ))
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle("Добавить по @username")
            .setMessage("Введите @username собеседника (как в Telegram). Сообщения идут через WebSocket-сервер, IP не нужен.")
            .setView(wrapper)
            .setPositiveButton("Добавить") { _, _ ->
                val user = input.text.toString().trim().removePrefix("@").lowercase()
                if (!isValidUsername(user)) {
                    toast("Некорректный @username")
                    return@setPositiveButton
                }
                if (user == username) {
                    toast("Это ваш собственный @username")
                    return@setPositiveButton
                }
                val net = network
                if (net == null || !connected) {
                    pendingCheckUser = user
                    toast("Подключаемся… проверим @$user")
                    initNetwork()
                } else {
                    net.checkUser(user)
                    toast("Проверяем @$user…")
                }
            }
            .setNegativeButton("Отмена", null)
            .create()
        dialog.show()
        styleDialog(dialog)
    }

    private fun onUserChecked(
        user: String,
        exists: Boolean,
        online: Boolean,
        lastSeenUtc: Long? = null
    ) {
        if (user.isBlank()) return
        if (!exists) {
            toast("Пользователь @$user не найден на сервере")
            return
        }
        val chat = chats.getOrPut(user) {
            ChatData().apply {
                peer = user
                title = "@$user"
            }
        }
        chat.online = online
        chat.lastSeenUtc = lastSeenUtc
        persistChats()
        openConversation(user)
        toast(if (online) "@$user в сети" else "@$user · " + LastSeen.format(false, lastSeenUtc))
    }

    // ---------------------------------------------------------------------
    //  LAN radar + group creation sheets
    // ---------------------------------------------------------------------

    private fun showLanRadar() {
        if (radarSheet?.isShowing == true) {
            radarSheet?.dismiss()
            return
        }
        if (lan?.isRunning() != true) startLan()

        val sheet = BottomSheetDialog(this)
        radarSheet = sheet

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18f), dp(16f), dp(18f), dp(20f))
            setBackgroundColor(palette.chatBg)
        }

        val title = TextView(this).apply {
            text = "📡 Рядом (LAN)"
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            setTextColor(palette.textMain)
        }
        root.addView(title)

        val status = TextView(this).apply {
            textSize = 12f
            setTextColor(palette.textDim)
            setPadding(0, dp(5f), 0, dp(10f))
        }
        root.addView(status)
        radarStatus = status

        val scroll = ScrollView(this)
        val container = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(container)
        root.addView(
            scroll,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(320f)
            )
        )
        radarContainer = container

        val refresh = TextView(this).apply {
            text = "Обновить"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = rounded(palette.accent, 10f)
            setPadding(dp(12f), dp(11f), dp(12f), dp(11f))
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
        }
        Animations.attachPress(refresh)
        refresh.setOnClickListener {
            if (lan?.isRunning() != true) startLan()
            rebuildRadarRows()
        }
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
        lp.topMargin = dp(12f)
        root.addView(refresh, lp)

        sheet.setContentView(root)
        sheet.setOnDismissListener {
            radarSheet = null
            radarContainer = null
            radarStatus = null
        }
        sheet.show()
        rebuildRadarRows()
    }

    private fun rebuildRadarRows() {
        val container = radarContainer ?: return
        val status = radarStatus
        container.removeAllViews()

        val peers = lanPeers.values.sortedBy { it.displayName().lowercase() }
        status?.text = if (peers.isEmpty()) {
            "Ищем устройства в вашей сети… Убедитесь, что Wi-Fi включён и на другом устройстве запущен OpenChat."
        } else {
            "Найдено: ${peers.size}. Нажмите, чтобы открыть чат."
        }

        if (peers.isEmpty()) {
            val hint = TextView(this).apply {
                text = "Устройства появятся здесь автоматически.\n\n" +
                    "Радар работает и без сервера: сообщения идут напрямую по локальной сети."
                textSize = 13f
                setTextColor(palette.textDim)
                gravity = Gravity.CENTER
                setPadding(dp(8f), dp(18f), dp(8f), dp(18f))
            }
            container.addView(
                hint,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
            return
        }

        for (peer in peers) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8f), dp(8f), dp(8f), dp(8f))
                background = rounded(palette.fieldBg, 10f)
            }

            val avatar = FrameLayout(this)
            avatar.bindAvatar(peer.displayName(), 18f, Theme.ONLINE)
            row.addView(
                avatar,
                LinearLayout.LayoutParams(dp(44f), dp(44f))
            )

            val info = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10f), 0, 0, 0)
            }
            val name = TextView(this).apply {
                text = peer.displayName()
                textSize = 15f
                setTypeface(null, Typeface.BOLD)
                setTextColor(palette.textMain)
            }
            val handle = TextView(this).apply {
                text = "@" + peer.username.ifBlank { "—" } + "  ·  ${peer.ip}:${peer.port}"
                textSize = 11f
                setTextColor(palette.textDim)
            }
            info.addView(name)
            info.addView(handle)
            row.addView(
                info,
                LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f
                )
            )

            val go = TextView(this).apply {
                text = "›"
                textSize = 24f
                setTextColor(palette.accent)
                gravity = Gravity.CENTER
            }
            row.addView(
                go,
                LinearLayout.LayoutParams(
                    dp(28f),
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )

            Animations.attachPress(row)
            row.setOnClickListener {
                val u = peer.username.trim().removePrefix("@").lowercase()
                if (u.isBlank()) {
                    toast("На этом устройстве не задан @username")
                    return@setOnClickListener
                }
                radarSheet?.dismiss()
                openLanConversation(peer)
            }

            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.bottomMargin = dp(8f)
            container.addView(row, lp)
        }
    }

    private fun openLanConversation(peer: LanPeer) {
        val u = peer.username.trim().removePrefix("@").lowercase()
        if (u.isBlank()) return
        val displayName = peer.displayName()
        val desc = peer.description
        val chat = chats.getOrPut(u) {
            ChatData().apply {
                this.peer = u
                title = displayName
            }
        }
        if (chat.title.isBlank() || chat.title == "@$u") chat.title = displayName
        if (desc.isNotBlank()) chat.description = desc
        chat.online = true
        chat.lastSeenUtc = null
        persistChats()
        refreshChatList()
        openConversation(u)
    }

    private fun showCreateGroupSheet() {
        if (groupSheet?.isShowing == true) {
            groupSheet?.dismiss()
            return
        }

        val sheet = BottomSheetDialog(this)
        groupSheet = sheet

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18f), dp(16f), dp(18f), dp(20f))
            setBackgroundColor(palette.chatBg)
        }

        val title = TextView(this).apply {
            text = "Новая группа"
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            setTextColor(palette.textMain)
        }
        root.addView(title)

        val nameField = EditText(this).apply {
            hint = "Название группы"
            inputType = InputType.TYPE_CLASS_TEXT
            isSingleLine = true
            maxLines = 1
        }
        styleField(nameField)
        val fieldLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
        fieldLp.topMargin = dp(10f)
        root.addView(nameField, fieldLp)

        val membersLabel = TextView(this).apply {
            text = "Участники"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(palette.textMain)
            setPadding(0, dp(14f), 0, dp(6f))
        }
        root.addView(membersLabel)

        val contacts = groupContacts()
        val checked = LinkedHashSet<String>()

        val scroll = ScrollView(this)
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(list)
        root.addView(
            scroll,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(300f)
            )
        )

        if (contacts.isEmpty()) {
            val hint = TextView(this).apply {
                text = "Нет контактов.\n\nДобавьте собеседника по @username " +
                    "или найдите его через «📡 Рядом»."
                textSize = 13f
                setTextColor(palette.textDim)
                gravity = Gravity.CENTER
                setPadding(dp(8f), dp(18f), dp(8f), dp(18f))
            }
            list.addView(
                hint,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
        } else {
            for (contact in contacts) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(6f), dp(6f), dp(6f), dp(6f))
                    background = rounded(palette.fieldBg, 10f)
                }

                val check = CheckBox(this).apply {
                    isClickable = false
                    isFocusable = false
                }
                row.addView(check)

                val avatar = FrameLayout(this)
                avatar.bindAvatar(contact.displayName, 16f)
                row.addView(
                    avatar,
                    LinearLayout.LayoutParams(dp(38f), dp(38f))
                )

                val name = TextView(this).apply {
                    text = contact.displayName
                    textSize = 14f
                    setTextColor(palette.textMain)
                    setPadding(dp(10f), 0, 0, 0)
                    isSingleLine = true
                }
                row.addView(
                    name,
                    LinearLayout.LayoutParams(
                        0,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        1f
                    )
                )

                row.setOnClickListener {
                    val nowChecked = !checked.contains(contact.username)
                    if (nowChecked) checked.add(contact.username)
                    else checked.remove(contact.username)
                    check.isChecked = nowChecked
                }

                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.bottomMargin = dp(7f)
                list.addView(row, lp)
            }
        }

        val create = TextView(this).apply {
            text = "Создать группу"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = rounded(palette.accent, 10f)
            setPadding(dp(12f), dp(11f), dp(12f), dp(11f))
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
        }
        Animations.attachPress(create)
        create.setOnClickListener {
            val gname = nameField.text.toString().trim()
            if (gname.length < 2) {
                toast("Название группы — минимум 2 символа")
                return@setOnClickListener
            }
            if (checked.isEmpty()) {
                toast("Выберите хотя бы одного участника")
                return@setOnClickListener
            }
            sheet.dismiss()
            createGroup(gname, checked.toList())
        }
        val createLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
        createLp.topMargin = dp(12f)
        root.addView(create, createLp)

        sheet.setContentView(root)
        sheet.setOnDismissListener { groupSheet = null }
        sheet.show()
    }

    private fun groupContacts(): List<GroupContact> {
        val result = LinkedHashMap<String, GroupContact>()
        for (chat in chats.values) {
            if (chat.isGroup || chat.isSaved || chat.isBot) continue
            val u = chat.peer.trim().removePrefix("@").lowercase()
            if (u.isBlank() || u == username) continue
            result[u] = GroupContact(u, chat.title.ifBlank { "@$u" })
        }
        for ((u, peer) in lanPeers) {
            if (u.isBlank() || u == username) continue
            if (!result.containsKey(u)) result[u] = GroupContact(u, peer.displayName())
        }
        return result.values.sortedBy { it.displayName.lowercase() }
    }

    private fun createGroup(name: String, memberUsernames: List<String>) {
        val gname = name.trim()
        if (gname.length < 2) return

        val gid = UUID.randomUUID().toString().replace("-", "")
        val selfU = username.trim().removePrefix("@").lowercase()
        val members = mutableListOf<String>()
        if (selfU.isNotBlank()) members.add(selfU)
        for (raw in memberUsernames) {
            val u = raw.trim().removePrefix("@").lowercase()
            if (u.isNotBlank() && !members.contains(u)) members.add(u)
        }
        if (members.size < 2) {
            toast("В группе должен быть хотя бы один участник")
            return
        }

        val groupPeer = "group:$gid"
        val memberList = members
        val chat = ChatData().apply {
            this.peer = groupPeer
            this.groupId = gid
            this.isGroup = true
            this.title = gname
            this.ownerUsername = selfU
            this.members = memberList
            this.description = "${memberList.size} участник(ов)"
        }
        chat.messages.add(
            Message(
                chatId = groupPeer,
                sender = selfName(),
                senderId = selfU,
                senderUsername = selfU,
                text = "${firstName.ifBlank { selfName() }} создал(а) группу «$gname»",
                kind = "system",
                outgoing = false
            )
        )
        chats[groupPeer] = chat
        persistChats()

        val csv = members.joinToString(",")
        val messageId = UUID.randomUUID().toString().replace("-", "")
        for (u in members) {
            if (u == selfU) continue
            val lanPeer = lanPeerFor(u)
            if (lanPeer != null) {
                lan?.sendGroupCreate(lanPeer, gid, gname, selfU, csv, messageId)
            } else {
                network?.sendGroupCreate(u, gid, gname, selfU, csv, messageId)
            }
        }

        refreshChatList()
        openConversation(groupPeer)
        toast("Группа «$gname» создана")
    }

    // ---------------------------------------------------------------------
    //  auth screen
    // ---------------------------------------------------------------------

    private fun showAuth(animate: Boolean = true) {
        if (recording) cancelRecording()
        currentSection = "auth"
        replyTarget = null
        bottomNavVisible(false)

        val view = inflateScreen(R.layout.screen_auth)
        view.setBackgroundColor(palette.chatBg)
        view.findViewById<View>(R.id.auth_root).setBackgroundColor(palette.chatBg)

        val logo = view.findViewById<FrameLayout>(R.id.auth_logo)
        logo.bindAvatar("OpenChat", 26f, palette.accent)

        val title = view.findViewById<TextView>(R.id.auth_title)
        title.setTextColor(palette.textMain)
        val subtitle = view.findViewById<TextView>(R.id.auth_subtitle)
        subtitle.setTextColor(palette.textDim)

        view.findViewById<View>(R.id.auth_card).background = rounded(palette.fieldBg, 12f)

        val fields = listOf(
            R.id.auth_username, R.id.auth_password, R.id.auth_first,
            R.id.auth_last, R.id.auth_bio
        )
        for (id in fields) {
            val field = view.findViewById<EditText>(id)
            field.background = rounded(palette.inputBg, 8f, palette.divider, 1f)
            styleField(field)
        }
        view.findViewById<EditText>(R.id.auth_username).setText(username)
        view.findViewById<EditText>(R.id.auth_first).setText(firstName)
        view.findViewById<EditText>(R.id.auth_last).setText(lastName)
        view.findViewById<EditText>(R.id.auth_bio).setText(description)

        val server = view.findViewById<TextView>(R.id.auth_server)
        server.setTextColor(palette.textDim)
        server.text = "Сервер: $wsUrl"

        val hint = view.findViewById<TextView>(R.id.auth_hint)
        hint.setTextColor(palette.textDim)

        val status = view.findViewById<TextView>(R.id.auth_status)
        status.setTextColor(palette.textDim)
        status.text = ""

        val tabRegister = view.findViewById<TextView>(R.id.auth_tab_register)
        val tabLogin = view.findViewById<TextView>(R.id.auth_tab_login)
        tabRegister.setOnClickListener {
            if (authMode != "register") {
                authMode = "register"
                bindAuthMode(view)
            }
        }
        tabLogin.setOnClickListener {
            if (authMode != "login") {
                authMode = "login"
                bindAuthMode(view)
            }
        }

        val submit = view.findViewById<TextView>(R.id.auth_submit)
        styleAction(submit, palette.accent, Color.WHITE)
        submit.setTypeface(null, Typeface.BOLD)
        submit.setOnClickListener { submitAuth(view) }

        bindAuthMode(view)
        if (animate) Animations.screenIn(view, true)
    }

    private fun bindAuthMode(view: View) {
        val p = palette
        val register = authMode == "register"

        fun styleTab(tab: TextView, active: Boolean) {
            tab.background = if (active) rounded(p.accent, 8f) else rounded(Color.TRANSPARENT, 8f)
            tab.setTextColor(if (active) Color.WHITE else p.textDim)
            tab.setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
        }
        styleTab(view.findViewById(R.id.auth_tab_register), register)
        styleTab(view.findViewById(R.id.auth_tab_login), !register)

        val visibility = if (register) View.VISIBLE else View.GONE
        for (id in listOf(
            R.id.auth_first_label, R.id.auth_first,
            R.id.auth_last_label, R.id.auth_last,
            R.id.auth_bio_label, R.id.auth_bio
        )) {
            view.findViewById<View>(id).visibility = visibility
        }

        view.findViewById<TextView>(R.id.auth_subtitle).text =
            if (register) "Впервые в OpenChat?" else "С возвращением!"
        view.findViewById<TextView>(R.id.auth_submit).text =
            if (register) "Создать аккаунт" else "Войти"
    }

    private fun submitAuth(view: View) {
        if (authBusy) return
        val user = view.findViewById<EditText>(R.id.auth_username)
            .text.toString().trim().removePrefix("@").lowercase()
        val password = view.findViewById<EditText>(R.id.auth_password)
            .text.toString()
        val first = view.findViewById<EditText>(R.id.auth_first).text.toString().trim()
        val last = view.findViewById<EditText>(R.id.auth_last).text.toString().trim()
        val bio = view.findViewById<EditText>(R.id.auth_bio).text.toString().trim()

        if (!isValidUsername(user)) {
            setAuthStatus(view, "Некорректный @username: 4–24 символа, латиница/цифры/_, начинается с буквы", true)
            return
        }
        if (password.length < 4) {
            setAuthStatus(view, "Пароль должен быть не короче 4 символов", true)
            return
        }
        if (authMode == "register" && first.isBlank()) {
            setAuthStatus(view, "Укажите имя", true)
            return
        }

        authBusy = true
        view.findViewById<TextView>(R.id.auth_submit).text = "Подключение…"
        setAuthStatus(view, "Подключаемся к серверу…", false)

        val register = authMode == "register"
        val action: (WebSocketNetwork) -> Unit = { net ->
            if (register) net.authRegister(user, password, first, last, bio)
            else net.authLogin(user, password)
        }

        val net = ensureNetwork()
        net.selfUsername = ""
        net.selfFirst = ""
        net.selfLast = ""
        net.selfDesc = ""
        net.authToken = ""
        net.setUrl(wsUrl)

        if (connected) {
            action(net)
        } else {
            pendingAuth = { action(net) }
            net.connect()
        }
    }

    private fun setAuthStatus(view: View, text: String, error: Boolean) {
        val status = view.findViewById<TextView>(R.id.auth_status)
        status.text = text
        status.setTextColor(if (error) Theme.DANGER else palette.textDim)
    }

    private fun onAuthSuccess(result: AuthResult) {
        authBusy = false
        val newUser = result.username.ifBlank { username }
        val switched = username.isNotBlank() &&
            !username.equals(newUser, ignoreCase = true)

        username = newUser
        firstName = result.firstName
        lastName = result.lastName
        description = result.bio
        authToken = result.authToken.ifBlank { authToken }

        prefs.edit()
            .putString("username", username)
            .putString("first", firstName)
            .putString("last", lastName)
            .putString("desc", description)
            .apply()
        securePrefs.edit()
            .putString("auth_token", authToken)
            .putString("auth_username", username)
            .apply()

        if (switched) {
            chats.clear()
            currentPeer = null
            ensureBuiltInChats()
        }

        val net = ensureNetwork()
        applyProfileTo(net)
        net.authToken = authToken
        net.watchUsers(watchedUsers())
        connected = true
        startLan()
        setServerStatus("Подключено: ${net.currentUrl()}")
        persistChats()

        if (currentSection == "auth") {
            showChats(false)
            toast("Вы вошли как @$username")
        } else {
            updateConversationHeader()
            if (currentSection == "chats") {
                chatAdapter?.notifyDataSetChanged()
            }
        }
    }

    private fun onAuthError(code: String, message: String) {
        authBusy = false
        val normalized = code.uppercase()
        val human = when (normalized) {
            "INVALID_CREDENTIALS" -> "Неверный логин или пароль"
            "USERNAME_TAKEN" -> "Этот @username уже занят"
            "WEAK_PASSWORD" -> "Пароль должен быть не короче 4 символов"
            "INVALID_USERNAME" -> "Некорректный @username"
            "INVALID_TOKEN" -> "Сессия истекла — войдите снова"
            "INVALID_REQUEST" -> "Проверьте введённые данные"
            else -> message.ifBlank { "Ошибка авторизации: $code" }
        }

        if (currentSection == "auth") {
            currentScreen?.let { screen ->
                setAuthStatus(screen, human, true)
                screen.findViewById<TextView>(R.id.auth_submit)?.text =
                    if (authMode == "register") "Создать аккаунт" else "Войти"
            }
            return
        }

        if (normalized == "INVALID_TOKEN" || normalized == "INVALID_CREDENTIALS") {
            clearSession(human)
        } else {
            toast(human)
        }
    }

    private fun clearSession(reason: String) {
        authToken = ""
        securePrefs.edit().remove("auth_token").remove("auth_username").apply()
        val net = network
        net?.authToken = ""
        net?.disconnect()
        connected = false
        stopLan()
        bottomNavVisible(false)
        showAuth(false)
        currentScreen?.let { setAuthStatus(it, reason, false) }
    }

    private fun confirmLogout() {
        val dialog = AlertDialog.Builder(this)
            .setTitle("Выход")
            .setMessage("Выйти из аккаунта @$username?\nТокен будет удалён с устройства.")
            .setPositiveButton("Выйти") { _, _ ->
                network?.authLogout()
                clearSession("Вы вышли из аккаунта")
                toast("Вы вышли из аккаунта")
            }
            .setNegativeButton("Отмена", null)
            .show()
        styleDialog(dialog)
    }

    // ---------------------------------------------------------------------
    //  moods / presence / reactions
    // ---------------------------------------------------------------------

    private fun showMoodPicker() {
        val labels = Mood.all.map { "${it.emoji}  ${it.label}" }.toTypedArray()
        val dialog = AlertDialog.Builder(this)
            .setTitle("Статус-настроение")
            .setItems(labels) { _, which ->
                mood = Mood.all[which]
                prefs.edit().putString("mood", mood.key).apply()
                refreshAfterMoodChange()
                toast("Статус: ${mood.emoji} ${mood.label}")
            }
            .setNegativeButton("Отмена", null)
            .show()
        styleDialog(dialog)
    }

    private fun refreshAfterMoodChange() {
        when (currentSection) {
            "chats" -> showChats(false)
            "settings" -> currentScreen?.let { bindSettings(it) }
            else -> updateConversationHeader()
        }
    }

    private fun applyPresence(presence: UserPresence) {
        val user = presence.username
        if (user.isBlank()) return
        val key = user.lowercase()
        if (presence.isOnline) serverOnline.add(key) else serverOnline.remove(key)
        val lanFresh = lanPeers.containsKey(key)
        val effectiveOnline = presence.isOnline || lanFresh
        var changed = false
        for (chat in chats.values) {
            if (chat.isGroup) continue
            if (!chat.peer.equals(user, ignoreCase = true)) continue
            val newLastSeen = if (effectiveOnline) null else presence.lastSeenUtc
            if (chat.online != effectiveOnline || chat.lastSeenUtc != newLastSeen) {
                chat.online = effectiveOnline
                chat.lastSeenUtc = newLastSeen
                changed = true
            }
        }
        if (!changed) return
        persistChats()
        if (currentSection == "conversation" && currentPeer.equals(user, ignoreCase = true)) {
            updateConversationHeader()
        }
        if (currentSection == "chats") chatAdapter?.notifyDataSetChanged()
    }

    private fun applyPeers(list: List<UserPresence>) {
        val online = list.map { it.username.lowercase() }.toSet()
        serverOnline.clear()
        serverOnline.addAll(online)
        val now = System.currentTimeMillis()
        for (chat in chats.values) {
            if (chat.isGroup || chat.isSaved || chat.isBot) continue
            val key = chat.peer.lowercase()
            if (online.contains(key) || lanPeers.containsKey(key)) {
                chat.online = true
                chat.lastSeenUtc = null
            } else if (chat.online) {
                chat.online = false
                if (chat.lastSeenUtc == null) chat.lastSeenUtc = now
            }
        }
        persistChats()
        updateConversationHeader()
        if (currentSection == "chats") chatAdapter?.notifyDataSetChanged()
    }

    private fun applyReactionUpdate(update: ReactionUpdate) {
        if (update.messageId.isBlank()) return
        val chat = if (update.groupId.isNotBlank()) {
            chats["group:" + update.groupId]
        } else {
            currentPeer?.let { chats[it] }?.takeIf { chat ->
                chat.messages.any { it.id == update.messageId }
            } ?: chats.values.firstOrNull { chat -> chat.messages.any { it.id == update.messageId } }
        } ?: return

        val message = chat.messages.firstOrNull { it.id == update.messageId } ?: return
        if (update.reactions.isNotEmpty()) {
            val restored = linkedMapOf<String, MutableList<String>>()
            for ((emoji, users) in update.reactions) {
                val list = mutableListOf<String>()
                for (u in users) {
                    val name = u.trim().removePrefix("@").lowercase()
                    if (name.isNotBlank() && !list.contains(name)) list.add(name)
                }
                if (list.isNotEmpty()) restored[emoji] = list
            }
            message.reactions = restored
        } else if (update.emoji.isNotBlank()) {
            val user = update.username.trim().removePrefix("@").lowercase()
            if (update.action == "remove") {
                message.reactions[update.emoji]?.remove(user)
                if (message.reactions[update.emoji].isNullOrEmpty()) {
                    message.reactions.remove(update.emoji)
                }
            } else {
                for ((emoji, users) in message.reactions) {
                    if (emoji != update.emoji) users.remove(user)
                }
                message.reactions.keys.toList().forEach { emoji ->
                    if (message.reactions[emoji].isNullOrEmpty()) message.reactions.remove(emoji)
                }
                val list = message.reactions.getOrPut(update.emoji) { mutableListOf() }
                if (user.isNotBlank() && !list.contains(user)) list.add(user)
            }
        }

        persistChats()
        if (currentSection == "conversation" && currentPeer == chat.peer) {
            refreshMessages(false)
        }
    }

    private fun toggleReaction(message: Message, emoji: String) {
        val chat = currentPeer?.let { chats[it] } ?: return
        val self = username.trim().removePrefix("@").lowercase()
        if (self.isBlank()) return
        val users = message.reactions[emoji]
        val mine = users?.any { it.equals(self, ignoreCase = true) } == true

        if (mine) {
            users?.removeAll { it.equals(self, ignoreCase = true) }
            if (message.reactions[emoji].isNullOrEmpty()) message.reactions.remove(emoji)
        } else {
            for ((key, list) in message.reactions) {
                if (key != emoji) list.removeAll { it.equals(self, ignoreCase = true) }
            }
            message.reactions.keys.toList().forEach { key ->
                if (message.reactions[key].isNullOrEmpty()) message.reactions.remove(key)
            }
            message.reactions.getOrPut(emoji) { mutableListOf() }.add(self)
        }

        if (chat.peer != SAVED_ID && chat.peer != BOT_ID) {
            val action = if (mine) "remove" else "add"
            if (chat.isGroup) {
                val gid = chat.groupId.ifBlank { chat.peer.removePrefix("group:") }
                network?.sendReaction(message.id, emoji, self, action, null, gid)
                for (member in chat.members) {
                    val u = member.trim().removePrefix("@").lowercase()
                    if (u.isBlank() || u == self) continue
                    network?.sendReaction(message.id, emoji, self, action, u, gid)
                }
            } else {
                network?.sendReaction(message.id, emoji, self, action, chat.peer, null)
            }
        }

        persistChats()
        refreshMessages(false)
    }

    private fun saveProfile(first: String, last: String, desc: String, user: String) {
        val normalized = user.trim().removePrefix("@").lowercase()
        if (username.isBlank()) {
            if (!isValidUsername(normalized)) {
                toast("Некорректный @username: 4–24 символа, латиница/цифры/_, начинается с буквы")
                return
            }
            username = normalized
        } else if (normalized.isNotBlank() && !normalized.equals(username, ignoreCase = true)) {
            toast("Юзернейм задаётся при регистрации и не меняется")
            return
        }
        firstName = first.trim()
        lastName = last.trim()
        description = desc.trim()
        prefs.edit()
            .putString("username", username)
            .putString("first", firstName)
            .putString("last", lastName)
            .putString("desc", description)
            .apply()

        val net = network
        if (net != null) {
            applyProfileTo(net)
            if (connected) net.register()
        } else if (username.isNotBlank()) {
            initNetwork()
        }

        toast("Профиль сохранён")
        if (currentSection == "settings") {
            currentScreen?.let { bindSettings(it) }
        }
        if (currentSection == "chats") showChats(false)
    }

    private fun connectToServer(wsField: EditText) {
        wsUrl = wsField.text.toString().trim().ifBlank { WebSocketNetwork.DEFAULT_SERVER }
        prefs.edit()
            .putString("ws_url", wsUrl)
            .apply()

        if (authToken.isBlank() || username.isBlank()) {
            clearSession("Войдите в аккаунт, чтобы подключиться")
            return
        }
        val net = ensureNetwork()
        applyProfileTo(net)
        net.setUrl(wsUrl)
        net.connect()
        setServerStatus("Подключение к $wsUrl…")
    }

    private fun checkServerReachable() {
        setServerStatus("Проверка сервера…")
        toast("Проверяем доступность сервера…")
        ServerCheck.check(wsUrl) { reachable, millis, detail ->
            runOnUiThread {
                val text = if (reachable) {
                    "Сервер доступен · $millis мс ($detail)"
                } else {
                    "Сервер недоступен · $millis мс ($detail)"
                }
                setServerStatus(text)
                toast(text)
            }
        }
    }

    // ---------------------------------------------------------------------
    //  small helpers
    // ---------------------------------------------------------------------

    private fun isValidUsername(user: String): Boolean =
        Regex("^[a-zA-Z][a-zA-Z0-9_]{3,23}$").matches(user)

    private fun styleDialog(dialog: AlertDialog) {
        try {
            dialog.window?.setBackgroundDrawable(rounded(palette.winBg, 14f))
            dialog.getButton(DialogInterface.BUTTON_POSITIVE)?.setTextColor(palette.accent)
            dialog.getButton(DialogInterface.BUTTON_NEGATIVE)?.setTextColor(palette.textDim)
            dialog.getButton(DialogInterface.BUTTON_NEUTRAL)?.setTextColor(palette.accent)
        } catch (_: Exception) {
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    @Suppress("DEPRECATION")
    private fun vibrate() {
        try {
            val vibrator = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            vibrator?.vibrate(60)
        } catch (_: Exception) {
        }
    }
}
