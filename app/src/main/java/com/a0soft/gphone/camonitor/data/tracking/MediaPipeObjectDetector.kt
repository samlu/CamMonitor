package com.a0soft.gphone.camonitor.data.tracking

import android.content.Context
import android.graphics.Bitmap
import com.a0soft.gphone.camonitor.log.AppLogger
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector
import java.util.concurrent.atomic.AtomicBoolean

interface ObjectDetectorBackend {
    fun detect(bitmap: Bitmap): List<RawDetection>
    fun close()
}

/**
 * MediaPipe Tasks Vision wrapper running EfficientDet-Lite0 INT8 on-device (Apache 2.0, zero GMS).
 */
class MediaPipeObjectDetector(
    context: Context,
    modelAssetPath: String = DEFAULT_MODEL_ASSET_PATH,
    scoreThreshold: Float = DEFAULT_SCORE_THRESHOLD,
    maxResults: Int = DEFAULT_MAX_RESULTS
) : ObjectDetectorBackend {
    private val closed = AtomicBoolean(false)
    private val detector: ObjectDetector

    init {
        val baseOptions = BaseOptions.builder()
            .setModelAssetPath(modelAssetPath)
            .build()
        val options = ObjectDetector.ObjectDetectorOptions.builder()
            .setBaseOptions(baseOptions)
            .setRunningMode(RunningMode.IMAGE)
            .setScoreThreshold(scoreThreshold)
            .setMaxResults(maxResults)
            .build()
        detector = ObjectDetector.createFromOptions(context.applicationContext, options)
        AppLogger.i(TAG, "Initialized MediaPipe ObjectDetector ($modelAssetPath)")
    }

    override fun detect(bitmap: Bitmap): List<RawDetection> {
        if (closed.get() || bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            return emptyList()
        }
        val mpImage = BitmapImageBuilder(bitmap).build()
        val result = detector.detect(mpImage) ?: return emptyList()
        val invW = 1f / bitmap.width.toFloat()
        val invH = 1f / bitmap.height.toFloat()

        return result.detections().mapNotNull { det ->
            val topCategory = det.categories().maxByOrNull { it.score() } ?: return@mapNotNull null
            val label = topCategory.categoryName()?.trim()?.lowercase() ?: return@mapNotNull null
            if (label.isEmpty()) return@mapNotNull null
            val bb = det.boundingBox()
            val rect = NormalizedRect(
                left = bb.left * invW,
                top = bb.top * invH,
                right = bb.right * invW,
                bottom = bb.bottom * invH
            ).clamped()
            if (rect.area <= 0f) return@mapNotNull null
            RawDetection(label = label, score = topCategory.score(), box = rect)
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            runCatching { detector.close() }
                .onFailure { AppLogger.w(TAG, "Error closing ObjectDetector: ${it.message}") }
        }
    }

    companion object {
        private const val TAG = "ActiveTrack"
        const val DEFAULT_MODEL_ASSET_PATH = "models/efficientdet_lite0_int8.tflite"
        const val DEFAULT_SCORE_THRESHOLD = 0.28f
        const val DEFAULT_MAX_RESULTS = 12
    }
}
