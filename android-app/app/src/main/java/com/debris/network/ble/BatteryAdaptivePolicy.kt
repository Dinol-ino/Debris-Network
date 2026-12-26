package com.debris.network.ble

import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.ScanSettings

/**
 * Adapts BLE scan/advertise aggressiveness and TX power to battery level.
 * Uses HIGH TX power & BLE 5 Long-Range Coded PHY when battery allows.
 */
enum class PowerTier { NORMAL, ECO, CRITICAL }

data class BleDutyConfig(
    val tier: PowerTier,
    val scanMode: Int,
    val advertiseMode: Int,
    val txPowerLevel: Int,
    val preferLongRangePhy: Boolean,
    val relayEnabled: Boolean
)

object BatteryAdaptivePolicy {
    fun resolve(batteryPercent: Int): BleDutyConfig = when {
        batteryPercent <= 15 -> BleDutyConfig(
            tier = PowerTier.CRITICAL,
            scanMode = ScanSettings.SCAN_MODE_OPPORTUNISTIC,
            advertiseMode = AdvertiseSettings.ADVERTISE_MODE_LOW_POWER,
            txPowerLevel = AdvertiseSettings.ADVERTISE_TX_POWER_LOW,
            preferLongRangePhy = false,
            relayEnabled = false
        )
        batteryPercent <= 30 -> BleDutyConfig(
            tier = PowerTier.ECO,
            scanMode = ScanSettings.SCAN_MODE_LOW_POWER,
            advertiseMode = AdvertiseSettings.ADVERTISE_MODE_LOW_POWER,
            txPowerLevel = AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM,
            preferLongRangePhy = true,
            relayEnabled = true
        )
        else -> BleDutyConfig(
            tier = PowerTier.NORMAL,
            scanMode = ScanSettings.SCAN_MODE_BALANCED,
            advertiseMode = AdvertiseSettings.ADVERTISE_MODE_BALANCED,
            txPowerLevel = AdvertiseSettings.ADVERTISE_TX_POWER_HIGH,
            preferLongRangePhy = true,
            relayEnabled = true
        )
    }
}
