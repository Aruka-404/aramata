package com.aruka.aramata.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.CornerPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import kotlinx.coroutines.*
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Compatibility wrapper for AccessibilityNodeInfo.recycle()
 *
 * Starting with Android 14 (API 34), the Accessibility Manager
 * handles node recycling automatically, making manual recycle()
 * calls unnecessary and deprecated.
 *
 * This function safely recycles nodes only on API <= 33.
 */
fun AccessibilityNodeInfo.recycleCompat() {
    if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.TIRAMISU) {
        @Suppress("DEPRECATION")
        recycle()
    }
}

/**
 * AccessibilityServiceModule (Version A - Performance Optimized)
 *
 * Architecture Change:
 * - Removed ALL direct View/UI manipulation logic.
 * - Removed "Heavy" recursive element detection.
 * - Role: Acts purely as a Bridge between Gaze Data and the UIHighlightScanner.
 * - Visuals: Fully delegated to UIHighlightScannerService (Single Canvas).
 */
class AccessibilityServiceModule : AccessibilityService() {

    // Listener untuk meneruskan posisi kursor ke komponen lain jika dibutuhkan
    interface CursorPositionListener {
        fun onCursorPositionUpdated(x: Float, y: Float, screenWidth: Int, screenHeight: Int)
    }

    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    // UI HIGHLIGHT SCANNER (Version A ENGINE)
    // Scanner ini yang sekarang bertanggung jawab penuh atas logika "Hit-Test" dan "Drawing"
    private var uiHighlightScanner: UIHighlightScannerService? = null

    private var windowManager: WindowManager? = null
    private var cursorPositionListener: CursorPositionListener? = null

    // Menyimpan data layar
    private var screenWidthForCursor = 0
    private var screenHeightForCursor = 0

    private val mainHandler = Handler(Looper.getMainLooper())

    companion object {
        private const val TAG = "AccessibilityService"

        @Volatile
        private var instance: AccessibilityServiceModule? = null

        fun getInstance(): AccessibilityServiceModule? = instance
    }

    fun setCursorPositionListener(listener: CursorPositionListener?) {
        this.cursorPositionListener = listener
    }

    // Di dalam class AccessibilityServiceModule

    /**
     * ✅ FIX: Fungsi untuk menyalakan ulang scanner
     * Dipanggil oleh CursorOverlayService saat start ulang.
     */
    fun restartScanner() {
        if (uiHighlightScanner == null) {
            // Jika null (jarang terjadi), buat baru
            windowManager?.let { wm ->
                uiHighlightScanner = UIHighlightScannerService(this, wm)
            }
        }

        // Paksa start scanner (fungsi start() di scanner sudah punya cek isEnabled, jadi aman)
        uiHighlightScanner?.start()
        Log.d(TAG, "♻️ Scanner restarted manually via command")
    }

    /**
     * ✅ Version A UPDATE:
     * Fungsi ini sekarang sangat ringan (O(1)).
     * Tidak ada lagi logika "cari elemen terdekat" atau "animasi view" di sini.
     * Cukup lempar koordinat ke Scanner, biarkan Scanner yang menggambar di Canvas-nya.
     */
    fun updateCursorPosition(x: Float, y: Float, screenWidth: Int, screenHeight: Int) {
        screenWidthForCursor = screenWidth
        screenHeightForCursor = screenHeight

        // 1. Lempar Koordinat DAN Ukuran Layar ke Scanner
        uiHighlightScanner?.updateCursorLocation(x.toInt(), y.toInt(), screenWidth, screenHeight)

        // 2. Send everything (Cursor + Button Info) to the Overlay Service
        cursorPositionListener?.onCursorPositionUpdated(
            x,
            y,
            screenWidth,
            screenHeight,
        )
    }

    /**
     * Meminta Scanner untuk menghapus semua highlight (misal saat stop tracking)
     */
    fun removeAllHighlights() {
        uiHighlightScanner?.stop() // Atau clearHighlight() tergantung implementasi Scanner nanti
    }

    // ============================================================================================
    // SERVICE LIFECYCLE
    // ============================================================================================

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.d(TAG, "Accessibility service connected (Version A Architecture)")

        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        // Inisialisasi Scanner (Version A)
        // Scanner akan membuat Overlay View sendiri (Single Canvas)
        uiHighlightScanner = UIHighlightScannerService(this, windowManager!!)

        mainHandler.post {
            Toast.makeText(
                this,
                "Accessibility ready. Eye tracking starts from the app.",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    /**
     * ✅ Version A UPDATE:
     * Menangani perubahan layar.
     * Saat jendela berubah, kita suruh Scanner untuk "Membangun Ulang Grid" (Rescan).
     */
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (uiHighlightScanner?.isRunning() != true) {
            return
        }

        when (event?.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> {
                // Layar berubah total (pindah aplikasi/activity)
                // Suruh scanner reset Grid-nya agar peta tombol akurat
                serviceScope.launch(Dispatchers.Default) {
                    uiHighlightScanner?.scanAndBuildGrid()
                }
            }

            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                // Isi konten berubah (misal scrolling atau loading selesai)
                if (event.contentChangeTypes and AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE != 0) {
                    // Opsional: Lakukan partial scan atau full scan tergantung kebutuhan performa
                    // Untuk stabilitas, kita bisa trigger scan ringan
                    // uiHighlightScanner?.updateGridContent()
                }
            }
        }
    }

    override fun onInterrupt() {
        Log.d(TAG, "Accessibility service interrupted")
        cleanupState()
    }

    override fun onDestroy() {
        super.onDestroy()
        Log.d(TAG, "Accessibility service destroying...")

        // Matikan scanner dan bersihkan overlay canvas
        uiHighlightScanner?.shutdown()
        uiHighlightScanner = null

        cleanupState()
        instance = null
        serviceScope.cancel()

        Log.d(TAG, "Accessibility service destroyed")
    }

    private fun cleanupState() {
        // Bersihkan job atau state lain jika ada di masa depan
    }

    // ============================================================================================
    // CLICK ACTION (Preparation for Future iOS 18 Feature)
    // ============================================================================================

    /**
     * Meminta scanner mengklik elemen yang sedang di-highlight.
     */
    fun performClickOnHighlightedElement(): Boolean {
        return uiHighlightScanner?.performClick() ?: false
    }

    fun hasHighlightedElement(): Boolean {
        return uiHighlightScanner?.hasHighlightedElement() == true
    }

    internal fun getHighlightedRect(): CursorMagnetRect? {
        return uiHighlightScanner?.getHighlightedRect()
    }

    fun performBackAction(): Boolean {
        return performGlobalAction(GLOBAL_ACTION_BACK)
    }

    fun performHomeAction(): Boolean {
        return performGlobalAction(GLOBAL_ACTION_HOME)
    }

    fun performRecentsAction(): Boolean {
        return performGlobalAction(GLOBAL_ACTION_RECENTS)
    }

    fun performScrollUpAction(): Boolean {
        return uiHighlightScanner?.performScrollUp() ?: false
    }

    fun performScrollDownAction(): Boolean {
        return uiHighlightScanner?.performScrollDown() ?: false
    }

    internal fun resolveCursorMagnetTarget(
        x: Float,
        y: Float,
        screenWidth: Int,
        screenHeight: Int,
        anchorCursorX: Float? = null,
        anchorCursorY: Float? = null,
        useStickyLock: Boolean = true,
        preferActiveHighlight: Boolean = true,
    ): CursorMagnetCandidate? {
        return uiHighlightScanner?.resolveCursorMagnetTarget(
            x = x.toInt(),
            y = y.toInt(),
            sWidth = screenWidth,
            sHeight = screenHeight,
            anchorCursorX = anchorCursorX,
            anchorCursorY = anchorCursorY,
            useStickyLock = useStickyLock,
            preferActiveHighlight = preferActiveHighlight,
        )
    }
}

/**
 * UI Highlight Scanner Service (Version A - Performance Refactored)
 *
 * IMPROVEMENTS:
 * 1. MEMORY FIX: Tidak lagi menyimpan AccessibilityNodeInfo di dalam List (Penyebab utama lag).
 * 2. LIGHTWEIGHT: Hanya menyimpan Rect (koordinat) untuk keperluan visual.
 * 3. JIT CLICK: Node hanya dicari ulang saat perintah klik dipanggil.
 * 4. SINGLE OVERLAY: Tetap menggunakan satu Canvas untuk rendering ringan.
 */
class UIHighlightScannerService(
    private val accessibilityService: AccessibilityService,
    private val windowManager: WindowManager
)
{

    companion object {
        private const val TAG = "UIHighlightScanner"
        private const val SCAN_INTERVAL = 1000L
    }

    // ============================================================================================
    // DATA MODEL (LIGHTWEIGHT)
    // ============================================================================================

    // Kita HAPUS 'node: AccessibilityNodeInfo' dari sini karena itu boros memori.
    // Kita hanya butuh Rect untuk menggambar kotak hijau.
    data class NodeBoundsInfo(
        val rect: Rect,
        val area: Int,
        val className: String // Opsional, untuk debug
    )

    // List ini sekarang sangat ringan, hanya berisi koordinat
    // Menggunakan referensi List biasa (Volatile untuk thread visibility)
    @Volatile private var interactiveNodes: List<NodeBoundsInfo> = emptyList()

    // Variabel untuk menyimpan posisi cursor terakhir (untuk keperluan Klik JIT)
    private var lastCursorX: Int = 0
    private var lastCursorY: Int = 0
    private var lastHighlightedScreenRect: Rect? = null
    private val highlightStickyLock = HighlightStickyLock()

    private val scannerScope = CoroutineScope(Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var scannerJob: Job? = null
    private var isEnabled = false

    // Offset correction
    private var statusBarHeight = 0

    private enum class ScrollDirection {
        UP,
        DOWN
    }

    // ============================================================================================
    // RENDERING: Single Canvas
    // ============================================================================================

    private var overlayView: SingleHighlightView? = null

    private val highlightPaint = Paint().apply {
        color = Color.parseColor("#3300FF00") // Hijau Transparan
        style = Paint.Style.FILL
        isAntiAlias = true
    }

    private val borderPaint = Paint().apply {
        color = Color.GREEN
        style = Paint.Style.STROKE
        strokeWidth = 6f
        isAntiAlias = true
        pathEffect = CornerPathEffect(12f)
    }

    private val clickFeedbackPaint = Paint().apply {
        color = Color.WHITE
        style = Paint.Style.FILL
        alpha = 180
    }

    // ============================================================================================
    // PUBLIC API
    // ============================================================================================

    fun start() {
        if (isEnabled) return
        isEnabled = true

        calculateStatusBarHeight()
        createOverlayView()
        startBackgroundScanning()

        Log.d(TAG, "🚀 Scanner Started (Memory Optimized Mode)")
    }

    fun stop() {
        if (!isEnabled) return
        isEnabled = false
        scannerJob?.cancel()
        removeOverlayView()
        interactiveNodes = emptyList()
        lastHighlightedScreenRect = null
        highlightStickyLock.clear()
        Log.d(TAG, "🛑 Scanner Stopped")
    }

    fun shutdown() {
        stop()
        scannerScope.cancel()
    }

    fun isRunning(): Boolean = isEnabled
    
    /**
     * UPDATED: Returns the Rect of the highlighted element (if any).
     */

    // TAMBAHKAN 2 VARIABEL INI:
    private var screenW = 0
    private var screenH = 0

    // UBAH FUNGSI INI:
    fun updateCursorLocation(x: Int, y: Int, sWidth: Int, sHeight: Int): Rect? {
        if (!isEnabled || overlayView == null) return null

        val candidate = resolveCursorMagnetTarget(x, y, sWidth, sHeight)
        val targetRect = if (shouldDisplayHighlight(candidate)) {
            candidate?.rect?.toAndroidRect()
        } else {
            null
        }

        return if (targetRect != null) {
            lastHighlightedScreenRect = Rect(targetRect)
            val adjustedRect = Rect(targetRect)
            adjustedRect.offset(0, -statusBarHeight)
            overlayView?.updateHighlight(adjustedRect)
            adjustedRect
        } else {
            lastHighlightedScreenRect = null
            overlayView?.clearHighlight()
            null
        }
    }

    internal fun resolveCursorMagnetTarget(
        x: Int,
        y: Int,
        sWidth: Int,
        sHeight: Int,
        anchorCursorX: Float? = null,
        anchorCursorY: Float? = null,
        useStickyLock: Boolean = true,
        preferActiveHighlight: Boolean = true,
    ): CursorMagnetCandidate? {
        if (!isEnabled) return null

        lastCursorX = x
        lastCursorY = y
        screenW = sWidth
        screenH = sHeight

        val currentNodes = interactiveNodes
        if (currentNodes.isEmpty()) {
            highlightStickyLock.clear()
            return null
        }

        val magnetRects = ArrayList<CursorMagnetRect>(currentNodes.size)
        for (i in 0 until currentNodes.size) {
            magnetRects += currentNodes[i].rect.toCursorMagnetRect()
        }

        val rawCandidate = CursorMagnetMath.selectNearestRect(
            rects = magnetRects,
            cursorX = x,
            cursorY = y,
        )
        val preferredCandidate = if (preferActiveHighlight) {
            val activeHighlightRect = lastHighlightedScreenRect?.toCursorMagnetRect()
            CursorMagnetMath.preferActiveHighlightCandidate(
                rawCandidate = rawCandidate,
                activeHighlightRect = activeHighlightRect,
                selectionX = x.toFloat(),
                selectionY = y.toFloat(),
                anchorCursorX = anchorCursorX,
                anchorCursorY = anchorCursorY,
            )
        } else {
            rawCandidate
        }
        if (preferredCandidate == null || !CursorMagnetMath.isCandidateWithinHighlightRange(preferredCandidate)) {
            highlightStickyLock.clear()
            return null
        }
        if (!useStickyLock) {
            return preferredCandidate
        }
        return highlightStickyLock.resolve(
            rawCandidate = preferredCandidate,
            rects = magnetRects,
            cursorX = anchorCursorX ?: x.toFloat(),
            cursorY = anchorCursorY ?: y.toFloat(),
            nowMs = SystemClock.elapsedRealtime(),
        )
    }

    /**
     * MELAKUKAN KLIK (Just-In-Time)
     * Karena kita tidak menyimpan Node di list (agar ringan),
     * saat klik diminta, kita cari Node-nya SEKARANG JUGA di posisi cursor terakhir.
     */
    fun performClick(): Boolean {
        if (!isEnabled) return false

        val highlightedRect = lastHighlightedScreenRect
        if (highlightedRect == null) {
            Log.d(TAG, "⚠️ Click aborted: Tidak ada elemen yang di-highlight saat ini.")
            return false
        }

        overlayView?.triggerClickFlash()
        val clickX = if (highlightedRect.contains(lastCursorX, lastCursorY)) {
            lastCursorX
        } else {
            highlightedRect.centerX()
        }
        val clickY = if (highlightedRect.contains(lastCursorX, lastCursorY)) {
            lastCursorY
        } else {
            highlightedRect.centerY()
        }

        scannerScope.launch {
            val root = try {
                accessibilityService.rootInActiveWindow
            } catch (e: Exception) { null }

            if (root != null) {
                val nodeToClick = findNodeDirectlyAt(root, clickX, clickY)

                val clickedByNode = nodeToClick?.let { performClickWithAncestors(it) } == true
                if (clickedByNode) {
                    Log.d(TAG, "⚡ JIT CLICK SUCCESS on ${nodeToClick?.className} @($clickX,$clickY)")
                    if (nodeToClick !== root) {
                        nodeToClick?.recycleCompat()
                    }
                } else {
                    Log.d(TAG, "⚠️ Node click missed; fallback tap gesture @($clickX,$clickY)")
                    dispatchTapGesture(clickX, clickY)
                    if (nodeToClick != null && nodeToClick !== root) {
                        nodeToClick.recycleCompat()
                    }
                }
                try { root.recycleCompat() } catch (e: Exception) {}
            } else {
                Log.d(TAG, "⚠️ Root unavailable; fallback tap gesture @($clickX,$clickY)")
                dispatchTapGesture(clickX, clickY)
            }
        }
        return true
    }

    private fun performClickWithAncestors(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        var depth = 0

        while (current != null && depth < 5) {
            if (current.isVisibleToUser && current.isClickable) {
                if (current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    return true
                }
            }

            val parent = current.parent
            if (current !== node) {
                current.recycleCompat()
            }
            current = parent
            depth++
        }

        return false
    }

    private fun dispatchTapGesture(x: Int, y: Int) {
        mainHandler.post {
            try {
                val path = Path().apply {
                    moveTo(x.toFloat(), y.toFloat())
                }
                val gesture = GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(path, 0L, 80L))
                    .build()
                val dispatched = accessibilityService.dispatchGesture(
                    gesture,
                    object : AccessibilityService.GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            Log.d(TAG, "👆 Fallback tap completed @($x,$y)")
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            Log.d(TAG, "⚠️ Fallback tap cancelled @($x,$y)")
                        }
                    },
                    null
                )
                Log.d(TAG, "Fallback tap dispatched=$dispatched @($x,$y)")
            } catch (e: Exception) {
                Log.e(TAG, "Fallback tap failed: ${e.message}", e)
            }
        }
    }

    fun hasHighlightedElement(): Boolean {
        return isEnabled && lastHighlightedScreenRect != null
    }

    internal fun getHighlightedRect(): CursorMagnetRect? {
        val rect = lastHighlightedScreenRect ?: return null
        return rect.toCursorMagnetRect()
    }

    fun performScrollUp(): Boolean {
        return performScroll(ScrollDirection.UP)
    }

    fun performScrollDown(): Boolean {
        return performScroll(ScrollDirection.DOWN)
    }

    private fun performScroll(direction: ScrollDirection): Boolean {
        if (!isEnabled) return false

        scannerScope.launch {
            val root = try {
                accessibilityService.rootInActiveWindow
            } catch (e: Exception) { null }

            if (root == null) {
                Log.d(TAG, "Scroll ${direction.name} missed: root window unavailable")
                return@launch
            }

            val scrollNode = findScrollableNodeAt(root, lastCursorX, lastCursorY, direction)
                ?: findAnyScrollableNode(root, direction)

            if (scrollNode == null) {
                Log.d(TAG, "Scroll ${direction.name} missed: no scrollable node")
                try { root.recycleCompat() } catch (e: Exception) {}
                return@launch
            }

            val handled = performScrollAction(scrollNode, direction)
            Log.d(TAG, "Scroll ${direction.name} ${if (handled) "success" else "failed"}")

            if (scrollNode !== root) {
                scrollNode.recycleCompat()
            }
            try { root.recycleCompat() } catch (e: Exception) {}
        }

        return true
    }

    fun scanAndBuildGrid() {
        // Trigger manual scan (misal saat window berubah)
        scannerScope.launch { scanLayoutInternal() }
    }

    // ============================================================================================
    // INTERNAL: OPTIMIZED SCANNING LOGIC
    // ============================================================================================

    private fun calculateStatusBarHeight() {
        try {
            val resourceId = accessibilityService.resources.getIdentifier("status_bar_height", "dimen", "android")
            if (resourceId > 0) {
                statusBarHeight = accessibilityService.resources.getDimensionPixelSize(resourceId)
            }
        } catch (e: Exception) {
            statusBarHeight = 0
        }
    }

    /**
     * Mencari RECT (Data Visual) terbaik di posisi X,Y.
     * Mengembalikan Rect dengan area terkecil (paling spesifik).
     */
    /**
     * Mencari NODE (Objek Berat) secara rekursif hanya saat KLIK.
     * Langsung mencari ke koordinat target tanpa scan seluruh layar.
     */
    private fun findNodeDirectlyAt(node: AccessibilityNodeInfo, targetX: Int, targetY: Int): AccessibilityNodeInfo? {
        val rect = Rect()
        node.getBoundsInScreen(rect)

        // Jika node ini tidak memuat kursor, abaikan (Pruning)
        if (!rect.contains(targetX, targetY)) {
            return null
        }

        // Cek anak-anaknya dulu (Depth-First Search) untuk cari yang paling dalam (tombol di atas layout)
        if (node.childCount > 0) {
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                val result = findNodeDirectlyAt(child, targetX, targetY)

                if (result != null) {
                    // ✅ PERBAIKAN: Selalu recycle child sebelum kita melompat keluar dari fungsi
                    if (result !== child) {
                        child.recycleCompat()
                    }
                    return result
                }
                // Jika tidak cocok, recycle dan lanjut ke child berikutnya
                child.recycleCompat()
            }
        }

        // Jika tidak ada anak yang pas, cek apakah diri sendiri interaktif
        if (node.isVisibleToUser && (node.isClickable || node.isCheckable || node.isFocusable)) {
            return node
        }

        return null
    }

    private fun findScrollableNodeAt(
        node: AccessibilityNodeInfo,
        targetX: Int,
        targetY: Int,
        direction: ScrollDirection
    ): AccessibilityNodeInfo? {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (!rect.contains(targetX, targetY)) {
            return null
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val result = findScrollableNodeAt(child, targetX, targetY, direction)
            if (result != null) {
                if (result !== child) {
                    child.recycleCompat()
                }
                return result
            }
            child.recycleCompat()
        }

        if (node.isVisibleToUser && supportsScrollAction(node, direction)) {
            return node
        }

        return null
    }

    private fun findAnyScrollableNode(
        node: AccessibilityNodeInfo,
        direction: ScrollDirection
    ): AccessibilityNodeInfo? {
        if (!node.isVisibleToUser) {
            return null
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val result = findAnyScrollableNode(child, direction)
            if (result != null) {
                if (result !== child) {
                    child.recycleCompat()
                }
                return result
            }
            child.recycleCompat()
        }

        if (supportsScrollAction(node, direction)) {
            return node
        }

        return null
    }

    private fun supportsScrollAction(
        node: AccessibilityNodeInfo,
        direction: ScrollDirection
    ): Boolean {
        val actionIds = when (direction) {
            ScrollDirection.UP -> intArrayOf(
                AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id,
                AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            )
            ScrollDirection.DOWN -> intArrayOf(
                AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id,
                AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            )
        }

        if (node.isScrollable) {
            return true
        }

        return node.actionList.any { action -> actionIds.contains(action.id) }
    }

    private fun performScrollAction(
        node: AccessibilityNodeInfo,
        direction: ScrollDirection
    ): Boolean {
        val actionOrder = when (direction) {
            ScrollDirection.UP -> intArrayOf(
                AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id,
                AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            )
            ScrollDirection.DOWN -> intArrayOf(
                AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id,
                AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            )
        }

        for (actionId in actionOrder) {
            if (node.performAction(actionId)) {
                return true
            }
        }

        return false
    }

    private fun startBackgroundScanning() {
        scannerJob = scannerScope.launch {
            while (isActive && isEnabled) {
                scanLayoutInternal()
                delay(SCAN_INTERVAL)
            }
        }
    }

    /**
     * LOGIC UTAMA: SCANNING RINGAN
     * Mengambil Root -> Ambil Koordinat -> Langsung RECYCLE Node.
     */
    private fun scanLayoutInternal() {
        try {
            val root = accessibilityService.rootInActiveWindow ?: return
            val foundNodes = ArrayList<NodeBoundsInfo>()

            collectInteractiveNodesRaw(root, foundNodes)

            // Update list utama (Thread-safe)
            // Update list utama secara ATOMIK (Pointer swap)
            interactiveNodes = foundNodes.toList()

            // PENTING: Root harus di-recycle setelah selesai scan
            root.recycleCompat()

        } catch (e: Exception) {
            Log.e(TAG, "Scan Error: ${e.message}")
        }
    }

    private fun collectInteractiveNodesRaw(node: AccessibilityNodeInfo, list: ArrayList<NodeBoundsInfo>) {
        if (!node.isVisibleToUser) return

        val rect = Rect()
        node.getBoundsInScreen(rect)

        // Filter elemen sampah dasar
        if (rect.isEmpty || rect.width() <= 0 || rect.height() <= 0) return

        val className = node.className?.toString() ?: ""

        // ========================================================
        // FILTER 1: BACKGROUND / CONTAINER RAKSASA
        // Jika elemen memakan >85% lebar DAN >55% tinggi layar,
        // itu hampir pasti sebuah background layout atau bottom sheet.
        // ========================================================
        val isScreenSizeKnown = screenW > 0 && screenH > 0
        val isGiantBackground = isScreenSizeKnown &&
                (rect.width() > screenW * 0.85f && rect.height() > screenH * 0.55f)

        // ========================================================
        // FILTER 2: SCROLL CONTAINERS
        // Kita tidak mau menyorot seluruh area scroll sebagai satu tombol.
        // Cukup item-item di dalamnya saja.
        // ========================================================
        val isScrollContainer = className.contains("ScrollView") ||
                className.contains("RecyclerView") ||
                className.contains("ListView") ||
                className.contains("GridView") ||
                className.contains("ViewPager")

        val isIgnoredWrapper = isGiantBackground || isScrollContainer

        // Jika dia BUKAN wrapper yang diabaikan, baru kita cek apakah dia bisa diklik
        if (!isIgnoredWrapper) {
            if (node.isClickable || node.isFocusable || node.isCheckable || className.contains("EditText")) {
                list.add(NodeBoundsInfo(
                    rect = Rect(rect),
                    area = rect.width() * rect.height(),
                    className = className
                ))
            }
        }

        // REKURSI: Apapun jenis elemennya (meskipun dia Giant Background),
        // KITA HARUS TETAP MENGECEK ANAK-ANAKNYA! Karena tombol aslinya ada di dalam background tersebut.
        for (i in 0 until node.childCount) {
            val child = node.getChild(i)
            if (child != null) {
                collectInteractiveNodesRaw(child, list)
                // PENTING: Recycle anak SEGERA setelah datanya diambil
                child.recycleCompat()
            }
        }
    }

    // ============================================================================================
    // OVERLAY VIEW (TIDAK BERUBAH - SUDAH OPTIMAL)
    // ============================================================================================

    private fun createOverlayView() {
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        )
        params.gravity = Gravity.TOP or Gravity.START
        params.alpha = 0.8f

        overlayView = SingleHighlightView(accessibilityService)
        try {
            windowManager.addView(overlayView, params)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create overlay")
        }
    }

    private fun removeOverlayView() {
        overlayView?.let {
            try { windowManager.removeView(it) } catch (e: Exception) {}
        }
        overlayView = null
    }

    private inner class SingleHighlightView(context: Context) : View(context) {
        private val drawRect = Rect()
        private var isVisible = false
        private var isClickFlashing = false

        init {
            setLayerType(LAYER_TYPE_HARDWARE, null)
        }

        fun updateHighlight(rect: Rect) {
            if (drawRect != rect) {
                drawRect.set(rect)
                isVisible = true
                invalidate()
            } else if (!isVisible) {
                isVisible = true
                invalidate()
            }
        }

        fun clearHighlight() {
            if (isVisible) {
                isVisible = false
                invalidate()
            }
        }

        fun triggerClickFlash() {
            isClickFlashing = true
            invalidate()
            postDelayed({
                isClickFlashing = false
                invalidate()
            }, 100)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (!isVisible) return

            if (isClickFlashing) {
                canvas.drawRect(drawRect, clickFeedbackPaint)
            } else {
                canvas.drawRect(drawRect, highlightPaint)
                canvas.drawRect(drawRect, borderPaint)
            }
        }
    }
}

internal fun shouldDisplayHighlight(candidate: CursorMagnetCandidate?): Boolean {
    val activeCandidate = candidate ?: return false
    if (activeCandidate.containsCursor) {
        return true
    }

    val longestEdgePx = maxOf(activeCandidate.rect.width, activeCandidate.rect.height).toFloat()
    val approachRadiusPx = (longestEdgePx * 0.28f).coerceIn(28f, 72f)
    return activeCandidate.distancePx <= approachRadiusPx
}

private fun Rect.toCursorMagnetRect(): CursorMagnetRect {
    return CursorMagnetRect(
        left = left,
        top = top,
        right = right,
        bottom = bottom,
    )
}

private fun CursorMagnetRect.toAndroidRect(): Rect {
    return Rect(left, top, right, bottom)
}

internal data class CursorMagnetRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val area: Int get() = width * height

    fun contains(x: Float, y: Float): Boolean {
        return x >= left && x <= right && y >= top && y <= bottom
    }

    fun centerX(): Float = (left + right) / 2f
    fun centerY(): Float = (top + bottom) / 2f
}

internal class HighlightStickyLock(
    private val holdDurationMs: Long = 1_400L,
    private val holdPaddingRatio: Float = 0.16f,
    private val holdPaddingMinPx: Float = 10f,
    private val holdPaddingMaxPx: Float = 36f,
    private val pendingSwitchDurationMs: Long = 100L,
    private val decisiveExitExtraPx: Float = 12f, )
{
    private var lockedRect: CursorMagnetRect? = null
    private var lockStartedAtMs: Long = 0L
    private var pendingRect: CursorMagnetRect? = null
    private var pendingStartedAtMs: Long = 0L

    fun resolve(
        rawCandidate: CursorMagnetCandidate?,
        rects: List<CursorMagnetRect>,
        cursorX: Float,
        cursorY: Float,
        nowMs: Long,
    ): CursorMagnetCandidate? {
        if (rawCandidate == null) {
            clear()
            return null
        }

        val activeLockedRect = lockedRect?.let { findMatchingRect(rects, it) }
        if (activeLockedRect == null) {
            clearPendingSwitch()
            lockTo(rawCandidate.rect, nowMs)
            return rawCandidate
        }

        val lockedCandidate = CursorMagnetCandidate(
            rect = activeLockedRect,
            containsCursor = activeLockedRect.contains(cursorX, cursorY),
            distancePx = distanceToRect(activeLockedRect, cursorX, cursorY),
        )

        if (sameRect(rawCandidate.rect, activeLockedRect)) {
            lockedRect = activeLockedRect
            lockStartedAtMs = nowMs
            clearPendingSwitch()
            return lockedCandidate
        }

        val isWithinHoldWindow = nowMs - lockStartedAtMs <= holdDurationMs
        val isWithinHoldZone = isWithinHoldZone(activeLockedRect, cursorX, cursorY)
        if (!isWithinHoldWindow || !isWithinHoldZone || hasDecisiveExit(activeLockedRect, cursorX, cursorY)) {
            clearPendingSwitch()
            lockTo(rawCandidate.rect, nowMs)
            return rawCandidate
        }

        if (shouldCommitPendingSwitch(rawCandidate.rect, nowMs)) {
            clearPendingSwitch()
            lockTo(rawCandidate.rect, nowMs)
            return rawCandidate
        }

        beginPendingSwitch(rawCandidate.rect, nowMs)
        if (isWithinHoldWindow && isWithinHoldZone) {
            lockedRect = activeLockedRect
            return lockedCandidate
        }

        clearPendingSwitch()
        lockTo(rawCandidate.rect, nowMs)
        return rawCandidate
    }

    fun clear() {
        lockedRect = null
        lockStartedAtMs = 0L
        clearPendingSwitch()
    }

    private fun lockTo(rect: CursorMagnetRect, nowMs: Long) {
        lockedRect = rect
        lockStartedAtMs = nowMs
    }

    private fun beginPendingSwitch(
        rect: CursorMagnetRect,
        nowMs: Long,
    ) {
        if (pendingRect?.let { sameRect(it, rect) } == true) {
            return
        }

        pendingRect = rect
        pendingStartedAtMs = nowMs
    }

    private fun shouldCommitPendingSwitch(
        rect: CursorMagnetRect,
        nowMs: Long,
    ): Boolean {
        val activePendingRect = pendingRect ?: return false
        if (!sameRect(activePendingRect, rect)) {
            return false
        }
        return nowMs - pendingStartedAtMs >= pendingSwitchDurationMs
    }

    private fun clearPendingSwitch() {
        pendingRect = null
        pendingStartedAtMs = 0L
    }

    private fun isWithinHoldZone(
        rect: CursorMagnetRect,
        cursorX: Float,
        cursorY: Float,
    ): Boolean {
        val holdPadding = computeHoldPadding(rect)
        return cursorX >= rect.left - holdPadding &&
            cursorX <= rect.right + holdPadding &&
            cursorY >= rect.top - holdPadding &&
            cursorY <= rect.bottom + holdPadding
    }

    private fun computeHoldPadding(rect: CursorMagnetRect): Float {
        val longestEdge = max(rect.width, rect.height).toFloat()
        return (longestEdge * holdPaddingRatio)
            .coerceIn(holdPaddingMinPx, holdPaddingMaxPx)
    }

    private fun hasDecisiveExit(
        rect: CursorMagnetRect,
        cursorX: Float,
        cursorY: Float,
    ): Boolean {
        val holdPadding = computeHoldPadding(rect)
        return distanceToRect(rect, cursorX, cursorY) >= holdPadding + decisiveExitExtraPx
    }

    private fun findMatchingRect(
        rects: List<CursorMagnetRect>,
        target: CursorMagnetRect,
    ): CursorMagnetRect? {
        for (rect in rects) {
            if (sameRect(rect, target)) {
                return rect
            }
        }
        return null
    }

    private fun sameRect(
        a: CursorMagnetRect,
        b: CursorMagnetRect,
    ): Boolean {
        return a.left == b.left &&
            a.top == b.top &&
            a.right == b.right &&
            a.bottom == b.bottom
    }

    private fun distanceToRect(
        rect: CursorMagnetRect,
        x: Float,
        y: Float,
    ): Float {
        val dx = when {
            x < rect.left -> rect.left - x
            x > rect.right -> x - rect.right
            else -> 0f
        }
        val dy = when {
            y < rect.top -> rect.top - y
            y > rect.bottom -> y - rect.bottom
            else -> 0f
        }
        return sqrt((dx * dx) + (dy * dy))
    }

}
