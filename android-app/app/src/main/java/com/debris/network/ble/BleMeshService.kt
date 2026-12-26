package com.debris.network.ble

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.Intent
import android.os.BatteryManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.ParcelUuid
import android.util.Log
import com.debris.network.core.DebrisNative
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Foreground BLE Mesh service acting as GATT Server (receives fragmented packets)
 * and GATT Client (negotiates MTU, fragments via BleFrameCodec, and waits for
 * onCharacteristicWrite before disconnecting). All crypto/routing runs in Rust via DebrisNative.
 */
@SuppressLint("MissingPermission")
class BleMeshService : Service() {

    companion object {
        private const val TAG = "DebrisBLE"
        private const val CHANNEL_ID = "debris_mesh_channel"
        private const val PEER_STALE_MS = 120_000L
        val SERVICE_UUID: UUID = UUID.fromString("de810001-7e57-4a9b-b10e-de8100000001")
        val RX_CHAR_UUID: UUID = UUID.fromString("de810002-7e57-4a9b-b10e-de8100000002")
    }

    data class PeerEntry(val device: BluetoothDevice, val lastSeenMs: Long)
    data class DeliveredMessage(val senderHex: String, val hops: Int, val timestampSec: Long, val text: String)

    inner class LocalBinder : Binder() {
        fun service(): BleMeshService = this@BleMeshService
    }

    private val binder = LocalBinder()
    private val discoveredPeers = ConcurrentHashMap<String, PeerEntry>()
    private val reassembly = BleFrameCodec.ReassemblyBuffer()

    private var bluetoothManager: BluetoothManager? = null
    private var bluetoothAdapter: BluetoothAdapter? = null
    private var gattServer: BluetoothGattServer? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var scanner: BluetoothLeScanner? = null
    private var advertiseCallback: AdvertiseCallback? = null
    private var scanCallback: ScanCallback? = null
    private var relayEnabled: Boolean = true

    var onMessageDelivered: ((DeliveredMessage) -> Unit)? = null
    var onPeerCountChanged: ((Int) -> Unit)? = null
    var onBatteryTierChanged: ((String) -> Unit)? = null

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForeground(101, buildNotification("Mesh active • 0 peers"))
        bluetoothManager = getSystemService(BLUETOOTH_SERVICE) as? BluetoothManager
        bluetoothAdapter = bluetoothManager?.adapter
    }

    override fun onDestroy() {
        stopMesh()
        super.onDestroy()
    }

    fun startMesh() {
        val adapter = bluetoothAdapter ?: return
        if (!adapter.isEnabled) {
            Log.w(TAG, "Bluetooth is disabled")
            return
        }
        val bm = getSystemService(BATTERY_SERVICE) as BatteryManager
        val pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).coerceIn(0, 100)
        val policy = BatteryAdaptivePolicy.resolve(pct)
        relayEnabled = policy.relayEnabled
        onBatteryTierChanged?.invoke(policy.tier.name)

        startGattServer()
        startAdvertising(policy.advertiseMode)
        startScanning(policy.scanMode)
    }

    fun stopMesh() {
        runCatching { advertiseCallback?.let { advertiser?.stopAdvertising(it) } }
        runCatching { scanCallback?.let { scanner?.stopScan(it) } }
        runCatching { gattServer?.close() }
        advertiseCallback = null
        scanCallback = null
        gattServer = null
        reassembly.clear()
        discoveredPeers.clear()
    }

    fun broadcastPacket(raw: ByteArray) {
        pruneStalePeers()
        discoveredPeers.values.forEach { entry ->
            sendToPeer(entry.device, raw)
        }
    }

    fun clearLocalBuffers() {
        reassembly.clear()
    }

    private fun startGattServer() {
        gattServer = bluetoothManager?.openGattServer(this, object : BluetoothGattServerCallback() {
            override fun onCharacteristicWriteRequest(
                device: BluetoothDevice,
                requestId: Int,
                characteristic: BluetoothGattCharacteristic,
                preparedWrite: Boolean,
                responseNeeded: Boolean,
                offset: Int,
                value: ByteArray?
            ) {
                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                }
                if (value == null || characteristic.uuid != RX_CHAR_UUID) return
                val fullPacket = reassembly.accept(value) ?: return
                handleIncomingPacket(fullPacket)
            }
        })

        val service = BluetoothGattService(SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        val rxChar = BluetoothGattCharacteristic(
            RX_CHAR_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_WRITE
        )
        service.addCharacteristic(rxChar)
        gattServer?.addService(service)
    }

    private fun handleIncomingPacket(raw: ByteArray) {
        val nowSec = System.currentTimeMillis() / 1000L
        val res = DebrisNative.ingestPacket(raw, nowSec)
        when {
            res.startsWith("OK|") -> {
                val parts = res.split("|", limit = 5)
                if (parts.size == 5) {
                    onMessageDelivered?.invoke(
                        DeliveredMessage(
                            senderHex = parts[1],
                            hops = parts[2].toIntOrNull() ?: 0,
                            timestampSec = parts[3].toLongOrNull() ?: nowSec,
                            text = parts[4]
                        )
                    )
                }
                flushRelayQueue(nowSec)
            }
            res.startsWith("PEER|") -> {
                Log.d(TAG, "Verified peer ${res.removePrefix("PEER|")}")
                flushRelayQueue(nowSec)
            }
            res.startsWith("ERR|") -> Log.w(TAG, "Rust rejected packet: $res")
        }
    }

    private fun flushRelayQueue(nowSec: Long) {
        if (!relayEnabled) return
        while (true) {
            val next = DebrisNative.drainNextRelay(nowSec) ?: break
            broadcastPacket(next)
        }
    }

    private fun sendToPeer(device: BluetoothDevice, raw: ByteArray) {
        device.connectGatt(this, false, object : BluetoothGattCallback() {
            private var effectiveMtu = 23
            private val chunkQueue = ArrayDeque<ByteArray>()
            private var rxChar: BluetoothGattCharacteristic? = null

            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                if (status != BluetoothGatt.GATT_SUCCESS && newState != BluetoothProfile.STATE_CONNECTED) {
                    gatt.close()
                    return
                }
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    if (!gatt.requestMtu(512)) {
                        gatt.discoverServices()
                    }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    gatt.close()
                }
            }

            override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
                effectiveMtu = if (status == BluetoothGatt.GATT_SUCCESS) mtu.coerceAtLeast(23) else 23
                gatt.discoverServices()
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    gatt.disconnect()
                    return
                }
                val ch = gatt.getService(SERVICE_UUID)?.getCharacteristic(RX_CHAR_UUID)
                if (ch == null) {
                    gatt.disconnect()
                    return
                }
                rxChar = ch
                chunkQueue.clear()
                chunkQueue.addAll(BleFrameCodec.fragment(raw, effectiveMtu))
                writeNextChunk(gatt)
            }

            override fun onCharacteristicWrite(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int
            ) {
                if (status != BluetoothGatt.GATT_SUCCESS || chunkQueue.isEmpty()) {
                    gatt.disconnect()
                    return
                }
                writeNextChunk(gatt)
            }

            private fun writeNextChunk(gatt: BluetoothGatt) {
                val ch = rxChar ?: run {
                    gatt.disconnect()
                    return
                }
                val next = chunkQueue.pollFirst() ?: run {
                    gatt.disconnect()
                    return
                }
                val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    gatt.writeCharacteristic(
                        ch,
                        next,
                        BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    ) == BluetoothStatusCodes.SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    ch.value = next
                    @Suppress("DEPRECATION")
                    gatt.writeCharacteristic(ch)
                }
                if (!ok) {
                    gatt.disconnect()
                }
            }
        })
    }

    private fun startAdvertising(mode: Int) {
        advertiser = bluetoothAdapter?.bluetoothLeAdvertiser ?: return
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(mode)
            .setConnectable(true)
            .build()
        val data = AdvertiseData.Builder()
            .addServiceUuid(ParcelUuid(SERVICE_UUID))
            .setIncludeDeviceName(false)
            .build()
        val cb = object : AdvertiseCallback() {
            override fun onStartFailure(errorCode: Int) {
                Log.e(TAG, "BLE advertising failed: code=$errorCode")
            }
        }
        advertiseCallback = cb
        advertiser?.startAdvertising(settings, data, cb)
    }

    private fun startScanning(mode: Int) {
        scanner = bluetoothAdapter?.bluetoothLeScanner ?: return
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE_UUID)).build()
        val settings = ScanSettings.Builder().setScanMode(mode).build()
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val dev = result.device ?: return
                val nowMs = System.currentTimeMillis()
                val isNew = discoveredPeers.put(dev.address, PeerEntry(dev, nowMs)) == null
                pruneStalePeers(nowMs)
                if (isNew) {
                    onPeerCountChanged?.invoke(discoveredPeers.size)
                    val announce = DebrisNative.buildPeerAnnounce(nowMs / 1000L)
                    if (announce != null) sendToPeer(dev, announce)
                }
            }

            override fun onScanFailed(errorCode: Int) {
                Log.e(TAG, "BLE scan failed: code=$errorCode")
            }
        }
        scanCallback = cb
        scanner?.startScan(listOf(filter), settings, cb)
    }

    private fun pruneStalePeers(nowMs: Long = System.currentTimeMillis()) {
        val removed = discoveredPeers.entries.removeIf { nowMs - it.value.lastSeenMs > PEER_STALE_MS }
        if (removed) {
            onPeerCountChanged?.invoke(discoveredPeers.size)
        }
    }

    private fun createNotificationChannel() {
        val mgr = getSystemService(NotificationManager::class.java)
        mgr.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Debris BLE Mesh", NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun buildNotification(text: String): Notification =
        Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Debris Network")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .build()
}
