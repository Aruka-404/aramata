package com.aruka.aramata.activity

import android.os.Bundle
import android.widget.Button
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.aruka.aramata.R
import com.aruka.aramata.preference.AppLanguage
import com.aruka.aramata.preference.LocaleManager
import com.aruka.aramata.service.CursorPreset
import com.aruka.aramata.service.CursorSettings
import com.aruka.aramata.service.CursorSettingsManager
import kotlinx.coroutines.launch
import java.util.Locale

class CursorSettingsActivity : AppCompatActivity() {

    private val defaultPreset = CursorPreset.BALANCED
    private val minDisplaySpeed = 1.0f
    private val normalDisplaySpeed = 2.0f
    private val maxDisplaySpeed = 3.0f
    private val minEngineSpeed = 1.0f
    private val normalEngineSpeed = 1.4f
    private val maxEngineSpeed = 2.0f

    private lateinit var btnBack: Button
    private lateinit var btnLanguageToggle: Button
    private lateinit var btnReset: Button

    private lateinit var seekBarSmoothness: SeekBar
    private lateinit var seekBarSpeed: SeekBar
    private lateinit var seekBarCursorSize: SeekBar
    private lateinit var seekBarCursorOpacity: SeekBar

    private lateinit var tvSmoothnessValue: TextView
    private lateinit var tvSpeedValue: TextView
    private lateinit var tvCursorSizeValue: TextView
    private lateinit var tvCursorOpacityValue: TextView
    private lateinit var switchDoubleBlinkTap: Switch
    private lateinit var switchLeftWinkBlink: Switch
    private lateinit var switchRightWinkBlink: Switch
    private lateinit var switchLeftWinkLeftWink: Switch
    private lateinit var switchRightWinkRightWink: Switch
    private lateinit var switchGestureDebugOverlay: Switch

    private var isApplyingSettings = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_cursor_settings)

        initializeViews()
        setupLanguageToggle()
        setupSeekBars()
        setupButtons()

        CursorSettingsManager.initialize(this)
        observeSettings()
    }

    private fun initializeViews() {
        btnBack = findViewById(R.id.btnBack)
        btnLanguageToggle = findViewById(R.id.btnLanguageToggle)
        btnReset = findViewById(R.id.btnReset)

        seekBarSmoothness = findViewById(R.id.seekBarSmoothness)
        seekBarSpeed = findViewById(R.id.seekBarSpeed)
        seekBarCursorSize = findViewById(R.id.seekBarCursorSize)
        seekBarCursorOpacity = findViewById(R.id.seekBarCursorOpacity)

        tvSmoothnessValue = findViewById(R.id.tvSmoothnessValue)
        tvSpeedValue = findViewById(R.id.tvSpeedValue)
        tvCursorSizeValue = findViewById(R.id.tvCursorSizeValue)
        tvCursorOpacityValue = findViewById(R.id.tvCursorOpacityValue)
        switchDoubleBlinkTap = findViewById(R.id.switchDoubleBlinkTap)
        switchLeftWinkBlink = findViewById(R.id.switchLeftWinkBlink)
        switchRightWinkBlink = findViewById(R.id.switchRightWinkBlink)
        switchLeftWinkLeftWink = findViewById(R.id.switchLeftWinkLeftWink)
        switchRightWinkRightWink = findViewById(R.id.switchRightWinkRightWink)
        switchGestureDebugOverlay = findViewById(R.id.switchGestureDebugOverlay)
    }

    private fun setupLanguageToggle() {
        updateLanguageToggleLabel()

        btnLanguageToggle.alpha = 0f
        btnLanguageToggle.translationY = -10f
        btnLanguageToggle.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(220L)
            .start()

        btnLanguageToggle.setOnClickListener {
            val nextLanguage = when (LocaleManager.getCurrentLanguage(this)) {
                AppLanguage.INDONESIAN -> AppLanguage.ENGLISH
                AppLanguage.ENGLISH -> AppLanguage.INDONESIAN
            }

            btnLanguageToggle.animate()
                .alpha(0f)
                .setDuration(120L)
                .withEndAction {
                    val changed = LocaleManager.updateLanguage(this, nextLanguage)
                    updateLanguageToggleLabel(nextLanguage)
                    btnLanguageToggle.animate()
                        .alpha(1f)
                        .setDuration(180L)
                        .start()

                    if (changed) {
                        Toast.makeText(
                            this,
                            getString(R.string.language_changed, getString(nextLanguage.labelRes)),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
                .start()
        }
    }

    private fun updateLanguageToggleLabel(language: AppLanguage = LocaleManager.getCurrentLanguage(this)) {
        btnLanguageToggle.text = getString(
            R.string.language_toggle_format,
            getString(
                when (language) {
                    AppLanguage.ENGLISH -> R.string.language_short_english
                    AppLanguage.INDONESIAN -> R.string.language_short_indonesian
                }
            )
        )
    }

    private fun setupSeekBars() {
        seekBarSmoothness.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val value = 0.1f + (progress / 80f) * 0.8f
                tvSmoothnessValue.text = formatDecimal(value, 2)
                if (fromUser && !isApplyingSettings) {
                    updateSettings()
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}

            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        seekBarSpeed.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val displayValue = progressToDisplaySpeed(progress)
                tvSpeedValue.text = formatSpeedValue(displayValue)

                if (fromUser && !isApplyingSettings) {
                    updateSettings()
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}

            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        seekBarCursorSize.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val value = 0.5f + (progress / 150f) * 1.5f
                tvCursorSizeValue.text = formatDecimal(value, 1)
                if (fromUser && !isApplyingSettings) {
                    updateSettings()
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}

            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        seekBarCursorOpacity.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val value = 0.3f + (progress / 70f) * 0.7f
                tvCursorOpacityValue.text = getString(R.string.cursor_value_percent, (value * 100).toInt())
                if (fromUser && !isApplyingSettings) {
                    updateSettings()
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}

            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        val gestureToggleListener = { _: android.widget.CompoundButton, _: Boolean ->
            if (!isApplyingSettings) {
                updateSettings()
            }
        }
        switchDoubleBlinkTap.setOnCheckedChangeListener(gestureToggleListener)
        switchLeftWinkBlink.setOnCheckedChangeListener(gestureToggleListener)
        switchRightWinkBlink.setOnCheckedChangeListener(gestureToggleListener)
        switchLeftWinkLeftWink.setOnCheckedChangeListener(gestureToggleListener)
        switchRightWinkRightWink.setOnCheckedChangeListener(gestureToggleListener)
        switchGestureDebugOverlay.setOnCheckedChangeListener(gestureToggleListener)
    }

    private fun setupButtons() {
        btnBack.setOnClickListener {
            finish()
        }

        btnReset.setOnClickListener {
            resetToDefaultSettings()
        }
    }

    private fun observeSettings() {
        lifecycleScope.launch {
            CursorSettingsManager.currentSettings.collect { settings ->
                applySettingsToUI(settings)
            }
        }
    }

    private fun resetToDefaultSettings() {
        CursorSettingsManager.applyPreset(this, defaultPreset)
        applySettingsToUI(defaultPreset.settings)
        Toast.makeText(this, getString(R.string.cursor_settings_default_restored), Toast.LENGTH_SHORT).show()
    }

    private fun applySettingsToUI(settings: CursorSettings) {
        isApplyingSettings = true

        seekBarSmoothness.progress = ((settings.smoothness - 0.1f) / 0.8f * 80f).toInt()
        seekBarSpeed.progress = displaySpeedToProgress(engineSpeedToDisplaySpeed(settings.cursormovementspeed))
        seekBarCursorSize.progress = ((settings.cursorSize - 0.5f) / 1.5f * 150f).toInt()
        seekBarCursorOpacity.progress = ((settings.cursorOpacity - 0.3f) / 0.7f * 70f).toInt()
        switchDoubleBlinkTap.isChecked = settings.doubleBlinkTapEnabled
        switchLeftWinkBlink.isChecked = settings.leftWinkBlinkEnabled
        switchRightWinkBlink.isChecked = settings.rightWinkBlinkEnabled
        switchLeftWinkLeftWink.isChecked = settings.leftWinkLeftWinkEnabled
        switchRightWinkRightWink.isChecked = settings.rightWinkRightWinkEnabled
        switchGestureDebugOverlay.isChecked = settings.gestureDebugOverlayEnabled

        tvSmoothnessValue.text = formatDecimal(settings.smoothness, 2)
        tvSpeedValue.text = formatSpeedValue(engineSpeedToDisplaySpeed(settings.cursormovementspeed))
        tvCursorSizeValue.text = formatDecimal(settings.cursorSize, 1)
        tvCursorOpacityValue.text = getString(R.string.cursor_value_percent, (settings.cursorOpacity * 100).toInt())

        isApplyingSettings = false
    }

    private fun updateSettings() {
        val currentSettings = CursorSettingsManager.currentSettings.value

        val settings = CursorSettings(
            responsiveness = currentSettings.responsiveness,
            smoothness = 0.1f + (seekBarSmoothness.progress / 80f) * 0.8f,
            cursormovementspeed = displaySpeedToEngineSpeed(progressToDisplaySpeed(seekBarSpeed.progress)),
            cursorSize = 0.5f + (seekBarCursorSize.progress / 150f) * 1.5f,
            cursorOpacity = 0.3f + (seekBarCursorOpacity.progress / 70f) * 0.7f,
            animationDuration = currentSettings.animationDuration,
            margins = currentSettings.margins,
            minMovementThreshold = currentSettings.minMovementThreshold,
            doubleBlinkTapEnabled = switchDoubleBlinkTap.isChecked,
            leftWinkBlinkEnabled = switchLeftWinkBlink.isChecked,
            rightWinkBlinkEnabled = switchRightWinkBlink.isChecked,
            leftWinkLeftWinkEnabled = switchLeftWinkLeftWink.isChecked,
            rightWinkRightWinkEnabled = switchRightWinkRightWink.isChecked,
            gestureDebugOverlayEnabled = switchGestureDebugOverlay.isChecked
        )

        CursorSettingsManager.updateSettings(this, settings)
    }

    private fun formatDecimal(value: Float, decimals: Int): String {
        return String.format(Locale.getDefault(), "%.${decimals}f", value)
    }

    private fun formatSpeedValue(value: Float): String {
        return formatDecimal(value, 1)
    }

    private fun progressToDisplaySpeed(progress: Int): Float {
        return minDisplaySpeed + (progress.coerceIn(0, 100) / 100f) * (maxDisplaySpeed - minDisplaySpeed)
    }

    private fun displaySpeedToProgress(displaySpeed: Float): Int {
        val normalized = (displaySpeed.coerceIn(minDisplaySpeed, maxDisplaySpeed) - minDisplaySpeed) /
            (maxDisplaySpeed - minDisplaySpeed)
        return (normalized * 100f).toInt()
    }

    private fun displaySpeedToEngineSpeed(displaySpeed: Float): Float {
        val clamped = displaySpeed.coerceIn(minDisplaySpeed, maxDisplaySpeed)
        return if (clamped <= normalDisplaySpeed) {
            val progress = (clamped - minDisplaySpeed) / (normalDisplaySpeed - minDisplaySpeed)
            minEngineSpeed + ((normalEngineSpeed - minEngineSpeed) * progress)
        } else {
            val progress = (clamped - normalDisplaySpeed) / (maxDisplaySpeed - normalDisplaySpeed)
            normalEngineSpeed + ((maxEngineSpeed - normalEngineSpeed) * progress)
        }
    }

    private fun engineSpeedToDisplaySpeed(engineSpeed: Float): Float {
        val clamped = engineSpeed.coerceIn(minEngineSpeed, maxEngineSpeed)
        return if (clamped <= normalEngineSpeed) {
            val progress = (clamped - minEngineSpeed) / (normalEngineSpeed - minEngineSpeed)
            minDisplaySpeed + ((normalDisplaySpeed - minDisplaySpeed) * progress)
        } else {
            val progress = (clamped - normalEngineSpeed) / (maxEngineSpeed - normalEngineSpeed)
            normalDisplaySpeed + ((maxDisplaySpeed - normalDisplaySpeed) * progress)
        }
    }
}
