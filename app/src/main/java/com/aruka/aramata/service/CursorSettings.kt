package com.aruka.aramata.service

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.annotation.StringRes
import com.aruka.aramata.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

private const val DEFAULT_CURSOR_MOVEMENT_SPEED = 1.4f

data class CursorSettings(
    val responsiveness: Float = 0.25f,
    val smoothness: Float = 0.6f,
    val cursormovementspeed: Float = DEFAULT_CURSOR_MOVEMENT_SPEED,
    val animationDuration: Long = 150L,
    val cursorSize: Float = 1.0f,
    val margins: Float = 40f,
    val minMovementThreshold: Float = 3f,
    val cursorOpacity: Float = 0.8f,
    val doubleBlinkTapEnabled: Boolean = true,
    val leftWinkBlinkEnabled: Boolean = true,
    val rightWinkBlinkEnabled: Boolean = true,
    val leftWinkLeftWinkEnabled: Boolean = true,
    val rightWinkRightWinkEnabled: Boolean = true,
    val gestureDebugOverlayEnabled: Boolean = false,
)

enum class CursorPreset(
    @StringRes val displayNameRes: Int,
    val settings: CursorSettings,
) {
    // Legacy quick presets are kept for backwards compatibility with stored values.
    PRECISION(
        R.string.cursor_preset_precision,
        CursorSettings(
            responsiveness = 0.15f,
            smoothness = 0.75f,
            cursormovementspeed = DEFAULT_CURSOR_MOVEMENT_SPEED,
            animationDuration = 200L,
            cursorSize = 0.9f,
            margins = 40f,
            minMovementThreshold = 2f,
            cursorOpacity = 0.9f,
        ),
    ),

    CALIBRATION(
        R.string.cursor_preset_calibration,
        CursorSettings(
            responsiveness = 0.20f,
            smoothness = 0.70f,
            cursormovementspeed = DEFAULT_CURSOR_MOVEMENT_SPEED,
            animationDuration = 100L,
            cursorSize = 1.0f,
            margins = 40f,
            minMovementThreshold = 3f,
            cursorOpacity = 1.0f,
        ),
    ),

    SMOOTH(
        R.string.cursor_preset_smooth,
        CursorSettings(
            responsiveness = 0.12f,
            smoothness = 0.85f,
            cursormovementspeed = DEFAULT_CURSOR_MOVEMENT_SPEED,
            animationDuration = 250L,
            cursorSize = 1.1f,
            margins = 40f,
            minMovementThreshold = 4f,
            cursorOpacity = 0.8f,
        ),
    ),

    BALANCED(
        R.string.cursor_preset_balanced,
        CursorSettings(
            responsiveness = 0.50f,
            smoothness = 0.6f,
            cursormovementspeed = DEFAULT_CURSOR_MOVEMENT_SPEED,
            animationDuration = 150L,
            cursorSize = 1.0f,
            margins = 40f,
            minMovementThreshold = 3f,
            cursorOpacity = 0.8f,
        ),
    ),

    CUSTOM(R.string.cursor_preset_custom, CursorSettings());

    fun getDisplayName(context: Context): String = context.getString(displayNameRes)
}

object CursorSettingsManager {
    private const val TAG = "CursorSettingsManager"
    private const val PREFS_NAME = "cursor_settings"
    private const val KEY_RESPONSIVENESS = "responsiveness"
    private const val KEY_SMOOTHNESS = "smoothness"
    private const val KEY_SPEED = "speed"
    private const val KEY_ANIMATION_DURATION = "animation_duration"
    private const val KEY_CURSOR_SIZE = "cursor_size"
    private const val KEY_MARGINS = "margins"
    private const val KEY_MIN_MOVEMENT_THRESHOLD = "min_movement_threshold"
    private const val KEY_CURSOR_OPACITY = "cursor_opacity"
    private const val KEY_DOUBLE_BLINK_TAP_ENABLED = "double_blink_tap_enabled"
    private const val KEY_LEFT_WINK_BLINK_ENABLED = "left_wink_blink_enabled"
    private const val KEY_RIGHT_WINK_BLINK_ENABLED = "right_wink_blink_enabled"
    private const val KEY_LEFT_WINK_LEFT_WINK_ENABLED = "left_wink_left_wink_enabled"
    private const val KEY_RIGHT_WINK_RIGHT_WINK_ENABLED = "right_wink_right_wink_enabled"
    private const val KEY_GESTURE_DEBUG_OVERLAY_ENABLED = "gesture_debug_overlay_enabled"
    private const val KEY_SELECTED_PRESET = "selected_preset"

    private val _currentSettings = MutableStateFlow(CursorPreset.BALANCED.settings)
    val currentSettings: StateFlow<CursorSettings> = _currentSettings.asStateFlow()

    private val _selectedPreset = MutableStateFlow(CursorPreset.BALANCED)
    val selectedPreset: StateFlow<CursorPreset> = _selectedPreset.asStateFlow()

    private val isInitialized = AtomicBoolean(false)
    private val currentContext = AtomicReference<Context?>(null)
    private val managementScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val settingsCache = AtomicReference<CursorSettings?>(null)
    private var preferencesListener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private var currentPreferences: SharedPreferences? = null

    private fun normalizePreset(preset: CursorPreset): CursorPreset = when (preset) {
        CursorPreset.BALANCED, CursorPreset.CUSTOM -> preset
        else -> CursorPreset.BALANCED
    }

    private fun readStoredPreset(prefs: SharedPreferences): CursorPreset {
        val storedPresetName = prefs.getString(KEY_SELECTED_PRESET, CursorPreset.BALANCED.name)
        val parsedPreset = try {
            CursorPreset.valueOf(storedPresetName ?: CursorPreset.BALANCED.name)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Invalid preset name: $storedPresetName, using BALANCED")
            CursorPreset.BALANCED
        }
        val normalizedPreset = normalizePreset(parsedPreset)

        if (storedPresetName != null && storedPresetName != normalizedPreset.name) {
            prefs.edit().putString(KEY_SELECTED_PRESET, normalizedPreset.name).apply()
            Log.d(TAG, "Legacy preset $storedPresetName normalized to ${normalizedPreset.name}")
        }

        return normalizedPreset
    }

    fun initialize(context: Context) {
        managementScope.launch {
            try {
                val appContext = context.applicationContext
                currentContext.set(appContext)

                val cached = settingsCache.get()
                if (cached != null) {
                    _currentSettings.value = cached
                    Log.d(TAG, "Quick initialization with cached settings")
                }

                performFullInitialization(appContext)
            } catch (e: Exception) {
                Log.e(TAG, "Error during initialization", e)
                _currentSettings.value = CursorPreset.BALANCED.settings
                _selectedPreset.value = CursorPreset.BALANCED
            }
        }
    }

    fun onActivityLifecycleChanged(newContext: Context) {
        if (currentContext.get()?.applicationContext != newContext.applicationContext) {
            Log.d(TAG, "Activity context changed - adapting quickly")
            managementScope.launch {
                try {
                    currentContext.set(newContext.applicationContext)
                    refreshSettingsQuickly(newContext.applicationContext)
                } catch (e: Exception) {
                    Log.e(TAG, "Error handling activity lifecycle change", e)
                }
            }
        }
    }

    fun onActivityDestroyed() {
        managementScope.launch(NonCancellable) {
            try {
                settingsCache.set(_currentSettings.value)
                preferencesListener?.let { listener ->
                    currentPreferences?.unregisterOnSharedPreferenceChangeListener(listener)
                }
                preferencesListener = null
                currentPreferences = null
                Log.d(TAG, "Quick cleanup completed for activity destruction")
            } catch (e: Exception) {
                Log.e(TAG, "Error during activity destruction cleanup", e)
            }
        }
    }

    private suspend fun performFullInitialization(context: Context) {
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            currentPreferences = prefs

            val preset = readStoredPreset(prefs)

            withContext(Dispatchers.Main) {
                _selectedPreset.value = preset
            }

            val settings = if (preset == CursorPreset.CUSTOM) {
                loadCustomSettings(prefs)
            } else {
                preset.settings
            }

            withContext(Dispatchers.Main) {
                _currentSettings.value = settings
            }

            setupPreferenceListener(prefs)
            settingsCache.set(settings)
            isInitialized.set(true)

            Log.d(TAG, "Full initialization completed - Active preset: ${preset.getDisplayName(context)}")
            Log.d(TAG, "Speed: ${settings.cursormovementspeed}x | Smoothness: ${settings.smoothness} | Responsiveness: ${settings.responsiveness}")
        } catch (e: Exception) {
            Log.e(TAG, "Error in full initialization", e)
            throw e
        }
    }

    private suspend fun refreshSettingsQuickly(context: Context) {
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val currentPreset = normalizePreset(_selectedPreset.value)
            val storedPreset = readStoredPreset(prefs)

            if (storedPreset != currentPreset) {
                withContext(Dispatchers.Main) {
                    _selectedPreset.value = storedPreset
                    _currentSettings.value = if (storedPreset == CursorPreset.CUSTOM) {
                        loadCustomSettings(prefs)
                    } else {
                        storedPreset.settings
                    }
                }
            }

            currentPreferences = prefs
            setupPreferenceListener(prefs)
            Log.d(TAG, "Quick settings refresh completed")
        } catch (e: Exception) {
            Log.e(TAG, "Error in quick settings refresh", e)
        }
    }

    private fun loadCustomSettings(prefs: SharedPreferences): CursorSettings {
        return CursorSettings(
            responsiveness = prefs.getFloat(KEY_RESPONSIVENESS, 0.25f).coerceIn(0.1f, 1.0f),
            smoothness = prefs.getFloat(KEY_SMOOTHNESS, 0.6f).coerceIn(0.1f, 0.9f),
            cursormovementspeed = prefs.getFloat(KEY_SPEED, DEFAULT_CURSOR_MOVEMENT_SPEED).coerceIn(1.0f, 2.0f),
            animationDuration = prefs.getLong(KEY_ANIMATION_DURATION, 150L).coerceIn(50L, 300L),
            cursorSize = prefs.getFloat(KEY_CURSOR_SIZE, 1.0f).coerceIn(0.5f, 2.0f),
            margins = prefs.getFloat(KEY_MARGINS, 32f).coerceIn(10f, 100f),
            minMovementThreshold = prefs.getFloat(KEY_MIN_MOVEMENT_THRESHOLD, 3f).coerceIn(1f, 20f),
            cursorOpacity = prefs.getFloat(KEY_CURSOR_OPACITY, 0.8f).coerceIn(0.3f, 1.0f),
            doubleBlinkTapEnabled = prefs.getBoolean(KEY_DOUBLE_BLINK_TAP_ENABLED, true),
            leftWinkBlinkEnabled = prefs.getBoolean(KEY_LEFT_WINK_BLINK_ENABLED, true),
            rightWinkBlinkEnabled = prefs.getBoolean(KEY_RIGHT_WINK_BLINK_ENABLED, true),
            leftWinkLeftWinkEnabled = prefs.getBoolean(KEY_LEFT_WINK_LEFT_WINK_ENABLED, true),
            rightWinkRightWinkEnabled = prefs.getBoolean(KEY_RIGHT_WINK_RIGHT_WINK_ENABLED, true),
            gestureDebugOverlayEnabled = prefs.getBoolean(KEY_GESTURE_DEBUG_OVERLAY_ENABLED, false),
        )
    }

    private fun setupPreferenceListener(prefs: SharedPreferences) {
        preferencesListener?.let { oldListener ->
            currentPreferences?.unregisterOnSharedPreferenceChangeListener(oldListener)
        }

        preferencesListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            managementScope.launch {
                try {
                    when (key) {
                        KEY_SELECTED_PRESET -> {
                            val presetName = prefs.getString(key, CursorPreset.BALANCED.name)
                            val preset = normalizePreset(
                                try {
                                    CursorPreset.valueOf(presetName ?: CursorPreset.BALANCED.name)
                                } catch (e: IllegalArgumentException) {
                                    CursorPreset.BALANCED
                                }
                            )

                            withContext(Dispatchers.Main) {
                                _selectedPreset.value = preset
                                _currentSettings.value = if (preset == CursorPreset.CUSTOM) {
                                    loadCustomSettings(prefs)
                                } else {
                                    preset.settings
                                }
                            }
                            val presetLabel = currentContext.get()?.let { preset.getDisplayName(it) } ?: preset.name
                            Log.d(TAG, "Preset changed to: $presetLabel")
                        }

                        in listOf(
                            KEY_RESPONSIVENESS,
                            KEY_SMOOTHNESS,
                            KEY_SPEED,
                            KEY_ANIMATION_DURATION,
                            KEY_CURSOR_SIZE,
                            KEY_MARGINS,
                            KEY_MIN_MOVEMENT_THRESHOLD,
                            KEY_CURSOR_OPACITY,
                            KEY_DOUBLE_BLINK_TAP_ENABLED,
                            KEY_LEFT_WINK_BLINK_ENABLED,
                            KEY_RIGHT_WINK_BLINK_ENABLED,
                            KEY_LEFT_WINK_LEFT_WINK_ENABLED,
                            KEY_RIGHT_WINK_RIGHT_WINK_ENABLED,
                            KEY_GESTURE_DEBUG_OVERLAY_ENABLED,
                        ) -> {
                            if (_selectedPreset.value == CursorPreset.CUSTOM) {
                                val updatedSettings = loadCustomSettings(prefs)
                                withContext(Dispatchers.Main) {
                                    _currentSettings.value = updatedSettings
                                }
                                settingsCache.set(updatedSettings)
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error handling preference change for key: $key", e)
                }
            }
        }

        try {
            prefs.registerOnSharedPreferenceChangeListener(preferencesListener)
            Log.d(TAG, "Preference listener registered successfully")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to register preference listener: ${e.message}", e)
        }
    }

    fun updateSettings(context: Context, settings: CursorSettings) {
        managementScope.launch {
            try {
                val appContext = context.applicationContext
                currentContext.set(appContext)

                withContext(Dispatchers.Main) {
                    _currentSettings.value = settings
                    _selectedPreset.value = CursorPreset.CUSTOM
                }

                saveSettings(appContext, settings)
                settingsCache.set(settings)
                Log.d(TAG, "Settings updated with lifecycle awareness")
            } catch (e: Exception) {
                Log.e(TAG, "Error updating settings", e)
            }
        }
    }

    fun applyPreset(context: Context, preset: CursorPreset) {
        managementScope.launch {
            try {
                val appContext = context.applicationContext
                val targetPreset = normalizePreset(preset)
                currentContext.set(appContext)

                withContext(Dispatchers.Main) {
                    _selectedPreset.value = targetPreset
                    _currentSettings.value = targetPreset.settings
                }

                savePreset(appContext, targetPreset)
                settingsCache.set(targetPreset.settings)

                Log.d(TAG, "Preset applied: ${targetPreset.getDisplayName(appContext)}")
                Log.d(TAG, "Speed: ${targetPreset.settings.cursormovementspeed}x | Smoothness: ${targetPreset.settings.smoothness} | Responsiveness: ${targetPreset.settings.responsiveness}")
            } catch (e: Exception) {
                Log.e(TAG, "Error applying preset", e)
            }
        }
    }

    private suspend fun saveSettings(context: Context, settings: CursorSettings) {
        withContext(Dispatchers.IO) {
            try {
                val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                prefs.edit().apply {
                    putFloat(KEY_RESPONSIVENESS, settings.responsiveness)
                    putFloat(KEY_SMOOTHNESS, settings.smoothness)
                    putFloat(KEY_SPEED, settings.cursormovementspeed)
                    putLong(KEY_ANIMATION_DURATION, settings.animationDuration)
                    putFloat(KEY_CURSOR_SIZE, settings.cursorSize)
                    putFloat(KEY_MARGINS, settings.margins)
                    putFloat(KEY_MIN_MOVEMENT_THRESHOLD, settings.minMovementThreshold)
                    putFloat(KEY_CURSOR_OPACITY, settings.cursorOpacity)
                    putBoolean(KEY_DOUBLE_BLINK_TAP_ENABLED, settings.doubleBlinkTapEnabled)
                    putBoolean(KEY_LEFT_WINK_BLINK_ENABLED, settings.leftWinkBlinkEnabled)
                    putBoolean(KEY_RIGHT_WINK_BLINK_ENABLED, settings.rightWinkBlinkEnabled)
                    putBoolean(KEY_LEFT_WINK_LEFT_WINK_ENABLED, settings.leftWinkLeftWinkEnabled)
                    putBoolean(KEY_RIGHT_WINK_RIGHT_WINK_ENABLED, settings.rightWinkRightWinkEnabled)
                    putBoolean(KEY_GESTURE_DEBUG_OVERLAY_ENABLED, settings.gestureDebugOverlayEnabled)
                    putString(KEY_SELECTED_PRESET, CursorPreset.CUSTOM.name)
                    apply()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error saving settings", e)
            }
        }
    }

    private suspend fun savePreset(context: Context, preset: CursorPreset) {
        withContext(Dispatchers.IO) {
            try {
                val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                prefs.edit().apply {
                    putString(KEY_SELECTED_PRESET, preset.name)
                    apply()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error saving preset", e)
            }
        }
    }

    fun getCurrentSettingsSync(): CursorSettings {
        return settingsCache.get() ?: _currentSettings.value
    }

    fun cleanup() {
        try {
            preferencesListener?.let { listener ->
                currentPreferences?.unregisterOnSharedPreferenceChangeListener(listener)
            }
            preferencesListener = null
            currentPreferences = null
            currentContext.set(null)
            managementScope.cancel()
            isInitialized.set(false)
            Log.d(TAG, "Cleanup completed")
        } catch (e: Exception) {
            Log.e(TAG, "Error during cleanup", e)
        }
    }

    fun isProperlyInitialized(): Boolean {
        return isInitialized.get() && currentContext.get() != null
    }
}
