package app.muse.devicebridge

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import java.io.ByteArrayOutputStream

/**
 * Screenshot provider.
 *   1. shell `screencap -p` (Shizuku / root / plain sh) — preferred, no UI.
 *   2. MediaProjection (user must start it once from the main screen) — fallback.
 *
 * Every screenshot reports which source produced it.
 */
object ScreenshotHelper {

    private const val TAG = "ScreenshotHelper"

    enum class Source { SHIZUKU, ROOT, SHELL, MEDIA_PROJECTION }

    data class Shot(val png: ByteArray, val source: Source, val width: Int, val height: Int)

    @Volatile
    private var mediaProjection: MediaProjection? = null

    @Volatile
    private var imageReader: ImageReader? = null

    @Volatile
    private var virtualDisplay: VirtualDisplay? = null

    @Volatile
    private var captureSize: Pair<Int, Int>? = null

    /** Reason the last startMediaProjection() call failed, if any. */
    @Volatile
    var lastError: String? = null
        private set

    fun isMediaProjectionActive(): Boolean = mediaProjection != null

    fun createScreenCaptureIntent(context: Context): Intent {
        val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        return mgr.createScreenCaptureIntent()
    }

    /**
     * Start MediaProjection from a granted capture intent.
     * Returns true only if the VirtualDisplay was created and the projection
     * is live. On failure returns false and records the reason in [lastError]
     * (callers must not report success when this returns false).
     */
    fun startMediaProjection(context: Context, resultCode: Int, data: Intent): Boolean {
        stopMediaProjection()
        lastError = null
        return try {
            val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val projection = mgr.getMediaProjection(resultCode, data)
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            val w = metrics.widthPixels
            val h = metrics.heightPixels
            val density = metrics.densityDpi
            val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
            val display = projection.createVirtualDisplay(
                "BridgeCapture", w, h, density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.surface, null, null
            )
            mediaProjection = projection
            imageReader = reader
            virtualDisplay = display
            captureSize = w to h
            Log.i(TAG, "MediaProjection started ${w}x$h")
            true
        } catch (e: Exception) {
            Log.e(TAG, "startMediaProjection failed", e)
            lastError = e.message ?: e.javaClass.simpleName
            stopMediaProjection()
            false
        }
    }

    fun stopMediaProjection() {
        try { virtualDisplay?.release() } catch (_: Exception) { }
        try { imageReader?.close() } catch (_: Exception) { }
        try { mediaProjection?.stop() } catch (_: Exception) { }
        virtualDisplay = null
        imageReader = null
        mediaProjection = null
        captureSize = null
    }

    /** Take a screenshot. Tries shell first, then MediaProjection. */
    fun take(): Shot? {
        val shell = ShellRunner.screencapBytes()
        if (shell != null) {
            val (bytes, tier) = shell
            val source = when (tier) {
                ShellRunner.Tier.SHIZUKU -> Source.SHIZUKU
                ShellRunner.Tier.SU -> Source.ROOT
                ShellRunner.Tier.SH -> Source.SHELL
            }
            val size = pngSize(bytes) ?: (0 to 0)
            return Shot(bytes, source, size.first, size.second)
        }
        return takeViaMediaProjection()
    }

    private fun takeViaMediaProjection(): Shot? {
        val reader = imageReader ?: return null
        val size = captureSize ?: return null
        return try {
            val image = reader.acquireLatestImage() ?: return null
            try {
                val planes = image.planes
                val buffer = planes[0].buffer
                val pixelStride = planes[0].pixelStride
                val rowStride = planes[0].rowStride
                val rowPadding = rowStride - pixelStride * size.first
                val bitmap = Bitmap.createBitmap(
                    size.first + rowPadding / pixelStride, size.second,
                    Bitmap.Config.ARGB_8888
                )
                bitmap.copyPixelsFromBuffer(buffer)
                val cropped = Bitmap.createBitmap(bitmap, 0, 0, size.first, size.second)
                val out = ByteArrayOutputStream()
                cropped.compress(Bitmap.CompressFormat.PNG, 100, out)
                bitmap.recycle()
                if (cropped != bitmap) cropped.recycle()
                Shot(out.toByteArray(), Source.MEDIA_PROJECTION, size.first, size.second)
            } finally {
                image.close()
            }
        } catch (e: Exception) {
            Log.w(TAG, "MediaProjection shot failed: ${e.message}")
            null
        }
    }

    /** Read PNG width/height from the IHDR chunk without decoding. */
    private fun pngSize(bytes: ByteArray): Pair<Int, Int>? {
        return try {
            if (bytes.size < 33) return null
            // PNG signature (8) + IHDR length (4) + "IHDR" (4) + width (4) + height (4)
            if (bytes[12] != 'I'.code.toByte() || bytes[13] != 'H'.code.toByte()) return null
            val w = ((bytes[16].toInt() and 0xFF) shl 24) or ((bytes[17].toInt() and 0xFF) shl 16) or
                ((bytes[18].toInt() and 0xFF) shl 8) or (bytes[19].toInt() and 0xFF)
            val h = ((bytes[20].toInt() and 0xFF) shl 24) or ((bytes[21].toInt() and 0xFF) shl 16) or
                ((bytes[22].toInt() and 0xFF) shl 8) or (bytes[23].toInt() and 0xFF)
            w to h
        } catch (_: Exception) {
            null
        }
    }

}