/*
 * Copyright (C) 2026 The PenguinOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lunaris.dolby.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.Spatializer
import android.util.Log

/** Android spatial audio (the Dolby spatializer) for the headphones media plays to. */
object SpatialAudio {

    private const val TAG = "SpatialAudio"

    private val HEADPHONE_TYPES = setOf(
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLE_BROADCAST,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_USB_HEADSET,
    )

    private val MEDIA = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()

    data class State(
        /** The device has a spatializer at all. */
        val supported: Boolean,
        /** Headphones media currently plays to, or null. */
        val device: AudioDeviceAttributes?,
        /** Spatial audio is on for [device]. */
        val on: Boolean,
        /** The spatializer can render for [device] right now. */
        val available: Boolean,
        /** Head tracking is on for [device]. */
        val headTracking: Boolean,
    )

    private fun spatializer(context: Context): Spatializer? =
        context.getSystemService(AudioManager::class.java)?.spatializer

    private fun headphones(context: Context): AudioDeviceAttributes? {
        val am = context.getSystemService(AudioManager::class.java) ?: return null
        return try {
            am.getDevicesForAttributes(MEDIA).firstOrNull { it.type in HEADPHONE_TYPES }
        } catch (e: RuntimeException) {
            Log.e(TAG, "Cannot read the media device", e)
            null
        }
    }

    fun state(context: Context): State {
        val s = spatializer(context)
        if (s == null ||
            s.immersiveAudioLevel == Spatializer.SPATIALIZER_IMMERSIVE_LEVEL_NONE
        ) {
            return State(false, null, false, false, false)
        }
        val device = headphones(context) ?: return State(true, null, false, false, false)
        return try {
            val on = s.isEnabled && s.compatibleAudioDevices.contains(device)
            State(
                supported = true,
                device = device,
                on = on,
                available = on && s.isAvailableForDevice(device),
                headTracking = on && s.hasHeadTracker(device) && s.isHeadTrackerEnabled(device),
            )
        } catch (e: RuntimeException) {
            Log.e(TAG, "Cannot read the spatializer state", e)
            State(true, device, false, false, false)
        }
    }

    /** Turns spatial audio on or off for the headphones media plays to. */
    fun setEnabled(context: Context, on: Boolean) {
        val s = spatializer(context) ?: return
        val device = headphones(context) ?: return
        try {
            if (on) {
                s.addCompatibleAudioDevice(device)
                if (!s.isEnabled) s.setEnabled(true)
            } else {
                s.removeCompatibleAudioDevice(device)
            }
        } catch (e: RuntimeException) {
            Log.e(TAG, "Cannot switch spatial audio", e)
        }
    }
}

