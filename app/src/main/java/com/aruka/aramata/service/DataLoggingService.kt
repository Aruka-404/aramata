package com.aruka.aramata.service

import android.app.*
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import com.aruka.aramata.R
import com.aruka.aramata.normalizer.DeviceConfig
import com.aruka.aramata.core.EyeTrackingCore
import com.aruka.aramata.core.GazeDataManager
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import java.io.File
import java.text.SimpleDateFormat
import java.util.*
import kotlin.math.abs

class DataLoggingService : Service() {

    companion object {
        private const val TAG = "DataLoggingService"
        private const val NOTIFICATION_ID = 2001
        private const val CHANNEL_ID = "data_logging_channel"

        const val ACTION_START_LOGGING = "START_LOGGING"
        const val ACTION_STOP_LOGGING = "STOP_LOGGING"
        const val ACTION_EXPORT_DATA = "EXPORT_DATA"

        const val GPU_DELEGATE_CHECK_ENABLED = true

        @Volatile
        private var instance: DataLoggingService? = null

        fun getInstance(): DataLoggingService? = instance

        fun isLogging(): Boolean = instance?.isLogging ?: false

        const val FORCE_GPU_TEST = true
    }

    @Volatile
    private var isLogging = false
    private var loggingStartTime = 0L

    private val logEntries = ArrayList<LogEntry>()
    private var totalGazeUpdates = 0
    private var validGazeUpdates = 0

    @Volatile
    private var currentFaceDistance = 64f
    @Volatile
    private var lastFacePitch = 0f
    @Volatile
    private var lastFaceYaw = 0f
    @Volatile
    private var lastFaceRoll = 0f
    @Volatile
    private var lastFaceArea = 0f

    private var ergonomicPositionDetected = 0
    private var closeDistanceDetected = 0
    private var normalPositionDetected = 0

    private var edgeReachAttempts = 0
    private var successfulEdgeReaches = 0
    private var rightCornerAttempts = 0
    private var rightCornerSuccesses = 0
    private var topRightCornerAttempts = 0
    private var topRightCornerSuccesses = 0

    private var lastAdaptiveScalingX = 1.0f
    private var lastAdaptiveScalingY = 1.0f
    private var lastRangeExpansionX = 1.0f
    private var lastRangeExpansionY = 1.0f

    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var dataCollectionJob: Job? = null
    private var gazeMonitoringJob: Job? = null
    private var debugMonitorJob: Job? = null
    private var positionMonitorJob: Job? = null
    private var faceMetricsJob: Job? = null

    data class LogEntry(
        val timestamp: Long,
        val category: String,
        val message: String,
        val data: Map<String, Any> = emptyMap()
    )

    override fun onCreate() {
        super.onCreate()
        instance = this
        createNotificationChannel()
        Log.d(TAG, "DataLoggingService created with GPU delegate check & face metrics")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_LOGGING -> startLogging()
            ACTION_STOP_LOGGING -> stopLogging()
            ACTION_EXPORT_DATA -> exportData()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Position Debug Logging with GPU Check",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "AramataAI position debugging with GPU support detection"
                setShowBadge(false)
            }

            val notificationManager = getSystemService(NotificationManager::class.java)
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun startLogging() {
        if (isLogging) return

        isLogging = true
        loggingStartTime = System.currentTimeMillis()

        resetCounters()

        startForeground(NOTIFICATION_ID, createNotification("Position debugging with GPU check active"))

        addLogEntry("SERVICE_LIFECYCLE", "Data logging started with GPU delegate check & face metrics")
        Log.i(TAG, "Position debugging started - GPU check, pitch, distance, and edge reach tracking")

        if (GPU_DELEGATE_CHECK_ENABLED) {
            Log.d(TAG, "═══════════════════════════════════════════════════════════════════")
            Log.d(TAG, "GPU DELEGATE CHECK ENABLED - Running GPU support detection...")
            Log.d(TAG, "═══════════════════════════════════════════════════════════════════")
            collectGpuDelegateInfo()
        } else {
            Log.d(TAG, "═══════════════════════════════════════════════════════════════════")
            Log.d(TAG, "GPU DELEGATE CHECK DISABLED - Skipping GPU support detection")
            Log.d(TAG, "═══════════════════════════════════════════════════════════════════")
            addLogEntry("GPU_DELEGATE_CHECK", "GPU delegate check disabled by configuration",
                mapOf(
                    "GPU_DELEGATE_CHECK_ENABLED" to false,
                    "reason" to "Configuration set to disabled"
                ))
        }

        startDataCollectionCoroutines()
    }

    private fun stopLogging() {
        if (!isLogging) return

        isLogging = false

        dataCollectionJob?.cancel()
        gazeMonitoringJob?.cancel()
        debugMonitorJob?.cancel()
        positionMonitorJob?.cancel()
        faceMetricsJob?.cancel()

        val duration = System.currentTimeMillis() - loggingStartTime

        addLogEntry("POSITION_SUMMARY", "Final position debug summary with face metrics",
            mapOf(
                "duration" to duration,
                "totalEntries" to logEntries.size,
                "ergonomicPositions" to ergonomicPositionDetected,
                "closeDistancePositions" to closeDistanceDetected,
                "normalPositions" to normalPositionDetected,
                "edgeReachAttempts" to edgeReachAttempts,
                "successfulEdgeReaches" to successfulEdgeReaches,
                "edgeReachSuccessRate" to if (edgeReachAttempts > 0)
                    (successfulEdgeReaches * 100.0 / edgeReachAttempts) else 0.0,
                "rightCornerAttempts" to rightCornerAttempts,
                "rightCornerSuccesses" to rightCornerSuccesses,
                "topRightCornerAttempts" to topRightCornerAttempts,
                "topRightCornerSuccesses" to topRightCornerSuccesses,
                "averageFaceDistance" to currentFaceDistance,
                "averagePitch" to lastFacePitch,
                "averageYaw" to lastFaceYaw
            ))

        addLogEntry("SERVICE_LIFECYCLE", "Data logging stopped",
            mapOf("duration" to duration, "totalEntries" to logEntries.size))

        stopForeground(STOP_FOREGROUND_DETACH)
        updateNotification("Position debug stopped - ${logEntries.size} entries with GPU check & face metrics")

        Log.i(TAG, "Position debugging stopped")
    }

    private fun resetCounters() {
        ergonomicPositionDetected = 0
        closeDistanceDetected = 0
        normalPositionDetected = 0
        edgeReachAttempts = 0
        successfulEdgeReaches = 0
        rightCornerAttempts = 0
        rightCornerSuccesses = 0
        topRightCornerAttempts = 0
        topRightCornerSuccesses = 0
        totalGazeUpdates = 0
        validGazeUpdates = 0
        logEntries.clear()
    }

    private fun collectGpuDelegateInfo() {
        try {
            Log.i(TAG, "Starting GPU delegate support check (force test: $FORCE_GPU_TEST)...")

            val (isSupported, details) = EyeTrackingCore.checkGpuDelegateSupport(
                this,
                forceTest = FORCE_GPU_TEST
            )

            addLogEntry("GPU_DELEGATE_CHECK", "GPU Delegate Support Test",
                mapOf(
                    "isSupported" to isSupported,
                    "forceTested" to FORCE_GPU_TEST,
                    "details" to details,
                    "deviceModel" to android.os.Build.MODEL,
                    "deviceManufacturer" to android.os.Build.MANUFACTURER,
                    "androidVersion" to android.os.Build.VERSION.RELEASE,
                    "sdkVersion" to Build.VERSION.SDK_INT,
                    "hardware" to android.os.Build.HARDWARE,
                    "board" to android.os.Build.BOARD,
                    "checkTime" to System.currentTimeMillis()
                ))

            Log.i(TAG, "═══════════════════════════════════════════════════════════════════")
            Log.i(TAG, "GPU DELEGATE ACTUAL MODEL TEST RESULTS")
            Log.i(TAG, "═══════════════════════════════════════════════════════════════════")
            Log.i(TAG, "Supported: $isSupported")
            Log.i(TAG, "Force Test: $FORCE_GPU_TEST")
            Log.i(TAG, "Device: ${android.os.Build.MODEL} (${android.os.Build.MANUFACTURER})")
            Log.i(TAG, "─────────────────────────────────────────────────────────────────────")
            Log.i(TAG, details)
            Log.i(TAG, "═══════════════════════════════════════════════════════════════════")

            if (isSupported) {
                Log.i(TAG, "✅ YOUR MODEL SUPPORTS GPU on this device!")
                Log.i(TAG, "GPU acceleration will be used for inference")
            } else {
                Log.w(TAG, "⚠️ GPU test failed - falling back to CPU")
                Log.w(TAG, "Model will run on CPU (still fast with XNNPACK)")
            }

        } catch (e: Exception) {
            addLogEntry("ERROR", "GPU delegate check failed: ${e.message}",
                mapOf(
                    "exception" to e.javaClass.simpleName,
                    "stackTrace" to e.stackTraceToString()
                ))
            Log.e(TAG, "GPU delegate check error", e)
        }
    }

    private fun getGpuVendor(): String {
        return try {
            val activityManager = getSystemService(ACTIVITY_SERVICE) as ActivityManager
            val configInfo = activityManager.deviceConfigurationInfo
            "OpenGL ES ${configInfo.glEsVersion}"
        } catch (e: Exception) {
            "Unknown"
        }
    }

    private fun getGpuRenderer(): String {
        return try {
            android.os.Build.HARDWARE
        } catch (e: Exception) {
            "Unknown"
        }
    }

    private fun startDataCollectionCoroutines() {

        dataCollectionJob = serviceScope.launch {
            while (isLogging) {
                collectSystemMetrics()
                delay(2000L)
            }
        }

        gazeMonitoringJob = serviceScope.launch {
            GazeDataManager.gazePoint.collectLatest { gazePoint ->
                if (isLogging) {
                    totalGazeUpdates++

                    val isValid = gazePoint.x > 0 && gazePoint.y > 0 &&
                            !gazePoint.x.isNaN() && !gazePoint.y.isNaN()

                    if (isValid) {
                        validGazeUpdates++

                        trackEdgeReachAttempts(gazePoint.x, gazePoint.y)
                    }

                    if (totalGazeUpdates % 100 == 0) {
                        addLogEntry("GAZE_TRACKING", "Gaze batch with face metrics",
                            mapOf(
                                "totalUpdates" to totalGazeUpdates,
                                "validUpdates" to validGazeUpdates,
                                "accuracy" to if (totalGazeUpdates > 0) (validGazeUpdates * 100.0 / totalGazeUpdates) else 0.0,
                                "currentX" to gazePoint.x,
                                "currentY" to gazePoint.y,
                                "faceDistance" to currentFaceDistance,
                                "facePitch" to lastFacePitch,
                                "faceYaw" to lastFaceYaw,
                                "faceRoll" to lastFaceRoll,
                                "edgeReachRate" to if (edgeReachAttempts > 0)
                                    (successfulEdgeReaches * 100.0 / edgeReachAttempts) else 0.0
                            ))

                        val accuracy = if (totalGazeUpdates > 0) "${(validGazeUpdates * 100.0 / totalGazeUpdates).toInt()}%" else "N/A"
                        val edgeRate = if (edgeReachAttempts > 0) "${(successfulEdgeReaches * 100.0 / edgeReachAttempts).toInt()}%" else "N/A"
                        updateNotification("Logging: ${logEntries.size} | Acc: $accuracy | Edge: $edgeRate | Dist: ${String.format("%.1f", currentFaceDistance)}cm")
                    }
                }
            }
        }

        positionMonitorJob = serviceScope.launch {
            while (isLogging) {
                collectPositionData()
                delay(1000L)
            }
        }

        faceMetricsJob = serviceScope.launch {
            while (isLogging) {
                collectFaceMetrics()
                delay(100L)
            }
        }

        debugMonitorJob = serviceScope.launch {
            while (isLogging) {
                val currentGaze = GazeDataManager.getCurrentGazePoint()
                val isActive = GazeDataManager.isActive()

                addLogEntry("DEBUG_MONITOR", "System status with face metrics",
                    mapOf(
                        "gazeActive" to isActive,
                        "currentGaze" to "(${currentGaze.x}, ${currentGaze.y})",
                        "totalEntries" to logEntries.size,
                        "totalGazeUpdates" to totalGazeUpdates,
                        "validGazeUpdates" to validGazeUpdates,
                        "faceDistance" to currentFaceDistance,
                        "facePitch" to lastFacePitch,
                        "faceYaw" to lastFaceYaw,
                        "faceRoll" to lastFaceRoll,
                        "ergonomicPositions" to ergonomicPositionDetected,
                        "closeDistancePositions" to closeDistanceDetected,
                        "rightCornerSuccessRate" to if (rightCornerAttempts > 0)
                            (rightCornerSuccesses * 100.0 / rightCornerAttempts) else 0.0
                    ))

                delay(10000L)
            }
        }
    }

    private fun collectFaceMetrics() {
        try {

            if (System.currentTimeMillis() % 5000 < 100) {
                addLogEntry("FACE_METRICS", "Current face pose and distance",
                    mapOf(
                        "distance" to currentFaceDistance,
                        "pitch" to lastFacePitch,
                        "yaw" to lastFaceYaw,
                        "roll" to lastFaceRoll,
                        "faceArea" to lastFaceArea,
                        "isOptimalDistance" to (currentFaceDistance in 60f..68f),
                        "isPoseNeutral" to (abs(lastFacePitch) < 12f && abs(lastFaceYaw) < 15f)
                    ))
            }

        } catch (e: Exception) {
            Log.e(TAG, "Error collecting face metrics: ${e.message}")
        }
    }

    fun updateFaceMetrics(distance: Float, pitch: Float, yaw: Float, roll: Float, faceArea: Float = 0f) {
        currentFaceDistance = distance
        lastFacePitch = pitch
        lastFaceYaw = yaw
        lastFaceRoll = roll
        lastFaceArea = faceArea
    }

    private fun collectPositionData() {
        try {
            val currentGaze = GazeDataManager.getCurrentGazePoint()

            val screenWidth = DeviceConfig.CustomDevice.WIDTH_PIXEL
            val screenHeight = DeviceConfig.CustomDevice.HEIGHT_PIXEL

            val normalizedX = if (screenWidth > 0) currentGaze.x / screenWidth else 0f
            val normalizedY = if (screenHeight > 0) currentGaze.y / screenHeight else 0f

            val positionType = determinePositionType(normalizedX, normalizedY)

            when (positionType) {
                "ERGONOMIC" -> ergonomicPositionDetected++
                "CLOSE" -> closeDistanceDetected++
                "NORMAL" -> normalPositionDetected++
            }

            val edgeProximity = calculateEdgeProximity(currentGaze.x, currentGaze.y, screenWidth, screenHeight)
            val isInCornerZone = isInCornerZone(normalizedX, normalizedY)
            val whichCorner = identifyCorner(normalizedX, normalizedY)

            addLogEntry("POSITION_DATA", "Position analysis with face metrics",
                mapOf(
                    "positionType" to positionType,
                    "normalizedX" to normalizedX,
                    "normalizedY" to normalizedY,
                    "gazeX" to currentGaze.x,
                    "gazeY" to currentGaze.y,
                    "screenWidth" to screenWidth,
                    "screenHeight" to screenHeight,

                    "faceDistance" to currentFaceDistance,
                    "facePitch" to lastFacePitch,
                    "faceYaw" to lastFaceYaw,
                    "faceRoll" to lastFaceRoll,

                    "edgeProximity" to edgeProximity,
                    "isInCornerZone" to isInCornerZone,
                    "whichCorner" to whichCorner,
                    "distanceToRightEdge" to (screenWidth - currentGaze.x),
                    "distanceToTopEdge" to currentGaze.y,
                    "distanceToLeftEdge" to currentGaze.x,
                    "distanceToBottomEdge" to (screenHeight - currentGaze.y),

                    "ergonomicCount" to ergonomicPositionDetected,
                    "closeDistanceCount" to closeDistanceDetected,
                    "normalCount" to normalPositionDetected,

                    "isNearLeftEdge" to (normalizedX < 0.1f),
                    "isNearRightEdge" to (normalizedX > 0.9f),
                    "isNearTopEdge" to (normalizedY < 0.1f),
                    "isNearBottomEdge" to (normalizedY > 0.9f),
                    "distanceFromCenter" to calculateDistanceFromCenter(normalizedX, normalizedY)
                ))

            if (normalizedX > 0.85f && normalizedY < 0.15f) {
                topRightCornerAttempts++
                if (normalizedX > 0.95f && normalizedY < 0.05f) {
                    topRightCornerSuccesses++
                }

                addLogEntry("TOP_RIGHT_CORNER_ATTEMPT", "Attempting top-right corner reach",
                    mapOf(
                        "actualX" to currentGaze.x,
                        "actualY" to currentGaze.y,
                        "maxPossibleX" to screenWidth,
                        "maxPossibleY" to screenHeight,
                        "reachedPercentageX" to (normalizedX * 100),
                        "reachedPercentageY" to (normalizedY * 100),
                        "faceDistance" to currentFaceDistance,
                        "facePitch" to lastFacePitch,
                        "faceYaw" to lastFaceYaw,
                        "faceRoll" to lastFaceRoll,
                        "blockingFactor" to identifyBlockingFactor(normalizedX, normalizedY, currentFaceDistance, lastFacePitch, lastFaceYaw),
                        "isOptimalDistance" to (currentFaceDistance in 60f..68f),
                        "isPoseNeutral" to (abs(lastFacePitch) < 12f && abs(lastFaceYaw) < 15f)
                    ))
            }

            if (normalizedX > 0.9f) {
                rightCornerAttempts++
                if (normalizedX > 0.95f) {
                    rightCornerSuccesses++
                }
            }

        } catch (e: Exception) {
            addLogEntry("ERROR", "Error collecting position data: ${e.message}")
        }
    }

    private fun trackEdgeReachAttempts(x: Float, y: Float) {
        val screenWidth = DeviceConfig.CustomDevice.WIDTH_PIXEL
        val screenHeight = DeviceConfig.CustomDevice.HEIGHT_PIXEL

        val threshold = 100f

        val isNearEdge = x <= threshold || x >= screenWidth - threshold ||
                y <= threshold || y >= screenHeight - threshold

        if (isNearEdge) {
            edgeReachAttempts++

            val successThreshold = 20f
            val isAtEdge = x <= successThreshold || x >= screenWidth - successThreshold ||
                    y <= successThreshold || y >= screenHeight - successThreshold

            if (isAtEdge) {
                successfulEdgeReaches++
            }
        }
    }

    private fun determinePositionType(normalizedX: Float, normalizedY: Float): String {
        val centerDistance = calculateDistanceFromCenter(normalizedX, normalizedY)
        val isHighPosition = normalizedY < 0.3f
        val isCenterConcentrated = centerDistance < 0.3f

        return when {
            isHighPosition && centerDistance > 0.4f -> "ERGONOMIC"
            isCenterConcentrated -> "CLOSE"
            else -> "NORMAL"
        }
    }

    private fun calculateDistanceFromCenter(normalizedX: Float, normalizedY: Float): Float {
        val centerX = 0.5f
        val centerY = 0.5f
        val deltaX = normalizedX - centerX
        val deltaY = normalizedY - centerY
        return kotlin.math.sqrt(deltaX * deltaX + deltaY * deltaY)
    }

    private fun calculateEdgeProximity(x: Float, y: Float, screenWidth: Float, screenHeight: Float): Float {
        val distToLeft = x / screenWidth
        val distToRight = (screenWidth - x) / screenWidth
        val distToTop = y / screenHeight
        val distToBottom = (screenHeight - y) / screenHeight

        val minDist = minOf(distToLeft, distToRight, distToTop, distToBottom)
        return 1f - minDist
    }

    private fun isInCornerZone(normalizedX: Float, normalizedY: Float): Boolean {
        val cornerThreshold = 0.1f
        return (normalizedX < cornerThreshold || normalizedX > (1f - cornerThreshold)) &&
                (normalizedY < cornerThreshold || normalizedY > (1f - cornerThreshold))
    }

    private fun identifyCorner(normalizedX: Float, normalizedY: Float): String {
        return when {
            normalizedX < 0.1f && normalizedY < 0.1f -> "TOP_LEFT"
            normalizedX > 0.9f && normalizedY < 0.1f -> "TOP_RIGHT"
            normalizedX < 0.1f && normalizedY > 0.9f -> "BOTTOM_LEFT"
            normalizedX > 0.9f && normalizedY > 0.9f -> "BOTTOM_RIGHT"
            else -> "NOT_IN_CORNER"
        }
    }

    private fun identifyBlockingFactor(
        normalizedX: Float,
        normalizedY: Float,
        faceDistance: Float,
        facePitch: Float,
        faceYaw: Float
    ): String {
        return when {
            normalizedX < 0.95f -> "Gaze not reaching 95% X-axis (${(normalizedX * 100).toInt()}%) - possible calibration issue"
            normalizedY < 0.95f -> "Gaze not reaching 95% Y-axis (${(normalizedY * 100).toInt()}%) - possible calibration issue"
            abs(facePitch) > 15f -> "Excessive pitch (${String.format("%.1f", facePitch)}°) may limit range"
            abs(faceYaw) > 20f -> "Excessive yaw (${String.format("%.1f", faceYaw)}°) may limit range"
            faceDistance < 60f -> "Too close (${String.format("%.1f", faceDistance)}cm) - optimal: 60-68cm"
            faceDistance > 68f -> "Too far (${String.format("%.1f", faceDistance)}cm) - optimal: 60-68cm"
            else -> "Unknown blocking factor - check smoothing/margins in GazeDataManager"
        }
    }

    private fun collectSystemMetrics() {
        try {
            val runtime = Runtime.getRuntime()
            val memoryInfo = ActivityManager.MemoryInfo()
            val activityManager = getSystemService(ACTIVITY_SERVICE) as ActivityManager
            activityManager.getMemoryInfo(memoryInfo)

            val currentMemoryUsage = runtime.totalMemory() - runtime.freeMemory()

            addLogEntry("SYSTEM_METRICS", "Memory and performance with face metrics",
                mapOf(
                    "memoryUsage" to currentMemoryUsage,
                    "availableMemory" to memoryInfo.availMem,
                    "freeRatio" to (runtime.freeMemory().toDouble() / runtime.totalMemory()),
                    "uptime" to (System.currentTimeMillis() - loggingStartTime),
                    "ergonomicPositions" to ergonomicPositionDetected,
                    "closeDistancePositions" to closeDistanceDetected,
                    "totalPositionDetections" to (ergonomicPositionDetected + closeDistanceDetected + normalPositionDetected),
                    "edgeReachSuccessRate" to if (edgeReachAttempts > 0)
                        (successfulEdgeReaches * 100.0 / edgeReachAttempts) else 0.0,
                    "rightCornerSuccessRate" to if (rightCornerAttempts > 0)
                        (rightCornerSuccesses * 100.0 / rightCornerAttempts) else 0.0,
                    "averageFaceDistance" to currentFaceDistance
                ))

            val cursorServiceRunning = CursorOverlayService.isServiceRunning

            addLogEntry("SERVICE_STATUS", "Service states with face metrics",
                mapOf(
                    "cursorServiceRunning" to cursorServiceRunning,
                    "gazeDataManagerActive" to GazeDataManager.isActive(),

                    "deviceType" to DeviceConfig.CustomDevice.DEVICE_TYPE.name,
                    "cameraType" to DeviceConfig.CustomDevice.CAMERA_TYPE.name,
                    "screenDimensions" to "${DeviceConfig.CustomDevice.WIDTH_PIXEL}x${DeviceConfig.CustomDevice.HEIGHT_PIXEL}",
                    "faceDistance" to currentFaceDistance,
                    "facePitch" to lastFacePitch,
                    "faceYaw" to lastFaceYaw
                ))

        } catch (e: Exception) {
            addLogEntry("ERROR", "Error collecting system metrics: ${e.message}")
        }
    }

    private fun addLogEntry(category: String, message: String, data: Map<String, Any> = emptyMap()) {
        val entry = LogEntry(System.currentTimeMillis(), category, message, data)

        synchronized(logEntries) {
            logEntries.add(entry)

            if (logEntries.size > 1000) {
                logEntries.removeAt(0)
            }
        }

        Log.d(TAG, "[$category] $message ${if (data.isNotEmpty()) "- Data: $data" else ""}")
    }

    private fun exportData() {
        serviceScope.launch(Dispatchers.IO) {
            try {
                val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
                val fileName = "aramata_gpucheck_facemetrics_$timestamp.json"

                val exportContent = createExportData()

                writeToInternalStorage(fileName, exportContent)

                shareExportedData(fileName, exportContent)

                addLogEntry("USER_ACTION", "Position debug data with GPU check & face metrics exported")
                updateNotification("Position debug data exported - ${logEntries.size} entries")

            } catch (e: Exception) {
                val errorMsg = "Export error: ${e.message}"
                addLogEntry("ERROR", errorMsg)
                updateNotification(errorMsg)
                Log.e(TAG, "Export failed", e)
            }
        }
    }

    private fun createExportData(): String {
        val exportMap = mutableMapOf<String, Any>()

        exportMap["sessionInfo"] = mapOf(
            "startTime" to loggingStartTime,
            "endTime" to System.currentTimeMillis(),
            "duration" to (System.currentTimeMillis() - loggingStartTime),
            "totalEntries" to logEntries.size,
            "appVersion" to "2.1",
            "deviceModel" to android.os.Build.MODEL,
            "androidVersion" to android.os.Build.VERSION.RELEASE,
            "gpuCheckEnabled" to GPU_DELEGATE_CHECK_ENABLED
        )

        exportMap["performanceSummary"] = mapOf(
            "totalGazeUpdates" to totalGazeUpdates,
            "validGazeUpdates" to validGazeUpdates,
            "gazeAccuracy" to if (totalGazeUpdates > 0) (validGazeUpdates * 100.0 / totalGazeUpdates) else 0.0
        )

        exportMap["positionDebuggingSummary"] = mapOf(
            "ergonomicPositionsDetected" to ergonomicPositionDetected,
            "closeDistancePositionsDetected" to closeDistanceDetected,
            "normalPositionsDetected" to normalPositionDetected,
            "totalPositionDetections" to (ergonomicPositionDetected + closeDistanceDetected + normalPositionDetected),
            "ergonomicPositionPercentage" to if ((ergonomicPositionDetected + closeDistanceDetected + normalPositionDetected) > 0)
                (ergonomicPositionDetected * 100.0 / (ergonomicPositionDetected + closeDistanceDetected + normalPositionDetected)) else 0.0,
            "edgeReachAttempts" to edgeReachAttempts,
            "successfulEdgeReaches" to successfulEdgeReaches,
            "edgeReachSuccessRate" to if (edgeReachAttempts > 0)
                (successfulEdgeReaches * 100.0 / edgeReachAttempts) else 0.0,
            "rightCornerAttempts" to rightCornerAttempts,
            "rightCornerSuccesses" to rightCornerSuccesses,
            "rightCornerSuccessRate" to if (rightCornerAttempts > 0)
                (rightCornerSuccesses * 100.0 / rightCornerAttempts) else 0.0,
            "topRightCornerAttempts" to topRightCornerAttempts,
            "topRightCornerSuccesses" to topRightCornerSuccesses,
            "topRightCornerSuccessRate" to if (topRightCornerAttempts > 0)
                (topRightCornerSuccesses * 100.0 / topRightCornerAttempts) else 0.0,
            "lastAdaptiveScalingFactors" to mapOf(
                "X" to lastAdaptiveScalingX,
                "Y" to lastAdaptiveScalingY
            ),
            "lastRangeExpansionFactors" to mapOf(
                "X" to lastRangeExpansionX,
                "Y" to lastRangeExpansionY
            ),
            "averageFaceMetrics" to mapOf(
                "distance" to currentFaceDistance,
                "pitch" to lastFacePitch,
                "yaw" to lastFaceYaw,
                "roll" to lastFaceRoll,
                "area" to lastFaceArea
            )
        )

        exportMap["deviceConfig"] = mapOf(
            "screenWidth" to DeviceConfig.CustomDevice.WIDTH_PIXEL,
            "screenHeight" to DeviceConfig.CustomDevice.HEIGHT_PIXEL,
            "physicalWidth" to DeviceConfig.CustomDevice.WIDTH_CM,
            "physicalHeight" to DeviceConfig.CustomDevice.HEIGHT_CM,
            "cameraType" to DeviceConfig.CustomDevice.CAMERA_TYPE.name,
            "deviceType" to DeviceConfig.CustomDevice.DEVICE_TYPE.name,
            "cameraPosition" to mapOf(
                "X" to DeviceConfig.CustomDevice.CAMERA_X_POS,
                "Y" to DeviceConfig.CustomDevice.CAMERA_Y_POS
            )
        )

        val entriesByCategory = synchronized(logEntries) {
            logEntries.groupBy { it.category }
        }

        exportMap["logEntries"] = entriesByCategory.mapValues { (_, entries) ->
            entries.map { entry ->
                mapOf(
                    "timestamp" to entry.timestamp,
                    "message" to entry.message,
                    "data" to entry.data
                )
            }
        }

        return formatAsJson(exportMap)
    }

    private fun formatAsJson(data: Any?, indent: Int = 0): String {
        val indentStr = "  ".repeat(indent)

        return when (data) {
            is Map<*, *> -> {
                val entries = data.entries.joinToString(",\n") { (key, value) ->
                    "$indentStr  \"$key\": ${formatAsJson(value, indent + 1)}"
                }
                "{\n$entries\n$indentStr}"
            }
            is List<*> -> {
                val entries = data.joinToString(",\n") { item ->
                    "$indentStr  ${formatAsJson(item, indent + 1)}"
                }
                "[\n$entries\n$indentStr]"
            }
            is String -> "\"$data\""
            is Number -> data.toString()
            is Boolean -> data.toString()
            null -> "null"
            else -> "\"$data\""
        }
    }

    private fun writeToInternalStorage(fileName: String, content: String): Boolean {
        return try {
            val file = File(filesDir, fileName)
            file.writeText(content)
            Log.i(TAG, "Position debug data backed up: ${file.absolutePath}")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to write backup: ${e.message}", e)
            false
        }
    }

    private fun shareExportedData(fileName: String, content: String) {
        try {
            val file = File(cacheDir, fileName)
            file.writeText(content)

            val uri = FileProvider.getUriForFile(
                this,
                "${packageName}.fileprovider",
                file
            )

            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "application/json"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "AramataAI Position Debug with GPU Check & Face Metrics")
                putExtra(Intent.EXTRA_TEXT, createShareDescription())
                flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
            }

            val chooser = Intent.createChooser(shareIntent, "Share Position Debug Export")
            chooser.flags = Intent.FLAG_ACTIVITY_NEW_TASK
            startActivity(chooser)

            addLogEntry("USER_ACTION", "Position debug data shared")
            Log.i(TAG, "Position debug data shared: $fileName")

        } catch (e: Exception) {
            Log.e(TAG, "Failed to share data", e)
            addLogEntry("ERROR", "Share failed: ${e.message}")
        }
    }

    private fun createShareDescription(): String {
        val stats = getCurrentStats()
        val accuracy = stats["accuracy"] as Double
        val duration = stats["duration"] as Long

        return """
AramataAI Position Debug Export with GPU Check & Face Metrics

Session Summary:
• GPU Check: ${if (GPU_DELEGATE_CHECK_ENABLED) "ENABLED" else "DISABLED"}
• Total Entries: ${stats["totalEntries"]}
• Gaze Updates: ${stats["totalGazeUpdates"]}
• Accuracy: ${"%.1f".format(accuracy)}%
• Duration: ${formatDuration(duration)}

Position Analysis:
• Ergonomic: $ergonomicPositionDetected
• Close Distance: $closeDistanceDetected
• Normal: $normalPositionDetected

Edge Reach Analysis:
• Total Attempts: $edgeReachAttempts
• Successful: $successfulEdgeReaches
• Success Rate: ${if (edgeReachAttempts > 0) "${(successfulEdgeReaches * 100.0 / edgeReachAttempts).toInt()}%" else "N/A"}

Right Corner Analysis:
• Attempts: $rightCornerAttempts
• Successes: $rightCornerSuccesses
• Success Rate: ${if (rightCornerAttempts > 0) "${(rightCornerSuccesses * 100.0 / rightCornerAttempts).toInt()}%" else "N/A"}

Face Metrics (Average):
• Distance: ${String.format("%.1f", currentFaceDistance)}cm (Optimal: 60-68cm)
• Pitch: ${String.format("%.1f", lastFacePitch)}°
• Yaw: ${String.format("%.1f", lastFaceYaw)}°
• Roll: ${String.format("%.1f", lastFaceRoll)}°

Device: ${android.os.Build.MODEL}
Android: ${android.os.Build.VERSION.RELEASE}
        """.trimIndent()
    }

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

    private fun createNotification(message: String): Notification {
        val stopIntent = Intent(this, DataLoggingService::class.java).apply {
            action = ACTION_STOP_LOGGING
        }
        val stopPendingIntent = PendingIntent.getService(
            this, 0, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val exportIntent = Intent(this, DataLoggingService::class.java).apply {
            action = ACTION_EXPORT_DATA
        }
        val exportPendingIntent = PendingIntent.getService(
            this, 1, exportIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Position Debug + GPU Check")
            .setContentText(message)
            .setSmallIcon(R.drawable.ic_visibility)
            .setOngoing(true)
            .addAction(R.drawable.ic_stop, "Stop", stopPendingIntent)
            .addAction(R.drawable.ic_save, "Export", exportPendingIntent)
            .build()
    }

    private fun updateNotification(message: String) {
        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.notify(NOTIFICATION_ID, createNotification(message))
    }

    fun getCurrentStats(): Map<String, Any> {
        return mapOf(
            "isLogging" to isLogging,
            "totalEntries" to logEntries.size,
            "totalGazeUpdates" to totalGazeUpdates,
            "validGazeUpdates" to validGazeUpdates,
            "accuracy" to if (totalGazeUpdates > 0) (validGazeUpdates * 100.0 / totalGazeUpdates) else 0.0,
            "duration" to if (isLogging) (System.currentTimeMillis() - loggingStartTime) else 0L,
            "ergonomicPositions" to ergonomicPositionDetected,
            "closeDistancePositions" to closeDistanceDetected,
            "normalPositions" to normalPositionDetected,
            "edgeReachAttempts" to edgeReachAttempts,
            "successfulEdgeReaches" to successfulEdgeReaches,
            "edgeReachSuccessRate" to if (edgeReachAttempts > 0)
                (successfulEdgeReaches * 100.0 / edgeReachAttempts) else 0.0,
            "rightCornerAttempts" to rightCornerAttempts,
            "rightCornerSuccesses" to rightCornerSuccesses,
            "topRightCornerAttempts" to topRightCornerAttempts,
            "topRightCornerSuccesses" to topRightCornerSuccesses,
            "lastFaceDistance" to currentFaceDistance,
            "lastFacePitch" to lastFacePitch,
            "lastFaceYaw" to lastFaceYaw,
            "lastFaceRoll" to lastFaceRoll,
            "adaptiveScalingX" to lastAdaptiveScalingX,
            "adaptiveScalingY" to lastAdaptiveScalingY,
            "gpuCheckEnabled" to GPU_DELEGATE_CHECK_ENABLED
        )
    }

    override fun onDestroy() {
        instance = null

        dataCollectionJob?.cancel()
        gazeMonitoringJob?.cancel()
        debugMonitorJob?.cancel()
        positionMonitorJob?.cancel()
        faceMetricsJob?.cancel()
        serviceScope.cancel()

        super.onDestroy()
        Log.d(TAG, "DataLoggingService destroyed")
    }
}
