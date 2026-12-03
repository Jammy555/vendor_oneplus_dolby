/*
 * Copyright (C) 2024-2025 Lunaris AOSP
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lunaris.dolby.data

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import org.lunaris.dolby.DolbyConstants
import org.lunaris.dolby.DolbyConstants.DsParam
import org.lunaris.dolby.R
import org.lunaris.dolby.audio.DolbyAudioEffect
import org.lunaris.dolby.domain.models.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class DolbyRepository private constructor(private val context: Context) : AutoCloseable {

    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val effectLock = Any()
    private var dolbyEffect = createDolbyEffect()
    
    private val defaultPrefs = context.getSharedPreferences("dolby_prefs", Context.MODE_PRIVATE)
    private val presetsPrefs = context.getSharedPreferences(DolbyConstants.PREF_FILE_PRESETS, Context.MODE_PRIVATE)
    
    private val _isOnSpeaker = MutableStateFlow(checkIsOnSpeaker())
    val isOnSpeaker: StateFlow<Boolean> = _isOnSpeaker.asStateFlow()
    
    private val _currentProfile = MutableStateFlow(0)
    val currentProfile: StateFlow<Int> = _currentProfile.asStateFlow()

    val stereoWideningSupported = context.resources.getBoolean(R.bool.dolby_stereo_widening_supported)
    val volumeLevelerSupported = context.resources.getBoolean(R.bool.dolby_volume_leveler_supported)
    
    private var isReleased = false
    
    private var cachedPresets: List<EqualizerPreset>? = null
    private val presetCacheLock = Any()

    private fun createDolbyEffect(): DolbyAudioEffect {
        return try {
            DolbyAudioEffect(EFFECT_PRIORITY, audioSession = 0)
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Failed to create Dolby effect: ${e.message}")
            throw e
        }
    }

    private fun checkEffect() {
        if (isReleased) {
            DolbyConstants.dlog(TAG, "Repository released, skipping effect check")
            return
        }
        
        try {
            if (!dolbyEffect.hasControl()) {
                DolbyConstants.dlog(TAG, "Lost audio effect control, recreating")
                dolbyEffect.release()
                dolbyEffect = createDolbyEffect()
                restoreSavedProfileIfNeeded()
            }
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error checking effect: ${e.message}")
        }
    }

    private fun readSavedProfile(): Int? {
        return defaultPrefs.getString(DolbyConstants.PREF_PROFILE, null)
            ?.toIntOrNull()
    }

    private fun restoreSavedProfileIfNeeded() {
        val savedProfile = readSavedProfile() ?: return
        if (dolbyEffect.profile != savedProfile) {
            dolbyEffect.profile = savedProfile
        }
        restoreProfilePreset(savedProfile)
        applyProfileSettings(savedProfile)
    }

    private fun applyProfileSettings(profile: Int) {
        try {
            val prefs = getProfilePrefs(profile)

            if (prefs.contains(DolbyConstants.PREF_IEQ)) {
                val ieqPreset = prefs.getString(DolbyConstants.PREF_IEQ, "0")?.toIntOrNull() ?: 0
                dolbyEffect.setDapParameter(DsParam.IEQ_PRESET, ieqPreset, profile)
            }

            if (prefs.contains(DolbyConstants.PREF_HP_VIRTUALIZER)) {
                val hpVirtualizer = prefs.getBoolean(DolbyConstants.PREF_HP_VIRTUALIZER, false)
                dolbyEffect.setDapParameter(DsParam.HEADPHONE_VIRTUALIZER, hpVirtualizer, profile)
            }

            if (prefs.contains(DolbyConstants.PREF_SPK_VIRTUALIZER)) {
                val spkVirtualizer = prefs.getBoolean(DolbyConstants.PREF_SPK_VIRTUALIZER, false)
                dolbyEffect.setDapParameter(DsParam.SPEAKER_VIRTUALIZER, spkVirtualizer, profile)
            }

            if (stereoWideningSupported && prefs.contains(DolbyConstants.PREF_STEREO_WIDENING)) {
                val stereoWidening = prefs.getInt(DolbyConstants.PREF_STEREO_WIDENING, 32)
                dolbyEffect.setDapParameter(DsParam.STEREO_WIDENING_AMOUNT, stereoWidening, profile)
            }

            if (prefs.contains(DolbyConstants.PREF_DIALOGUE)) {
                val dialogueEnabled = prefs.getBoolean(DolbyConstants.PREF_DIALOGUE, false)
                dolbyEffect.setDapParameter(DsParam.DIALOGUE_ENHANCER_ENABLE, dialogueEnabled, profile)
            }

            if (prefs.contains(DolbyConstants.PREF_DIALOGUE_AMOUNT)) {
                val dialogueAmount = prefs.getInt(DolbyConstants.PREF_DIALOGUE_AMOUNT, 6)
                dolbyEffect.setDapParameter(DsParam.DIALOGUE_ENHANCER_AMOUNT, dialogueAmount, profile)
            }

            if (prefs.contains(DolbyConstants.PREF_BASS)) {
                val bassEnabled = prefs.getBoolean(DolbyConstants.PREF_BASS, false)
                dolbyEffect.setDapParameter(DsParam.BASS_ENHANCER_ENABLE, bassEnabled, profile)
            }

            if (volumeLevelerSupported && prefs.contains(DolbyConstants.PREF_VOLUME)) {
                val volumeLeveler = prefs.getBoolean(DolbyConstants.PREF_VOLUME, false)
                dolbyEffect.setDapParameter(DsParam.VOLUME_LEVELER_ENABLE, volumeLeveler, profile)
            }
            
            DolbyConstants.dlog(TAG, "Successfully restored all settings for profile $profile")
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Failed to restore profile settings: ${e.message}")
        }
    }

    fun applySavedState() {
        synchronized(effectLock) {
            checkEffect()
            val enabled = defaultPrefs.getBoolean(DolbyConstants.PREF_ENABLE, false)
            try {
                dolbyEffect.dsOn = enabled
            } catch (e: Exception) {
                // The effect HAL can reject the parameter write while audio is still coming up
                // (UnsupportedOperationException from AudioEffect.checkStatus); the next device or
                // playback callback calls this again.
                DolbyConstants.dlog(TAG, "Failed to apply saved state: ${e.message}")
                return
            }
            if (enabled) {
                restoreSavedProfileIfNeeded()
            }
        }
    }

    private fun checkIsOnSpeaker(): Boolean {
        return try {
            val device = audioManager.getDevicesForAttributes(ATTRIBUTES_MEDIA)[0]
            device.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error checking speaker state: ${e.message}")
            false
        }
    }

    fun updateSpeakerState() {
        if (!isReleased) {
            _isOnSpeaker.value = checkIsOnSpeaker()
        }
    }

    fun getDolbyEnabled(): Boolean = synchronized(effectLock) {
        return try {
            dolbyEffect.dsOn
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error getting Dolby enabled state: ${e.message}")
            false
        }
    }

    fun setDolbyEnabled(enabled: Boolean) {
        synchronized(effectLock) {
            if (isReleased) return

            try {
                checkEffect()
                dolbyEffect.dsOn = enabled
                defaultPrefs.edit().putBoolean(DolbyConstants.PREF_ENABLE, enabled).apply()
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error setting Dolby enabled: ${e.message}")
            }
        }
    }

    fun getCurrentProfile(): Int = synchronized(effectLock) {
        return try {
            checkEffect()
            restoreSavedProfileIfNeeded()
            dolbyEffect.profile
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error getting current profile: ${e.message}")
            0
        }
    }

    fun setCurrentProfile(profile: Int) {
        synchronized(effectLock) {
            if (isReleased) return

            try {
                checkEffect()
                dolbyEffect.profile = profile
                defaultPrefs.edit().putString(DolbyConstants.PREF_PROFILE, profile.toString()).apply()
                if (!verifyProfileSaved(profile)) {
                    DolbyConstants.dlog(TAG, "WARNING: Profile may not have been saved correctly!")
                }
                restoreProfilePreset(profile)
                _currentProfile.value = profile
                DolbyConstants.dlog(TAG, "Profile set to: $profile")
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error setting current profile: ${e.message}")
            }
        }
    }

    private fun restoreProfilePreset(profile: Int) {
        try {
            val prefs = getProfilePrefs(profile)
            val savedPresetGains = prefs.getString(DolbyConstants.PREF_PRESET, null)
            
            if (savedPresetGains != null) {
                val gains = savedPresetGains.split(",").mapNotNull { it.toIntOrNull() }.toIntArray()
                if (gains.size == 20) {
                    dolbyEffect.setDapParameter(DsParam.GEQ_BAND_GAINS, gains, profile)
                    DolbyConstants.dlog(TAG, "Restored preset for profile $profile")
                }
            }
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Failed to restore preset for profile $profile: ${e.message}")
        }
    }

    fun verifyProfileSaved(profile: Int): Boolean {
        val prefs = defaultPrefs.getString(DolbyConstants.PREF_PROFILE, "0")?.toIntOrNull()
        val saved = prefs == profile
        DolbyConstants.dlog(TAG, "Profile verification: requested=$profile, saved=$prefs, match=$saved")
        return saved
    }

    private fun getProfilePrefs(profile: Int): SharedPreferences {
        return context.getSharedPreferences("profile_$profile", Context.MODE_PRIVATE)
    }

    fun getBandMode(): BandMode {
        val mode = defaultPrefs.getString(DolbyConstants.PREF_BAND_MODE, "10")
        return when (mode) {
            "10" -> BandMode.TEN_BAND
            "15" -> BandMode.FIFTEEN_BAND
            "20" -> BandMode.TWENTY_BAND
            else -> BandMode.TEN_BAND
        }
    }

    fun setBandMode(mode: BandMode) {
        defaultPrefs.edit().putString(DolbyConstants.PREF_BAND_MODE, mode.value).apply()
    }

    fun getBassEnhancerEnabled(profile: Int): Boolean = synchronized(effectLock) {
        return try {
            dolbyEffect.getDapParameterBool(DsParam.BASS_ENHANCER_ENABLE, profile)
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error getting bass enhancer: ${e.message}")
            false
        }
    }

    fun setBassEnhancerEnabled(profile: Int, enabled: Boolean) {
        synchronized(effectLock) {
            if (isReleased) return

            try {
                checkEffect()
                dolbyEffect.setDapParameter(DsParam.BASS_ENHANCER_ENABLE, enabled, profile)
                getProfilePrefs(profile).edit().putBoolean(DolbyConstants.PREF_BASS, enabled).apply()
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error setting bass enhancer: ${e.message}")
            }
        }
    }

    private fun parseGainsArray(raw: String?): IntArray? {
        val gains = raw?.split(",")?.mapNotNull { it.trim().toIntOrNull() }?.toIntArray()
        return if (gains != null && gains.size == 20) gains else null
    }

    private fun activeEnhancerOffset(prefs: SharedPreferences, bandIndex: Int): Int {
        var offset = 0
        val bassLevel = prefs.getInt(DolbyConstants.PREF_BASS_LEVEL, 0)
        if (bassLevel > 0) {
            val curve = prefs.getInt(DolbyConstants.PREF_BASS_CURVE, 0)
            val weights = BASS_CURVES.getOrElse(curve) { BASS_CURVES[0] }
            if (bandIndex < weights.size) {
                offset += (bassLevel * BASS_GAIN_MULTIPLIER * weights[bandIndex]).toInt()
            }
        }
        val midLevel = prefs.getInt(DolbyConstants.PREF_MID_LEVEL, 0)
        if (midLevel > 0 && bandIndex in MID_BAND_RANGE) {
            offset += (midLevel * MID_GAIN_MULTIPLIER).toInt()
        }
        val trebleLevel = prefs.getInt(DolbyConstants.PREF_TREBLE_LEVEL, 0)
        if (trebleLevel > 0 && bandIndex in TREBLE_BAND_RANGE) {
            offset += (trebleLevel * TREBLE_GAIN_MULTIPLIER).toInt()
        }
        return offset
    }

    private fun readOrSeedBaseGains(prefs: SharedPreferences, profile: Int): IntArray {
        parseGainsArray(prefs.getString(DolbyConstants.PREF_BASE_PRESET, null))?.let { return it }
        val current = dolbyEffect.getDapParameter(DsParam.GEQ_BAND_GAINS, profile)
        return IntArray(20) { i ->
            val raw = current.getOrElse(i) { 0 }
            raw - activeEnhancerOffset(prefs, i)
        }
    }

    private fun applyBaseAndEnhancersLocked(prefs: SharedPreferences, profile: Int, baseGains: IntArray) {
        val outputGains = IntArray(20) { i ->
            (baseGains.getOrElse(i) { 0 } + activeEnhancerOffset(prefs, i)).coerceIn(-150, 150)
        }
        dolbyEffect.setDapParameter(DsParam.GEQ_BAND_GAINS, outputGains, profile)
        prefs.edit()
            .putString(DolbyConstants.PREF_BASE_PRESET, baseGains.joinToString(","))
            .putString(DolbyConstants.PREF_PRESET, outputGains.joinToString(","))
            .apply()
    }

    private fun updateEnhancerLevel(
        profile: Int,
        level: Int,
        levelKey: String,
        enableKey: String,
        label: String,
        alsoToggleDapBass: Boolean = false
    ) {
        if (isReleased) return
        if (level !in 0..100) {
            DolbyConstants.dlog(TAG, "Invalid $label level: $level")
            throw IllegalArgumentException("$label level must be between 0 and 100")
        }
        synchronized(effectLock) {
            if (isReleased) return
            val prefs = getProfilePrefs(profile)
            checkEffect()
            val baseGains = readOrSeedBaseGains(prefs, profile)
            prefs.edit()
                .putInt(levelKey, level)
                .putBoolean(enableKey, level > 0)
                .apply()
            if (alsoToggleDapBass) {
                dolbyEffect.setDapParameter(DsParam.BASS_ENHANCER_ENABLE, level > 0, profile)
            }
            applyBaseAndEnhancersLocked(prefs, profile, baseGains)
        }
    }

    fun getBassLevel(profile: Int): Int {
        val prefs = getProfilePrefs(profile)
        return prefs.getInt(DolbyConstants.PREF_BASS_LEVEL, 0)
    }

    fun getBassCurve(profile: Int): Int {
        val prefs = getProfilePrefs(profile)
        return prefs.getInt(DolbyConstants.PREF_BASS_CURVE, 0)
    }

    fun setBassCurve(profile: Int, curve: Int) {
        synchronized(effectLock) {
            if (isReleased) return
            val prefs = getProfilePrefs(profile)
            val previousCurve = prefs.getInt(DolbyConstants.PREF_BASS_CURVE, 0)
            if (previousCurve == curve) return
            val level = prefs.getInt(DolbyConstants.PREF_BASS_LEVEL, 0)
            if (level <= 0) {
                prefs.edit().putInt(DolbyConstants.PREF_BASS_CURVE, curve).apply()
                return
            }
            checkEffect()
            val baseGains = readOrSeedBaseGains(prefs, profile)
            prefs.edit().putInt(DolbyConstants.PREF_BASS_CURVE, curve).apply()
            applyBaseAndEnhancersLocked(prefs, profile, baseGains)
        }
    }

    fun setBassLevel(profile: Int, level: Int) = updateEnhancerLevel(
        profile = profile,
        level = level,
        levelKey = DolbyConstants.PREF_BASS_LEVEL,
        enableKey = DolbyConstants.PREF_BASS,
        label = "Bass",
        alsoToggleDapBass = true
    )

    fun getTrebleEnhancerEnabled(profile: Int): Boolean {
        val prefs = getProfilePrefs(profile)
        return prefs.getBoolean(DolbyConstants.PREF_TREBLE, false)
    }

    fun setTrebleEnhancerEnabled(profile: Int, enabled: Boolean) {
        getProfilePrefs(profile).edit().putBoolean(DolbyConstants.PREF_TREBLE, enabled).apply()
    }

    fun getTrebleLevel(profile: Int): Int {
        val prefs = getProfilePrefs(profile)
        return prefs.getInt(DolbyConstants.PREF_TREBLE_LEVEL, 0)
    }

    fun setTrebleLevel(profile: Int, level: Int) = updateEnhancerLevel(
        profile = profile,
        level = level,
        levelKey = DolbyConstants.PREF_TREBLE_LEVEL,
        enableKey = DolbyConstants.PREF_TREBLE,
        label = "Treble"
    )

    fun getVolumeLevelerEnabled(profile: Int): Boolean = synchronized(effectLock) {
        if (!volumeLevelerSupported) return false
        return try {
            dolbyEffect.getDapParameterBool(DsParam.VOLUME_LEVELER_ENABLE, profile)
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error getting volume leveler: ${e.message}")
            false
        }
    }

    fun setVolumeLevelerEnabled(profile: Int, enabled: Boolean) {
        synchronized(effectLock) {
            if (!volumeLevelerSupported || isReleased) return

            try {
                checkEffect()
                dolbyEffect.setDapParameter(DsParam.VOLUME_LEVELER_ENABLE, enabled, profile)
                getProfilePrefs(profile).edit().putBoolean(DolbyConstants.PREF_VOLUME, enabled).apply()
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error setting volume leveler: ${e.message}")
            }
        }
    }

    fun getIeqPreset(profile: Int): Int = synchronized(effectLock) {
        return try {
            dolbyEffect.getDapParameterInt(DsParam.IEQ_PRESET, profile)
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error getting IEQ preset: ${e.message}")
            0
        }
    }

    fun setIeqPreset(profile: Int, preset: Int) {
        synchronized(effectLock) {
            if (isReleased) return

            try {
                checkEffect()
                dolbyEffect.setDapParameter(DsParam.IEQ_PRESET, preset, profile)
                getProfilePrefs(profile).edit().putString(DolbyConstants.PREF_IEQ, preset.toString()).apply()
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error setting IEQ preset: ${e.message}")
            }
        }
    }

    fun getHeadphoneVirtualizerEnabled(profile: Int): Boolean = synchronized(effectLock) {
        return try {
            dolbyEffect.getDapParameterBool(DsParam.HEADPHONE_VIRTUALIZER, profile)
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error getting headphone virtualizer: ${e.message}")
            false
        }
    }

    fun setHeadphoneVirtualizerEnabled(profile: Int, enabled: Boolean) {
        synchronized(effectLock) {
            if (isReleased) return

            try {
                checkEffect()
                dolbyEffect.setDapParameter(DsParam.HEADPHONE_VIRTUALIZER, enabled, profile)
                getProfilePrefs(profile).edit().putBoolean(DolbyConstants.PREF_HP_VIRTUALIZER, enabled).apply()
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error setting headphone virtualizer: ${e.message}")
            }
        }
    }

    fun getSpeakerVirtualizerEnabled(profile: Int): Boolean = synchronized(effectLock) {
        return try {
            dolbyEffect.getDapParameterBool(DsParam.SPEAKER_VIRTUALIZER, profile)
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error getting speaker virtualizer: ${e.message}")
            false
        }
    }

    fun setSpeakerVirtualizerEnabled(profile: Int, enabled: Boolean) {
        synchronized(effectLock) {
            if (isReleased) return

            try {
                checkEffect()
                dolbyEffect.setDapParameter(DsParam.SPEAKER_VIRTUALIZER, enabled, profile)
                getProfilePrefs(profile).edit().putBoolean(DolbyConstants.PREF_SPK_VIRTUALIZER, enabled).apply()
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error setting speaker virtualizer: ${e.message}")
            }
        }
    }

    fun getStereoWideningAmount(profile: Int): Int = synchronized(effectLock) {
        if (!stereoWideningSupported) return 0
        return try {
            dolbyEffect.getDapParameterInt(DsParam.STEREO_WIDENING_AMOUNT, profile)
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error getting stereo widening: ${e.message}")
            32
        }
    }

    fun setStereoWideningAmount(profile: Int, amount: Int) {
        synchronized(effectLock) {
            if (!stereoWideningSupported || isReleased) return

            try {
                checkEffect()
                dolbyEffect.setDapParameter(DsParam.STEREO_WIDENING_AMOUNT, amount, profile)
                getProfilePrefs(profile).edit().putInt(DolbyConstants.PREF_STEREO_WIDENING, amount).apply()
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error setting stereo widening: ${e.message}")
            }
        }
    }

    fun getDialogueEnhancerEnabled(profile: Int): Boolean = synchronized(effectLock) {
        return try {
            dolbyEffect.getDapParameterBool(DsParam.DIALOGUE_ENHANCER_ENABLE, profile)
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error getting dialogue enhancer: ${e.message}")
            false
        }
    }

    fun setDialogueEnhancerEnabled(profile: Int, enabled: Boolean) {
        synchronized(effectLock) {
            if (isReleased) return

            try {
                checkEffect()
                dolbyEffect.setDapParameter(DsParam.DIALOGUE_ENHANCER_ENABLE, enabled, profile)
                getProfilePrefs(profile).edit().putBoolean(DolbyConstants.PREF_DIALOGUE, enabled).apply()
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error setting dialogue enhancer: ${e.message}")
            }
        }
    }

    fun getDialogueEnhancerAmount(profile: Int): Int = synchronized(effectLock) {
        return try {
            dolbyEffect.getDapParameterInt(DsParam.DIALOGUE_ENHANCER_AMOUNT, profile)
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error getting dialogue enhancer amount: ${e.message}")
            6
        }
    }

    fun setDialogueEnhancerAmount(profile: Int, amount: Int) {
        synchronized(effectLock) {
            if (isReleased) return

            try {
                checkEffect()
                dolbyEffect.setDapParameter(DsParam.DIALOGUE_ENHANCER_AMOUNT, amount, profile)
                getProfilePrefs(profile).edit().putInt(DolbyConstants.PREF_DIALOGUE_AMOUNT, amount).apply()
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error setting dialogue enhancer amount: ${e.message}")
            }
        }
    }

    fun getEqualizerGains(profile: Int, bandMode: BandMode): List<BandGain> = synchronized(effectLock) {
        return try {
            val gains = dolbyEffect.getDapParameter(DsParam.GEQ_BAND_GAINS, profile)
            deserializeGains(gains, bandMode)
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error getting equalizer gains: ${e.message}")
            val frequencies = when (bandMode) {
                BandMode.TEN_BAND -> BAND_FREQUENCIES_10
                BandMode.FIFTEEN_BAND -> BAND_FREQUENCIES_15
                BandMode.TWENTY_BAND -> BAND_FREQUENCIES_20
            }
            frequencies.map { BandGain(frequency = it, gain = 0) }
        }
    }

    fun setEqualizerGains(profile: Int, bandGains: List<BandGain>, bandMode: BandMode) {
        synchronized(effectLock) {
            if (isReleased) return

            try {
                checkEffect()
                val prefs = getProfilePrefs(profile)
                val gains = serializeGains(bandGains, bandMode)
                dolbyEffect.setDapParameter(DsParam.GEQ_BAND_GAINS, gains, profile)
                val baseGains = IntArray(20) { i ->
                    gains[i] - activeEnhancerOffset(prefs, i)
                }
                prefs.edit()
                    .putString(DolbyConstants.PREF_PRESET, gains.joinToString(","))
                    .putString(DolbyConstants.PREF_BASE_PRESET, baseGains.joinToString(","))
                    .apply()
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error setting equalizer gains: ${e.message}")
            }
        }
    }

    fun resetEnhancersAndGains(profile: Int, bandGains: List<BandGain>, bandMode: BandMode) {
        synchronized(effectLock) {
            if (isReleased) return

            try {
                checkEffect()
                val gains = serializeGains(bandGains, bandMode)
                dolbyEffect.setDapParameter(DsParam.GEQ_BAND_GAINS, gains, profile)
                val gainsString = gains.joinToString(",")
                getProfilePrefs(profile).edit()
                    .putInt(DolbyConstants.PREF_BASS_LEVEL, 0)
                    .putInt(DolbyConstants.PREF_MID_LEVEL, 0)
                    .putInt(DolbyConstants.PREF_TREBLE_LEVEL, 0)
                    .putBoolean(DolbyConstants.PREF_MID, false)
                    .putBoolean(DolbyConstants.PREF_TREBLE, false)
                    .putString(DolbyConstants.PREF_BASE_PRESET, gainsString)
                    .putString(DolbyConstants.PREF_PRESET, gainsString)
                    .apply()
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error resetting enhancers and gains: ${e.message}")
            }
        }
    }

    fun restoreEnhancerLevelsAndGains(
        profile: Int,
        bassLevel: Int,
        bassCurve: Int,
        midLevel: Int,
        trebleLevel: Int,
        bandGains: List<BandGain>?,
        bandMode: BandMode
    ) {
        synchronized(effectLock) {
            if (isReleased) return

            try {
                checkEffect()
                val prefs = getProfilePrefs(profile)
                prefs.edit()
                    .putInt(DolbyConstants.PREF_BASS_LEVEL, bassLevel.coerceIn(0, 100))
                    .putInt(DolbyConstants.PREF_BASS_CURVE, bassCurve)
                    .putInt(DolbyConstants.PREF_MID_LEVEL, midLevel.coerceIn(0, 100))
                    .putInt(DolbyConstants.PREF_TREBLE_LEVEL, trebleLevel.coerceIn(0, 100))
                    .apply()
                if (bandGains != null) {
                    val gains = serializeGains(bandGains, bandMode)
                    dolbyEffect.setDapParameter(DsParam.GEQ_BAND_GAINS, gains, profile)
                    val baseGains = IntArray(20) { i ->
                        gains[i] - activeEnhancerOffset(prefs, i)
                    }
                    prefs.edit()
                        .putString(DolbyConstants.PREF_PRESET, gains.joinToString(","))
                        .putString(DolbyConstants.PREF_BASE_PRESET, baseGains.joinToString(","))
                        .apply()
                } else {
                    val baseGains = readOrSeedBaseGains(prefs, profile)
                    applyBaseAndEnhancersLocked(prefs, profile, baseGains)
                }
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error restoring enhancer snapshot: ${e.message}")
            }
        }
    }

    fun getPresetName(profile: Int): String = synchronized(effectLock) {
        return try {
            val gains = dolbyEffect.getDapParameter(DsParam.GEQ_BAND_GAINS, profile)
            
            val tenBandGains = gains.filterIndexed { index, _ -> index % 2 == 0 }
            val currentGainsString = tenBandGains.joinToString(",")
            
            val presetValues = context.resources.getStringArray(R.array.dolby_preset_values)
            val presetNames = context.resources.getStringArray(R.array.dolby_preset_entries)
            
            presetValues.forEachIndexed { index, preset ->
                val presetTenBand = convertTo10Band(preset)
                if (gainsMatch(presetTenBand, currentGainsString)) {
                    return presetNames[index]
                }
            }
            
            presetsPrefs.all.forEach { (name, value) ->
                val presetTenBand = convertTo10Band(value.toString())
                if (gainsMatch(presetTenBand, currentGainsString)) {
                    return name
                }
            }
            
            context.getString(R.string.dolby_preset_custom)
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error getting preset name: ${e.message}")
            context.getString(R.string.dolby_preset_custom)
        }
    }

    private fun convertTo10Band(gainsString: String): String {
        val gains = gainsString.split(",").map { it.trim().toIntOrNull() ?: 0 }
        
        if (gains.size == 10) {
            return gains.joinToString(",")
        }
        
        if (gains.size == 20) {
            val tenBand = gains.filterIndexed { index, _ -> index % 2 == 0 }
            return tenBand.joinToString(",")
        }
        
        return gainsString
    }

    private fun gainsMatch(gains1: String, gains2: String): Boolean {
        val g1 = gains1.split(",").map { it.trim().toIntOrNull() ?: 0 }
        val g2 = gains2.split(",").map { it.trim().toIntOrNull() ?: 0 }
        
        if (g1.size != g2.size) return false
        
        return g1.zip(g2).all { (a, b) -> kotlin.math.abs(a - b) <= 1 }
    }

    fun getUserPresets(): List<EqualizerPreset> {
        synchronized(presetCacheLock) {
            cachedPresets?.let { return it }
            
            val bandMode = getBandMode()
            val presets = presetsPrefs.all.mapNotNull { (name, value) ->
                try {
                    val valueStr = value as? String ?: return@mapNotNull null
                    parsePreset(name, valueStr)
                } catch (e: Exception) {
                    DolbyConstants.dlog(TAG, "Error parsing preset $name: ${e.message}")
                    null
                }
            }
            
            cachedPresets = presets
            return presets
        }
    }

    private fun parsePreset(name: String, valueStr: String): EqualizerPreset? {
        return try {
            if (valueStr.contains("|")) {
                val parts = valueStr.split("|")
                val presetBandMode = BandMode.fromValue(parts[1])
                val gains = parts[0].split(",").map { it.toInt() }.toIntArray()
                EqualizerPreset(
                    name = name,
                    bandGains = deserializeGains(gains, presetBandMode),
                    isUserDefined = true,
                    bandMode = presetBandMode
                )
            } else {
                val gains = valueStr.split(",").map { it.toInt() }.toIntArray()
                EqualizerPreset(
                    name = name,
                    bandGains = deserializeGains(gains, BandMode.TEN_BAND),
                    isUserDefined = true,
                    bandMode = BandMode.TEN_BAND
                )
            }
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error parsing preset value: ${e.message}")
            null
        }
    }

    fun addUserPreset(name: String, bandGains: List<BandGain>, bandMode: BandMode) {
        try {
            val gains = serializeGains(bandGains, bandMode).joinToString(",")
            val value = "$gains|${bandMode.value}"
            presetsPrefs.edit().putString(name, value).apply()
            
            synchronized(presetCacheLock) {
                cachedPresets = null
            }
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error adding user preset: ${e.message}")
        }
    }

    fun deleteUserPreset(name: String) {
        try {
            presetsPrefs.edit().remove(name).apply()
            
            synchronized(presetCacheLock) {
                cachedPresets = null
            }
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error deleting user preset: ${e.message}")
        }
    }

    fun resetProfile(profile: Int) {
        synchronized(effectLock) {
            if (isReleased) return

            try {
                checkEffect()
                dolbyEffect.resetProfileSpecificSettings(profile)
                context.deleteSharedPreferences("profile_$profile")
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error resetting profile: ${e.message}")
            }
        }
    }

    fun resetAllProfiles() {
        synchronized(effectLock) {
            if (isReleased) return

            try {
                checkEffect()
                context.resources.getStringArray(R.array.dolby_profile_values)
                    .map { it.toInt() }
                    .forEach { resetProfile(it) }
                setCurrentProfile(0)
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error resetting all profiles: ${e.message}")
            }
        }
    }

    private fun deserializeGains(gains: IntArray, bandMode: BandMode): List<BandGain> {
        val frequencies = when (bandMode) {
            BandMode.TEN_BAND -> BAND_FREQUENCIES_10
            BandMode.FIFTEEN_BAND -> BAND_FREQUENCIES_15
            BandMode.TWENTY_BAND -> BAND_FREQUENCIES_20
        }
        
        val indices = when (bandMode) {
            BandMode.TEN_BAND -> TEN_BAND_INDICES
            BandMode.FIFTEEN_BAND -> FIFTEEN_BAND_INDICES
            BandMode.TWENTY_BAND -> (0..19).toList()
        }
        
        return frequencies.mapIndexed { index, freq ->
            val gainIndex = indices.getOrNull(index) ?: index
            BandGain(frequency = freq, gain = gains.getOrElse(gainIndex) { 0 })
        }
    }

    private fun serializeGains(bandGains: List<BandGain>, bandMode: BandMode): IntArray {
        val result = IntArray(20) { 0 }
        
        when (bandMode) {
            BandMode.TEN_BAND -> {
                TEN_BAND_INDICES.forEachIndexed { index, targetIndex ->
                    if (index < bandGains.size && targetIndex < 20) {
                        result[targetIndex] = bandGains[index].gain
                    }
                }
                for (i in 0 until 19 step 2) {
                    if (i + 2 < 20) {
                        result[i + 1] = (result[i] + result[i + 2]) / 2
                    }
                }   
                result[19] = result[18]
            }
            BandMode.FIFTEEN_BAND -> {
                FIFTEEN_BAND_INDICES.forEachIndexed { index, targetIndex ->
                    if (index < bandGains.size && targetIndex < 20) {
                        result[targetIndex] = bandGains[index].gain
                    }
                }
                val missing = (0..19).filter { it !in FIFTEEN_BAND_INDICES }
                missing.forEach { idx ->
                    val prev = FIFTEEN_BAND_INDICES.filter { it < idx }.maxOrNull() ?: 0
                    val next = FIFTEEN_BAND_INDICES.filter { it > idx }.minOrNull() ?: 19
                    
                    if (prev < idx && next > idx && prev < 20 && next < 20) {
                        val prevValue = result[prev]
                        val nextValue = result[next]
                        val ratio = (idx - prev).toFloat() / (next - prev)
                        result[idx] = (prevValue + ratio * (nextValue - prevValue)).toInt()
                    } else if (prev < 20) {
                        result[idx] = result[prev]
                    }
                }
            }
            BandMode.TWENTY_BAND -> {
                bandGains.forEachIndexed { index, bandGain ->
                    if (index < 20) {
                        result[index] = bandGain.gain
                    }
                }
            }
        }
        
        return result
    }

    fun getMidEnhancerEnabled(profile: Int): Boolean {
        val prefs = getProfilePrefs(profile)
        return prefs.getBoolean(DolbyConstants.PREF_MID, false)
    }

    fun setMidEnhancerEnabled(profile: Int, enabled: Boolean) {
        getProfilePrefs(profile).edit().putBoolean(DolbyConstants.PREF_MID, enabled).apply()
    }

    fun getMidLevel(profile: Int): Int {
        val prefs = getProfilePrefs(profile)
        return prefs.getInt(DolbyConstants.PREF_MID_LEVEL, 0)
    }

    fun setMidLevel(profile: Int, level: Int) = updateEnhancerLevel(
        profile = profile,
        level = level,
        levelKey = DolbyConstants.PREF_MID_LEVEL,
        enableKey = DolbyConstants.PREF_MID,
        label = "Mid"
    )

    private fun release() {
        synchronized(effectLock) {
            if (!isReleased) {
                DolbyConstants.dlog(TAG, "Releasing repository resources")
                isReleased = true
                try {
                    dolbyEffect.release()
                } catch (e: Exception) {
                    DolbyConstants.dlog(TAG, "Error releasing effect: ${e.message}")
                }
            }
        }
    }

    override fun close() {
        release()
    }

    companion object {
        private const val TAG = "DolbyRepository"
        private const val EFFECT_PRIORITY = 100

        private const val BASS_GAIN_MULTIPLIER = 1.4f
        private const val MID_GAIN_MULTIPLIER = 1.3f
        private const val TREBLE_GAIN_MULTIPLIER = 1.5f

        private val MID_BAND_RANGE = 5..13
        private val TREBLE_BAND_RANGE = 14..19

        @Volatile
        private var instance: DolbyRepository? = null
        private val instanceLock = Any()

        fun get(context: Context): DolbyRepository {
            val appContext = context.applicationContext
            synchronized(instanceLock) {
                val existing = instance
                if (existing != null && !existing.isReleased) {
                    return existing
                }
                return DolbyRepository(appContext).also { instance = it }
            }
        }
        
        private val ATTRIBUTES_MEDIA = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .build()

        val BAND_FREQUENCIES_20 = listOf(
            47, 141, 234, 328, 469, 656, 844, 1031, 1313, 1688,
            2250, 3000, 3750, 4688, 5813, 7125, 9000, 11250, 13875, 19688
        )
        
        private val TEN_BAND_INDICES = listOf(0, 2, 4, 6, 8, 10, 12, 14, 16, 18)
        
        private val FIFTEEN_BAND_INDICES = listOf(0, 1, 2, 3, 4, 5, 6, 8, 11, 12, 14, 15, 17, 18, 19)

        val BAND_FREQUENCIES_10 = TEN_BAND_INDICES.map { BAND_FREQUENCIES_20[it] }

        val BAND_FREQUENCIES_15 = FIFTEEN_BAND_INDICES.map { BAND_FREQUENCIES_20[it] }
        
        private val BASS_CURVES = listOf(
            floatArrayOf(
                1.00f, 1.00f, 0.95f, 0.90f, 0.80f, 0.70f, 0.55f, 0.40f, 0.25f, 0.15f,
                0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f
            ),
            floatArrayOf(
                1.20f, 1.15f, 1.05f, 0.90f, 0.70f, 0.55f, 0.40f, 0.25f, 0.10f, 0.05f,
                0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f
            ),
            floatArrayOf(
                0.90f, 0.95f, 1.00f, 1.00f, 0.90f, 0.75f, 0.60f, 0.45f, 0.30f, 0.20f,
                0.10f, 0.05f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f
            )
        )
    }
}
