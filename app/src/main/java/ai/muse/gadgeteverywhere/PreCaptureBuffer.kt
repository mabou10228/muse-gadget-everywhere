package ai.muse.gadgeteverywhere

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * In-memory pre-capture buffer fed by CameraActivity while its screen is
 * open and the user has started the camera.
 *
 * Only the latest frame is kept, already resized to 640x480 and encoded as
 * JPEG quality 70, so a trigger (a button, or the start of speech in
 * VoiceActivity) can use the frame from that moment without restarting a
 * shutter or a capture session. Nothing is written to storage until a
 * trigger explicitly asks for a snapshot file.
 */
object PreCaptureBuffer {
    private const val TAG = "PreCaptureBuffer"
    const val WIDTH = 640
    const val HEIGHT = 480
    const val JPEG_QUALITY = 70
    /** Frames older than this are treated as stale by consumers. */
    const val FRESH_MS = 5 * 60 * 1000L

    private val lock = Any()
    @Volatile private var latestJpeg: ByteArray? = null
    @Volatile var updatedAtMs: Long = 0L
        private set

    /** Encode [bitmap] at 640x480 / JPEG 70 and keep it as the latest frame. */
    fun store(bitmap: Bitmap) {
        try {
            val scaled = if (bitmap.width == WIDTH && bitmap.height == HEIGHT) bitmap
                         else Bitmap.createScaledBitmap(bitmap, WIDTH, HEIGHT, true)
            try {
                val out = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
                synchronized(lock) {
                    latestJpeg = out.toByteArray()
                    updatedAtMs = System.currentTimeMillis()
                }
            } finally {
                if (scaled !== bitmap) scaled.recycle()
            }
        } catch (e: Exception) {
            Log.d(TAG, "store failed: ${e.message}")
        }
    }

    /** Keep an already-encoded JPEG frame (e.g. straight from a camera
     *  ImageReader) as the latest frame. */
    fun offerJpeg(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        synchronized(lock) {
            latestJpeg = bytes
            updatedAtMs = System.currentTimeMillis()
        }
    }

    /** The latest buffered frame as a JPEG byte array, or null if none yet. */
    fun captureCurrentFrameAsJpeg(): ByteArray? = synchronized(lock) { latestJpeg?.copyOf() }

    /** Decode the latest buffered frame, downscaled. For on-device scene
     *  analysis only; never written to storage. */
    fun latestFrameBitmap(maxDim: Int = 320): Bitmap? {
        val jpeg = captureCurrentFrameAsJpeg() ?: return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        if (bounds.outWidth <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > maxDim || bounds.outHeight / sample > maxDim) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts)
    }

    fun isFresh(nowMs: Long = System.currentTimeMillis()): Boolean =
        latestJpeg != null && nowMs - updatedAtMs in 0..FRESH_MS

    /**
     * Write the latest frame under cacheDir and return the file.
     * This is a fast scratch copy only: it is NOT a path the existing
     * workspace-based commands can read (see [writeSnapshotToWorkspace]).
     */
    fun writeSnapshotToCache(context: Context): File? {
        val bytes = captureCurrentFrameAsJpeg() ?: return null
        return try {
            val dir = File(context.cacheDir, "precapture").apply { mkdirs() }
            File(dir, "latest.jpg").apply { writeBytes(bytes) }
        } catch (e: Exception) {
            Log.d(TAG, "cache snapshot failed: ${e.message}")
            null
        }
    }

    /**
     * Write the latest frame into the app workspace and return its
     * workspace-relative path, the format the existing `camera.captured`
     * event and `vision.analyze` command already accept.
     * (DeviceBridge.workspaceFile rejects paths outside the workspace,
     * including cacheDir, so vision consumers must use this variant.)
     */
    fun writeSnapshotToWorkspace(context: Context): String? {
        // Workspace snapshots are forwarded to Muse, so keep them small:
        // re-encode at 512x384 / quality 60 (roughly half the bytes) so a
        // single bounded file read - or the inline copy the forwarder
        // embeds - stays fast.
        val source = captureCurrentFrameAsJpeg() ?: return null
        val bytes = try {
            val bmp = android.graphics.BitmapFactory.decodeByteArray(source, 0, source.size)
            if (bmp != null && bmp.width > 512) {
                val scaled = Bitmap.createScaledBitmap(bmp, 512, 384, true)
                val out = java.io.ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, 60, out)
                out.toByteArray()
            } else source
        } catch (e: Exception) { source }
        return try {
            val relative = "camera/precapture-${System.currentTimeMillis()}.jpg"
            val file = DeviceBridge.workspaceFile(context, relative)
            file.parentFile?.mkdirs()
            file.writeBytes(bytes)
            relative
        } catch (e: Exception) {
            Log.d(TAG, "workspace snapshot failed: ${e.message}")
            null
        }
    }

    fun clear() {
        synchronized(lock) {
            latestJpeg = null
            updatedAtMs = 0L
        }
    }
}
