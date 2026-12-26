package com.debris.network.ble

import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.ScanSettings

/**
 * Adapts BLE scan/advertise aggressiveness to battery level so off-grid devices
 * can stay on the mesh longer during emergencies.
 */
enum class PowerTier { NORMAL, ECO, CRITICAL }

data class BleDutyConfig(
    val tier: PowerTier,
    val scanMode: Int,
    val advertiseMode: Int,
    val relayEnabled: Boolean
)

object BatteryAdaptivePolicy {
    fun resolve(batteryPercent: Int): BleDutyConfig = when {
        batteryPercent <= 15 -> BleDutyConfig(
            tier = PowerTier.CRITICAL,
            scanMode = ScanSettings.SCAN_MODE_OPPORTUNISTIC,
            advertiseMode = AdvertiseSettings.ADVERTISE_MODE_LOW_POWER,
            relayEnabled = false
        )
        batteryPercent <= 30 -> BleDutyConfig(
            tier = PowerTier.ECO,
            scanMode = ScanSettings.SCAN_MODE_LOW_POWER,
            advertiseMode = AdvertiseSettings.ADVERTISE_MODE_LOW_POWER,
            relayEnabled = true
        )
        else -> BleDutyConfig(
            tier = PowerTier.NORMAL,
            scanMode = ScanSettings.SCAN_MODE_BALANCED,
            advertiseMode = AdvertiseSettings.ADVERTISE_MODE_BALANCED,
            relayEnabled = true
        )
    }
}

