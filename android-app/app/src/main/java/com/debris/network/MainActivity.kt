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
import com.debris.network.ble.BleMeshService
import com.debris.network.core.ChatStore
import com.debris.network.core.DebrisNative
import com.debris.network.core.IdentityStore
import com.debris.network.ui.ChatLine
import com.debris.network.ui.TerminalChatScreen
import java.text.SimpleDateFormat
import java.util.*

class MainActivity : ComponentActivity() {
    private val timeFmt = SimpleDateFormat("HH:mm", Locale.US)

    private var meshService: BleMeshService? = null
    private var localFpHex by mutableStateOf("--------")
    private var localNickname by mutableStateOf("")
    private val messages = mutableStateListOf<ChatLine>()
    private val verifiedPeers = mutableStateListOf<BleMeshService.VerifiedPeer>()
    private var selectedDmPeer by mutableStateOf<BleMeshService.VerifiedPeer?>(null)
    private var peerCount by mutableIntStateOf(0)
    private var batteryTier by mutableStateOf("NORM")

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val svc = (service as BleMeshService.LocalBinder).service()
            meshService = svc
            svc.onPeerCountChanged = { count -> runOnUiThread { peerCount = count } }
            svc.onBatteryTierChanged = { tier -> runOnUiThread { batteryTier = tier } }
            svc.onVerifiedPeersChanged = { peers ->
                runOnUiThread {
                    verifiedPeers.clear()
                    verifiedPeers.addAll(peers)
                }
            }
            svc.onMessageDelivered = { msg ->
                runOnUiThread {
                    val peerNick = verifiedPeers.firstOrNull { it.fpHex == msg.senderHex }?.nickname.orEmpty()
                    val displaySender = if (peerNick.isNotBlank()) {
                        "$peerNick#${msg.senderHex.take(4)}"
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
                            isDm = msg.isDm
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

        val storedChat = ChatStore.load(this)
        localNickname = storedChat.nickname
        if (localNickname.isNotBlank()) DebrisNative.setNickname(localNickname)
        messages.addAll(storedChat.messages)

        ensurePermissionsAndStart()

        setContent {
            TerminalChatScreen(
                localFingerprintHex = localFpHex,
                localNickname = localNickname,
                peerCount = peerCount,
                batteryTier = batteryTier,
                verifiedPeers = verifiedPeers,
                selectedDmPeer = selectedDmPeer,
                onSelectDmPeer = { selectedDmPeer = it },
                messages = messages,
                onSend = { input -> handleSend(input) },
                onPanicWipe = {
                    DebrisNative.panicWipe()
                    IdentityStore.wipe(this)
                    ChatStore.wipe(this)
                    messages.clear()
                    verifiedPeers.clear()
                    selectedDmPeer = null
                    localNickname = ""
                    meshService?.clearLocalBuffers()
                    localFpHex = DebrisNative.initOrLoadIdentity(null)
                    DebrisNative.exportIdentitySeeds()?.let { IdentityStore.saveSeeds(this, it) }
                }
            )
        }
    }

    private fun handleSend(input: String) {
        val nowSec = System.currentTimeMillis() / 1000L
        if (input.startsWith("/nick ")) {
            val newNick = input.removePrefix("/nick ").trim().take(24)
            localNickname = newNick
            DebrisNative.setNickname(newNick)
            ChatStore.save(this, localNickname, messages)
            DebrisNative.buildPeerAnnounce(nowSec)?.let { meshService?.broadcastPacket(it) }
            appendMessage(
                ChatLine(
                    id = "sys-nick-$nowSec-${messages.size}",
                    timestamp = timeFmt.format(Date(nowSec * 1000L)),
                    senderHex = "SYSTEM",
                    text = "Nickname set to '$newNick' and announced to mesh.",
                    hops = 0,
                    isSelf = true
                )
            )
            return
        }

        val activeDm = selectedDmPeer
        if (activeDm != null && !input.startsWith("/dm ")) {
            sendEncryptedDm(activeDm.fpHex, input, nowSec)
            return
        }

        if (input.startsWith("/dm ")) {
            val parts = input.removePrefix("/dm ").trim().split(" ", limit = 2)
            if (parts.size == 2 && parts[1].isNotBlank()) {
                sendEncryptedDm(parts[0], parts[1], nowSec)
            }
            return
        }

        val encoded = DebrisNative.createBroadcastText(input, nowSec)
        if (encoded != null) {
            meshService?.broadcastPacket(encoded)
            val selfDisplay = if (localNickname.isNotBlank()) {
                "$localNickname#${localFpHex.take(4)}"
            } else {
                localFpHex.take(8)
            }
            appendMessage(
                ChatLine(
                    id = "$localFpHex-$nowSec-${messages.size}",
                    timestamp = timeFmt.format(Date(nowSec * 1000L)),
                    senderHex = selfDisplay,
                    text = input,
                    hops = 0,
                    isSelf = true
                )
            )
        }
    }

    private fun sendEncryptedDm(targetFp: String, dmText: String, nowSec: Long) {
        val encoded = DebrisNative.createDirectEncrypted(targetFp, dmText, nowSec)
        if (encoded != null) {
            meshService?.broadcastPacket(encoded)
            appendMessage(
                ChatLine(
                    id = "dm-$localFpHex-$nowSec-${messages.size}",
                    timestamp = timeFmt.format(Date(nowSec * 1000L)),
                    senderHex = "to:${targetFp.take(8)}",
                    text = dmText,
                    hops = 0,
                    isSelf = true,
                    isDm = true
                )
            )
        } else {
            appendMessage(
                ChatLine(
                    id = "sys-dm-err-${messages.size}",
                    timestamp = timeFmt.format(Date(nowSec * 1000L)),
                    senderHex = "SYSTEM",
                    text = "Unknown peer '$targetFp' (wait for PeerAnnounce).",
                    hops = 0,
                    isSelf = true
                )
            )
        }
    }

    private fun appendMessage(line: ChatLine) {
        messages.add(line)
        ChatStore.save(this, localNickname, messages)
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
