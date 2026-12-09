package ai.muse.gadgeteverywhere

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions

/**
 * Change-triggered, on-device scene memo.
 *
 * The camera buffer already holds the latest frame. Re-analysing it on
 * every utterance would mostly re-derive the same room, so this sampler
 * only runs the (on-device, offline) image labeler when the view has
 * actually changed and a cooldown has passed. The result is a short text
 * memo ("室内・机・食べ物") that the conversation screen attaches to each
 * utterance as lightweight context; the image itself is still only sent
 * when the user asks to look at something. All failures are silent: the
 * memo simply stays stale.
 */
object SceneMemo {
    private const val CHANGE_THRESHOLD = 14.0 // mean abs diff, 32x24 grayscale
    private const val COOLDOWN_MS = 20_000L
    private const val MEMO_FRESH_MS = 5 * 60_000L
    private const val ANALYZING_TIMEOUT_MS = 30_000L

    @Volatile private var memo: String? = null
    @Volatile private var memoAtMs = 0L
    @Volatile private var lastAnalysisMs = 0L
    @Volatile private var analyzing = false
    private var lastSample: ByteArray? = null

    fun current(): String? {
        val m = memo ?: return null
        return if (System.currentTimeMillis() - memoAtMs <= MEMO_FRESH_MS) m else null
    }

    fun maybeUpdate(context: Context, bitmap: Bitmap?) {
        if (bitmap == null) return
        val now = System.currentTimeMillis()
        if (analyzing && now - lastAnalysisMs > ANALYZING_TIMEOUT_MS) analyzing = false
        val sample = sampleOf(bitmap)
        val prev = lastSample
        lastSample = sample
        if (prev == null) return
        var diff = 0L
        for (i in sample.indices) diff += kotlin.math.abs(sample[i].toInt() - prev[i].toInt())
        if (diff.toDouble() / sample.size < CHANGE_THRESHOLD) return
        if (analyzing || now - lastAnalysisMs < COOLDOWN_MS) return
        analyzing = true
        lastAnalysisMs = now
        try {
            val labeler = ImageLabeling.getClient(
                ImageLabelerOptions.Builder().setConfidenceThreshold(0.55f).build()
            )
            labeler.process(InputImage.fromBitmap(bitmap, 0))
                .addOnSuccessListener { labels ->
                    val names = labels.take(4).map { JA[it.text] ?: it.text }
                    if (names.isNotEmpty()) {
                        memo = names.joinToString("・")
                        memoAtMs = System.currentTimeMillis()
                    }
                    analyzing = false
                }
                .addOnFailureListener { analyzing = false }
        } catch (e: Exception) {
            analyzing = false
        }
    }

    private fun sampleOf(bitmap: Bitmap): ByteArray {
        val w = 32
        val h = 24
        val small = Bitmap.createScaledBitmap(bitmap, w, h, true)
        val px = IntArray(w * h)
        small.getPixels(px, 0, w, 0, 0, w, h)
        if (small !== bitmap) small.recycle()
        val out = ByteArray(w * h)
        for (i in px.indices) {
            val c = px[i]
            out[i] = ((Color.red(c) * 30 + Color.green(c) * 59 + Color.blue(c) * 11) / 100).toByte()
        }
        return out
    }

    // ML Kit's default labels are English; translate the common ones.
    private val JA = mapOf(
        "Room" to "室内", "Desk" to "机", "Table" to "テーブル", "Chair" to "椅子",
        "Food" to "食べ物", "Drink" to "飲み物", "Sky" to "空", "Cloud" to "雲",
        "Tree" to "木", "Plant" to "植物", "Flower" to "花", "Grass" to "草",
        "Water" to "水", "Beach" to "浜辺", "Mountain" to "山", "Building" to "建物",
        "Street" to "通り", "Car" to "車", "Train" to "電車", "Book" to "本",
        "Computer" to "パソコン", "Television" to "テレビ", "Kitchen" to "台所",
        "Bedroom" to "寝室", "Bathroom" to "浴室", "Garden" to "庭", "Park" to "公園",
        "Restaurant" to "飲食店", "Vehicle" to "乗り物", "Cat" to "猫", "Dog" to "犬",
        "Bird" to "鳥", "Clothing" to "服", "Bag" to "かばん", "Bottle" to "ボトル",
        "Cup" to "カップ", "Window" to "窓", "Door" to "ドア", "Wall" to "壁"
    )
}
