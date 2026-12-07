package com.example.videocam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.face.FaceLandmark

/**
 * Eye autofocus helper: finds the largest face in a small picture of the preview and reports where its eye is
 * (0..1 in the picture). When the head is turned, the eye nearer the camera is used.
 */
class EyeTracker {
    private val detector: FaceDetector = FaceDetection.getClient(
        FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
            .setMinFaceSize(0.08f)
            .build()
    )

    @Volatile
    var isBusy = false
        private set

    /** Takes ownership of [bitmap]. [onResult] runs on the main thread with the eye position or null. */
    fun detect(bitmap: Bitmap, onError: (String) -> Unit = {}, onResult: (Pair<Float, Float>?) -> Unit) {
        if (isBusy) {
            bitmap.recycle()
            return
        }
        isBusy = true
        val w = bitmap.width.toFloat()
        val h = bitmap.height.toFloat()
        try {
            detector.process(InputImage.fromBitmap(bitmap, 0))
                .addOnSuccessListener { faces ->
                    val face = faces.maxByOrNull { it.boundingBox.width() * it.boundingBox.height() }
                    var result: Pair<Float, Float>? = null
                    if (face != null) {
                        val a = face.getLandmark(FaceLandmark.LEFT_EYE)?.position
                        val b = face.getLandmark(FaceLandmark.RIGHT_EYE)?.position
                        val eye = when {
                            a != null && b != null -> {
                                val leftInImage = if (a.x <= b.x) a else b
                                val rightInImage = if (a.x <= b.x) b else a
                                val yaw = face.headEulerAngleY
                                when {
                                    // head turned toward the right of the picture: the left-hand eye is nearer
                                    yaw > 12f -> leftInImage
                                    yaw < -12f -> rightInImage
                                    else -> if (Math.abs(leftInImage.x - w / 2f) <= Math.abs(rightInImage.x - w / 2f)) leftInImage else rightInImage
                                }
                            }
                            a != null -> a
                            else -> b
                        }
                        if (eye != null) result = Pair((eye.x / w).coerceIn(0f, 1f), (eye.y / h).coerceIn(0f, 1f))
                    }
                    onResult(result)
                }
                .addOnFailureListener {
                    onError(it.message ?: "face detection failed")
                    onResult(null)
                }
                .addOnCompleteListener {
                    bitmap.recycle()
                    isBusy = false
                }
        } catch (_: Throwable) {
            bitmap.recycle()
            isBusy = false
        }
    }

    fun close() {
        try {
            detector.close()
        } catch (_: Throwable) {
        }
    }
}

/** Small green box drawn on the tracked eye. Sits exactly over the preview and ignores touches. */
class EyeBoxView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xFF39E75F.toInt()
        strokeWidth = 2.5f * resources.displayMetrics.density
    }
    private val rect = RectF()
    private var nx = 0.5f
    private var ny = 0.5f
    private var shown = false

    init {
        isClickable = false
        isFocusable = false
    }

    fun show(x: Float, y: Float) {
        nx = x
        ny = y
        shown = true
        invalidate()
    }

    fun hide() {
        if (shown) {
            shown = false
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        if (!shown || width == 0 || height == 0) return
        val half = minOf(width, height) * 0.035f
        val cx = nx * width
        val cy = ny * height
        rect.set(cx - half, cy - half, cx + half, cy + half)
        canvas.drawRoundRect(rect, half * 0.25f, half * 0.25f, paint)
    }
}
