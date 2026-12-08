package com.opencchat.app

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.util.Base64
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A device discovered on the local network via the UDP presence beacon.
 * Mirrors PeerInfo in OpenChat/Net.cs.
 */
data class LanPeer(
    val id: String,
    var name: String = "",
    var ip: String = "",
    var port: Int = 0,
    var firstName: String = "",
    var lastName: String = "",
    var description: String = "",
    var username: String = "",
    var lastSeen: Long = System.currentTimeMillis()
) {
    fun displayName(): String {
        val composed = listOf(firstName, lastName).filter { it.isNotBlank() }.joinToString(" ")
        return composed.ifBlank { name.ifBlank { username.ifBlank { "Пользователь" } } }
    }
}

/**
 * LAN transport compatible with the desktop OpenChat/Net.cs:
 *  - UDP broadcast presence on port 45678 every 2 seconds;
 *  - line-delimited JSON over TCP (one JSON object per line);
 *  - text / file / voice / group_create / delete packets.
 *
 * Peers expire after 30 seconds without a fresh presence packet, which keeps
 * the radar in sync with the "LAN presence is valid for 30s" rule of the PC app.
 */
class LanNetwork(
    context: Context,
    private var selfId: String,
    private var selfName: String,
    private var selfUsername: String,
    private var selfFirst: String,
    private var selfLast: String,
    private var selfDesc: String
) {

    companion object {
        const val DISCOVERY_PORT = 45678
        private const val PRESENCE_EVERY_MS = 2000L
        private const val PEER_TTL_MS = 30000L
        private const val MAX_LAN_FILE = 8 * 1024 * 1024
    }

    var onPeers: ((List<LanPeer>) -> Unit)? = null
    var onMessage: ((Message) -> Unit)? = null
    var onDeleted: ((String) -> Unit)? = null
    var onLog: ((String) -> Unit)? = null

    private val appContext = context.applicationContext
    private val gson = Gson()
    private val main = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    private val peers = LinkedHashMap<String, LanPeer>()

    private var tcpServer: ServerSocket? = null
    private var receiveSocket: DatagramSocket? = null
    private var sendSocket: DatagramSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    @Volatile private var tcpPort = 0

    // ------------------------------------------------------------------
    //  lifecycle
    // ------------------------------------------------------------------

    fun start() {
        if (!running.compareAndSet(false, true)) return

        if (selfId.isBlank()) selfId = UUID.randomUUID().toString().replace("-", "")

        acquireMulticastLock()

        daemon("lan-accept") { openAndAccept() }
        daemon("lan-udp") { receiveLoop() }
        daemon("lan-presence") { presenceLoop() }
        daemon("lan-reaper") { reapLoop() }
    }

    private fun openAndAccept() {
        try {
            tcpServer = ServerSocket(0)
            tcpPort = tcpServer?.localPort ?: 0
        } catch (e: Exception) {
            onLog?.invoke("LAN: не удалось открыть порт — ${e.message}")
        }
        acceptLoop()
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        try { tcpServer?.close() } catch (_: Exception) { }
        try { receiveSocket?.close() } catch (_: Exception) { }
        try { sendSocket?.close() } catch (_: Exception) { }
        try { multicastLock?.release() } catch (_: Exception) { }
        tcpServer = null
        receiveSocket = null
        sendSocket = null
        multicastLock = null
        main.post {
            peers.clear()
            emitPeers()
        }
    }

    fun updateProfile(
        name: String,
        first: String,
        last: String,
        desc: String,
        username: String
    ) {
        selfName = name
        selfFirst = first
        selfLast = last
        selfDesc = desc
        selfUsername = username.removePrefix("@").lowercase()
        daemon("lan-presence-once") { sendPresence() }
    }

    fun isRunning(): Boolean = running.get()

    fun peersSnapshot(): List<LanPeer> = peers.values.toList()

    fun peerByName(username: String): LanPeer? {
        val u = username.trim().removePrefix("@").lowercase()
        if (u.isBlank()) return null
        return peers.values.firstOrNull { it.username.equals(u, ignoreCase = true) }
    }

    // ------------------------------------------------------------------
    //  presence (UDP)
    // ------------------------------------------------------------------

    private fun presenceLoop() {
        while (running.get()) {
            try {
                sendPresence()
            } catch (_: Exception) {
            }
            sleep(PRESENCE_EVERY_MS)
        }
    }

    private fun sendPresence() {
        if (!running.get() || tcpPort <= 0) return
        val packet = JsonObject().apply {
            addProperty("type", "presence")
            addProperty("id", selfId)
            addProperty("name", selfName.ifBlank { selfUsername })
            addProperty("port", tcpPort)
            addProperty("first", selfFirst)
            addProperty("last", selfLast)
            addProperty("desc", selfDesc)
            addProperty("username", selfUsername)
        }
        val bytes = packet.toString().toByteArray(Charsets.UTF_8)
        val socket = ensureSendSocket() ?: return
        for (target in discoveryTargets()) {
            try {
                socket.send(DatagramPacket(bytes, bytes.size, target, DISCOVERY_PORT))
            } catch (_: Exception) {
            }
        }
    }

    private fun ensureSendSocket(): DatagramSocket? {
        val current = sendSocket
        if (current != null && !current.isClosed) return current
        return try {
            val created = DatagramSocket().apply { broadcast = true }
            sendSocket = created
            created
        } catch (e: Exception) {
            onLog?.invoke("LAN: UDP недоступен — ${e.message}")
            null
        }
    }

    private fun receiveLoop() {
        val socket = try {
            DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                bind(InetSocketAddress(DISCOVERY_PORT))
            }
        } catch (e: Exception) {
            onLog?.invoke("LAN-радар: порт ${DISCOVERY_PORT} занят — ${e.message}")
            null
        }
        receiveSocket = socket ?: return

        val buffer = ByteArray(65536)
        while (running.get()) {
            try {
                val packet = DatagramPacket(buffer, buffer.size)
                socket!!.receive(packet)
                val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                val ip = packet.address?.hostAddress ?: ""
                handlePresence(text, ip)
            } catch (_: Exception) {
                if (!running.get()) break
            }
        }
    }

    private fun handlePresence(text: String, ip: String) {
        val obj = try {
            JsonParser.parseString(text).asJsonObject
        } catch (_: Exception) {
            return
        }
        if (obj.strVal("type") != "presence") return
        val id = obj.strVal("id")
        if (id.isBlank() || id == selfId) return
        val port = obj.intVal("port")
        if (port <= 0) return

        val username = obj.strVal("username").removePrefix("@").lowercase()
        val name = obj.strVal("name")
        val first = obj.strVal("first")
        val last = obj.strVal("last")
        val desc = obj.strVal("desc")
        val now = System.currentTimeMillis()

        main.post {
            val existing = peers[id]
            if (existing == null) {
                peers[id] = LanPeer(
                    id = id,
                    name = name,
                    ip = ip,
                    port = port,
                    firstName = first,
                    lastName = last,
                    description = desc,
                    username = username,
                    lastSeen = now
                )
            } else {
                existing.name = name
                existing.ip = ip
                existing.port = port
                existing.firstName = first
                existing.lastName = last
                existing.description = desc
                existing.username = username
                existing.lastSeen = now
            }
            emitPeers()
        }
    }

    private fun reapLoop() {
        while (running.get()) {
            sleep(5000L)
            val cutoff = System.currentTimeMillis() - PEER_TTL_MS
            main.post {
                val stale = peers.values.filter { it.lastSeen < cutoff }.map { it.id }
                if (stale.isNotEmpty()) {
                    for (id in stale) peers.remove(id)
                    emitPeers()
                }
            }
        }
    }

    private fun emitPeers() {
        val snapshot = peers.values
            .sortedBy { it.displayName().lowercase() }
            .toList()
        onPeers?.invoke(snapshot)
    }

    private fun discoveryTargets(): List<InetAddress> {
        val targets = ArrayList<InetAddress>()
        try {
            targets.add(InetAddress.getByName("255.255.255.255"))
        } catch (_: Exception) {
        }
        try {
            targets.add(InetAddress.getByName("127.0.0.1"))
        } catch (_: Exception) {
        }
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return targets
            while (interfaces.hasMoreElements()) {
                val ni = interfaces.nextElement()
                if (!ni.isUp || ni.isLoopback) continue
                val addresses = try { ni.interfaceAddresses } catch (_: Exception) { null } ?: continue
                for (address in addresses) {
                    val broadcast = address.broadcast ?: continue
                    if (!targets.contains(broadcast)) targets.add(broadcast)
                }
            }
        } catch (_: Exception) {
        }
        return targets
    }

    // ------------------------------------------------------------------
    //  TCP server (incoming packets)
    // ------------------------------------------------------------------

    private fun acceptLoop() {
        while (running.get()) {
            val server = tcpServer ?: break
            try {
                val client = server.accept()
                daemon("lan-client") { handleClient(client) }
            } catch (_: Exception) {
                if (!running.get()) break
            }
        }
    }

    private fun handleClient(client: Socket) {
        try {
            val remoteIp = try { client.inetAddress?.hostAddress } catch (_: Exception) { null }
            val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.UTF_8))
            reader.use { input ->
                while (running.get()) {
                    val line = input.readLine() ?: break
                    if (line.isBlank()) continue
                    try {
                        handleLine(line, remoteIp)
                    } catch (_: Exception) {
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            try { client.close() } catch (_: Exception) { }
        }
    }

    private fun handleLine(line: String, remoteIp: String?) {
        val obj = try {
            JsonParser.parseString(line).asJsonObject
        } catch (_: Exception) {
            return
        }
        val type = obj.strVal("type")

        if (type == "delete") {
            val messageId = obj.strVal("messageId").ifBlank { obj.strVal("id") }
            if (messageId.isNotBlank()) main.post { onDeleted?.invoke(messageId) }
            return
        }
        if (type != "msg" && type != "file" && type != "voice" && type != "group_create") return

        val fromUsername = obj.strVal("username").removePrefix("@").lowercase()
        val fromId = obj.strVal("fromId")
        val groupId = obj.strVal("groupId")
        val chatId = if (groupId.isNotBlank()) "group:$groupId" else fromUsername.ifBlank { fromId }
        val sender = listOf(obj.strVal("first"), obj.strVal("last"))
            .filter { it.isNotBlank() }
            .joinToString(" ")
            .ifBlank { obj.strVal("fromName") }

        val kind = when (type) {
            "file" -> "file"
            "voice" -> "voice"
            "group_create" -> "group_create"
            else -> "text"
        }
        val payload = obj.strVal("data").ifBlank { obj.strVal("dataBase64") }

        val message = Message(
            id = obj.strVal("id").ifBlank { UUID.randomUUID().toString().replace("-", "") },
            chatId = chatId,
            sender = sender,
            senderId = fromId,
            senderUsername = fromUsername,
            senderDescription = obj.strVal("desc").takeIf { it.isNotBlank() },
            text = obj.strVal("text").ifBlank { obj.strVal("caption") },
            time = System.currentTimeMillis(),
            outgoing = false,
            kind = kind,
            fileName = obj.strVal("filename").takeIf { it.isNotBlank() },
            mime = obj.strVal("mime").takeIf { it.isNotBlank() },
            mediaType = obj.strVal("mediaType").takeIf { it.isNotBlank() },
            fileSize = obj.longVal("size"),
            voiceSeconds = obj.dblVal("seconds"),
            pendingDataBase64 = payload.takeIf { it.isNotBlank() },
            replyToId = obj.strVal("replyToId").takeIf { it.isNotBlank() },
            replyToSender = obj.strVal("replyToSender").takeIf { it.isNotBlank() },
            replyToText = obj.strVal("replyToText").takeIf { it.isNotBlank() },
            forwardedFrom = obj.strVal("forwardedFrom").takeIf { it.isNotBlank() },
            forwardedFromChat = obj.strVal("forwardedFromChat").takeIf { it.isNotBlank() },
            groupId = groupId,
            groupName = obj.strVal("groupName"),
            groupOwner = obj.strVal("groupOwner"),
            groupMembersCsv = obj.strVal("groupMembers")
        )

        if (obj.has("linkPreview") && !obj.get("linkPreview").isJsonNull) {
            try {
                message.linkPreview = gson.fromJson(obj.get("linkPreview"), LinkPreviewData::class.java)
            } catch (_: Exception) {
            }
        }

        if (remoteIp != null && message.senderId.isBlank()) message.senderId = remoteIp
        main.post { onMessage?.invoke(message) }
    }

    // ------------------------------------------------------------------
    //  outgoing packets (TCP)
    // ------------------------------------------------------------------

    fun sendText(
        peer: LanPeer?,
        text: String,
        meta: MessageMeta? = null,
        messageId: String? = null,
        preview: LinkPreviewData? = null
    ): Boolean {
        if (peer == null) return false
        val packet = base()
        packet.addProperty("type", "msg")
        packet.addProperty("text", text)
        applyMeta(packet, meta, messageId)
        if (preview != null && preview.hasContent) packet.add("linkPreview", gson.toJsonTree(preview))
        return sendAsync(peer, packet)
    }

    fun sendFile(
        peer: LanPeer?,
        file: File,
        meta: MessageMeta? = null,
        messageId: String? = null,
        mimeOverride: String? = null
    ): Boolean {
        if (peer == null || !file.exists()) return false
        if (file.length() > MAX_LAN_FILE) return false
        val mime = mimeOverride?.takeIf { it.isNotBlank() } ?: guessMime(file.name)
        daemon("lan-send-file") {
            try {
                val bytes = file.readBytes()
                val packet = base()
                packet.addProperty("type", "file")
                packet.addProperty("filename", file.name)
                packet.addProperty("mime", mime)
                packet.addProperty("size", bytes.size.toLong())
                packet.addProperty("mediaType", if (mime.startsWith("image/", true)) "image" else "file")
                applyMeta(packet, meta, messageId)
                packet.addProperty("data", Base64.encodeToString(bytes, Base64.NO_WRAP))
                sendNow(peer, packet.toString())
            } catch (e: Exception) {
                onLog?.invoke("LAN: файл не отправлен — ${e.message}")
            }
        }
        return true
    }

    fun sendVoice(
        peer: LanPeer?,
        file: File,
        seconds: Double,
        meta: MessageMeta? = null,
        messageId: String? = null
    ): Boolean {
        if (peer == null || !file.exists()) return false
        if (file.length() > MAX_LAN_FILE) return false
        daemon("lan-send-voice") {
            try {
                val bytes = file.readBytes()
                val packet = base()
                packet.addProperty("type", "voice")
                packet.addProperty("filename", file.name)
                packet.addProperty("mime", "audio/mp4")
                packet.addProperty("size", bytes.size.toLong())
                packet.addProperty("seconds", seconds)
                applyMeta(packet, meta, messageId)
                packet.addProperty("data", Base64.encodeToString(bytes, Base64.NO_WRAP))
                sendNow(peer, packet.toString())
            } catch (e: Exception) {
                onLog?.invoke("LAN: голосовое не отправлено — ${e.message}")
            }
        }
        return true
    }

    fun sendDelete(peer: LanPeer?, messageId: String): Boolean {
        if (peer == null || messageId.isBlank()) return false
        val packet = base()
        packet.addProperty("type", "delete")
        packet.addProperty("messageId", messageId)
        packet.addProperty("to", peer.username)
        return sendAsync(peer, packet)
    }

    fun sendGroupCreate(
        peer: LanPeer?,
        groupId: String,
        groupName: String,
        groupOwner: String,
        groupMembersCsv: String,
        messageId: String? = null
    ): Boolean {
        if (peer == null || groupId.isBlank()) return false
        val meta = MessageMeta(
            groupId = groupId,
            groupName = groupName,
            groupOwner = groupOwner,
            groupMembersCsv = groupMembersCsv
        )
        val packet = base()
        packet.addProperty("type", "group_create")
        packet.addProperty("text", groupName)
        applyMeta(packet, meta, messageId)
        return sendAsync(peer, packet)
    }

    private fun base(): JsonObject = JsonObject().apply {
        addProperty("fromId", selfId)
        addProperty("fromName", selfName.ifBlank { selfUsername })
        addProperty("first", selfFirst)
        addProperty("last", selfLast)
        addProperty("desc", selfDesc)
        addProperty("username", selfUsername)
        addProperty("myPort", tcpPort)
    }

    private fun applyMeta(packet: JsonObject, meta: MessageMeta?, messageId: String?) {
        if (!messageId.isNullOrBlank()) packet.addProperty("id", messageId)
        if (meta == null) return
        if (!meta.replyToId.isNullOrBlank()) packet.addProperty("replyToId", meta.replyToId)
        if (!meta.replyToSender.isNullOrBlank()) packet.addProperty("replyToSender", meta.replyToSender)
        if (!meta.replyToText.isNullOrBlank()) packet.addProperty("replyToText", meta.replyToText)
        if (!meta.forwardedFrom.isNullOrBlank()) packet.addProperty("forwardedFrom", meta.forwardedFrom)
        if (!meta.forwardedFromChat.isNullOrBlank()) packet.addProperty("forwardedFromChat", meta.forwardedFromChat)
        if (!meta.caption.isNullOrBlank()) {
            packet.addProperty("text", meta.caption)
            packet.addProperty("caption", meta.caption)
        }
        if (!meta.groupId.isNullOrBlank()) {
            packet.addProperty("groupId", meta.groupId)
            packet.addProperty("groupName", meta.groupName ?: "")
            packet.addProperty("groupOwner", meta.groupOwner ?: "")
            packet.addProperty("groupMembers", meta.groupMembersCsv ?: "")
        }
        val preview = meta.linkPreview
        if (preview != null && preview.hasContent) packet.add("linkPreview", gson.toJsonTree(preview))
    }

    private fun sendAsync(peer: LanPeer, packet: JsonObject): Boolean {
        if (peer.port <= 0 || peer.ip.isBlank()) return false
        val json = packet.toString()
        daemon("lan-send") { sendNow(peer, json) }
        return true
    }

    private fun sendNow(peer: LanPeer, json: String) {
        try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(peer.ip, peer.port), 6000)
                socket.soTimeout = 6000
                OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8).use { writer ->
                    writer.write(json)
                    writer.write("\n")
                    writer.flush()
                }
            }
        } catch (e: Exception) {
            onLog?.invoke("LAN: не удалось отправить — ${e.message}")
        }
    }

    // ------------------------------------------------------------------
    //  helpers
    // ------------------------------------------------------------------

    private fun acquireMulticastLock() {
        try {
            val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            val lock = wifi.createMulticastLock("opencchat-lan") ?: return
            lock.setReferenceCounted(false)
            lock.acquire()
            multicastLock = lock
        } catch (_: Exception) {
        }
    }

    private fun daemon(name: String, block: () -> Unit) {
        val thread = Thread(Runnable { block() }, name)
        thread.isDaemon = true
        thread.start()
    }

    private fun sleep(millis: Long) {
        try {
            Thread.sleep(millis)
        } catch (_: InterruptedException) {
        }
    }

    private fun guessMime(name: String): String {
        return when (name.substringAfterLast('.', "").lowercase()) {
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "bmp" -> "image/bmp"
            "webp" -> "image/webp"
            "txt" -> "text/plain"
            "pdf" -> "application/pdf"
            "zip" -> "application/zip"
            "mp3" -> "audio/mpeg"
            "wav" -> "audio/wav"
            "m4a", "mp4" -> "audio/mp4"
            else -> "application/octet-stream"
        }
    }
}

// ---------------------------------------------------------------------------
//  Small Gson helpers shared by the LAN parser.
// ---------------------------------------------------------------------------

private fun JsonObject.strVal(name: String): String {
    return try {
        if (has(name) && !get(name).isJsonNull) get(name).asString else ""
    } catch (_: Exception) {
        ""
    }
}

private fun JsonObject.intVal(name: String): Int {
    return try {
        if (has(name) && !get(name).isJsonNull) get(name).asInt else 0
    } catch (_: Exception) {
        0
    }
}

private fun JsonObject.longVal(name: String): Long {
    return try {
        if (has(name) && !get(name).isJsonNull) get(name).asLong else 0L
    } catch (_: Exception) {
        0L
    }
}

private fun JsonObject.dblVal(name: String): Double {
    return try {
        if (has(name) && !get(name).isJsonNull) get(name).asDouble else 0.0
    } catch (_: Exception) {
        0.0
    }
}
