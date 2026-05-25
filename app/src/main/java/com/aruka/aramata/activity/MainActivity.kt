package com.aruka.aramata.activity

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.PointF
import android.graphics.RectF
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.aruka.aramata.R
import com.aruka.aramata.normalizer.DeviceConfig
import com.aruka.aramata.core.EyeTrackingCore
import com.aruka.aramata.core.HeadPostureCompensator
import com.aruka.aramata.service.CursorOverlayService
import com.aruka.aramata.service.CursorSettingsManager
import com.aruka.aramata.service.TestTelemetryManager
import org.json.JSONObject
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "MainActivity"
    }

    private var calibrationNoticeShown = false

    private val serviceStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == CursorOverlayService.ACTION_SERVICE_STOPPED) {
                Log.d(TAG, "Received Service Stop Signal -> Updating UI")
                updateUIState()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initializeDeviceConfiguration()
        setupMainActivity()
    }

    override fun onStart() {
        super.onStart()
        try {
            val filter = IntentFilter(CursorOverlayService.ACTION_SERVICE_STOPPED)
            ContextCompat.registerReceiver(
                this,
                serviceStateReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error registering receiver: ${e.message}")
        }

        updateUIState()
    }

    override fun onStop() {
        super.onStop()
        try {
            unregisterReceiver(serviceStateReceiver)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Receiver not registered, skipping unregister")
        } catch (e: Exception) {
            Log.e(TAG, "Error unregistering receiver: ${e.message}")
        }
    }

    private fun initializeDeviceConfiguration() {
        try {
            DeviceConfig.initializeDeviceConfig(applicationContext)

            val customDevice = DeviceConfig.CustomDevice
            Log.d(TAG, "Device Configuration Initialized:")
            Log.d(TAG, "  Screen: ${customDevice.WIDTH_PIXEL}x${customDevice.HEIGHT_PIXEL} pixels")
            Log.d(TAG, "  Physical: ${customDevice.WIDTH_CM}x${customDevice.HEIGHT_CM} cm")
            Log.d(TAG, "  Camera: (${customDevice.CAMERA_X_POS}, ${customDevice.CAMERA_Y_POS}) cm")
            Log.d(TAG, "  Device Type: ${customDevice.DEVICE_TYPE}")
            Log.d(TAG, "  Camera Type: ${customDevice.CAMERA_TYPE}")
            Log.d(TAG, "  Confidence: ${customDevice.CONFIDENCE_SCORE}")
        } catch (e: Exception) {
            Log.e(TAG, "Error initializing device configuration", e)
        }
    }
    private fun setupMainActivity() {
        setContentView(R.layout.activity_main)

        CursorSettingsManager.initialize(this)

        val btnStartOverlay = findViewById<Button>(R.id.btnStartOverlay)
        btnStartOverlay.setOnClickListener {
            if (!btnStartOverlay.isEnabled) {
                return@setOnClickListener
            }

            if (!hasCompletedCalibration()) {
                Toast.makeText(this, R.string.calibration_required_before_tracking, Toast.LENGTH_LONG).show()
                updateUIState()
                return@setOnClickListener
            }

            if (allPermissionsGranted()) {
                if (CursorOverlayService.isServiceRunning) {
                    Toast.makeText(this, R.string.service_already_running, Toast.LENGTH_SHORT).show()
                    updateUIState()
                    return@setOnClickListener
                }

                TestTelemetryManager.ensureConsent(this) {
                    btnStartOverlay.isEnabled = false
                    btnStartOverlay.text = getString(R.string.main_starting)
                    setCalibrationButtonEnabled(false)

                    TestTelemetryManager.beginSession(this, "main_start_overlay")
                    TestTelemetryManager.recordEvent(this, "overlay_start_requested")
                    val intent = Intent(this, CursorOverlayService::class.java).apply {
                        action = CursorOverlayService.ACTION_START_OVERLAY
                    }
                    ContextCompat.startForegroundService(this, intent)
                    Toast.makeText(this, R.string.starting_eye_tracking, Toast.LENGTH_SHORT).show()
                }

            } else {
                Toast.makeText(this, R.string.grant_permissions, Toast.LENGTH_SHORT).show()
                showPermissionDialog()
            }
        }

        val btnCalibration = findViewById<Button>(R.id.btnCalibration)
        btnCalibration.setOnClickListener {
            if (!btnCalibration.isEnabled) {
                return@setOnClickListener
            }

            if (allPermissionsGranted()) {
                // DIUBAH: Pembungkus ensureConsent dihapus. Langsung buka CalibrationActivity.
                TestTelemetryManager.ensureConsent(this) {
                    startActivity(Intent(this, CalibrationActivity::class.java))
                }
            } else {
                Toast.makeText(this, R.string.permissions_required_for_calibration, Toast.LENGTH_SHORT).show()
                showPermissionDialog()
            }
        }

        findViewById<Button>(R.id.btnCursorSettings).setOnClickListener {
            startActivity(Intent(this, CursorSettingsActivity::class.java))
        }

        findViewById<Button>(R.id.btnAbout).setOnClickListener {
            showAboutDialog()
        }

        Log.d(TAG, "MainActivity setup completed with cursor settings integration")
    }
    private fun updateUIState() {
        val btnStartOverlay = findViewById<Button>(R.id.btnStartOverlay) ?: return
        val isOverlayRunning = CursorOverlayService.isServiceRunning

        runOnUiThread {
            setCalibrationButtonEnabled(!isOverlayRunning)

            if (isOverlayRunning) {
                btnStartOverlay.isEnabled = false
                btnStartOverlay.text = getString(R.string.main_overlay_running_button)
                btnStartOverlay.alpha = 0.5f
            } else if (!hasCompletedCalibration()) {
                btnStartOverlay.isEnabled = true
                btnStartOverlay.text = getString(R.string.main_calibration_required_button)
                btnStartOverlay.alpha = 0.5f

                if (!calibrationNoticeShown) {
                    calibrationNoticeShown = true
                    Toast.makeText(this, R.string.calibration_required_before_tracking, Toast.LENGTH_LONG).show()
                }
            } else {
                btnStartOverlay.isEnabled = true
                btnStartOverlay.text = getString(R.string.main_start_eye_tracking_button)
                btnStartOverlay.alpha = 1.0f
            }
        }
    }

    private fun setCalibrationButtonEnabled(enabled: Boolean) {
        findViewById<Button>(R.id.btnCalibration)?.apply {
            isEnabled = enabled
            isClickable = enabled
            alpha = if (enabled) 1.0f else 0.5f
        }
    }

    private fun hasCompletedCalibration(): Boolean {
        DeviceConfig.GazeCenterCalibration.load(applicationContext)
        return DeviceConfig.GazeCenterCalibration.hasFivePointProfile ||
            DeviceConfig.GazeCenterCalibration.hasCenterBias
    }

    override fun onResume() {
        super.onResume()
        if (this::class.java.simpleName == "MainActivity" && !allPermissionsGranted()) {
            Log.d(TAG, "Some permissions missing, will show dialog if needed")
        }
        updateUIState()
    }

    private fun allPermissionsGranted(): Boolean {
        val cameraGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        val overlayGranted = Settings.canDrawOverlays(this)
        val accessibilityGranted = isAccessibilityServiceEnabled()

        Log.d(
            TAG,
            "Permissions status - Camera: $cameraGranted, Overlay: $overlayGranted, Accessibility: $accessibilityGranted"
        )

        return cameraGranted && overlayGranted && accessibilityGranted
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        return try {
            val accessibilityEnabled = Settings.Secure.getInt(
                contentResolver,
                Settings.Secure.ACCESSIBILITY_ENABLED
            )

            if (accessibilityEnabled != 1) {
                Log.d(TAG, "Accessibility services are disabled")
                return false
            }

            val enabledServices = Settings.Secure.getString(
                contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: ""

            val isOurServiceEnabled =
                enabledServices.contains("com.aruka.aramata/.service.AccessibilityServiceModule") ||
                    enabledServices.contains("AccessibilityServiceModule")

            Log.d(TAG, "Our accessibility service enabled: $isOurServiceEnabled")
            Log.d(TAG, "Enabled services: $enabledServices")

            isOurServiceEnabled
        } catch (e: Settings.SettingNotFoundException) {
            Log.e(TAG, "Accessibility setting not found", e)
            false
        } catch (e: Exception) {
            Log.e(TAG, "Error checking accessibility service", e)
            false
        }
    }

    private fun showPermissionDialog() {
        val missingPermissions = mutableListOf<String>()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            missingPermissions.add(getString(R.string.permission_name_camera))
        }

        if (!Settings.canDrawOverlays(this)) {
            missingPermissions.add(getString(R.string.permission_name_overlay))
        }

        if (!isAccessibilityServiceEnabled()) {
            missingPermissions.add(getString(R.string.permission_name_accessibility))
        }

        val permissionList = missingPermissions.joinToString(separator = "\n") { "- $it" }

        AlertDialog.Builder(this)
            .setTitle(R.string.permissions_required_title)
            .setMessage(getString(R.string.permissions_required_message, permissionList))
            .setPositiveButton(R.string.btn_grant) { _, _ ->
                startActivity(Intent(this, PermissionActivity::class.java))
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun showAboutDialog() {
        AlertDialog.Builder(this)
            .setTitle(R.string.about_aramata_title)
            .setMessage(R.string.about_aramata_message)
            .setPositiveButton(R.string.btn_close, null)
            .show()
    }
}

class CalibrationActivity : AppCompatActivity() {

    companion object {
        private const val ENABLE_CLEAN_CALIBRATION_VIEW = true
        private const val ENABLE_CALIBRATION_CAMERA_PREVIEW = false
        private const val CALIBRATION_INTRO_COUNTDOWN_SECONDS = 5
    }

    // =========================================================================
    // UI
    // =========================================================================

    private lateinit var instructionText: TextView
    private lateinit var rootView: View
    private lateinit var targetView: View

    // =========================================================================
    // STATE
    // =========================================================================

    private enum class Phase {
        INTRO,
        CENTER_SNAPSHOT,
        VERIFY_TOP_LEFT,
        VERIFY_TOP_RIGHT,
        VERIFY_BOTTOM_LEFT,
        VERIFY_BOTTOM_RIGHT,
        FINISHED
    }

    private var phase: Phase = Phase.INTRO
    private var dwellJob: Job? = null
    private var cursorPollJob: Job? = null
    private var assistArmJob: Job? = null
    private var visualModeJob: Job? = null
    private var centerWaitJob: Job? = null
    private var introCountdownJob: Job? = null
    private var isExiting = false
    private var isWaitingForCenterMetrics = false
    private var calibrationOverlayStarted = false
    private var calibrationAssistReady = false

    // Cursor state
    private var lastCursor: PointF? = null

    // Temporary Baseline Storage (Hanya yang dibutuhkan oleh HeadPostureCompensator)
    private var tempBaselinePitch: Float = 0f
    private var tempBaselineYaw: Float = 0f
    private var tempBaselineRoll: Float = 0f
    private var tempFaceDistance: Float = 60f
    private var tempBaselineGazeX: Float = EyeTrackingCore.CANVAS_WIDTH / 2f
    private var tempBaselineGazeY: Float = EyeTrackingCore.CANVAS_HEIGHT / 2f
    private val tempCenterGazeSamples = ArrayList<PointF>()
    private val tempFivePointGazeSamples = mutableMapOf<Phase, ArrayList<PointF>>()
    private val maxCenterGazeSamples = 16
    private val minCenterGazeSamples = 12
    private val maxStableCenterSpreadX = EyeTrackingCore.CANVAS_WIDTH * 0.16f
    private val maxStableCenterSpreadY = EyeTrackingCore.CANVAS_HEIGHT * 0.18f

    // Verification parameters (SAFE defaults)
    private val cornerDwellMs = 1200L
    private val cornerRadiusPx by lazy {
        resources.getDimensionPixelSize(R.dimen.calibration_square_size) / 2f
    }
    private val assistActivationRadiusPx by lazy { cornerRadiusPx * 2.4f }
    private val assistPrisonHalfSizePx by lazy { cornerRadiusPx }
    private val assistMagnetStrength = 0.48f
    private var hasRestoredCursorInteraction = false

    // =========================================================================
    // BROADCAST: CURSOR POSITION
    // =========================================================================

    private val cursorReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val x = intent?.getFloatExtra("x", Float.NaN) ?: return
            val y = intent.getFloatExtra("y", Float.NaN)
            if (x.isNaN() || y.isNaN()) return

            lastCursor = PointF(x, y)

            // Jalankan verifikasi selama belum selesai
            if (isCalibrationPhaseActive()) {
                verifyTargetHit(PointF(x, y))
            }
        }
    }

    private val serviceStoppedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != CursorOverlayService.ACTION_SERVICE_STOPPED) {
                return
            }

            Log.d("CalibrationActivity", "Cursor overlay service stopped while calibration is active")
            handleOverlayStoppedExternally()
        }
    }

    // =========================================================================
    // ACTIVITY LIFECYCLE
    // =========================================================================

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_calibration)

        rootView = findViewById(R.id.root)
        instructionText = findViewById(R.id.calibrationInfo)
        targetView = findViewById(R.id.calibrationSquare)

        enterImmersiveMode()
        TestTelemetryManager.beginSession(this, "calibration_activity")
        TestTelemetryManager.recordEvent(this, "calibration_opened")

        // (Dihapus: CalibrationManager.beginCalibration())

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                exitCalibration()
            }
        })

        targetView.post {
            startCalibrationIntroCountdown()
        }
    }

    override fun onResume() {
        super.onResume()
        val cursorFilter = IntentFilter("CURSOR_POSITION_CHANGED")
        ContextCompat.registerReceiver(this, cursorReceiver, cursorFilter, ContextCompat.RECEIVER_NOT_EXPORTED)
        val serviceFilter = IntentFilter(CursorOverlayService.ACTION_SERVICE_STOPPED)
        ContextCompat.registerReceiver(this, serviceStoppedReceiver, serviceFilter, ContextCompat.RECEIVER_NOT_EXPORTED)
        startCursorVerificationLoop()
        enterImmersiveMode()
    }

    override fun onPause() {
        super.onPause()
        cursorPollJob?.cancel()
        cursorPollJob = null
        assistArmJob?.cancel()
        assistArmJob = null
        visualModeJob?.cancel()
        visualModeJob = null
        centerWaitJob?.cancel()
        centerWaitJob = null
        introCountdownJob?.cancel()
        introCountdownJob = null
        unregisterReceiver(cursorReceiver)
        try {
            unregisterReceiver(serviceStoppedReceiver)
        } catch (_: IllegalArgumentException) {
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        dwellJob?.cancel()
        assistArmJob?.cancel()
        visualModeJob?.cancel()
        centerWaitJob?.cancel()
        introCountdownJob?.cancel()
        if (!isExiting) {
            // (Dihapus: CalibrationManager.cancelCalibration())
            TestTelemetryManager.recordEvent(
                this,
                "calibration_destroyed",
                JSONObject()
                    .put("phase", phase.name)
                    .put("finished", phase == Phase.FINISHED)
            )
            enableCursorInteraction()
        }
    }

    // =========================================================================
    // PHASE LOGIC
    // =========================================================================

    private fun startCalibrationIntroCountdown() {
        phase = Phase.INTRO
        TestTelemetryManager.recordEvent(this, "calibration_intro_started")
        targetView.visibility = View.INVISIBLE
        instructionText.visibility = View.VISIBLE

        introCountdownJob?.cancel()
        introCountdownJob = lifecycleScope.launch {
            for (secondsLeft in CALIBRATION_INTRO_COUNTDOWN_SECONDS downTo 1) {
                instructionText.text = getString(R.string.calibration_intro_countdown, secondsLeft)
                delay(1000L)
            }

            instructionText.text = ""
            instructionText.visibility = View.GONE
            introCountdownJob = null
            startCenterSnapshot()
            disableCursorInteraction()
        }
    }

    private fun startCenterSnapshot() {
        phase = Phase.CENTER_SNAPSHOT
        TestTelemetryManager.recordEvent(this, "calibration_phase_started", JSONObject().put("phase", phase.name))
        isWaitingForCenterMetrics = false
        centerWaitJob?.cancel()
        centerWaitJob = null
        calibrationAssistReady = false
        tempCenterGazeSamples.clear()
        tempFivePointGazeSamples.clear()
        instructionText.text = ""
        instructionText.visibility = View.GONE

        val bounds = getCalibrationBounds()
        moveTargetTo(bounds.centerX(), bounds.centerY())
        armCalibrationAssist(bounds.centerX(), bounds.centerY())
    }

    private fun startCornerVerification(next: Phase) {
        phase = next
        TestTelemetryManager.recordEvent(this, "calibration_phase_started", JSONObject().put("phase", phase.name))
        isWaitingForCenterMetrics = false
        centerWaitJob?.cancel()
        centerWaitJob = null
        calibrationAssistReady = false
        tempFivePointGazeSamples[next] = ArrayList()

        val bounds = getCalibrationBounds()
        val target = when (next) {
            Phase.VERIFY_TOP_LEFT -> PointF(bounds.left, bounds.top)
            Phase.VERIFY_TOP_RIGHT -> PointF(bounds.right, bounds.top)
            Phase.VERIFY_BOTTOM_LEFT -> PointF(bounds.left, bounds.bottom)
            Phase.VERIFY_BOTTOM_RIGHT -> PointF(bounds.right, bounds.bottom)
            else -> PointF(bounds.centerX(), bounds.centerY())
        }

        instructionText.text = ""
        instructionText.visibility = View.GONE
        moveTargetTo(target.x, target.y)
        armCalibrationAssist(target.x, target.y)
    }

    private fun verifyTargetHit(cursor: PointF) {
        if (!calibrationAssistReady) {
            dwellJob?.cancel()
            dwellJob = null
            isWaitingForCenterMetrics = false
            centerWaitJob?.cancel()
            centerWaitJob = null
            return
        }

        val target = PointF(
            targetView.x + targetView.width / 2f,
            targetView.y + targetView.height / 2f
        )

        val dx = abs(cursor.x - target.x)
        val dy = abs(cursor.y - target.y)

        // Jika kursor berada di dalam batas kotak
        if (dx <= cornerRadiusPx && dy <= cornerRadiusPx) {
            captureCurrentPhaseGazeSample()

            if (isWaitingForCenterMetrics) {
                ensureCenterMetricsWait()
                return
            }

            if (dwellJob != null) return

            // Mulai menghitung dwell (tahan kursor)
            dwellJob = lifecycleScope.launch {
                delay(cornerDwellMs)
                dwellJob = null

                if (phase == Phase.CENTER_SNAPSHOT) {
                    if (!saveBaselineCalibration()) {
                        ensureCenterMetricsWait()
                        return@launch
                    }
                }

                TestTelemetryManager.recordEvent(
                    this@CalibrationActivity,
                    "calibration_phase_completed",
                    JSONObject()
                        .put("phase", phase.name)
                        .put("cursorX", cursor.x)
                        .put("cursorY", cursor.y)
                        .put("targetX", target.x)
                        .put("targetY", target.y)
                        .put("sampleCount", getCurrentPhaseSampleCount())
                )
                advancePhase()
            }
        } else {
            // Kursor keluar kotak, batalkan hitungan
            dwellJob?.cancel()
            dwellJob = null
            isWaitingForCenterMetrics = false
            centerWaitJob?.cancel()
            centerWaitJob = null
        }
    }

    private fun saveBaselineCalibration(): Boolean {
        val service = CursorOverlayService.instance

        if (service == null) {
            instructionText.text =
                getString(R.string.calibration_waiting_tracking)
            Log.e("Calibration", "CursorOverlayService instance is null! Cannot save baseline.")
            return false
        }

        if (!service.hasFreshFaceMetrics()) {
            instructionText.text =
                getString(R.string.calibration_waiting_face)
            Log.w("CalibrationActivity", "Skipping center baseline save until fresh face metrics are available")
            return false
        }

        tempBaselinePitch = service.lastPitch
        tempBaselineYaw = service.lastYaw
        tempBaselineRoll = service.lastRoll
        tempFaceDistance = service.lastFaceDistance

        captureCenterGazeSample(service)
        val stableGaze = resolveStableCenterGazeSample()
        if (stableGaze == null) {
            instructionText.text =
                getString(R.string.calibration_waiting_raw_gaze)
            Log.w("CalibrationActivity", "Skipping center bias save until raw gaze samples are stable")
            return false
        }

        tempBaselineGazeX = stableGaze.x
        tempBaselineGazeY = stableGaze.y

        Log.d("CalibrationActivity", "Temporary Baseline Captured - Pitch: $tempBaselinePitch, Yaw: $tempBaselineYaw, Roll: $tempBaselineRoll, Dist: $tempFaceDistance, Gaze: ($tempBaselineGazeX, $tempBaselineGazeY)")

        HeadPostureCompensator.applyWorkingBaseline(
            currentPitch = tempBaselinePitch,
            currentYaw = tempBaselineYaw,
            currentRoll = tempBaselineRoll,
            faceDistance = tempFaceDistance
        )

        return true
    }

    private fun advancePhase() {
        when (phase) {
            Phase.CENTER_SNAPSHOT -> startCornerVerification(Phase.VERIFY_TOP_LEFT)
            Phase.VERIFY_TOP_LEFT -> startCornerVerification(Phase.VERIFY_TOP_RIGHT)
            Phase.VERIFY_TOP_RIGHT -> startCornerVerification(Phase.VERIFY_BOTTOM_LEFT)
            Phase.VERIFY_BOTTOM_LEFT -> startCornerVerification(Phase.VERIFY_BOTTOM_RIGHT)
            Phase.VERIFY_BOTTOM_RIGHT -> finishCalibration()
            else -> {}
        }
    }

    private fun finishCalibration() {
        phase = Phase.FINISHED
        isWaitingForCenterMetrics = false
        centerWaitJob?.cancel()
        centerWaitJob = null
        targetView.visibility = View.INVISIBLE
        instructionText.visibility = View.VISIBLE
        instructionText.text = getString(R.string.calibration_completed_short)

        // Apply the captured center posture only after the full calibration path succeeds.
        HeadPostureCompensator.calibrateCenter(this, tempBaselinePitch, tempBaselineYaw, tempBaselineRoll, tempFaceDistance)
        val center = resolveStableGazeSample(Phase.CENTER_SNAPSHOT)
        val topLeft = resolveStableGazeSample(Phase.VERIFY_TOP_LEFT)
        val topRight = resolveStableGazeSample(Phase.VERIFY_TOP_RIGHT)
        val bottomLeft = resolveStableGazeSample(Phase.VERIFY_BOTTOM_LEFT)
        val bottomRight = resolveStableGazeSample(Phase.VERIFY_BOTTOM_RIGHT)
        if (center != null && topLeft != null && topRight != null && bottomLeft != null && bottomRight != null) {
            DeviceConfig.GazeCenterCalibration.saveFivePoint(
                context = this,
                center = center,
                topLeft = topLeft,
                topRight = topRight,
                bottomLeft = bottomLeft,
                bottomRight = bottomRight,
                sourceWidth = EyeTrackingCore.CANVAS_WIDTH,
                sourceHeight = EyeTrackingCore.CANVAS_HEIGHT
            )
        } else {
            DeviceConfig.GazeCenterCalibration.save(
                context = this,
                sampleX = tempBaselineGazeX,
                sampleY = tempBaselineGazeY,
                sourceWidth = EyeTrackingCore.CANVAS_WIDTH,
                sourceHeight = EyeTrackingCore.CANVAS_HEIGHT
            )
        }
        Log.d("CalibrationActivity", "Baseline Permanently Saved - Pitch: $tempBaselinePitch, Yaw: $tempBaselineYaw, Roll: $tempBaselineRoll, Dist: $tempFaceDistance")
        TestTelemetryManager.recordEvent(
            this,
            "calibration_finished",
            JSONObject()
                .put("pitch", tempBaselinePitch)
                .put("yaw", tempBaselineYaw)
                .put("roll", tempBaselineRoll)
                .put("faceDistanceCm", tempFaceDistance)
                .put("usedFivePoint", center != null && topLeft != null && topRight != null && bottomLeft != null && bottomRight != null)
                .put("centerSamples", tempCenterGazeSamples.size)
                .put("topLeftSamples", tempFivePointGazeSamples[Phase.VERIFY_TOP_LEFT]?.size ?: 0)
                .put("topRightSamples", tempFivePointGazeSamples[Phase.VERIFY_TOP_RIGHT]?.size ?: 0)
                .put("bottomLeftSamples", tempFivePointGazeSamples[Phase.VERIFY_BOTTOM_LEFT]?.size ?: 0)
                .put("bottomRightSamples", tempFivePointGazeSamples[Phase.VERIFY_BOTTOM_RIGHT]?.size ?: 0)
        )

        // (Dihapus: Seluruh blok CalibrationManager.captureBaseline dan finalizeCalibration)

        stopCursorOverlayService()

        lifecycleScope.launch {
            delay(1000L)
            exitCalibration()
        }
    }

    // =========================================================================
    // HELPERS
    // =========================================================================

    private fun moveTargetTo(x: Float, y: Float) {
        val size = resources.getDimensionPixelSize(R.dimen.calibration_square_size)
        targetView.visibility = View.VISIBLE
        targetView.x = x - size / 2f
        targetView.y = y - size / 2f
    }

    private fun isCursorInsideCurrentTarget(cursor: PointF): Boolean {
        val targetCenterX = targetView.x + targetView.width / 2f
        val targetCenterY = targetView.y + targetView.height / 2f
        val dx = abs(cursor.x - targetCenterX)
        val dy = abs(cursor.y - targetCenterY)
        return dx <= cornerRadiusPx && dy <= cornerRadiusPx
    }

    private fun getCurrentPhaseSampleCount(): Int {
        return if (phase == Phase.CENTER_SNAPSHOT) {
            tempCenterGazeSamples.size
        } else {
            tempFivePointGazeSamples[phase]?.size ?: 0
        }
    }

    private fun isCalibrationPhaseActive(): Boolean {
        return phase != Phase.INTRO && phase != Phase.FINISHED
    }

    private fun ensureCenterMetricsWait() {
        if (phase != Phase.CENTER_SNAPSHOT || phase == Phase.FINISHED) return

        isWaitingForCenterMetrics = true
        if (centerWaitJob != null) return

        centerWaitJob = lifecycleScope.launch {
            while (!isExiting && phase == Phase.CENTER_SNAPSHOT) {
                val cursor = lastCursor ?: CursorOverlayService.instance?.getCurrentCursorCenter()
                if (cursor == null || !isCursorInsideCurrentTarget(cursor)) {
                    isWaitingForCenterMetrics = false
                    centerWaitJob = null
                    return@launch
                }

                captureCenterGazeSample()

                if (saveBaselineCalibration()) {
                    isWaitingForCenterMetrics = false
                    centerWaitJob = null
                    advancePhase()
                    return@launch
                }

                delay(50L)
            }

            centerWaitJob = null
        }
    }

    private fun captureCenterGazeSample(service: CursorOverlayService? = CursorOverlayService.instance) {
        val rawModelGaze = service?.getLatestRawModelGazePoint() ?: return
        tempCenterGazeSamples.add(PointF(rawModelGaze.x, rawModelGaze.y))
        if (tempCenterGazeSamples.size > maxCenterGazeSamples) {
            tempCenterGazeSamples.removeAt(0)
        }
        tempFivePointGazeSamples.getOrPut(Phase.CENTER_SNAPSHOT) { ArrayList() }.let { samples ->
            samples.add(PointF(rawModelGaze.x, rawModelGaze.y))
            if (samples.size > maxCenterGazeSamples) samples.removeAt(0)
        }
    }

    private fun captureCurrentPhaseGazeSample(service: CursorOverlayService? = CursorOverlayService.instance) {
        if (phase == Phase.CENTER_SNAPSHOT) {
            captureCenterGazeSample(service)
            return
        }
        val rawModelGaze = service?.getLatestRawModelGazePoint() ?: return
        val samples = tempFivePointGazeSamples.getOrPut(phase) { ArrayList() }
        samples.add(PointF(rawModelGaze.x, rawModelGaze.y))
        if (samples.size > maxCenterGazeSamples) {
            samples.removeAt(0)
        }
    }

    private fun resolveStableCenterGazeSample(): PointF? {
        return resolveStableSamples(tempCenterGazeSamples, "Center")
    }

    private fun resolveStableGazeSample(samplePhase: Phase): PointF? {
        return resolveStableSamples(tempFivePointGazeSamples[samplePhase].orEmpty(), samplePhase.name)
    }

    private fun hasStableCurrentPhaseGazeSample(): Boolean {
        return resolveStableGazeSample(phase) != null
    }

    private fun resolveStableSamples(samples: List<PointF>, label: String): PointF? {
        if (samples.size < minCenterGazeSamples) {
            return null
        }

        val sortedX = samples.map { it.x }.sorted()
        val sortedY = samples.map { it.y }.sorted()
        val spreadX = sortedX.last() - sortedX.first()
        val spreadY = sortedY.last() - sortedY.first()
        if (spreadX > maxStableCenterSpreadX || spreadY > maxStableCenterSpreadY) {
            Log.w(
                "CalibrationActivity",
                "$label gaze samples too noisy: spread=($spreadX,$spreadY), samples=${samples.size}"
            )
            return null
        }

        return PointF(
            medianOf(sortedX),
            medianOf(sortedY),
        )
    }

    private fun medianOf(values: List<Float>): Float {
        val size = values.size
        val middle = size / 2
        return if (size % 2 == 0) {
            (values[middle - 1] + values[middle]) / 2f
        } else {
            values[middle]
        }
    }

    private fun getCalibrationBounds(): RectF {
        val rootWidth = rootView.width.takeIf { it > 0 }?.toFloat()
            ?: resources.displayMetrics.widthPixels.toFloat()
        val rootHeight = rootView.height.takeIf { it > 0 }?.toFloat()
            ?: resources.displayMetrics.heightPixels.toFloat()
        val half = cornerRadiusPx
        val left = half
        val top = half
        val right = rootWidth - half
        val bottom = rootHeight - half

        return RectF(
            left.coerceAtMost(right),
            top.coerceAtMost(bottom),
            right.coerceAtLeast(left),
            bottom.coerceAtLeast(top)
        )
    }

    private fun startCursorVerificationLoop() {
        cursorPollJob?.cancel()
        cursorPollJob = lifecycleScope.launch {
            while (true) {
                CursorOverlayService.instance?.getCurrentCursorCenter()?.let { cursor ->
                    lastCursor = cursor
                    if (isCalibrationPhaseActive()) {
                        verifyTargetHit(cursor)
                    }
                }
                delay(16L)
            }
        }
    }

    private fun armCalibrationAssist(targetX: Float, targetY: Float) {
        val expectedPhase = phase
        calibrationAssistReady = false
        assistArmJob?.cancel()
        assistArmJob = lifecycleScope.launch {
            while (!isExiting && phase == expectedPhase) {
                val service = CursorOverlayService.instance
                if (service != null) {
                    service.setCalibrationAssistTarget(
                        targetX = targetX,
                        targetY = targetY,
                        activationRadiusPx = assistActivationRadiusPx,
                        prisonHalfSizePx = assistPrisonHalfSizePx,
                        magnetStrength = assistMagnetStrength
                    )
                    calibrationAssistReady = true
                    return@launch
                }
                delay(50L)
            }
        }
    }

    private fun clearCalibrationAssist() {
        calibrationAssistReady = false
        assistArmJob?.cancel()
        assistArmJob = null
        CursorOverlayService.instance?.clearCalibrationAssistTarget()
    }

    private fun syncCalibrationVisualMode() {
        val expectedCleanMode = ENABLE_CLEAN_CALIBRATION_VIEW
        val expectedCameraPreviewVisible = ENABLE_CALIBRATION_CAMERA_PREVIEW
        visualModeJob?.cancel()
        visualModeJob = lifecycleScope.launch {
            while (!isExiting && !hasRestoredCursorInteraction) {
                val service = CursorOverlayService.instance
                if (service != null) {
                    service.setCalibrationVisualCleanMode(expectedCleanMode)
                    service.setCalibrationCameraPreviewVisible(expectedCameraPreviewVisible)
                    return@launch
                }
                delay(50L)
            }
        }
    }

    private fun disableCursorInteraction() {
        hasRestoredCursorInteraction = false
        tempBaselinePitch = 0f
        tempBaselineYaw = 0f
        tempBaselineRoll = 0f
        tempFaceDistance = 60f
        tempBaselineGazeX = EyeTrackingCore.CANVAS_WIDTH / 2f
        tempBaselineGazeY = EyeTrackingCore.CANVAS_HEIGHT / 2f
        tempCenterGazeSamples.clear()
        DeviceConfig.GazeCenterCalibration.setBiasEnabled(false)
        HeadPostureCompensator.clearBaseline(this)
        calibrationOverlayStarted = true
        val intent = Intent(this, CursorOverlayService::class.java)
        intent.action = CursorOverlayService.ACTION_START_CALIBRATION_MODE
        ContextCompat.startForegroundService(this, intent)
        syncCalibrationVisualMode()
    }

    private fun enableCursorInteraction() {
        if (hasRestoredCursorInteraction) return
        visualModeJob?.cancel()
        visualModeJob = null
        if (phase != Phase.FINISHED) {
            HeadPostureCompensator.clearBaseline(this)
        }
        DeviceConfig.GazeCenterCalibration.setBiasEnabled(true)
        if (!calibrationOverlayStarted) {
            hasRestoredCursorInteraction = true
            return
        }
        CursorOverlayService.instance?.setCalibrationVisualCleanMode(false)
        CursorOverlayService.instance?.setCalibrationCameraPreviewVisible(true)
        clearCalibrationAssist()
        val intent = Intent(this, CursorOverlayService::class.java)
        intent.action = CursorOverlayService.ACTION_STOP_CALIBRATION_MODE
        startService(intent)
        hasRestoredCursorInteraction = true
    }

    private fun stopCursorOverlayService() {
        if (hasRestoredCursorInteraction) return
        visualModeJob?.cancel()
        visualModeJob = null
        DeviceConfig.GazeCenterCalibration.setBiasEnabled(true)
        if (!calibrationOverlayStarted) {
            hasRestoredCursorInteraction = true
            return
        }
        CursorOverlayService.instance?.setCalibrationVisualCleanMode(false)
        CursorOverlayService.instance?.setCalibrationCameraPreviewVisible(true)
        clearCalibrationAssist()
        val intent = Intent(this, CursorOverlayService::class.java)
        intent.action = CursorOverlayService.ACTION_STOP_OVERLAY
        startService(intent)
        hasRestoredCursorInteraction = true
    }

    private fun handleOverlayStoppedExternally() {
        if (hasRestoredCursorInteraction || isFinishing || isDestroyed) {
            return
        }

        isExiting = true
        dwellJob?.cancel()
        dwellJob = null
        cursorPollJob?.cancel()
        cursorPollJob = null
        assistArmJob?.cancel()
        assistArmJob = null
        visualModeJob?.cancel()
        visualModeJob = null
        centerWaitJob?.cancel()
        centerWaitJob = null

        if (phase != Phase.FINISHED) {
            HeadPostureCompensator.clearBaseline(this)
        }
        DeviceConfig.GazeCenterCalibration.setBiasEnabled(true)

        clearCalibrationAssist()
        hasRestoredCursorInteraction = true

        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        startActivity(intent)
        finish()
    }

    private fun exitCalibration() {
        isExiting = true
        enableCursorInteraction()
        finish()
    }

    private fun enterImmersiveMode() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.navigationBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }
}
