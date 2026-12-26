package com.debris.network

import android.Manifest
import android.content.*
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File
import com.debris.network.ble.BleMeshService
import com.debris.network.core.ChatStore
import com.debris.network.core.ContactStore
import com.debris.network.core.DebrisNative
import com.debris.network.core.IdentityStore
import com.debris.network.ui.ChatLine
import com.debris.network.ui.SendTarget
import com.debris.network.ui.TerminalChatScreen
import java.text.SimpleDateFormat
import java.util.*

class MainActivity : ComponentActivity() {
    private val timeFmt = SimpleDateFormat("HH:mm", Locale.US)

    private var meshService: BleMeshService? = null
    private var localFpHex by mutableStateOf("--------")
    private var localNickname by mutableStateOf("")
    private val messages = mutableStateListOf<ChatLine>()
    private val savedGroups = mutableStateListOf<ChatStore.SavedGroup>()
    private val savedContacts = mutableListOf<ContactStore.SavedContact>()
    private val verifiedPeers = mutableStateListOf<BleMeshService.VerifiedPeer>()
    private var sendTarget by mutableStateOf<SendTarget>(SendTarget.MeshBroadcast)
    private var peerCount by mutableIntStateOf(0)
    private var batteryTier by mutableStateOf("NORM")

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val svc = (service as BleMeshService.LocalBinder).service()
            meshService = svc
            svc.onPeerCountChanged = { count -> runOnUiThread { peerCount = count } }
            svc.onBatteryTierChanged = { tier -> runOnUiThread { batteryTier = tier } }
            svc.onVerifiedPeersChanged = { peers ->
                runOnUiThread { refreshPeerList(peers) }
            }
            svc.onMessageDelivered = { msg ->
                runOnUiThread {
                    val savedAlias = savedContacts.firstOrNull { it.fpHex == msg.senderHex }?.alias.orEmpty()
                    val peerNick = verifiedPeers.firstOrNull { it.fpHex == msg.senderHex }?.nickname.orEmpty()
                    val resolvedName = savedAlias.ifBlank { peerNick }
                    val displaySender = if (resolvedName.isNotBlank()) {
                        "$resolvedName#${msg.senderHex.take(4)}"
                    } else {
                        msg.senderHex.take(8)
                    }
                    appendMessage(
                        ChatLine(
                            id = "${msg.senderHex}-${msg.timestampSec}-${messages.size}",
                            timestamp = timeFmt.format(Date(msg.timestampSec * 1000L)),
                            senderHex = displaySender,
                            text = msg.text,
                            hops = msg.hops,
                            isSelf = false,
                            isDm = msg.isDm,
                            groupChannel = msg.groupChannel
                        )
                    )
                }
            }
            svc.startMesh()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            meshService = null
        }
    }

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val bleGranted = requiredBlePermissions().all { grants[it] == true || hasPermission(it) }
        if (bleGranted) {
            startAndBindMesh()
        } else {
            appendMessage(
                ChatLine(
                    id = "sys-perm-denied",
                    timestamp = timeFmt.format(Date()),
                    senderHex = "SYSTEM",
                    text = "BLE permissions denied; mesh radio disabled.",
                    hops = 0,
                    isSelf = true
                )
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val savedSeeds = IdentityStore.loadSeeds(this)
        localFpHex = DebrisNative.initOrLoadIdentity(savedSeeds)
        if (savedSeeds == null) {
            DebrisNative.exportIdentitySeeds()?.let { IdentityStore.saveSeeds(this, it) }
        }

        // Restore permanent chat history, nickname, and joined encrypted groups
        val storedChat = ChatStore.load(this)
        localNickname = storedChat.nickname
        if (localNickname.isNotBlank()) DebrisNative.setNickname(localNickname)
        messages.addAll(storedChat.messages)
        savedGroups.addAll(storedChat.groups)
        savedGroups.forEach { DebrisNative.joinGroup(it.channel, it.passphrase) }

        // Restore private saved contacts into Rust PeerDirectory
        savedContacts.addAll(ContactStore.load(this))
        savedContacts.forEach { c ->
            DebrisNative.registerSavedPeer(c.fpHex, c.keys64, c.alias)
            verifiedPeers.add(BleMeshService.VerifiedPeer(c.fpHex, c.alias))
        }

        ensurePermissionsAndStart()

        setContent {
            TerminalChatScreen(
                localFingerprintHex = localFpHex,
                localNickname = localNickname,
                peerCount = peerCount,
                batteryTier = batteryTier,
                verifiedPeers = verifiedPeers,
                joinedGroups = savedGroups.map { it.channel },
                sendTarget = sendTarget,
                onSelectTarget = { sendTarget = it },
                messages = messages,
                onSend = { input -> handleSend(input) },
                onShareApk = { shareApkOffline() },
                onPanicWipe = {
                    DebrisNative.panicWipe()
                    IdentityStore.wipe(this)
                    ChatStore.wipe(this)
                    ContactStore.wipe(this)
                    messages.clear()
                    savedGroups.clear()
                    savedContacts.clear()
                    verifiedPeers.clear()
                    sendTarget = SendTarget.MeshBroadcast
                    localNickname = ""
                    meshService?.clearLocalBuffers()
                    localFpHex = DebrisNative.initOrLoadIdentity(null)
                    DebrisNative.exportIdentitySeeds()?.let { IdentityStore.saveSeeds(this, it) }
                }
            )
        }
    }

    private fun refreshPeerList(discovered: List<BleMeshService.VerifiedPeer>) {
        val merged = LinkedHashMap<String, BleMeshService.VerifiedPeer>()
        savedContacts.forEach { c -> merged[c.fpHex] = BleMeshService.VerifiedPeer(c.fpHex, c.alias) }
        discovered.forEach { p ->
            val savedAlias = savedContacts.firstOrNull { it.fpHex == p.fpHex }?.alias.orEmpty()
            merged[p.fpHex] = BleMeshService.VerifiedPeer(p.fpHex, savedAlias.ifBlank { p.nickname })
        }
        verifiedPeers.clear()
        verifiedPeers.addAll(merged.values)
    }

    private fun handleSend(input: String) {
        val nowSec = System.currentTimeMillis() / 1000L
        when {
            input.startsWith("/nick ") -> {
                val newNick = input.removePrefix("/nick ").trim().take(24)
                localNickname = newNick
                DebrisNative.setNickname(newNick)
                persistChat()
                DebrisNative.buildPeerAnnounce(nowSec)?.let { meshService?.broadcastPacket(it) }
                addSystemLine("Nickname set to '$newNick' and announced.", nowSec)
            }
            input.startsWith("/join ") -> {
                val parts = input.removePrefix("/join ").trim().split(" ", limit = 2)
                if (parts.size == 2 && parts[1].isNotBlank()) {
                    val ch = parts[0].trimStart('#').lowercase()
                    val pass = parts[1]
                    val gid = DebrisNative.joinGroup(ch, pass)
                    if (gid.isNotEmpty()) {
                        savedGroups.removeAll { it.channel == ch }
                        savedGroups.add(ChatStore.SavedGroup(ch, pass))
                        persistChat()
                        sendTarget = SendTarget.GroupChannel(ch)
                        addSystemLine("Joined encrypted group #$ch (id:$gid).", nowSec)
                    }
                } else {
                    addSystemLine("Usage: /join <channel> <passphrase>", nowSec)
                }
            }
            input.startsWith("/leave ") -> {
                val ch = input.removePrefix("/leave ").trim().trimStart('#').lowercase()
                DebrisNative.leaveGroup(ch)
                savedGroups.removeAll { it.channel == ch }
                if (sendTarget is SendTarget.GroupChannel && (sendTarget as SendTarget.GroupChannel).channel == ch) {
                    sendTarget = SendTarget.MeshBroadcast
                }
                persistChat()
                addSystemLine("Left group #$ch.", nowSec)
            }
            input.startsWith("/save ") -> {
                val parts = input.removePrefix("/save ").trim().split(" ", limit = 2)
                if (parts.size == 2 && parts[1].isNotBlank()) {
                    val prefix = parts[0].lowercase()
                    val alias = parts[1].trim().take(24)
                    val matched = verifiedPeers.firstOrNull { it.fpHex.startsWith(prefix) }
                    val keys64 = matched?.let { DebrisNative.exportPeerKeys(it.fpHex) }
                    if (matched != null && keys64 != null) {
                        savedContacts.removeAll { it.fpHex == matched.fpHex }
                        savedContacts.add(ContactStore.SavedContact(matched.fpHex, keys64, alias))
                        ContactStore.save(this, savedContacts)
                        DebrisNative.registerSavedPeer(matched.fpHex, keys64, alias)
                        refreshPeerList(verifiedPeers.toList())
                        addSystemLine("Saved contact '$alias' (${matched.fpHex.take(8)}) privately.", nowSec)
                    } else {
                        addSystemLine("Peer '$prefix' not found yet.", nowSec)
                    }
                } else {
                    addSystemLine("Usage: /save <id_prefix> <name>", nowSec)
                }
            }
            input.startsWith("/dm ") -> {
                val parts = input.removePrefix("/dm ").trim().split(" ", limit = 2)
                if (parts.size == 2 && parts[1].isNotBlank()) {
                    sendEncryptedDm(parts[0], parts[1], nowSec)
                }
            }
            sendTarget is SendTarget.DirectPeer -> {
                sendEncryptedDm((sendTarget as SendTarget.DirectPeer).peer.fpHex, input, nowSec)
            }
            sendTarget is SendTarget.GroupChannel -> {
                val ch = (sendTarget as SendTarget.GroupChannel).channel
                val encoded = DebrisNative.createGroupMessage(ch, input, nowSec)
                if (encoded != null) {
                    meshService?.broadcastPacket(encoded)
                    appendMessage(
                        ChatLine(
                            id = "grp-$ch-$nowSec-${messages.size}",
                            timestamp = timeFmt.format(Date(nowSec * 1000L)),
                            senderHex = selfDisplay(),
                            text = input,
                            hops = 0,
                            isSelf = true,
                            groupChannel = ch
                        )
                    )
                }
            }
            else -> {
                val encoded = DebrisNative.createBroadcastText(input, nowSec)
                if (encoded != null) {
                    meshService?.broadcastPacket(encoded)
                    appendMessage(
                        ChatLine(
                            id = "$localFpHex-$nowSec-${messages.size}",
                            timestamp = timeFmt.format(Date(nowSec * 1000L)),
                            senderHex = selfDisplay(),
                            text = input,
                            hops = 0,
                            isSelf = true
                        )
                    )
                }
            }
        }
    }

    private fun selfDisplay(): String = if (localNickname.isNotBlank()) {
        "$localNickname#${localFpHex.take(4)}"
    } else {
        localFpHex.take(8)
    }

    private fun addSystemLine(text: String, nowSec: Long) {
        appendMessage(
            ChatLine(
                id = "sys-$nowSec-${messages.size}",
                timestamp = timeFmt.format(Date(nowSec * 1000L)),
                senderHex = "SYSTEM",
                text = text,
                hops = 0,
                isSelf = true
            )
        )
    }

    private fun sendEncryptedDm(targetFp: String, dmText: String, nowSec: Long) {
        val encoded = DebrisNative.createDirectEncrypted(targetFp, dmText, nowSec)
        if (encoded != null) {
            meshService?.broadcastPacket(encoded)
            val alias = savedContacts.firstOrNull { it.fpHex.startsWith(targetFp) }?.alias.orEmpty()
            val label = alias.ifBlank { targetFp.take(8) }
            appendMessage(
                ChatLine(
                    id = "dm-$localFpHex-$nowSec-${messages.size}",
                    timestamp = timeFmt.format(Date(nowSec * 1000L)),
                    senderHex = "to:$label",
                    text = dmText,
                    hops = 0,
                    isSelf = true,
                    isDm = true
                )
            )
        } else {
            addSystemLine("Unknown peer '$targetFp' (wait for PeerAnnounce).", nowSec)
        }
    }

    private fun appendMessage(line: ChatLine) {
        messages.add(line)
        persistChat()
    }

    private fun persistChat() {
        ChatStore.save(this, localNickname, messages, savedGroups)
    }

    private fun shareApkOffline() {
        runCatching {
            val src = File(applicationInfo.sourceDir)
            val dst = File(cacheDir, "debris-network.apk")
            src.copyTo(dst, overwrite = true)
            val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", dst)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "application/vnd.android.package-archive"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "Share Debris Network APK (Offline)"))
        }
    }

    private fun startAndBindMesh() {
        val intent = Intent(this, BleMeshService::class.java)
        startForegroundService(intent)
        bindService(intent, conn, BIND_AUTO_CREATE)
    }

    private fun ensurePermissionsAndStart() {
        val allPerms = requiredAllPermissions()
        if (requiredBlePermissions().all { hasPermission(it) }) {
            startAndBindMesh()
        } else {
            permLauncher.launch(allPerms)
        }
    }

    private fun hasPermission(perm: String): Boolean =
        ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED

    private fun requiredBlePermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_ADVERTISE,
                Manifest.permission.BLUETOOTH_CONNECT
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    private fun requiredAllPermissions(): Array<String> {
        val list = requiredBlePermissions().toMutableList()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return list.toTypedArray()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (meshService != null) unbindService(conn)
    }
}
