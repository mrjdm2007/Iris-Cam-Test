package com.example.videocam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.view.View
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.face.FaceLandmark
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import com.google.mlkit.vision.objects.ObjectDetection
import com.google.mlkit.vision.objects.defaults.ObjectDetectorOptions

/**
 * Eye autofocus helper. On a small picture of the preview it:
 *  1. looks for a person: the eye of the largest face (the eye nearer the camera when the head is turned);
 *  2. if there is no face and animals are enabled, checks whether an animal is in the picture and, if so,
 *     aims at the head area of the main object. ML Kit has no animal-eye model, so for animals this is
 *     the animal's head area, not the exact eye.
 * Positions are 0..1 in the picture.
 */
class EyeTracker {
    private val faceDetector: FaceDetector = FaceDetection.getClient(
        FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
            .setMinFaceSize(0.08f)
            .build()
    )

    // The animal models are only created when animals are switched on.
    private val labeler by lazy {
        ImageLabeling.getClient(ImageLabelerOptions.Builder().setConfidenceThreshold(0.6f).build())
    }
    private val objects by lazy {
        ObjectDetection.getClient(
            ObjectDetectorOptions.Builder()
                .setDetectorMode(ObjectDetectorOptions.SINGLE_IMAGE_MODE)
                .enableMultipleObjects()
                .build()
        )
    }

    @Volatile
    var isBusy = false
        private set

    private var lastAnimalMs = 0L

    private val animalWords = setOf(
        "dog", "cat", "bird", "horse", "rabbit", "puppy", "kitten", "pet", "mammal", "animal", "fur", "snout",
        "whiskers", "carnivore", "dog breed", "cat breed", "livestock", "cow", "sheep", "goat", "hamster",
        "parrot", "duck", "chicken", "pony", "squirrel", "deer", "fox", "wildlife"
    )

    /** Takes ownership of [bitmap]. [onResult] runs on the main thread with the target position or null. */
    fun detect(
        bitmap: Bitmap,
        animals: Boolean,
        onError: (String) -> Unit = {},
        onResult: (Pair<Float, Float>?) -> Unit
    ) {
        if (isBusy) {
            bitmap.recycle()
            return
        }
        isBusy = true
        val w = bitmap.width.toFloat()
        val h = bitmap.height.toFloat()
        fun finish(result: Pair<Float, Float>?) {
            bitmap.recycle()
            isBusy = false
            onResult(result)
        }
        try {
            val image = InputImage.fromBitmap(bitmap, 0)
            faceDetector.process(image)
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
                    val now = SystemClock.elapsedRealtime()
                    if (result != null || !animals || now - lastAnimalMs < 600) {
                        finish(result)
                    } else {
                        // no person: is there an animal? (checked about twice a second to stay light)
                        lastAnimalMs = now
                        findAnimal(image, w, h, ::finish, onError)
                    }
                }
                .addOnFailureListener {
                    onError(it.message ?: "face detection failed")
                    finish(null)
                }
        } catch (_: Throwable) {
            finish(null)
        }
    }

    private fun findAnimal(
        image: InputImage,
        w: Float,
        h: Float,
        finish: (Pair<Float, Float>?) -> Unit,
        onError: (String) -> Unit
    ) {
        labeler.process(image)
            .addOnSuccessListener { labels ->
                val isAnimal = labels.any { it.text.lowercase() in animalWords }
                if (!isAnimal) {
                    finish(null)
                    return@addOnSuccessListener
                }
                objects.process(image)
                    .addOnSuccessListener { found ->
                        // the biggest object that doesn't fill the whole picture
                        val main = found
                            .filter { it.boundingBox.width() < w * 0.98f || it.boundingBox.height() < h * 0.98f }
                            .maxByOrNull { it.boundingBox.width() * it.boundingBox.height() }
                        if (main == null) {
                            finish(null)
                        } else {
                            val box = main.boundingBox
                            // head area: horizontally centred, in the upper part of the animal
                            finish(
                                Pair(
                                    (box.exactCenterX() / w).coerceIn(0f, 1f),
                                    ((box.top + box.height() * 0.30f) / h).coerceIn(0f, 1f)
                                )
                            )
                        }
                    }
                    .addOnFailureListener {
                        onError(it.message ?: "object detection failed")
                        finish(null)
                    }
            }
            .addOnFailureListener {
                onError(it.message ?: "animal detection failed")
                finish(null)
            }
    }

    fun close() {
        try {
            faceDetector.close()
        } catch (_: Throwable) {
        }
    }
}

/** Small green box on the tracked eye. It glides to each new position and ignores touches. */
class EyeBoxView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xFF39E75F.toInt()
        strokeWidth = 2.5f * resources.displayMetrics.density
    }
    private val rect = RectF()
    private var tx = 0.5f
    private var ty = 0.5f
    private var cx = 0.5f
    private var cy = 0.5f
    private var shown = false

    init {
        isClickable = false
        isFocusable = false
    }

    fun show(x: Float, y: Float) {
        tx = x
        ty = y
        if (!shown) {
            cx = x
            cy = y
        }
        shown = true
        postInvalidateOnAnimation()
    }

    fun hide() {
        if (shown) {
            shown = false
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        if (!shown || width == 0 || height == 0) return
        // glide toward the newest position
        cx += (tx - cx) * 0.35f
        cy += (ty - cy) * 0.35f
        val half = minOf(width, height) * 0.035f
        rect.set(cx * width - half, cy * height - half, cx * width + half, cy * height + half)
        canvas.drawRoundRect(rect, half * 0.25f, half * 0.25f, paint)
        if (Math.abs(tx - cx) > 0.002f || Math.abs(ty - cy) > 0.002f) postInvalidateOnAnimation()
    }
}
