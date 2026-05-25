package com.aruka.aramata.preference

import android.content.Context
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.SharedPreferencesMigration
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.aruka.aramata.R
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import java.util.Locale

enum class AppLanguage(val tag: String, @StringRes val labelRes: Int) {
    ENGLISH("en", R.string.language_english),
    INDONESIAN("id", R.string.language_indonesian);

    companion object {
        fun fromTag(tag: String?): AppLanguage {
            return when (tag?.lowercase(Locale.ROOT)) {
                "id", "in" -> INDONESIAN
                else -> ENGLISH
            }
        }
    }
}

object LocaleManager {
    private const val PREFS_NAME = "AramataSettings"
    private const val KEY_APP_LANGUAGE = "app_language"
    private const val KEY_APP_LANGUAGE_INITIALIZED = "app_language_initialized"

    fun initialize(context: Context) {
        val preferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val language = if (preferences.getBoolean(KEY_APP_LANGUAGE_INITIALIZED, false)) {
            AppLanguage.fromTag(preferences.getString(KEY_APP_LANGUAGE, null))
        } else {
            detectInitialLanguage().also {
                preferences.edit()
                    .putString(KEY_APP_LANGUAGE, it.tag)
                    .putBoolean(KEY_APP_LANGUAGE_INITIALIZED, true)
                    .apply()
            }
        }

        applyLanguage(language)
    }

    fun getCurrentLanguage(context: Context): AppLanguage {
        val preferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return AppLanguage.fromTag(preferences.getString(KEY_APP_LANGUAGE, null))
    }

    fun updateLanguage(context: Context, language: AppLanguage): Boolean {
        val currentLanguage = getCurrentLanguage(context)
        if (currentLanguage == language) {
            return false
        }

        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_APP_LANGUAGE, language.tag)
            .putBoolean(KEY_APP_LANGUAGE_INITIALIZED, true)
            .apply()

        applyLanguage(language)
        return true
    }

    private fun detectInitialLanguage(): AppLanguage {
        val locale = LocaleListCompat.getAdjustedDefault()[0]
        return AppLanguage.fromTag(locale?.language)
    }

    private fun applyLanguage(language: AppLanguage) {
        val currentTags = AppCompatDelegate.getApplicationLocales().toLanguageTags()
        if (currentTags != language.tag) {
            AppCompatDelegate.setApplicationLocales(
                LocaleListCompat.forLanguageTags(language.tag)
            )
        }
    }
}

// Create DataStore instance with automatic SharedPreferences migration
val Context.dataStore: DataStore<Preferences> by preferencesDataStore(
    name = "app_preferences",
    produceMigrations = { context ->
        listOf(
            SharedPreferencesMigration(
                context,
                // Use the default SharedPreferences name that your app was using
                "com.aruka.aramata_preferences"
            )
        )
    }
)

/**
 * Updated utility class to use DataStore instead of SharedPreferences
 * Same API, but now with modern DataStore backend
 */
object PreferenceUtils {
    private const val TAG = "PreferenceUtils"

    // ============================================================================================
// GLOBAL FEATURE FLAGS SYSTEM
// ============================================================================================

    object FeatureFlags {

        // ═══════════════════════════════════════════════════════════════
        // CORE TRACKING FEATURES
        // ═══════════════════════════════════════════════════════════════
        /**
         * Master switch for smart auto zoom functionality
         * Controls: CameraSource auto zoom optimizer
         */
        @Volatile
        var AUTO_ZOOM_ENABLED = true

        // ═══════════════════════════════════════════════════════════════
        // FILTERING AND SMOOTHING FEATURES
        // ═══════════════════════════════════════════════════════════════

        /**
         * Master switch for gaze point stability filtering
         * Controls: GazeDataManager EMA smoothing and stability layer
         */
        @Volatile
        var STABILITY_FILTER_ENABLED = true

        /**
         * Master switch for distance limiter (working distance validation)
         * Controls: GazeDataManager distance validation and grace period
         */
        @Volatile
        var DISTANCE_LIMITER_ENABLED = true

        // ═══════════════════════════════════════════════════════════════
        // VALIDATION AND DEBUG FEATURES
        // ═══════════════════════════════════════════════════════════════

        /**
         * Master switch for debug overlay/visualization
         * Controls: Performance monitors and debug displays
         */
        @Volatile
        var DEBUG_OVERLAY_ENABLED = false

    }

    // CAMERA LIVE VIEWPORT (ASYNC AND SYNC VERSIONS)
    suspend fun isCameraLiveViewportEnabledAsync(context: Context): Boolean {
        val key = booleanPreferencesKey(context.getString(R.string.pref_key_camera_live_viewport))
        return context.dataStore.data.map { preferences ->
            preferences[key] ?: false
        }.first()
    }

    fun isCameraLiveViewportEnabled(context: Context): Boolean {
        return runBlocking {
            isCameraLiveViewportEnabledAsync(context)
        }
    }

}