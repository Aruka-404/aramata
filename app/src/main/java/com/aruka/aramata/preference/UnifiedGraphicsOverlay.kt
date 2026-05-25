package com.aruka.aramata.preference

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.util.AttributeSet
import android.util.Log
import android.view.View
import com.google.common.base.Preconditions

/**
 * A comprehensive graphics overlay system that combines all rendering functionality
 * into a single class. This includes:
 * - Base overlay functionality (from GraphicOverlay)
 * - Camera image rendering (from CameraImageGraphic)
 * - Performance metrics display (from InferenceInfoGraphic)
 */
class UnifiedGraphicsOverlay(context: Context?, attrs: AttributeSet?) : View(context, attrs) {
    constructor(context: Context?) : this(context, null)
    private val TAG = "MOBED_UnifiedGraphics"
    private val lock = Any()
    private val graphics: MutableList<Graphic> = ArrayList()

    // Matrix for transforming from image coordinates to overlay view coordinates
    private val transformationMatrix = Matrix()

    // Image source dimensions
    private var imageWidth = 0
    private var imageHeight = 0

    // Scaling factors and offsets
    var scaleFactor: Float = 1.0f
    var postScaleWidthOffset: Float = 0f
    var postScaleHeightOffset: Float = 0f
    var isImageFlipped: Boolean = false
    private var needUpdateTransformation = true

    // Performance metrics properties
    private val textPaint = Paint().apply {
        color = Color.WHITE
        textSize = 60.0f
    }

    // Camera image reference
    private var cameraImage: Bitmap? = null

    // Performance metrics
    private var inferenceLatency: Double = 0.0
    private var framesPerSecond: Int? = null

    private var maxAllowedWidth = Float.MAX_VALUE
    private var maxAllowedHeight = Float.MAX_VALUE

    fun setMaxAllowedCoordinates(maxWidth: Float, maxHeight: Float) {
        maxAllowedWidth = maxWidth
        maxAllowedHeight = maxHeight
    }

    fun getMaxAllowedWidth(): Float = maxAllowedWidth
    fun getMaxAllowedHeight(): Float = maxAllowedHeight

    /**
     * Base class for all graphics that render on the overlay
     */
    abstract class Graphic(val overlay: UnifiedGraphicsOverlay) {
        abstract fun draw(canvas: Canvas?)

        /**
         * Adjusts the supplied value from the image scale to the view scale.
         */
        fun scale(imagePixel: Float): Float {
            return imagePixel * overlay.scaleFactor
        }

        val applicationContext: Context
            get() = overlay.context.applicationContext

        fun isImageFlipped(): Boolean {
            return overlay.isImageFlipped
        }

        /**
         * Adjusts the x coordinate from the image's coordinate system to the view coordinate system.
         */
        fun translateX(x: Float): Float {
            return if (overlay.isImageFlipped) {
                overlay.width - (scale(x) - overlay.postScaleWidthOffset)
            } else {
                scale(x) - overlay.postScaleWidthOffset
            }
        }

        /**
         * Adjusts the y coordinate from the image's coordinate system to the view coordinate system.
         */
        fun translateY(y: Float): Float {
            return scale(y) - overlay.postScaleHeightOffset
        }

        /**
         * Returns a [Matrix] for transforming from image coordinates to overlay view coordinates.
         */
        fun getTransformationMatrix(): Matrix {
            return overlay.transformationMatrix
        }

        fun postInvalidate() {
            overlay.postInvalidate()
        }
    }

    init {
        addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            needUpdateTransformation = true
        }
    }

    /**
     * Sets the camera image bitmap to be displayed as background
     */
    fun setCameraImage(bitmap: Bitmap) {
        synchronized(lock) {
            cameraImage = bitmap
        }
        postInvalidate()
    }

    fun setFullScreenMode(isFullScreen: Boolean) {
        if (isFullScreen) {
            val displayMetrics = context.resources.displayMetrics
            maxAllowedWidth = displayMetrics.widthPixels.toFloat()
            maxAllowedHeight = displayMetrics.heightPixels.toFloat()
            Log.d(TAG, "Full screen mode: ${maxAllowedWidth}x${maxAllowedHeight}")
        } else {
            maxAllowedWidth = Float.MAX_VALUE
            maxAllowedHeight = Float.MAX_VALUE
        }
    }

    /**
     * Sets performance metrics to be displayed on the overlay
     */
    fun setPerformanceMetrics(latencyMs: Double, fps: Int?) {
        synchronized(lock) {
            this.inferenceLatency = latencyMs
            this.framesPerSecond = fps
        }
        postInvalidate()
    }

    /**
     * Removes all graphics from the overlay.
     */
    fun clear() {
        synchronized(lock) {
            graphics.clear()
            cameraImage = null
        }
        postInvalidate()
    }

    /**
     * Adds a graphic to the overlay.
     */
    fun add(graphic: Graphic) {
        synchronized(lock) {
            graphics.add(graphic)
        }
        postInvalidate()
    }

    /**
     * Removes a graphic from the overlay.
     */
    fun remove(graphic: Graphic) {
        synchronized(lock) {
            graphics.remove(graphic)
        }
        postInvalidate()
    }

    /**
     * Sets information about the source image
     */
    fun setImageSourceInfo(imageWidth: Int, imageHeight: Int, isFlipped: Boolean) {
        Preconditions.checkState(imageWidth > 0, "image width must be positive")
        Preconditions.checkState(imageHeight > 0, "image height must be positive")
        synchronized(lock) {
            this.imageWidth = imageWidth
            this.imageHeight = imageHeight
            this.isImageFlipped = isFlipped
            Log.d(TAG, "isImageFlipped: $isImageFlipped")
            needUpdateTransformation = true
        }
        postInvalidate()
    }

    fun getImageWidth(): Int = imageWidth
    fun getImageHeight(): Int = imageHeight

    private fun updateTransformationIfNeeded() {
        if (!needUpdateTransformation || imageWidth <= 0 || imageHeight <= 0) {
            return
        }

        val viewAspectRatio = width.toFloat() / height
        val imageAspectRatio = imageWidth.toFloat() / imageHeight
        postScaleWidthOffset = 0f
        postScaleHeightOffset = 0f

        if (viewAspectRatio > imageAspectRatio) {
            scaleFactor = width.toFloat() / imageWidth
            postScaleHeightOffset = (width.toFloat() / imageAspectRatio - height) / 2
        } else {
            scaleFactor = height.toFloat() / imageHeight
            postScaleWidthOffset = (height.toFloat() * imageAspectRatio - width) / 2
        }

        transformationMatrix.reset()
        transformationMatrix.setScale(scaleFactor, scaleFactor)
        transformationMatrix.postTranslate(-postScaleWidthOffset, -postScaleHeightOffset)

        if (isImageFlipped) {
            transformationMatrix.postScale(-1f, 1f, width / 2f, height / 2f)
        }

        needUpdateTransformation = false
    }

    /**
     * Draws the camera image in the background
     */
    private fun drawCameraImage(canvas: Canvas) {
        cameraImage?.let {
            canvas.drawBitmap(it, transformationMatrix, null)
        }
    }

    /**
     * Draws the performance metrics text
     */
    private fun drawPerformanceMetrics(canvas: Canvas) {
        val lines = mutableListOf<String>().apply {
            add("Inference time: ${String.format("%.2f", inferenceLatency)} ms")
            if (framesPerSecond != null) {
                add("FPS: $framesPerSecond")
            }
        }

        val bgPaint = Paint().apply {
            color = Color.BLACK
            alpha = 128
        }
        val textHeight = textPaint.textSize
        val lineSpacing = 8f
        val padding = 10f

        val maxWidth = lines.maxOf { textPaint.measureText(it) }
        val totalHeight = lines.size * (textHeight + lineSpacing) - lineSpacing

        canvas.drawRect(
            0f,
            0f,
            maxWidth + 2 * padding,
            totalHeight + 2 * padding,
            bgPaint
        )

        var y = padding + textHeight
        for (line in lines) {
            canvas.drawText(line, padding, y, textPaint)
            y += textHeight + lineSpacing
        }
    }

    /**
     * Draws the overlay with all its components
     */
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        synchronized(lock) {
            updateTransformationIfNeeded()

            canvas.drawColor(Color.BLACK)

            cameraImage?.let { drawCameraImage(canvas) }

            for (graphic in graphics) {
                graphic.draw(canvas)
            }

            if (inferenceLatency > 0) {
                drawPerformanceMetrics(canvas)
            }
        }
    }
}
