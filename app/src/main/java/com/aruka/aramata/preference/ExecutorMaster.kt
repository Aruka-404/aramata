package com.aruka.aramata.preference

import android.app.ActivityManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * ExecutorMaster - Production Release Candidate (Refined & Fixed)
 *
 * FIX APPLIED:
 * - Changed executors from 'val' to custom getters backed by nullable variables.
 * - This allows the thread pools to be recreated (resurrected) after a shutdown+restart.
 */
object ExecutorMaster {

    private const val TAG = "ExecutorMaster"

    enum class DeviceTier {
        ENTRY,      // < 4.5 GB RAM
        MID,        // < 6.5 GB RAM (Itel P55 is here: ~5.8GB Usable)
        HIGH,       // < 8.5 GB RAM
        FLAGSHIP    // > 8.5 GB RAM
    }

    @Volatile
    private var deviceTier: DeviceTier = DeviceTier.ENTRY

    @Volatile
    private var initialized = false

    private var processingPoolSize = 2

    // =============================================================================================
    // TFLITE EXECUTOR (SINGLE THREAD, PRIORITY SHAPED)
    // =============================================================================================

    // FIX: Backing field to hold the instance
    @Volatile
    private var _tfliteExecutor: ExecutorService? = null

    // FIX: Custom getter that checks if resurrection is needed
    val tfliteExecutor: ExecutorService
        get() {
            synchronized(this) {
                if (_tfliteExecutor == null || _tfliteExecutor!!.isShutdown) {
                    Log.i(TAG, "♻️ Resurrecting TFLite Executor")
                    _tfliteExecutor = Executors.newSingleThreadExecutor { r ->
                        Thread(r, "Aramata-Inference").apply {
                            priority = when (deviceTier) {
                                DeviceTier.ENTRY -> Thread.NORM_PRIORITY + 3
                                DeviceTier.MID -> Thread.NORM_PRIORITY + 3
                                DeviceTier.HIGH -> Thread.NORM_PRIORITY + 2
                                DeviceTier.FLAGSHIP -> Thread.NORM_PRIORITY + 1
                            }
                            isDaemon = true
                        }
                    }
                }
                return _tfliteExecutor!!
            }
        }

    // =============================================================================================
    // PROCESSING EXECUTOR (DEVICE-AWARE)
    // =============================================================================================

    // FIX: Backing field
    @Volatile
    private var _processingExecutor: ExecutorService? = null

    // FIX: Custom getter
    val processingExecutor: ExecutorService
        get() {
            synchronized(this) {
                // Emergency Fallback Check inside getter
                if (!initialized && _processingExecutor == null) {
                    Log.w(TAG, "⚠️ ExecutorMaster accessed before initialize()! Using default settings.")
                }

                if (_processingExecutor == null || _processingExecutor!!.isShutdown) {
                    Log.i(TAG, "♻️ Resurrecting Processing Executor (Threads: $processingPoolSize)")
                    _processingExecutor = Executors.newFixedThreadPool(
                        processingPoolSize,
                        object : ThreadFactory {
                            private val counter = AtomicInteger(1)
                            override fun newThread(r: Runnable): Thread {
                                return Thread(r, "Aramata-Worker-${counter.getAndIncrement()}").apply {
                                    priority = Thread.NORM_PRIORITY
                                    isDaemon = true
                                }
                            }
                        }
                    )
                }
                return _processingExecutor!!
            }
        }

    // =============================================================================================
    // INITIALIZATION
    // =============================================================================================

    fun initialize(context: Context) {
        // We allow re-initialization to update device tiers if needed,
        // but primarily to reset flags.

        try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val memInfo = ActivityManager.MemoryInfo()
            am.getMemoryInfo(memInfo)

            val totalMemGB = memInfo.totalMem / (1024.0 * 1024.0 * 1024.0)
            val cpuCount = Runtime.getRuntime().availableProcessors()

            // 1. Determine Tier
            deviceTier = when {
                totalMemGB <= 4.5 || cpuCount <= 4 -> DeviceTier.ENTRY
                totalMemGB <= 6.5 -> DeviceTier.MID
                totalMemGB <= 8.5 -> DeviceTier.HIGH
                else -> DeviceTier.FLAGSHIP
            }

            // 2. Determine Thread Count
            processingPoolSize = when (deviceTier) {
                DeviceTier.ENTRY -> 2
                DeviceTier.MID -> 3
                DeviceTier.HIGH -> 3
                DeviceTier.FLAGSHIP -> 4
            }

            initialized = true

            Log.i(TAG, "ExecutorMaster Initialized | Tier: $deviceTier | Pool: $processingPoolSize")

        } catch (e: Exception) {
            Log.e(TAG, "Initialization failed, falling back to ENTRY defaults: ${e.message}")
            initialized = true
        }
    }

    // =============================================================================================
    // MAIN THREAD HELPER
    // =============================================================================================

    private val mainHandler = Handler(Looper.getMainLooper())

    fun runOnMain(action: () -> Unit) {
        mainHandler.post(action)
    }

    // =============================================================================================
    // SHUTDOWN
    // =============================================================================================

    fun shutdown() {
        Log.i(TAG, "Shutting down ExecutorMaster...")

        fun safeShutdown(executor: ExecutorService?, name: String) {
            if (executor == null || executor.isShutdown) return
            try {
                executor.shutdown()
                if (!executor.awaitTermination(500, TimeUnit.MILLISECONDS)) {
                    Log.w(TAG, "$name didn't finish in time, forcing shutdown...")
                    executor.shutdownNow()
                }
            } catch (e: InterruptedException) {
                Log.w(TAG, "$name interrupted during shutdown")
                executor.shutdownNow()
                Thread.currentThread().interrupt()
            }
        }

        synchronized(this) {
            safeShutdown(_tfliteExecutor, "TFLiteExecutor")
            _tfliteExecutor = null // Nullify so next access recreates it

            safeShutdown(_processingExecutor, "ProcessingExecutor")
            _processingExecutor = null // Nullify so next access recreates it

            initialized = false
        }

        Log.i(TAG, "ExecutorMaster shutdown complete")
    }

    // Debug helpers
    fun getDeviceTier(): DeviceTier = deviceTier
    fun isInitialized(): Boolean = initialized
}

// ============================================================================================
// SCOPED EXECUTOR (NO UI DEPENDENCIES)
// ============================================================================================

/**
 * Wraps an existing executor to provide a shutdown method that allows subsequent
 * cancellation of submitted runnables.
 */
class ScopedExecutor(private val executor: Executor) : Executor {
    private val shutdown = AtomicBoolean()

    override fun execute(command: Runnable) {
        if (shutdown.get()) {
            return
        }
        executor.execute scoped@{
            if (shutdown.get()) {
                return@scoped
            }
            command.run()
        }
    }

    fun shutdown() {
        shutdown.set(true)
    }
}
