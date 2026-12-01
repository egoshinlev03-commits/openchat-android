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
import android.graphics.Color
import android.graphics.Typeface
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Vibrator
import android.provider.OpenableColumns
import android.util.Base64
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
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
import com.google.gson.Gson
import java.io.File
import java.util.UUID

/** Built-in "Saved Messages" chat, same as the PC build's «Избранное». */
private const val SAVED_ID = "saved"

/** Built-in demo bot chat, same as the PC build's «OpenChat Бот». */
private const val BOT_ID = "bot"
private const val BOT_NAME = "OpenChat Бот"

class MainActivity : AppCompatActivity() {

    // ---------------------------------------------------------------------
    //  state
    // ---------------------------------------------------------------------

    private lateinit var prefs: SharedPreferences
    private val gson = Gson()

    private var palette: Palette = Theme.dark
    private var themeKey = "dark"
    private var soundName = Sounds.DEFAULT

    private var username = ""
    private var firstName = ""
    private var lastName = ""
    private var description = ""
    private var selfId = ""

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

        showChats(false)
        val restoredSection = savedInstanceState?.getString("section")
        val restoredPeer = savedInstanceState?.getString("peer")
        if (restoredSection == "settings") {
            showSettings(false)
        } else if (restoredSection == "conversation" && restoredPeer != null && restoredPeer.isNotBlank()) {
            openConversation(restoredPeer)
        }
        if (username.isBlank()) promptUsername() else initNetwork()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("section", currentSection)
        outState.putString("peer", currentPeer)
    }

    override fun onDestroy() {
        super.onDestroy()
        cancelRecording()
        try {
            player?.release()
        } catch (_: Exception) {
        }
        player = null
        network?.disconnect()
    }

    override fun onPause() {
        super.onPause()
        if (recording) cancelRecording()
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        when (currentSection) {
            "conversation" -> showChats()
            "settings" -> showChats()
            else -> super.onBackPressed()
        }
    }

    // ---------------------------------------------------------------------
    //  settings / persistence
    // ---------------------------------------------------------------------

    private fun loadSettings() {
        themeKey = prefs.getString("theme", "dark") ?: "dark"
        soundName = prefs.getString("sound", Sounds.DEFAULT) ?: Sounds.DEFAULT
        username = prefs.getString("username", "") ?: ""
        firstName = prefs.getString("first", "") ?: ""
        lastName = prefs.getString("last", "") ?: ""
        description = prefs.getString("desc", "") ?: ""
        selfId = prefs.getString("self_id", "") ?: ""
        wsUrl = prefs.getString("ws_url", WebSocketNetwork.DEFAULT_SERVER)
            ?: WebSocketNetwork.DEFAULT_SERVER

        if (selfId.isBlank()) {
            selfId = UUID.randomUUID().toString().replace("-", "")
            prefs.edit().putString("self_id", selfId).apply()
        }
        loadChats()
    }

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
                        if (chat.peer.isBlank()) continue
                        if (chat.messages == null) chat.messages = mutableListOf()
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
                    copy.unread = chat.unread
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
    }

    private fun ensureNetwork(): WebSocketNetwork {
        val existing = network
        if (existing != null) return existing
        val net = WebSocketNetwork(wsUrl)
        net.onLog = { log -> runOnUiThread { setServerStatus(log) } }
        net.onConnected = {
            runOnUiThread {
                connected = true
                setServerStatus("Подключено: ${net.currentUrl()}")
                updateConversationHeader()
                pendingCheckUser?.let { user ->
                    pendingCheckUser = null
                    net.checkUser(user)
                }
            }
        }
        net.onDisconnected = {
            runOnUiThread {
                connected = false
                for (chat in chats.values) chat.online = false
                setServerStatus("Не подключено")
                updateConversationHeader()
            }
        }
        net.onMessage = { message -> runOnUiThread { onIncoming(message) } }
        net.onUserChecked = { user, exists, online ->
            runOnUiThread { onUserChecked(user, exists, online) }
        }
        net.onDeleted = { id -> runOnUiThread { onRemoteDelete(id) } }
        net.onError = { code ->
            runOnUiThread {
                toast(
                    when (code) {
                        "recipient_offline" -> "Собеседник не в сети — сообщение не доставлено"
                        "invalid_username" -> "Некорректный @username"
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
        if (username.isBlank()) return
        val net = ensureNetwork()
        applyProfileTo(net)
        net.setUrl(wsUrl)
        net.connect()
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
        currentSection = "chats"
        replyTarget = null
        bottomNavVisible(true)

        val view = inflateScreen(R.layout.screen_chats)
        view.setBackgroundColor(palette.sidebarBg)
        view.findViewById<View>(R.id.chats_header).setBackgroundColor(palette.sidebarBg)

        view.findViewById<FrameLayout>(R.id.self_avatar).bindAvatar(selfName(), 20f)
        view.findViewById<FrameLayout>(R.id.self_avatar).setOnClickListener { showSettings() }

        val name = view.findViewById<TextView>(R.id.self_name)
        name.text = selfName()
        name.setTextColor(palette.textMain)
        name.setOnClickListener { showSettings() }

        val handle = view.findViewById<TextView>(R.id.self_handle)
        handle.text = if (username.isNotBlank()) "@$username" else "профиль не заполнен"
        handle.setTextColor(palette.accent)

        val myProfile = view.findViewById<TextView>(R.id.btn_my_profile)
        myProfile.setTextColor(palette.accent)
        Animations.attachPress(myProfile)
        myProfile.setOnClickListener { showSettings() }

        val addPeer = view.findViewById<TextView>(R.id.btn_add_peer)
        addPeer.setTextColor(palette.accent)
        Animations.attachPress(addPeer)
        addPeer.setOnClickListener { showAddPeerDialog() }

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
        root.findViewById<FrameLayout>(R.id.profile_avatar).bindAvatar(selfName(), 20f)
        val profileName = root.findViewById<TextView>(R.id.profile_name)
        profileName.text = selfName()
        profileName.setTextColor(p.textMain)
        val profileHandle = root.findViewById<TextView>(R.id.profile_handle)
        profileHandle.text = if (username.isNotBlank()) "@$username" else "@username"
        profileHandle.setTextColor(p.accent)

        val first = root.findViewById<EditText>(R.id.field_first)
        val last = root.findViewById<EditText>(R.id.field_last)
        val user = root.findViewById<EditText>(R.id.field_username)
        val desc = root.findViewById<EditText>(R.id.field_desc)
        first.setText(firstName)
        last.setText(lastName)
        user.setText(username)
        desc.setText(description)
        for (field in listOf(first, last, user, desc)) styleField(field)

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
        currentPeer = peer
        currentSection = "conversation"
        replyTarget = null
        persistChats()
        bottomNavVisible(false)

        val view = inflateScreen(R.layout.screen_conversation)
        view.setBackgroundColor(palette.chatBg)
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
            setBackgroundColor(palette.chatBg)
            divider = null
            emptyView = empty
        }

        val messageListAdapter = MessageAdapter(this).apply {
            palette = this@MainActivity.palette
            onAction = { m -> showMessageMenu(m) }
            onOpenAttachment = { m -> openAttachment(m) }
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
        val subtitle = StringBuilder("@$peer")
        if (chat.description.isNotBlank()) subtitle.append(" · ").append(chat.description)
        subtitle.append(if (chat.online) " · в сети" else " · не в сети")
        convSubtitle?.text = subtitle.toString()
        convAvatar?.bindAvatar(chat.title.ifBlank { peer }, 16f)
    }

    private fun refreshMessages(animateLast: Boolean) {
        val peer = currentPeer ?: return
        val chat = chats[peer] ?: return
        if (animateLast) messageAdapter?.animateId = chat.messages.lastOrNull()?.id
        messageAdapter?.items = chat.messages.toList()
        messageList?.post {
            val count = messageList?.adapter?.count ?: 0
            if (count > 0) messageList?.setSelection(count - 1)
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

        val meta = currentReplyMeta()
        val message = Message(
            chatId = peer,
            sender = selfName(),
            senderId = username,
            text = text,
            outgoing = true
        )
        appendReply(message)
        if (peer != SAVED_ID && peer != BOT_ID) {
            val sent = network?.sendMessage(peer, text, meta, message.id) ?: false
            if (!sent) toast("Нет соединения с сервером — сообщение сохранено локально")
        }

        inputBox?.setText("")
        addOutgoing(message)
        clearReply()
        if (peer == BOT_ID) scheduleBotReply(text)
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
        val peer = message.senderId.ifBlank { message.sender }
        if (peer.isBlank() || peer == SAVED_ID || peer == BOT_ID) return
        message.senderId = peer
        message.chatId = peer

        val chat = chats.getOrPut(peer) {
            ChatData().also { created -> created.peer = peer }
        }
        if (message.sender.isNotBlank()) chat.title = message.sender
        if (!message.senderDescription.isNullOrBlank()) chat.description = message.senderDescription!!
        chat.online = true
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
                "🗑  Удалить"
            )
        } else {
            arrayOf(
                "↩  Ответить",
                "➦  Переслать",
                "📋  Копировать",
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
                    3 -> {
                        if (localOnly) deleteMessage(message, remote = false)
                        else confirmDeleteMessage(message, remote = false)
                    }
                    4 -> confirmDeleteMessage(message, remote = true)
                }
            }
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
        chats[peer]?.messages?.removeAll { it.id == message.id }
        if (remote && peer.isNotBlank() && peer != SAVED_ID && peer != BOT_ID) network?.sendDelete(peer, message.id)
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
            outgoing = true,
            kind = source.kind,
            fileName = source.fileName,
            fileSize = source.fileSize,
            voiceSeconds = source.voiceSeconds,
            forwardedFrom = forwardedFrom,
            forwardedFromChat = sourceChatTitle
        )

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
                if (target != SAVED_ID && target != BOT_ID) network?.sendFile(target, file, meta, copy.id)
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
                if (target != SAVED_ID && target != BOT_ID) network?.sendVoice(target, file, source.voiceSeconds, meta, copy.id)
            }
            else -> {
                copy.text = source.text
                if (target != SAVED_ID && target != BOT_ID) network?.sendMessage(target, source.text, meta, copy.id)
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
        val body = StringBuilder("@").append(peer)
        if (chat.description.isNotBlank()) body.append("\n\n").append(chat.description)
        body.append("\n\n").append(if (chat.online) "в сети" else "не в сети")
        val dialog = AlertDialog.Builder(this)
            .setTitle(chat.title.ifBlank { "@$peer" })
            .setMessage(body.toString())
            .setPositiveButton("Закрыть", null)
            .show()
        styleDialog(dialog)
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
            val originalName = queryName(uri) ?: "file_${System.currentTimeMillis()}"
            val dir = File(filesDir, "sent").apply { mkdirs() }
            val safeName = originalName.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val file = File(dir, "${System.currentTimeMillis()}_$safeName")
            contentResolver.openInputStream(uri)?.use { input ->
                file.outputStream().use { output -> input.copyTo(output) }
            }
            if (!file.exists() || file.length() == 0L) {
                toast("Не удалось прочитать файл")
                return
            }
            if (file.length() > 12L * 1024 * 1024) {
                toast("Файл больше 12 МБ — сервер может его не принять")
            }
            val mime = contentResolver.getType(uri)
            val meta = currentReplyMeta()

            val message = Message(
                chatId = peer,
                sender = selfName(),
                senderId = username,
                outgoing = true,
                kind = "file",
                fileName = originalName,
                filePath = file.absolutePath,
                mime = mime,
                fileSize = file.length(),
                downloaded = true
            )
            appendReply(message)
            if (peer != SAVED_ID && peer != BOT_ID) network?.sendFile(peer, file, meta, message.id)
            addOutgoing(message)
            clearReply()
            if (peer == BOT_ID) scheduleBotText("Получил файл: ${originalName}")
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

    private fun playVoice(message: Message) {
        val file = ensureLocalFile(message)
        if (file == null) {
            toast("Голосовое недоступно")
            return
        }
        try {
            player?.release()
            val mp = MediaPlayer()
            mp.setDataSource(file.absolutePath)
            mp.prepare()
            mp.setOnCompletionListener {
                it.release()
                if (player === it) player = null
            }
            mp.start()
            player = mp
        } catch (e: Exception) {
            toast("Не удалось воспроизвести: ${e.message}")
        }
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
        if (peer != SAVED_ID && peer != BOT_ID) network?.sendVoice(peer, file, seconds, meta, message.id)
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

    private fun onUserChecked(user: String, exists: Boolean, online: Boolean) {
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
        persistChats()
        openConversation(user)
        toast(if (online) "@$user в сети" else "@$user не в сети")
    }

    private fun promptUsername() {
        val input = EditText(this).apply {
            hint = "например, ivan_petrov"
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
            .setTitle("Ваш @username")
            .setMessage("5–32 символа: латиница, цифры и _. Начинается с буквы.")
            .setView(wrapper)
            .setCancelable(false)
            .setPositiveButton("Сохранить") { _, _ ->
                val user = input.text.toString().trim().removePrefix("@").lowercase()
                if (!isValidUsername(user)) {
                    toast("Некорректный @username")
                    input.post { promptUsername() }
                    return@setPositiveButton
                }
                username = user
                prefs.edit().putString("username", user).apply()
                showChats(false)
                initNetwork()
            }
            .create()
        dialog.show()
        styleDialog(dialog)
    }

    private fun saveProfile(first: String, last: String, desc: String, user: String) {
        val normalized = user.trim().removePrefix("@").lowercase()
        if (!isValidUsername(normalized)) {
            toast("Некорректный @username: 5–32 символа, латиница/цифры/_, начинается с буквы")
            return
        }
        username = normalized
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

        if (username.isBlank()) {
            promptUsername()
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
        Regex("^[a-zA-Z][a-zA-Z0-9_]{4,31}$").matches(user)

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
