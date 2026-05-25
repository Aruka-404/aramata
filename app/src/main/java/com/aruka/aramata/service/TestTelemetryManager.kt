package com.aruka.aramata.service

import android.content.Context
import android.os.Build
import android.util.Log
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.aruka.aramata.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

object TestTelemetryManager {
    private const val TAG = "TestTelemetryManager"
    private const val PREFS_NAME = "aramata_test_telemetry"
    private const val KEY_CONSENT_GRANTED = "consent_granted"
    private const val KEY_INSTALL_ID = "install_id"
    private const val KEY_CURRENT_SESSION_ID = "current_session_id"
    private const val KEY_CURRENT_SESSION_FILE = "current_session_file"
    private const val MAX_CURSOR_LOG_LINES = 6_000

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun ensureConsent(activity: AppCompatActivity, onComplete: () -> Unit) {
        val prefs = prefs(activity)

        // 1. Cek apakah consent telemetri internal sudah pernah diberikan
        if (prefs.contains(KEY_CONSENT_GRANTED)) {
            onComplete()
            return
        }

        // 2. Jika belum, cek apakah EULA sudah disetujui di WizardActivity
        val eulaPrefs = activity.getSharedPreferences("AramataSettings", Context.MODE_PRIVATE)
        val isEulaAccepted = eulaPrefs.getBoolean("eula_accepted", false)

        if (isEulaAccepted) {
            // 3. Jika EULA sudah disetujui, otomatis berikan consent telemetri tanpa dialog
            prefs.edit().putBoolean(KEY_CONSENT_GRANTED, true).apply()
            onComplete()
        } else {
            // Fallback: Jika karena alasan tertentu EULA belum disetujui,
            // jalankan saja onComplete() agar aplikasi tidak stuck.
            onComplete()
        }
    }

    fun beginSession(context: Context, source: String) {
        if (!isConsentGranted(context)) return

        val prefs = prefs(context)
        val existingSessionId = prefs.getString(KEY_CURRENT_SESSION_ID, null)
        if (existingSessionId != null) {
            recordEvent(context, "session_resume", JSONObject().put("source", source))
            return
        }

        val sessionId = createSessionId()
        val file = File(resolveTelemetryDirectory(context), "test_session_$sessionId.jsonl")
        prefs.edit()
            .putString(KEY_CURRENT_SESSION_ID, sessionId)
            .putString(KEY_CURRENT_SESSION_FILE, file.name)
            .apply()

        appendEvent(
            context = context,
            type = "session_start",
            details = JSONObject()
                .put("source", source)
                .put("device", createDeviceInfo(context))
        )
    }

    fun recordEvent(context: Context, type: String, details: JSONObject = JSONObject()) {
        if (!isConsentGranted(context)) return
        if (prefs(context).getString(KEY_CURRENT_SESSION_ID, null) == null) return
        appendEvent(context, type, details)
    }

    fun recordCursorLogFile(context: Context, file: File?) {
        if (!isConsentGranted(context) || file == null || !file.exists()) return

        recordEvent(
            context,
            "cursor_log_attached",
            JSONObject()
                .put("fileName", file.name)
                .put("bytes", file.length())
        )

        var attachedLines = 0
        file.bufferedReader().useLines { lines ->
            lines.take(MAX_CURSOR_LOG_LINES).forEach { line ->
                val payload = runCatching { JSONObject(line) }
                    .getOrElse { JSONObject().put("rawLine", line) }
                appendEvent(
                    context = context,
                    type = "cursor_log_line",
                    details = JSONObject().put("payload", payload)
                )
                attachedLines++
            }
        }

        recordEvent(
            context,
            "cursor_log_attach_complete",
            JSONObject()
                .put("fileName", file.name)
                .put("attachedLines", attachedLines)
                .put("truncated", attachedLines >= MAX_CURSOR_LOG_LINES)
        )
    }

    fun endSession(context: Context, reason: String) {
        if (!isConsentGranted(context)) return
        val prefs = prefs(context)
        val sessionId = prefs.getString(KEY_CURRENT_SESSION_ID, null) ?: return

        appendEvent(
            context = context,
            type = "session_end",
            details = JSONObject()
                .put("reason", reason)
                .put("sessionId", sessionId)
        )
        prefs.edit()
            .remove(KEY_CURRENT_SESSION_ID)
            .remove(KEY_CURRENT_SESSION_FILE)
            .apply()
        uploadPendingSessionsAsync(context.applicationContext)
    }

    fun uploadPendingSessionsAsync(context: Context) {
        if (!isConsentGranted(context)) return
        scope.launch {
            uploadPendingSessions(context.applicationContext)
        }
    }

    private fun uploadPendingSessions(context: Context) {
        val endpoint = context.getString(R.string.telemetry_upload_endpoint).trim()
        if (endpoint.isBlank()) {
            Log.i(TAG, "Telemetry endpoint is empty; keeping sessions pending locally")
            return
        }

        val activeFileName = prefs(context).getString(KEY_CURRENT_SESSION_FILE, null)
        val directory = resolveTelemetryDirectory(context)
        val files = directory.listFiles { file ->
            file.isFile && file.extension == "jsonl" && file.name != activeFileName
        } ?: return

        files.forEach { file ->
            val uploaded = runCatching {
                postSessionFile(endpoint, file)
            }.onFailure { error ->
                Log.w(TAG, "Telemetry upload failed for ${file.name}: ${error.message}")
            }.getOrDefault(false)

            if (uploaded && !file.delete()) {
                Log.w(TAG, "Uploaded telemetry but failed to delete ${file.absolutePath}")
            }
        }
    }

    private fun postSessionFile(endpoint: String, file: File): Boolean {
        val events = JSONArray()
        file.bufferedReader().useLines { lines ->
            lines.forEach { line ->
                events.put(runCatching { JSONObject(line) }.getOrElse { JSONObject().put("rawLine", line) })
            }
        }

        val body = JSONObject()
            .put("app", "Aramata")
            .put("schemaVersion", 1)
            .put("uploadedAt", System.currentTimeMillis())
            .put("fileName", file.name)
            .put("events", events)
            .toString()

        val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 20_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
        }

        return try {
            connection.outputStream.use { stream ->
                stream.write(body.toByteArray(Charsets.UTF_8))
            }
            val code = connection.responseCode
            code in 200..299
        } finally {
            connection.disconnect()
        }
    }

    @Synchronized
    private fun appendEvent(context: Context, type: String, details: JSONObject) {
        val prefs = prefs(context)
        val sessionId = prefs.getString(KEY_CURRENT_SESSION_ID, null) ?: return
        val fileName = prefs.getString(KEY_CURRENT_SESSION_FILE, null) ?: return
        val file = File(resolveTelemetryDirectory(context), fileName)

        val event = JSONObject()
            .put("type", type)
            .put("time", System.currentTimeMillis())
            .put("sessionId", sessionId)
            .put("installId", getInstallId(context))
            .put("details", details)

        file.parentFile?.mkdirs()
        file.appendText(event.toString() + "\n")
    }

    private fun createDeviceInfo(context: Context): JSONObject {
        return JSONObject()
            .put("manufacturer", Build.MANUFACTURER)
            .put("brand", Build.BRAND)
            .put("model", Build.MODEL)
            .put("device", Build.DEVICE)
            .put("androidVersion", Build.VERSION.RELEASE)
            .put("sdkInt", Build.VERSION.SDK_INT)
            .put("appVersionName", getAppVersionName(context))
            .put("screenWidthPx", context.resources.displayMetrics.widthPixels)
            .put("screenHeightPx", context.resources.displayMetrics.heightPixels)
            .put("density", context.resources.displayMetrics.density)
    }

    private fun getAppVersionName(context: Context): String {
        return runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "unknown"
        }.getOrDefault("unknown")
    }

    private fun getInstallId(context: Context): String {
        val prefs = prefs(context)
        val existing = prefs.getString(KEY_INSTALL_ID, null)
        if (existing != null) return existing
        val created = UUID.randomUUID().toString()
        prefs.edit().putString(KEY_INSTALL_ID, created).apply()
        return created
    }

    private fun createSessionId(): String {
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        return "${timestamp}_${UUID.randomUUID().toString().take(8)}"
    }

    private fun resolveTelemetryDirectory(context: Context): File {
        return File(context.filesDir, "test_telemetry").apply {
            if (!exists()) mkdirs()
        }
    }

    private fun isConsentGranted(context: Context): Boolean {
        return prefs(context).getBoolean(KEY_CONSENT_GRANTED, false)
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
