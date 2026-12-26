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
import com.debris.network.core.DebrisNative
import com.debris.network.ui.ChatLine
import com.debris.network.ui.TerminalChatScreen
import java.text.SimpleDateFormat
import java.util.*

class MainActivity : ComponentActivity() {
    private val timeFmt = SimpleDateFormat("HH:mm", Locale.US)

    private var meshService: BleMeshService? = null
    private var localFpHex by mutableStateOf("--------")
    private val messages = mutableStateListOf<ChatLine>()
    private var peerCount by mutableIntStateOf(0)
    private var batteryTier by mutableStateOf("NORM")

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val svc = (service as BleMeshService.LocalBinder).service()
            meshService = svc
            svc.onPeerCountChanged = { count -> runOnUiThread { peerCount = count } }
            svc.onBatteryTierChanged = { tier -> runOnUiThread { batteryTier = tier } }
            svc.onMessageDelivered = { msg ->
                runOnUiThread {
                    messages.add(
                        ChatLine(
                            id = "${msg.senderHex}-${msg.timestampSec}-${messages.size}",
                            timestamp = timeFmt.format(Date(msg.timestampSec * 1000L)),
                            senderHex = msg.senderHex,
                            text = msg.text,
                            hops = msg.hops,
                            isSelf = false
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
            messages.add(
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
        localFpHex = DebrisNative.initNode()
        ensurePermissionsAndStart()

        setContent {
            TerminalChatScreen(
                localFingerprintHex = localFpHex,
                peerCount = peerCount,
                batteryTier = batteryTier,
                messages = messages,
                onSend = { text ->
                    val nowSec = System.currentTimeMillis() / 1000L
                    val encoded = DebrisNative.createBroadcastText(text, nowSec)
                    if (encoded != null) {
                        meshService?.broadcastPacket(encoded)
                        messages.add(
                            ChatLine(
                                id = "$localFpHex-$nowSec-${messages.size}",
                                timestamp = timeFmt.format(Date(nowSec * 1000L)),
                                senderHex = localFpHex,
                                text = text,
                                hops = 0,
                                isSelf = true
                            )
                        )
                    }
                },
                onPanicWipe = {
                    DebrisNative.panicWipe()
                    messages.clear()
                    meshService?.clearLocalBuffers()
                    localFpHex = DebrisNative.initNode()
                }
            )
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
