package com.aruka.aramata.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.Rect
import android.os.SystemClock
import android.util.Log
import com.aruka.aramata.normalizer.DeviceConfig
import com.aruka.aramata.normalizer.HardwareAnalyzer
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.aruka.aramata.preference.PreferenceUtils
import com.aruka.aramata.preference.UnifiedGraphicsOverlay
import java.nio.ByteBuffer
import java.util.ArrayDeque
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

object Utils {
    private const val TAG = "Utils"

    interface UICallback {
        fun showDistanceIndicator(message: String, isGood: Boolean)
        fun showErrorMessage(message: String)
        fun runOnMainThread(action: () -> Unit)
    }
    
    object ContextCompatibilityUtils {
        private const val TAG = "ContextCompatibility"
        private var uiCallback: UICallback? = null

        fun safeUIOperation(operation: (UICallback) -> Unit) {
            uiCallback?.let { callback ->
                try {
                    operation(callback)
                } catch (e: Exception) {
                    Log.e(TAG, "UI operation failed: ${e.message}")
                }
            }
        }

        fun showMessage(message: String, isError: Boolean = false) {
            safeUIOperation { callback ->
                if (isError) {
                    callback.showErrorMessage(message)
                } else {
                    callback.showDistanceIndicator(message, true)
                }
            }
            if (isError) {
                Log.e(TAG, "Message: $message")
            } else {
                Log.i(TAG, "Message: $message")
            }
        }
    }

    object ImageProcessingUtils {
        private const val TAG = "ImageProcessingUtils"
        class FrameMetadata private constructor(
            val width: Int, val height: Int, val rotation: Int
        ) {
            class Builder {
                private var width = 0
                private var height = 0
                private var rotation = 0

                fun setWidth(width: Int): Builder {
                    this.width = width
                    return this
                }

                fun setHeight(height: Int): Builder {
                    this.height = height
                    return this
                }

                fun setRotation(rotation: Int): Builder {
                    this.rotation = rotation
                    return this
                }

                fun build(): FrameMetadata {
                    return FrameMetadata(width, height, rotation)
                }
            }
        }

        fun processImage(data: ByteBuffer, frameMetadata: FrameMetadata,
            graphicOverlay: UnifiedGraphicsOverlay, processor: EyeTrackingCore
        ) {
            if (processor.isShutdown) return
            val bitmap = try {
                if (PreferenceUtils.isCameraLiveViewportEnabled(graphicOverlay.context)) {
                    null
                } else {
                    BitmapUtils.getBitmap(data, frameMetadata)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error creating bitmap", e)
                null
            }
            try {
                val imageInput = FaceDetectionCore.ImageInput(
                    data = data,
                    width = frameMetadata.width,
                    height = frameMetadata.height,
                    rotation = frameMetadata.rotation,
                    format = FaceDetectionCore.ImageFormat.NV21
                )
                requestDetectInImage(imageInput, graphicOverlay, bitmap,
                    true, processor)
                    ?.addOnSuccessListener(processor.executor) {
                        if (!processor.isShutdown) {
                            processor.processLatestImage(graphicOverlay)
                        }
                    }
                    ?.addOnFailureListener(processor.executor) { e ->
                        Log.e(TAG, "Error in image processing chain", e)
                        if (!processor.isShutdown) {
                            processor.processLatestImage(graphicOverlay)
                        }
                    }
            } catch (e: Exception) {
                Log.e(TAG, "Error creating ImageInput", e)
                processor.onFailure(e)
            }
        }

        fun requestDetectInImage(
            imageInput: FaceDetectionCore.ImageInput, graphicOverlay: UnifiedGraphicsOverlay,
            originalCameraImage: Bitmap?, shouldShowFps: Boolean, processor: EyeTrackingCore
        ): Task<FaceDetectionCore.DetectionResult>? {
            if (processor.isShutdown) {
                return null
            }
            val startMs = SystemClock.elapsedRealtime()
            return try {
                val detectionTask = processor.detectInImage(imageInput)
                detectionTask
                    .addOnSuccessListener(processor.executor) { result: FaceDetectionCore.DetectionResult ->
                        if (processor.isShutdown) return@addOnSuccessListener
                        try {
                            if (originalCameraImage != null) {
                                EyeTrackingCore.setImage(originalCameraImage)
                                graphicOverlay.setCameraImage(originalCameraImage)
                            }
                            val currentLatencyMs = SystemClock.elapsedRealtime() - startMs
                            updatePerformanceMetrics(currentLatencyMs, processor)
                            when (result) {
                                is FaceDetectionCore.DetectionResult.Success -> {
                                    processor.onSuccess(result.faces, graphicOverlay)
                                }
                                is FaceDetectionCore.DetectionResult.NoFaces -> {
                                    graphicOverlay.clear()
                                    processor.onSuccess(emptyList(), graphicOverlay)
                                }
                                is FaceDetectionCore.DetectionResult.Failure -> {
                                    val error = "Detection failed: ${result.error}"
                                    Log.e(TAG, error, result.exception)
                                    processor.onFailure(
                                        result.exception ?: Exception(result.error)
                                    )
                                }
                            }
                            graphicOverlay.setPerformanceMetrics(
                                currentLatencyMs.toDouble(),
                                if (shouldShowFps) processor.framesPerSecond else null
                            )
                            graphicOverlay.postInvalidate()
                        } catch (e: Exception) {
                            Log.e(TAG, "Error in success callback", e)
                            processor.onFailure(e)
                        }
                    }
                    .addOnFailureListener(processor.executor) { e: Exception ->
                        if (processor.isShutdown) return@addOnFailureListener
                        try {
                            graphicOverlay.clear()
                            graphicOverlay.postInvalidate()
                            val error = "Failed to process. Error: ${e.localizedMessage}"
                            ContextCompatibilityUtils.showMessage(
                                "$error\nCause: ${e.cause}",
                                isError = true
                            )
                            Log.e(TAG, error, e)
                            processor.onFailure(e)
                        } catch (messageException: Exception) {
                            Log.e(TAG, "Error showing error message", messageException)
                        }
                    }
            } catch (e: Exception) {
                Log.e(TAG, "Error in requestDetectInImage", e)
                Tasks.forException(e)
            }
        }
        fun updatePerformanceMetrics(currentLatencyMs: Long, processor: EyeTrackingCore) {
            processor.updateMetrics(currentLatencyMs)
        }
    }

    object FaceProcessingUtils {
        private const val TAG = "FaceProcessingUtils"
        private val bitmapScalePaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
        private class TensorScratch {
            val canvas = Canvas()
            val dstRect = Rect()
        }
        private val tensorScratch = ThreadLocal<TensorScratch>()

        enum class ProcessingQuality { LOW, MEDIUM, HIGH }

        data class EyeBitmaps(val leftBitmap: Bitmap, val rightBitmap: Bitmap)

        data class EyeCornerTensors(
            val rightEyeRightTop: ByteBuffer,
            val leftEyeLeftBottom: ByteBuffer,
            val rightEyeLeftBottom: ByteBuffer,
            val leftEyeRightTop: ByteBuffer
        )

        data class EyeTensors(val leftBuffer: ByteBuffer, val rightBuffer: ByteBuffer)

        fun updateDistanceIndicator(face: FaceDetectionCore.DetectedFace) {
            val faceArea = face.boundingBox.width() * face.boundingBox.height()
            val optimalArea = 80000f
            val distanceRatio = faceArea / optimalArea
            val message = when {
                distanceRatio < 0.7f -> "Move closer to camera (ratio: ${String.format("%.2f", distanceRatio)})"
                distanceRatio > 1.3f -> "Move away from camera (ratio: ${String.format("%.2f", distanceRatio)})"
                else -> "Distance OK (ratio: ${String.format("%.2f", distanceRatio)})"
            }
            Log.d(TAG, "Face distance: $message")
            val isGood = distanceRatio >= 0.7f && distanceRatio <= 1.3f
            ContextCompatibilityUtils.safeUIOperation { callback ->
                callback.runOnMainThread {
                    callback.showDistanceIndicator(message, isGood)
                }
            }
        }
        
        fun validateFaceDistance(face: FaceDetectionCore.DetectedFace): Boolean {
            val faceBox = face.boundingBox
            val faceArea = faceBox.width() * faceBox.height()
            val minFaceArea = 15000
            val maxFaceArea = 150000
            val isValid = faceArea in minFaceArea..maxFaceArea
            Log.d(TAG, "Face distance validation: area=$faceArea, valid=$isValid")
            return isValid
        }
        
        fun estimateEyeDistance(leftEyeContour: List<PointF>, rightEyeContour: List<PointF>): Float {
            val leftEyeCenter = PointF(
                (leftEyeContour[0].x + leftEyeContour[8].x) / 2,
                (leftEyeContour[0].y + leftEyeContour[8].y) / 2
            )
            val rightEyeCenter = PointF(
                (rightEyeContour[0].x + rightEyeContour[8].x) / 2,
                (rightEyeContour[0].y + rightEyeContour[8].y) / 2
            )
            val ipdPixels = sqrt(
                (leftEyeCenter.x - rightEyeCenter.x).toDouble().pow(2.0) +
                        (leftEyeCenter.y - rightEyeCenter.y).toDouble().pow(2.0)
            ).toFloat()
            val averageIPDmm = 63f
            val focalLength = 1000f
            val estimatedDistance = (averageIPDmm * focalLength) / ipdPixels
            Log.d(TAG, "Estimated eye distance: ${estimatedDistance}mm (IPD pixels: $ipdPixels)")
            return estimatedDistance
        }

        data class EyeRegions(
            val leftEyeleft: Float, val leftEyetop: Float, val leftEyeright: Float,
            val leftEyebottom: Float, val rightEyeleft: Float, val rightEyetop: Float,
            val rightEyeright: Float, val rightEyebottom: Float, val lefteyeboxsize: Float,
            val righteyeboxsize: Float
        )

        fun calculateEyeRegions(leftEyeContour: List<PointF>, rightEyeContour: List<PointF>
        ): EyeRegions {
            val righteye_leftx = rightEyeContour[0].x
            val righteye_lefty = rightEyeContour[0].y
            val righteye_rightx = rightEyeContour[8].x
            val righteye_righty = rightEyeContour[8].y
            val lefteye_leftx = leftEyeContour[0].x
            val lefteye_lefty = leftEyeContour[0].y
            val lefteye_rightx = leftEyeContour[8].x
            val lefteye_righty = leftEyeContour[8].y
            val righteye_centerx = (righteye_leftx + righteye_rightx) / 2.0f
            val righteye_centery = (righteye_lefty + righteye_righty) / 2.0f
            val lefteye_centerx = (lefteye_leftx + lefteye_rightx) / 2.0f
            val lefteye_centery = (lefteye_lefty + lefteye_righty) / 2.0f
            val lefteyeboxsize = (lefteye_centerx - lefteye_leftx) * 1.4f
            val righteyeboxsize = (righteye_centerx - righteye_leftx) * 1.4f

            return EyeRegions(
                lefteye_centerx - lefteyeboxsize,
                lefteye_centery + lefteyeboxsize,
                lefteye_centerx + lefteyeboxsize,
                lefteye_centery - lefteyeboxsize,
                righteye_centerx - righteyeboxsize,
                righteye_centery + righteyeboxsize,
                righteye_centerx + righteyeboxsize,
                righteye_centery - righteyeboxsize,
                lefteyeboxsize,
                righteyeboxsize
            )
        }
        
        fun validateAndClampBoundaries(regions: EyeRegions, imgWidth: Int, imgHeight: Int
        ): EyeRegions? {
            val clampedRegions = EyeRegions(
                regions.leftEyeleft.coerceIn(0f, imgWidth - 1f),
                regions.leftEyetop.coerceIn(0f, imgHeight - 1f),
                regions.leftEyeright.coerceIn(0f, imgWidth - 1f),
                regions.leftEyebottom.coerceIn(0f, imgHeight - 1f),
                regions.rightEyeleft.coerceIn(0f, imgWidth - 1f),
                regions.rightEyetop.coerceIn(0f, imgHeight - 1f),
                regions.rightEyeright.coerceIn(0f, imgWidth - 1f),
                regions.rightEyebottom.coerceIn(0f, imgHeight - 1f),
                regions.lefteyeboxsize,
                regions.righteyeboxsize
            )

            val leftWidth = (clampedRegions.lefteyeboxsize * 2).toInt()
            val leftHeight = (clampedRegions.lefteyeboxsize * 2).toInt()
            val rightWidth = (clampedRegions.righteyeboxsize * 2).toInt()
            val rightHeight = (clampedRegions.righteyeboxsize * 2).toInt()

            if (leftWidth <= 0 || leftHeight <= 0 ||
                clampedRegions.leftEyeleft.toInt() + leftWidth > imgWidth ||
                clampedRegions.leftEyebottom.toInt() + leftHeight > imgHeight) {
                Log.e(TAG, "Invalid left eye dimensions")
                return null
            }

            if (rightWidth <= 0 || rightHeight <= 0 ||
                clampedRegions.rightEyeleft.toInt() + rightWidth > imgWidth ||
                clampedRegions.rightEyebottom.toInt() + rightHeight > imgHeight) {
                Log.e(TAG, "Invalid right eye dimensions")
                return null
            }
            return clampedRegions
        }

        fun cropEyeRegions(img: Bitmap, regions: EyeRegions, matrix: Matrix
        ): EyeBitmaps {
            val leftWidth = (regions.lefteyeboxsize * 2).toInt()
            val leftHeight = (regions.lefteyeboxsize * 2).toInt()
            val rightWidth = (regions.righteyeboxsize * 2).toInt()
            val rightHeight = (regions.righteyeboxsize * 2).toInt()
            val leftBitmap = Bitmap.createBitmap(
                img, regions.leftEyeleft.toInt(), regions.leftEyebottom.toInt(),
                leftWidth, leftHeight, matrix, false
            )
            val rightBitmap = Bitmap.createBitmap(
                img, regions.rightEyeleft.toInt(), regions.rightEyebottom.toInt(),
                rightWidth, rightHeight, matrix, false
            )
            return EyeBitmaps(leftBitmap, rightBitmap)
        }

        fun createEyeTensorsInParallel(eyeBitmaps: EyeBitmaps, resolution: Int,
                                       eyeProcessor: EyeTrackingCore, leftGamma: Float, rightGamma: Float,
                                       leftPixelBuffer: IntArray, rightPixelBuffer: IntArray
        ): EyeTensors {
            return createEyeTensorsSequential(
                eyeBitmaps, resolution, eyeProcessor, leftGamma, rightGamma,
                leftPixelBuffer, rightPixelBuffer
            )
        }
        
        private fun processEyeTensorOptimized(eyeBitmap: Bitmap, resolution: Int, isLeftEye: Boolean,
                                              eyeProcessor: EyeTrackingCore, gamma: Float, pixelBuffer: IntArray
        ): ByteBuffer {
            val scaledBitmap = BitmapPoolUtils.globalBitmapPool.acquire(
                resolution, resolution, Bitmap.Config.ARGB_8888
            )
            val inputBuffer = eyeProcessor.getReusableByteBuffer(isLeftEye, resolution, 1)
            val pixelCount = resolution * resolution
            val intValues = if (pixelBuffer.size >= pixelCount) pixelBuffer else IntArray(pixelCount)

            try {
                val scratch = tensorScratch.get() ?: TensorScratch().also { tensorScratch.set(it) }
                scratch.dstRect.set(0, 0, resolution, resolution)
                scratch.canvas.setBitmap(scaledBitmap)
                scratch.canvas.drawBitmap(eyeBitmap, null, scratch.dstRect, bitmapScalePaint)
                scratch.canvas.setBitmap(null)
                scaledBitmap.getPixels(intValues, 0, resolution, 0, 0, resolution, resolution)

                val applyGamma = gamma != 1.0f
                val gammaValue = gamma.toDouble()
                for (i in 0 until pixelCount) {
                    val pixelValue = intValues[i]
                    val red = (pixelValue ushr 16) and 0xFF
                    val green = (pixelValue ushr 8) and 0xFF
                    val blue = pixelValue and 0xFF
                    val gray = ((red * 76 + green * 150 + blue * 29) ushr 8) / 255.0f
                    inputBuffer.putFloat(
                        if (applyGamma) gray.toDouble().pow(gammaValue).toFloat() else gray
                    )
                }
            } finally {
                BitmapPoolUtils.globalBitmapPool.release(scaledBitmap)
            }

            return inputBuffer
        }

        private fun createEyeTensorsSequential(eyeBitmaps: EyeBitmaps, resolution: Int,
                                               eyeProcessor: EyeTrackingCore, leftGamma: Float = 1.0f, rightGamma: Float = 1.0f,
                                               leftPixelBuffer: IntArray, rightPixelBuffer: IntArray
        ): EyeTensors {
            val leftTensor = processEyeTensorOptimized(
                eyeBitmaps.leftBitmap, resolution, true, eyeProcessor, leftGamma,
                leftPixelBuffer
            )

            val rightTensor = processEyeTensorOptimized(eyeBitmaps.rightBitmap, resolution,
                false, eyeProcessor, rightGamma, rightPixelBuffer
            )

            return EyeTensors(leftTensor, rightTensor)
        }

        fun getProcessingQuality(): ProcessingQuality {
            return when (DeviceConfig.CustomDevice.PERFORMANCE_TIER) {
                HardwareAnalyzer.PerformanceTier.ENTRY -> ProcessingQuality.LOW
                HardwareAnalyzer.PerformanceTier.BALANCED -> ProcessingQuality.MEDIUM
                HardwareAnalyzer.PerformanceTier.HIGH -> ProcessingQuality.HIGH
            }
        }

        fun fillEyeCornerTensors(targetTensors: EyeCornerTensors, regions: EyeRegions,
        canvasWidth: Float, canvasHeight: Float, usesRelativeEyeCornerTensors: Boolean
        ) {
            val rert = targetTensors.rightEyeRightTop
            val lelb = targetTensors.leftEyeLeftBottom
            val relb = targetTensors.rightEyeLeftBottom
            val lert = targetTensors.leftEyeRightTop

            rert.clear()
            lelb.clear()
            relb.clear()
            lert.clear()

            var rertX = regions.rightEyeright / canvasWidth
            var rertY = regions.rightEyetop / canvasHeight
            var lelbX = regions.leftEyeleft / canvasWidth
            var lelbY = regions.leftEyebottom / canvasHeight
            val relbX = regions.rightEyeleft / canvasWidth
            val relbY = regions.rightEyebottom / canvasHeight
            var lertX = regions.leftEyeright / canvasWidth
            var lertY = regions.leftEyetop / canvasHeight

            if (usesRelativeEyeCornerTensors) {
                rertY = rertY - relbY
                rertX = relbX - rertX
                lertY = lertY - lelbY
                lertX = lelbX - lertX
            }

            rert.putFloat(rertX).putFloat(rertY)
            lelb.putFloat(lelbX).putFloat(lelbY)
            relb.putFloat(relbX).putFloat(relbY)
            lert.putFloat(lertX).putFloat(lertY)
        }
        
        fun createFaceTensor(img: Bitmap, facePos: Rect, matrix: Matrix, resolution: Int,
            targetBuffer: ByteBuffer, pixelBuffer: IntArray
        ): ByteBuffer? {

            val faceboxWsize = (facePos.right - facePos.left).toFloat()
            val faceboxHsize = (facePos.bottom - facePos.top).toFloat()
            val left = maxOf(0, facePos.left)
            val top = maxOf(0, facePos.top)
            val width = minOf(faceboxWsize.toInt(), img.width - left)
            val height = minOf(faceboxHsize.toInt(), img.height - top)
            if (width <= 0 || height <= 0) return null
            val faceBitmap = Bitmap.createBitmap(img, left, top, width, height, matrix, false)
            val scaledFaceBitmap = Bitmap.createScaledBitmap(faceBitmap, resolution, resolution, false)
            val pixelCount = resolution * resolution
            val facePix = if (pixelBuffer.size >= pixelCount) pixelBuffer else IntArray(pixelCount)

            scaledFaceBitmap.getPixels(facePix, 0, resolution, 0, 0, resolution, resolution)

            targetBuffer.clear()

            for (y in 0 until resolution) {
                for (x in 0 until resolution) {
                    val index = y * resolution + x
                    val grayVal = ((facePix[index] and 0x00FF0000) shr 16) / 255f
                    targetBuffer.putFloat(grayVal)
                }
            }

            if (faceBitmap != scaledFaceBitmap) faceBitmap.recycle()
            scaledFaceBitmap.recycle()
            return targetBuffer
        }

        fun implementFaceGrid(facePos: Rect, imageWidth: Int, imageHeight: Int, gridSize: Int,
            targetBuffer: ByteBuffer
        ): ByteBuffer {
            val leftNorm = facePos.left.coerceAtLeast(0).toFloat() / imageWidth
            val topNorm = facePos.top.coerceAtLeast(0).toFloat() / imageHeight
            val widthNorm = (facePos.width().toFloat() / imageWidth).coerceAtLeast(1f / gridSize)
            val heightNorm = (facePos.height().toFloat() / imageHeight).coerceAtLeast(1f / gridSize)
            val wStart = (leftNorm * gridSize).roundToInt().coerceIn(0, gridSize - 1)
            val hStart = (topNorm * gridSize).roundToInt().coerceIn(0, gridSize - 1)
            val wCells = (widthNorm * gridSize).roundToInt().coerceAtLeast(1)
            val hCells = (heightNorm * gridSize).roundToInt().coerceAtLeast(1)

            targetBuffer.clear()

            for (h in 0 until gridSize) {
                for (w in 0 until gridSize) {
                    val inBox = w >= wStart && w < (wStart + wCells).coerceAtMost(gridSize) &&
                            h >= hStart && h < (hStart + hCells).coerceAtMost(gridSize)
                    targetBuffer.putFloat(if (inBox) 1f else 0f)
                }
            }
            return targetBuffer
        }

        fun implementEyeGrids(imageWidth: Int, imageHeight: Int, leftEyeLeft: Float, leftEyeBottom: Float,
            leftEyeBoxSize: Float, rightEyeLeft: Float, rightEyeBottom: Float, rightEyeBoxSize: Float,
            gridSize: Int, leftGridBuffer: ByteBuffer, rightGridBuffer: ByteBuffer
        ): Pair<ByteBuffer, ByteBuffer> {

            fun fillEyeGrid(eyeLeft: Float, eyeBottom: Float, eyeBoxSize: Float, buffer: ByteBuffer) {
                val xNorm = (eyeLeft / imageWidth).coerceIn(0f, 1f)
                val yNorm = (eyeBottom / imageHeight).coerceIn(0f, 1f)
                val wNorm = ((2f * eyeBoxSize) / imageWidth).coerceAtLeast(1f / gridSize)
                val hNorm = ((2f * eyeBoxSize) / imageHeight).coerceAtLeast(1f / gridSize)
                val wStart = (xNorm * gridSize).roundToInt().coerceIn(0, gridSize - 1)
                val hStart = (yNorm * gridSize).roundToInt().coerceIn(0, gridSize - 1)
                val wCells = (wNorm * gridSize).roundToInt().coerceAtLeast(1)
                val hCells = (hNorm * gridSize).roundToInt().coerceAtLeast(1)

                buffer.clear()

                for (h in 0 until gridSize) {
                    for (w in 0 until gridSize) {
                        val flippedW = (gridSize - 1) - w
                        val inside = flippedW >= wStart &&
                                flippedW < (wStart + wCells).coerceAtMost(gridSize) &&
                                h >= hStart &&
                                h < (hStart + hCells).coerceAtMost(gridSize)
                        buffer.putFloat(if (inside) 1f else 0f)
                    }
                }
            }

            fillEyeGrid(leftEyeLeft, leftEyeBottom, leftEyeBoxSize, leftGridBuffer)
            fillEyeGrid(rightEyeLeft, rightEyeBottom, rightEyeBoxSize, rightGridBuffer)

            return Pair(leftGridBuffer, rightGridBuffer)
        }

        fun safeRecycleBitmaps(vararg bitmaps: Bitmap?) {
            bitmaps.forEach { bitmap ->
                bitmap?.let {
                    if (!it.isRecycled) {
                        try {
                            it.recycle()
                        } catch (e: Exception) {
                            Log.e(TAG, "Error recycling bitmap: ${e.message}")
                        }
                    }
                }
            }
        }

        fun performMemoryCleanup() {
            try {
                val runtime = Runtime.getRuntime()
                val usedMemory = runtime.totalMemory() - runtime.freeMemory()
                val pressure = usedMemory.toFloat() / runtime.maxMemory().coerceAtLeast(1L)
                when {
                    pressure > 0.82f -> BitmapPoolUtils.globalBitmapPool.trimToSize(2)
                    pressure > 0.68f -> BitmapPoolUtils.globalBitmapPool.trimToSize(6)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Memory cleanup error: ${e.message}")
            }
        }
    }

    object BitmapUtils {
        private const val TAG = "BitmapUtils"
        private class DecodeBuffers {
            var pixelBuffer = IntArray(0)
            var yCopyBuffer = ByteArray(0)
        }
        private val decodeBuffers = ThreadLocal<DecodeBuffers>()


        fun getBitmap(data: ByteBuffer, metadata: ImageProcessingUtils.FrameMetadata): Bitmap? {
            data.rewind()
            val width = metadata.width
            val height = metadata.height
            val size = width * height
            val buffers = decodeBuffers.get() ?: DecodeBuffers().also { decodeBuffers.set(it) }

            if (buffers.pixelBuffer.size != size) {
                buffers.pixelBuffer = IntArray(size)
            }

            val yBytes = if (data.hasArray()) {
                data.array()
            } else {
                if (buffers.yCopyBuffer.size < size) {
                    buffers.yCopyBuffer = ByteArray(size)
                }
                data.get(buffers.yCopyBuffer, 0, size.coerceAtMost(data.remaining()))
                buffers.yCopyBuffer
            }

            decodeYToGrayscaleSequential(buffers.pixelBuffer, yBytes, width, height)

            val bitmap = BitmapPoolUtils.globalBitmapPool.acquire(width, height,
                Bitmap.Config.ARGB_8888
            )

            bitmap.setPixels(buffers.pixelBuffer, 0, width, 0, 0, width, height)

            return if (metadata.rotation != 0) {
                rotateBitmap(bitmap, metadata.rotation)
            } else {
                bitmap
            }
        }

        private fun decodeYToGrayscaleSequential(rgb: IntArray, yData: ByteArray, width: Int, height: Int) {
            val size = width * height
            for (i in 0 until size) {
                val y = yData[i].toInt() and 0xFF
                rgb[i] = -0x1000000 or (y shl 16) or (y shl 8) or y
            }
        }

        private fun rotateBitmap(bitmap: Bitmap, rotationDegrees: Int): Bitmap {
            if (rotationDegrees == 0) return bitmap
            val matrix = Matrix()
            matrix.postRotate(rotationDegrees.toFloat())
            val rotatedBitmap = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)

            if (rotatedBitmap != bitmap) {
                BitmapPoolUtils.globalBitmapPool.release(bitmap)
            }
            return rotatedBitmap
        }
    }

    object BitmapPoolUtils {
        private const val TAG = "BitmapPool"
        private const val MAX_POOL_SIZE_PER_KEY = 4
        private const val MAX_TOTAL_BITMAPS = 14

        class BitmapPool {
            private val pool = HashMap<Long, ArrayDeque<Bitmap>>()
            private val lock = Any()
            private var pooledBitmapCount = 0

            private fun getBitmapKey(width: Int, height: Int, config: Bitmap.Config?): Long {
                val configId = config?.ordinal ?: 0
                return (width.toLong() shl 42) xor (height.toLong() shl 10) xor configId.toLong()
            }

            fun acquire(width: Int, height: Int, config: Bitmap.Config = Bitmap.Config.ARGB_8888
            ): Bitmap {
                synchronized(lock) {
                    val key = getBitmapKey(width, height, config)
                    val bitmaps = pool[key]

                    if (!bitmaps.isNullOrEmpty()) {
                        val bitmap = bitmaps.removeLast()
                        pooledBitmapCount--
                        if (!bitmap.isRecycled) {
                            return bitmap
                        }
                    }

                    return Bitmap.createBitmap(width, height, config)
                }
            }

            fun release(bitmap: Bitmap?) {
                if (bitmap == null || bitmap.isRecycled) return
                if (!bitmap.isMutable) {
                    bitmap.recycle()
                    return
                }

                synchronized(lock) {
                    val key = getBitmapKey(bitmap.width, bitmap.height, bitmap.config)
                    val bitmaps = pool.getOrPut(key) { ArrayDeque() }

                    if (bitmaps.size < MAX_POOL_SIZE_PER_KEY && pooledBitmapCount < MAX_TOTAL_BITMAPS) {
                        bitmaps.addLast(bitmap)
                        pooledBitmapCount++
                    } else {
                        bitmap.recycle()
                    }
                }
            }

            fun trimToSize(maxTotalBitmaps: Int) {
                synchronized(lock) {
                    val targetSize = maxTotalBitmaps.coerceAtLeast(0)
                    val iterator = pool.values.iterator()
                    while (pooledBitmapCount > targetSize && iterator.hasNext()) {
                        val bitmaps = iterator.next()
                        while (pooledBitmapCount > targetSize && bitmaps.isNotEmpty()) {
                            val bitmap = bitmaps.removeLast()
                            pooledBitmapCount--
                            if (!bitmap.isRecycled) bitmap.recycle()
                        }
                        if (bitmaps.isEmpty()) iterator.remove()
                    }
                }
            }
            
            fun clear() {
                synchronized(lock) {
                    pool.values.forEach { bitmaps ->
                        bitmaps.forEach { bitmap ->
                            if (!bitmap.isRecycled) {
                                bitmap.recycle()
                            }
                        }
                        bitmaps.clear()
                    }
                    pool.clear()
                    pooledBitmapCount = 0
                }
            }
        }
        val globalBitmapPool = BitmapPool()
    }
}
