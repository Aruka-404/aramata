package com.aruka.aramata.activity

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.aruka.aramata.R
import com.aruka.aramata.preference.AppLanguage
import com.aruka.aramata.preference.LocaleManager
import com.aruka.aramata.normalizer.DeviceConfig
import com.aruka.aramata.core.EyeTrackingCore
import com.aruka.aramata.core.GazeDataManager
import com.aruka.aramata.service.CursorOverlayService
import com.aruka.aramata.service.CursorSettingsManager
import com.aruka.aramata.service.DataLoggingService
import kotlinx.coroutines.*

/**
 * DataLoggingActivity - Enhanced with GPU Delegate Support Display
 * Version: 2.1 - Shows GPU check results at the top
 */
class DataLoggingActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "DataLoggingActivity"
        private const val UPDATE_INTERVAL_MS = 1000L
    }

    // UI Components
    private lateinit var logTextView: TextView
    private lateinit var scrollView: ScrollView
    private lateinit var startLoggingBtn: Button
    private lateinit var stopLoggingBtn: Button
    private lateinit var exportDataBtn: Button
    private lateinit var clearDataBtn: Button
    private lateinit var statusTextView: TextView
    private lateinit var realTimeStatsText: TextView

    // UI Update Management
    private var uiUpdateJob: Job? = null
    private var serviceMonitorJob: Job? = null

    // Handlers
    private val mainHandler = Handler(Looper.getMainLooper())

    // Statistics tracking
    private var sessionStartTime = 0L

    // Service status tracking
    private var cursorServiceRunning = false
    private var calibrationInProgress = false

    // GPU check results cache
    private var gpuCheckPerformed = false
    private var gpuIsSupported = false
    private var gpuCheckDetails = ""

    // Service monitoring receiver
    private val serviceStatusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                "CURSOR_SERVICE_STARTED" -> {
                    cursorServiceRunning = true
                    Log.d(TAG, "Cursor service started")
                }
                "CURSOR_SERVICE_STOPPED" -> {
                    cursorServiceRunning = false
                    Log.d(TAG, "Cursor service stopped")
                }
                "CALIBRATION_STARTED" -> {
                    calibrationInProgress = true
                    Log.d(TAG, "Calibration started")
                }
                "CALIBRATION_COMPLETED" -> {
                    calibrationInProgress = false
                    Log.d(TAG, "Calibration completed")
                }
            }
            updateDisplay()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_data_logging)

        Log.d(TAG, "DataLoggingActivity created with GPU check display")

        initializeUI()
        registerServiceReceiver()
        checkInitialSystemState()
        startUIMonitoring()

        // Perform GPU check on activity creation to show immediately
        performInitialGpuCheck()
    }

    override fun onDestroy() {
        stopUIMonitoring()
        unregisterReceiver(serviceStatusReceiver)
        super.onDestroy()
        Log.d(TAG, "DataLoggingActivity destroyed")
    }

    override fun onResume() {
        super.onResume()
        updateDisplay()
        updateButtonStates()
        if (isServiceLogging()) {
            startUIUpdates()
        }
    }

    override fun onPause() {
        super.onPause()
        stopUIUpdates()
    }

    // ============================================================================================
    // GPU CHECK (NEW)
    // ============================================================================================

    /**
     * Perform GPU check when activity starts to show results immediately
     */
    private fun performInitialGpuCheck() {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val (isSupported, details) = EyeTrackingCore.checkGpuDelegateSupport(this@DataLoggingActivity)

                withContext(Dispatchers.Main) {
                    gpuCheckPerformed = true
                    gpuIsSupported = isSupported
                    gpuCheckDetails = details
                    updateDisplay()

                    Log.i(TAG, "═══════════════════════════════════════════════════════════════════")
                    Log.i(TAG, "GPU CHECK RESULTS (Activity)")
                    Log.i(TAG, "Supported: $isSupported")
                    Log.i(TAG, details)
                    Log.i(TAG, "═══════════════════════════════════════════════════════════════════")
                }
            } catch (e: Exception) {
                Log.e(TAG, "GPU check failed in activity: ${e.message}", e)
                withContext(Dispatchers.Main) {
                    gpuCheckPerformed = true
                    gpuIsSupported = false
                    gpuCheckDetails = "GPU check failed: ${e.message}"
                    updateDisplay()
                }
            }
        }
    }

    // ============================================================================================
    // UI INITIALIZATION
    // ============================================================================================

    private fun initializeUI() {
        logTextView = findViewById(R.id.log_text_view)
        scrollView = findViewById(R.id.log_scroll_view)
        startLoggingBtn = findViewById(R.id.start_logging_btn)
        stopLoggingBtn = findViewById(R.id.stop_logging_btn)
        exportDataBtn = findViewById(R.id.export_data_btn)
        clearDataBtn = findViewById(R.id.clear_data_btn)
        statusTextView = findViewById(R.id.status_text_view)
        realTimeStatsText = findViewById(R.id.real_time_stats_text)

        startLoggingBtn.setOnClickListener {
            Log.d(TAG, "Start button clicked")
            startLogging()
        }
        stopLoggingBtn.setOnClickListener {
            Log.d(TAG, "Stop button clicked")
            stopLogging()
        }
        exportDataBtn.setOnClickListener {
            Log.d(TAG, "Export button clicked")
            showExportDialog()
        }
        clearDataBtn.setOnClickListener {
            Log.d(TAG, "Clear button clicked")
            showClearDataDialog()
        }

        // Set initial button states
        updateButtonStates()
        Log.d(TAG, "UI initialized successfully with GPU check display")
    }

    private fun updateButtonStates() {
        val isLogging = isServiceLogging()
        val service = DataLoggingService.getInstance()
        val hasData = service?.getCurrentStats()?.let {
            (it["totalEntries"] as? Int ?: 0) > 0
        } ?: false

        Log.d(TAG, "updateButtonStates - isLogging: $isLogging, hasData: $hasData, service: ${service != null}")

        startLoggingBtn.isEnabled = !isLogging
        stopLoggingBtn.isEnabled = isLogging
        exportDataBtn.isEnabled = hasData
        clearDataBtn.isEnabled = hasData

        startLoggingBtn.alpha = if (!isLogging) 1.0f else 0.5f
        stopLoggingBtn.alpha = if (isLogging) 1.0f else 0.5f
        exportDataBtn.alpha = if (hasData) 1.0f else 0.5f
        clearDataBtn.alpha = if (hasData) 1.0f else 0.5f
    }

    private fun isServiceLogging(): Boolean {
        val logging = DataLoggingService.isLogging()
        Log.d(TAG, "isServiceLogging: $logging")
        return logging
    }

    private fun registerServiceReceiver() {
        val intentFilter = IntentFilter().apply {
            addAction("CURSOR_SERVICE_STARTED")
            addAction("CURSOR_SERVICE_STOPPED")
            addAction("CALIBRATION_STARTED")
            addAction("CALIBRATION_COMPLETED")
        }
        registerReceiver(serviceStatusReceiver, intentFilter)
        Log.d(TAG, "Service status receiver registered")
    }

    private fun checkInitialSystemState() {
        cursorServiceRunning = CursorOverlayService.isServiceRunning
        calibrationInProgress = false
        Log.d(TAG, "Initial system state checked: cursor=$cursorServiceRunning, calibration=$calibrationInProgress")
    }

    // ============================================================================================
    // LOGGING CONTROL
    // ============================================================================================

    private fun startLogging() {
        if (isServiceLogging()) {
            Toast.makeText(this, R.string.data_logging_already_running, Toast.LENGTH_SHORT).show()
            return
        }

        Log.d(TAG, "Starting position debugging service...")
        val intent = Intent(this, DataLoggingService::class.java).apply {
            action = DataLoggingService.ACTION_START_LOGGING
        }
        startService(intent)

        sessionStartTime = System.currentTimeMillis()

        mainHandler.postDelayed({
            updateButtonStates()
            if (isServiceLogging()) {
                startUIUpdates()
                Toast.makeText(this, R.string.data_logging_started, Toast.LENGTH_SHORT).show()
            }
        }, 500)

        Log.d(TAG, "Started data logging service with GPU check & position debugging")
    }

    private fun stopLogging() {
        if (!isServiceLogging()) {
            Toast.makeText(this, R.string.data_logging_not_running, Toast.LENGTH_SHORT).show()
            return
        }

        Log.d(TAG, "Stopping position debugging service...")
        val intent = Intent(this, DataLoggingService::class.java).apply {
            action = DataLoggingService.ACTION_STOP_LOGGING
        }
        startService(intent)

        mainHandler.postDelayed({
            updateButtonStates()
            stopUIUpdates()
            Toast.makeText(this, R.string.data_logging_stopped, Toast.LENGTH_SHORT).show()
        }, 500)

        Log.d(TAG, "Stopped data logging service")
    }

    // ============================================================================================
    // EXPORT & CLEAR
    // ============================================================================================

    private fun showExportDialog() {
        val service = DataLoggingService.getInstance()
        val stats = service?.getCurrentStats()
        val totalEntries = stats?.get("totalEntries") as? Int ?: 0
        val totalGazeUpdates = stats?.get("totalGazeUpdates") as? Int ?: 0
        val accuracy = stats?.get("accuracy") as? Double ?: 0.0
        val duration = stats?.get("duration") as? Long ?: 0L

        val ergonomicPositions = stats?.get("ergonomicPositions") as? Int ?: 0
        val closeDistancePositions = stats?.get("closeDistancePositions") as? Int ?: 0
        val edgeReachRate = stats?.get("edgeReachSuccessRate") as? Double ?: 0.0

        val message = if (isIndonesian()) """
Ekspor Data Diagnostik Kursor

Dukungan GPU: ${if (gpuIsSupported) "YA" else "TIDAK"}

Ringkasan Sesi:
• Entri Log: $totalEntries
• Update Gaze: $totalGazeUpdates
• Akurasi: ${"%.1f".format(accuracy)}%
• Durasi: ${formatDuration(duration)}

Analisis Posisi:
• Posisi Ergonomis: $ergonomicPositions
• Jarak Dekat: $closeDistancePositions
• Keberhasilan Menjangkau Tepi: ${"%.1f".format(edgeReachRate)}%

Data ini membantu menganalisis mapping gaze, performa model, posisi wajah, dan kemampuan kursor menjangkau area layar.

Ekspor dan bagikan data sekarang?
        """.trimIndent() else """
Export Position Debug Data with GPU Check

GPU Support: ${if (gpuIsSupported) "✅ YES" else "⚠️ NO"}

Session Summary:
• Log Entries: $totalEntries
• Gaze Updates: $totalGazeUpdates  
• Accuracy: ${"%.1f".format(accuracy)}%
• Duration: ${formatDuration(duration)}

Position Analysis:
• Ergonomic Positions: $ergonomicPositions
• Close Distance: $closeDistancePositions
• Edge Reach Success: ${"%.1f".format(edgeReachRate)}%

The data will be exported as JSON with:
• GPU delegate support check results
• Face position detection patterns
• Adaptive scaling factors applied
• Range expansion effectiveness
• Edge reach analysis
• Ergonomic vs close distance usage

Export and share the data now?
        """.trimIndent()

        AlertDialog.Builder(this)
            .setTitle(R.string.data_logging_export_title)
            .setMessage(message)
            .setPositiveButton(R.string.data_logging_export_action) { _, _ ->
                exportData()
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .setIcon(R.drawable.ic_save)
            .show()
    }

    private fun exportData() {
        val intent = Intent(this, DataLoggingService::class.java).apply {
            action = DataLoggingService.ACTION_EXPORT_DATA
        }
        startService(intent)

        Toast.makeText(this, R.string.data_logging_export_preparing, Toast.LENGTH_SHORT).show()
        Log.d(TAG, "Requested data export")
    }

    private fun showClearDataDialog() {
        val service = DataLoggingService.getInstance()
        val stats = service?.getCurrentStats()
        val totalEntries = stats?.get("totalEntries") as? Int ?: 0
        val duration = stats?.get("duration") as? Long ?: 0L
        val ergonomicPositions = stats?.get("ergonomicPositions") as? Int ?: 0
        val closeDistancePositions = stats?.get("closeDistancePositions") as? Int ?: 0

        AlertDialog.Builder(this)
            .setTitle(R.string.data_logging_clear_title)
            .setMessage(buildClearDataMessage(totalEntries, duration, ergonomicPositions, closeDistancePositions))
            .setPositiveButton(R.string.data_logging_clear_action) { _, _ ->
                clearAllData()
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun clearAllData() {
        sessionStartTime = System.currentTimeMillis()
        updateButtonStates()
        updateDisplay()
        Toast.makeText(this, R.string.data_logging_cleared, Toast.LENGTH_SHORT).show()
        Log.d(TAG, "Cleared session data")
    }

    private fun buildClearDataMessage(
        totalEntries: Int,
        duration: Long,
        ergonomicPositions: Int,
        closeDistancePositions: Int
    ): String {
        return if (isIndonesian()) {
            "Hapus semua data diagnostik yang sudah direkam?\n\n" +
                    "Sesi saat ini:\n" +
                    "• $totalEntries entri log\n" +
                    "• Durasi sesi: ${formatDuration(duration)}\n" +
                    "• Posisi ergonomis: $ergonomicPositions\n" +
                    "• Jarak dekat: $closeDistancePositions\n\n" +
                    "Tindakan ini tidak dapat dibatalkan. Ekspor data terlebih dahulu jika masih dibutuhkan."
        } else {
            "Are you sure you want to clear all logged data?\n\n" +
                    "Current session:\n" +
                    "• $totalEntries log entries\n" +
                    "• Session duration: ${formatDuration(duration)}\n" +
                    "• Ergonomic positions: $ergonomicPositions\n" +
                    "• Close distance: $closeDistancePositions\n\n" +
                    "This action cannot be undone. Consider exporting first."
        }
    }

    private fun isIndonesian(): Boolean {
        return LocaleManager.getCurrentLanguage(this) == AppLanguage.INDONESIAN
    }

    // ============================================================================================
    // UI MONITORING
    // ============================================================================================

    private fun startUIMonitoring() {
        serviceMonitorJob = lifecycleScope.launch {
            while (true) {
                checkSystemStates()
                runOnUiThread { updateButtonStates() }
                delay(2000L)
            }
        }
    }

    private fun stopUIMonitoring() {
        serviceMonitorJob?.cancel()
    }

    private fun startUIUpdates() {
        uiUpdateJob = lifecycleScope.launch {
            while (isServiceLogging()) {
                runOnUiThread {
                    updateDisplay()
                    updateButtonStates()
                }
                delay(UPDATE_INTERVAL_MS)
            }
        }
    }

    private fun stopUIUpdates() {
        uiUpdateJob?.cancel()
    }

    private fun checkSystemStates() {
        val wasCursorRunning = cursorServiceRunning
        cursorServiceRunning = CursorOverlayService.isServiceRunning

        if (wasCursorRunning != cursorServiceRunning) {
            Log.d(TAG, "Cursor service state changed: $cursorServiceRunning")
        }
    }

    // ============================================================================================
    // DISPLAY UPDATE (UPDATED WITH GPU CHECK)
    // ============================================================================================

    private fun updateDisplay() {
        val displayText = StringBuilder()
        val service = DataLoggingService.getInstance()

        // ════════════════════════════════════════════════════════════════════════════════════════
        // GPU DELEGATE CHECK - FIRST SECTION (NEW)
        // ════════════════════════════════════════════════════════════════════════════════════════
        displayText.append("╔═══════════════════════════════════════════════╗\n")
        displayText.append("║     GPU DELEGATE SUPPORT CHECK                ║\n")
        displayText.append("╚═══════════════════════════════════════════════╝\n")

        if (gpuCheckPerformed) {
            displayText.append("Status: ${if (gpuIsSupported) "✅ SUPPORTED" else "⚠️ NOT SUPPORTED"}\n")
            displayText.append("Config: ${if (DataLoggingService.GPU_DELEGATE_CHECK_ENABLED) "ENABLED" else "DISABLED"}\n")
            displayText.append("Device: ${android.os.Build.MODEL}\n")
            displayText.append("Android: ${android.os.Build.VERSION.RELEASE} (SDK ${android.os.Build.VERSION.SDK_INT})\n\n")

            if (gpuIsSupported) {
                displayText.append("✅ GPU acceleration available\n")
                displayText.append("✅ TFLite model can use GPU delegate\n")
                displayText.append("✅ Faster inference possible\n")
            } else {
                displayText.append("⚠️ GPU acceleration not available\n")
                displayText.append("⚠️ Model will run on CPU only\n")
                displayText.append("⚠️ Inference may be slower\n")
            }

            // Show condensed details
            val detailLines = gpuCheckDetails.split("\n").take(3)
            detailLines.forEach { line ->
                if (line.isNotEmpty()) displayText.append("$line\n")
            }
        } else {
            displayText.append("⏳ Checking GPU support...\n")
            displayText.append("Please wait...\n")
        }
        displayText.append("\n")

        // ════════════════════════════════════════════════════════════════════════════════════════

        if (service != null) {
            val stats = service.getCurrentStats()
            val isLogging = stats["isLogging"] as? Boolean ?: false
            val totalEntries = stats["totalEntries"] as? Int ?: 0
            val totalGazeUpdates = stats["totalGazeUpdates"] as? Int ?: 0
            val validGazeUpdates = stats["validGazeUpdates"] as? Int ?: 0
            val accuracy = stats["accuracy"] as? Double ?: 0.0
            val duration = stats["duration"] as? Long ?: 0L

            val ergonomicPositions = stats["ergonomicPositions"] as? Int ?: 0
            val closeDistancePositions = stats["closeDistancePositions"] as? Int ?: 0
            val normalPositions = stats["normalPositions"] as? Int ?: 0
            val edgeReachAttempts = stats["edgeReachAttempts"] as? Int ?: 0
            val successfulEdgeReaches = stats["successfulEdgeReaches"] as? Int ?: 0
            val edgeReachSuccessRate = stats["edgeReachSuccessRate"] as? Double ?: 0.0
            val adaptiveScalingX = stats["adaptiveScalingX"] as? Float ?: 1.0f
            val adaptiveScalingY = stats["adaptiveScalingY"] as? Float ?: 1.0f

            // Header
            displayText.append("═══ POSITION DEBUG LOGGING ═══\n")
            displayText.append("Status: ${if (isLogging) "✅ ACTIVE" else "⏸ STOPPED"}\n")
            displayText.append("Duration: ${formatDuration(duration)}\n")
            displayText.append("Log Entries: $totalEntries\n\n")

            // Position debugging metrics
            displayText.append("═══ POSITION DETECTION ANALYSIS ═══\n")
            displayText.append("Ergonomic Positions: $ergonomicPositions\n")
            displayText.append("Close Distance: $closeDistancePositions\n")
            displayText.append("Normal Positions: $normalPositions\n")
            val totalPositions = ergonomicPositions + closeDistancePositions + normalPositions
            if (totalPositions > 0) {
                displayText.append("Ergonomic Usage: ${"%.1f".format(ergonomicPositions * 100.0 / totalPositions)}%\n")
            }
            displayText.append("Adaptive Scaling: X=${"%.2f".format(adaptiveScalingX)}, Y=${"%.2f".format(adaptiveScalingY)}\n\n")

            // Edge reach analysis
            displayText.append("═══ EDGE REACH ANALYSIS ═══\n")
            displayText.append("Edge Reach Attempts: $edgeReachAttempts\n")
            displayText.append("Successful Reaches: $successfulEdgeReaches\n")
            displayText.append("Success Rate: ${"%.1f".format(edgeReachSuccessRate)}%\n")
            //val currentGaze = GazeDataManager.getCurrentGazePoint()
            //displayText.append("Current Gaze: (${"%.0f".format(currentGaze.x)}, ${"%.0f".format(currentGaze.y)})\n")
            //displayText.append("Near Edge: ${isNearEdge(currentGaze.x, currentGaze.y)}\n\n")

            // Performance metrics
            displayText.append("═══ GAZE TRACKING METRICS ═══\n")
            displayText.append("Total Gaze Updates: $totalGazeUpdates\n")
            displayText.append("Valid Updates: $validGazeUpdates\n")
            displayText.append("Accuracy: ${"%.1f".format(accuracy)}%\n\n")

            // System status
            displayText.append("═══ SYSTEM STATUS ═══\n")
            displayText.append("Cursor Service: ${if (cursorServiceRunning) "✅ Running" else "⏸ Stopped"}\n")
            displayText.append("Calibration: ${if (calibrationInProgress) "🔄 In Progress" else "✓ Idle"}\n")
            displayText.append("GazeDataManager: ${if (GazeDataManager.isActive()) "✅ Active" else "⏸ Inactive"}\n\n")

            // Device info
            displayText.append("═══ DEVICE & POSITION CONFIG ═══\n")
            displayText.append("Screen: ${DeviceConfig.CustomDevice.WIDTH_PIXEL.toInt()}x${DeviceConfig.CustomDevice.HEIGHT_PIXEL.toInt()}\n")
            displayText.append("Physical: ${"%.1f".format(DeviceConfig.CustomDevice.WIDTH_CM)}x${"%.1f".format(DeviceConfig.CustomDevice.HEIGHT_CM)} cm\n")
            displayText.append("Camera: (${"%.2f".format(DeviceConfig.CustomDevice.CAMERA_X_POS)}, ${"%.2f".format(DeviceConfig.CustomDevice.CAMERA_Y_POS)}) cm\n")
            displayText.append("Type: ${DeviceConfig.CustomDevice.DEVICE_TYPE}\n")
            displayText.append("Camera Type: ${DeviceConfig.CustomDevice.CAMERA_TYPE}\n\n")
            displayText.append("\n")

            // Settings info
            val currentSettings = CursorSettingsManager.getCurrentSettingsSync()
            val selectedPreset = CursorSettingsManager.selectedPreset.value
            displayText.append("═══ CURSOR SETTINGS ═══\n")
            displayText.append("Preset: ${selectedPreset.getDisplayName(this)}\n")
            displayText.append("Responsiveness: ${"%.2f".format(currentSettings.responsiveness)}\n")
            displayText.append("Smoothness: ${"%.2f".format(currentSettings.smoothness)}\n\n")

            // Instructions
            if (isLogging) {
                displayText.append("═══ DEBUG ACTIVE ═══\n")
                displayText.append("✓ Logging GPU support\n")
                displayText.append("✓ Tracking position detection\n")
                displayText.append("✓ Analyzing edge reach\n")
                displayText.append("✓ Recording face metrics\n")
            } else {
                displayText.append("═══ READY TO DEBUG ═══\n")
                displayText.append("• Start logging to begin\n")
                displayText.append("• GPU check completed\n")
                displayText.append("• Export data when done\n")
            }

        } else {
            displayText.append("═══ SERVICE NOT INITIALIZED ═══\n")
            displayText.append("Please start logging to initialize.\n")
        }

        logTextView.text = displayText.toString()
        updateRealTimeStats()

        scrollView.post {
            scrollView.smoothScrollTo(0, 0)
        }
    }

    private fun isNearEdge(x: Float, y: Float): Boolean {
        val screenWidth = DeviceConfig.CustomDevice.WIDTH_PIXEL
        val screenHeight = DeviceConfig.CustomDevice.HEIGHT_PIXEL
        val edgeThreshold = 100f

        return x <= edgeThreshold || x >= screenWidth - edgeThreshold ||
                y <= edgeThreshold || y >= screenHeight - edgeThreshold
    }

    private fun updateRealTimeStats() {
        val sessionDuration = if (sessionStartTime > 0) {
            System.currentTimeMillis() - sessionStartTime
        } else 0L

        val service = DataLoggingService.getInstance()
        val serviceStats = service?.getCurrentStats()
        val totalGazeUpdates = serviceStats?.get("totalGazeUpdates") as? Int ?: 0
        val accuracy = serviceStats?.get("accuracy") as? Double ?: 0.0
        val ergonomicPositions = serviceStats?.get("ergonomicPositions") as? Int ?: 0
        val edgeReachRate = serviceStats?.get("edgeReachSuccessRate") as? Double ?: 0.0

        val gpuStatus = if (gpuIsSupported) "GPU:ON" else "GPU:OFF"

        val statsText = "Session: ${formatDuration(sessionDuration)} | " +
                "Updates: $totalGazeUpdates | " +
                "Acc: ${"%.1f".format(accuracy)}% | " +
                "Ergonomic: $ergonomicPositions | " +
                "Edge: ${"%.1f".format(edgeReachRate)}% | " +
                gpuStatus

        realTimeStatsText.text = statsText

        val totalEntries = serviceStats?.get("totalEntries") as? Int ?: 0

        statusTextView.text = "Entries: $totalEntries | " +
                "System: ${if (cursorServiceRunning) "Active" else "Idle"} | " +
                "Memory: ${formatMemoryUsage()}"
    }

    // ============================================================================================
    // UTILITY METHODS
    // ============================================================================================

    private fun formatDuration(durationMs: Long): String {
        if (durationMs <= 0) return "0s"

        val seconds = (durationMs / 1000) % 60
        val minutes = (durationMs / (1000 * 60)) % 60
        val hours = durationMs / (1000 * 60 * 60)

        return when {
            hours > 0 -> String.format("%02d:%02d:%02d", hours, minutes, seconds)
            minutes > 0 -> String.format("%02d:%02d", minutes, seconds)
            else -> "${seconds}s"
        }
    }

    private fun formatMemoryUsage(): String {
        val runtime = Runtime.getRuntime()
        val usedMemory = runtime.totalMemory() - runtime.freeMemory()
        val usedMB = usedMemory / (1024 * 1024)
        val totalMB = runtime.totalMemory() / (1024 * 1024)

        return "${usedMB}MB/${totalMB}MB"
    }
}
