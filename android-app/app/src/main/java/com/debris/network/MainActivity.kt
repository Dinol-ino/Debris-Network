package com.debris.network

import android.Manifest
import android.annotation.SuppressLint
import android.content.*
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.debris.network.ble.BleMeshService
import com.debris.network.core.ChatStore
import com.debris.network.core.ContactStore
import com.debris.network.core.DebrisNative
import com.debris.network.core.IdentityStore
import com.debris.network.ui.ChatLine
import com.debris.network.ui.SendTarget
import com.debris.network.ui.TerminalChatScreen
import com.debris.network.ui.WALLPAPER_THEMES
import java.io.File
import java.text.SimpleDateFormat
import java.util.*

class MainActivity : ComponentActivity() {
    private val timeFmt = SimpleDateFormat("HH:mm", Locale.US)

    private var meshService: BleMeshService? = null
    private var localFpHex by mutableStateOf("--------")
    private var localNickname by mutableStateOf("")
    private var wallpaperIndex by mutableIntStateOf(0)
    private val messages = mutableStateListOf<ChatLine>()
    private val savedGroups = mutableStateListOf<ChatStore.SavedGroup>()
    private val savedContacts = mutableListOf<ContactStore.SavedContact>()
    private val verifiedPeers = mutableStateListOf<BleMeshService.VerifiedPeer>()
    private var sendTarget by mutableStateOf<SendTarget>(SendTarget.MeshBroadcast)
    private var peerCount by mutableIntStateOf(0)
    private var batteryTier by mutableStateOf("NORM")
    private var locationEnabled by mutableStateOf(false)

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
            addSystemLine("BLE permissions denied; mesh radio disabled.", System.currentTimeMillis() / 1000L)
        }
    }

    private val locPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val granted = grants[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        locationEnabled = granted
        val nowSec = System.currentTimeMillis() / 1000L
        addSystemLine(
            if (granted) "Location module ON (only shared when you send /loc or /sos)."
            else "Location permission denied; staying OFF.",
            nowSec
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val savedSeeds = IdentityStore.loadSeeds(this)
        localFpHex = DebrisNative.initOrLoadIdentity(savedSeeds)
        if (savedSeeds == null) {
            DebrisNative.exportIdentitySeeds()?.let { IdentityStore.saveSeeds(this, it) }
        }

        val storedChat = ChatStore.load(this)
        localNickname = storedChat.nickname
        wallpaperIndex = storedChat.wallpaperIndex
        if (localNickname.isNotBlank()) DebrisNative.setNickname(localNickname)
        messages.addAll(storedChat.messages)
        savedGroups.addAll(storedChat.groups)
        savedGroups.forEach { DebrisNative.joinGroup(it.channel, it.passphrase) }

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
                locationEnabled = locationEnabled,
                onToggleLocation = { toggleLocation() },
                wallpaperIndex = wallpaperIndex,
                verifiedPeers = verifiedPeers,
                joinedGroups = savedGroups.map { it.channel },
                sendTarget = sendTarget,
                onSelectTarget = { sendTarget = it },
                messages = messages,
                onSend = { input -> handleSend(input) },
                onShareApk = { shareApkOffline() },
                onOpenMapCoord = { line -> openGeoIntent(line) },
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
                    wallpaperIndex = 0
                    locationEnabled = false
                    meshService?.clearLocalBuffers()
                    localFpHex = DebrisNative.initOrLoadIdentity(null)
                    DebrisNative.exportIdentitySeeds()?.let { IdentityStore.saveSeeds(this, it) }
                }
            )
        }
    }

    private fun toggleLocation() {
        val nowSec = System.currentTimeMillis() / 1000L
        if (locationEnabled) {
            locationEnabled = false
            addSystemLine("Location module turned OFF.", nowSec)
            return
        }
        val fine = hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)
        val coarse = hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
        if (fine || coarse) {
            locationEnabled = true
            addSystemLine("Location module ON (only shared when you send /loc or /sos).", nowSec)
        } else {
            locPermLauncher.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                )
            )
        }
    }

    @SuppressLint("MissingPermission")
    private fun readBestLocation(): Location? {
        if (!locationEnabled) return null
        val lm = getSystemService(LOCATION_SERVICE) as? LocationManager ?: return null
        val providers = listOf(
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
            LocationManager.PASSIVE_PROVIDER
        )
        return providers.mapNotNull { p -> runCatching { lm.getLastKnownLocation(p) }.getOrNull() }
            .maxByOrNull { it.time }
    }

    private fun openGeoIntent(line: String) {
        val match = Regex("""(-?\d+\.\d+),\s*(-?\d+\.\d+)""").find(line) ?: return
        val lat = match.groupValues[1]
        val lon = match.groupValues[2]
        runCatching {
            val uri = Uri.parse("geo:$lat,$lon?q=$lat,$lon")
            startActivity(Intent(Intent.ACTION_VIEW, uri))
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
        val trimmed = input.trim()

        if (trimmed == "/help" || trimmed == "--help" || trimmed.endsWith(" --help")) {
            handleHelpCommand(trimmed, nowSec)
            return
        }

        when {
            trimmed == "/wall" || trimmed.startsWith("/wall ") -> {
                val arg = trimmed.removePrefix("/wall").trim()
                if (arg.isEmpty()) {
                    wallpaperIndex = (wallpaperIndex + 1) % WALLPAPER_THEMES.size
                    persistChat()
                    val t = WALLPAPER_THEMES[wallpaperIndex]
                    addSystemLine("Wallpaper [${t.id}]: ${t.name}", nowSec)
                } else {
                    val id = arg.toIntOrNull()
                    val idx = WALLPAPER_THEMES.indexOfFirst { it.id == id }
                    if (idx >= 0) {
                        wallpaperIndex = idx
                        persistChat()
                        val t = WALLPAPER_THEMES[idx]
                        addSystemLine("Wallpaper switched to [${t.id}] ${t.name}", nowSec)
                    } else {
                        addSystemLine("Invalid wallpaper '$arg'. Type /wall --help for IDs (1-${WALLPAPER_THEMES.size}).", nowSec)
                    }
                }
            }
            trimmed == "/loc" || trimmed == "/sos" -> {
                if (!locationEnabled) {
                    addSystemLine("Location is OFF. Tap LOC OFF at top to enable.", nowSec)
                    return
                }
                val loc = readBestLocation()
                if (loc == null) {
                    addSystemLine("No GPS/location fix yet (try outdoors).", nowSec)
                    return
                }
                val bm = getSystemService(BATTERY_SERVICE) as BatteryManager
                val batt = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).coerceIn(0, 100)
                val tag = if (trimmed == "/sos") "[SOS]" else "[LOC]"
                val msg = String.format(Locale.US, "%s %.5f, %.5f (batt:%d%%)", tag, loc.latitude, loc.longitude, batt)
                dispatchToActiveTarget(msg, nowSec)
            }
            trimmed.startsWith("/name ") || trimmed.startsWith("/nick ") -> {
                val rawArg = if (trimmed.startsWith("/name ")) {
                    trimmed.removePrefix("/name ").trim()
                } else {
                    trimmed.removePrefix("/nick ").trim()
                }
                val newNick = if (rawArg.startsWith("--edit ")) {
                    rawArg.removePrefix("--edit ").trim().take(24)
                } else {
                    rawArg.take(24)
                }
                if (newNick.isBlank()) {
                    addSystemLine("Usage: /name <name> or /name --edit <new_name>", nowSec)
                    return
                }
                localNickname = newNick
                DebrisNative.setNickname(newNick)
                persistChat()
                DebrisNative.buildPeerAnnounce(nowSec)?.let { meshService?.broadcastPacket(it) }
                addSystemLine("Display name set to '$newNick' and announced.", nowSec)
            }
            trimmed.startsWith("/join ") -> {
                val parts = trimmed.removePrefix("/join ").trim().split(" ", limit = 2)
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
                    addSystemLine("Usage: /join <channel> <passphrase> (or /join --help)", nowSec)
                }
            }
            trimmed.startsWith("/leave ") -> {
                val ch = trimmed.removePrefix("/leave ").trim().trimStart('#').lowercase()
                DebrisNative.leaveGroup(ch)
                savedGroups.removeAll { it.channel == ch }
                if (sendTarget is SendTarget.GroupChannel && (sendTarget as SendTarget.GroupChannel).channel == ch) {
                    sendTarget = SendTarget.MeshBroadcast
                }
                persistChat()
                addSystemLine("Left group #$ch.", nowSec)
            }
            trimmed.startsWith("/save ") -> {
                val parts = trimmed.removePrefix("/save ").trim().split(" ", limit = 2)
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
                    addSystemLine("Usage: /save <id_prefix> <name> (or /save --help)", nowSec)
                }
            }
            trimmed.startsWith("/dm ") -> {
                val parts = trimmed.removePrefix("/dm ").trim().split(" ", limit = 2)
                if (parts.size == 2 && parts[1].isNotBlank()) {
                    sendEncryptedDm(parts[0], parts[1], nowSec)
                } else {
                    addSystemLine("Usage: /dm <id_prefix> <message> (or /dm --help)", nowSec)
                }
            }
            else -> dispatchToActiveTarget(trimmed, nowSec)
        }
    }

    private fun handleHelpCommand(cmd: String, nowSec: Long) {
        val topic = cmd.removeSuffix("--help").trim().trimStart('/').lowercase()
        val helpText = when (topic) {
            "", "help" -> """
                Debris Commands (add --help to any):
                /name <name> | /name --edit <new>
                /wall [1-4]  (switch wallpaper + theme)
                /join <ch> <pass>  |  /leave <ch>
                /save <id> <alias> (private contact)
                /dm <id> <msg>     (encrypted DM)
                /loc  |  /sos      (needs LOC ON)
            """.trimIndent()
            "wall" -> {
                val list = WALLPAPER_THEMES.joinToString("\n") { "  ${it.id}: ${it.name}" }
                "Switch background & accent theme:\n  /wall (cycle next)\n  /wall <id> (pick exact)\nWallpapers:\n$list"
            }
            "name", "nick" -> "Set or edit your mesh display name (max 24B):\n  /name Dinol\n  /name --edit dinolino"
            "join" -> "Create or join an encrypted group (236B max):\n  /join rescue alpha123\nAnyone with the same channel + passphrase decrypts it."
            "leave" -> "Leave an encrypted group:\n  /leave rescue"
            "save" -> "Save a peer's keys locally under an alias:\n  /save a1b2 Reevan"
            "dm" -> "Send an end-to-end encrypted DM:\n  /dm a1b2 meet at gate 4"
            "loc" -> "Broadcast GPS coordinates + battery (requires LOC ON):\n  /loc"
            "sos" -> "Broadcast emergency [SOS] coordinates + battery:\n  /sos"
            else -> "No help topic for '$topic'. Type /help for all commands."
        }
        addSystemLine(helpText, nowSec)
    }

    private fun dispatchToActiveTarget(text: String, nowSec: Long) {
        when (val t = sendTarget) {
            is SendTarget.DirectPeer -> sendEncryptedDm(t.peer.fpHex, text, nowSec)
            is SendTarget.GroupChannel -> {
                val encoded = DebrisNative.createGroupMessage(t.channel, text, nowSec)
                if (encoded != null) {
                    meshService?.broadcastPacket(encoded)
                    appendMessage(
                        ChatLine(
                            id = "grp-${t.channel}-$nowSec-${messages.size}",
                            timestamp = timeFmt.format(Date(nowSec * 1000L)),
                            senderHex = selfDisplay(),
                            text = text,
                            hops = 0,
                            isSelf = true,
                            groupChannel = t.channel
                        )
                    )
                }
            }
            is SendTarget.MeshBroadcast -> {
                val encoded = DebrisNative.createBroadcastText(text, nowSec)
                if (encoded != null) {
                    meshService?.broadcastPacket(encoded)
                    appendMessage(
                        ChatLine(
                            id = "$localFpHex-$nowSec-${messages.size}",
                            timestamp = timeFmt.format(Date(nowSec * 1000L)),
                            senderHex = selfDisplay(),
                            text = text,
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
        ChatStore.save(this, localNickname, messages, savedGroups, wallpaperIndex)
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
