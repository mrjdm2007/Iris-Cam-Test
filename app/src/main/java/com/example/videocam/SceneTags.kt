package com.example.videocam

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions

/**
 * Photo mode scene tags: a small ML Kit image-labeling model on a tiny copy of the preview tells which of
 * sky, vegetation, buildings, people, ground are in the frame. It is lightweight and image-level (no per-pixel map).
 */
class SceneTags {
    private val labeler = ImageLabeling.getClient(ImageLabelerOptions.Builder().setConfidenceThreshold(0.55f).build())

    @Volatile
    var busy = false
        private set

    private val sky = setOf("sky", "cloud", "sunset", "sunrise", "atmosphere", "horizon", "dusk", "dawn", "sunlight")
    private val green = setOf("plant", "tree", "grass", "flower", "leaf", "forest", "vegetation", "garden", "shrub", "lawn",
        "branch", "flowering plant", "jungle", "woody plant", "palm tree", "bush")
    private val buildings = setOf("building", "architecture", "house", "skyscraper", "tower", "bridge", "facade", "city",
        "home", "roof", "tourist attraction", "urban area", "window", "castle", "temple", "monument", "landmark")
    private val people = setOf("person", "face", "smile", "head", "skin", "selfie", "crowd", "hair", "selfie", "child",
        "toddler", "man", "woman", "beard", "eyelash")
    private val ground = setOf("road", "asphalt", "soil", "sand", "pavement", "gravel", "floor", "street", "rock", "path",
        "land lot", "road surface", "beach", "field", "ground", "mud", "dirt", "sidewalk", "tar", "terrain")

    /** [bmp] is recycled here. [onDone] gets e.g. "Sky · Vegetation · People" (empty if nothing recognised). */
    fun analyse(bmp: Bitmap, onDone: (String) -> Unit) {
        if (busy) {
            bmp.recycle()
            return
        }
        busy = true
        try {
            labeler.process(InputImage.fromBitmap(bmp, 0))
                .addOnSuccessListener { labels ->
                    val found = LinkedHashSet<String>()
                    for (l in labels) {
                        val t = l.text.lowercase()
                        when {
                            t in people -> found.add("People")
                            t in sky -> found.add("Sky")
                            t in green -> found.add("Vegetation")
                            t in buildings -> found.add("Buildings")
                            t in ground -> found.add("Ground")
                        }
                    }
                    onDone(found.joinToString(" · "))
                }
                .addOnFailureListener { onDone("") }
                .addOnCompleteListener {
                    bmp.recycle()
                    busy = false
                }
        } catch (_: Throwable) {
            bmp.recycle()
            busy = false
        }
    }

    fun close() {
        try {
            labeler.close()
        } catch (_: Throwable) {
        }
    }
}
