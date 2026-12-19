package app.pocketmind.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.ParcelFileDescriptor
import app.pocketmind.llm.RgbImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.max

/** An image for the vision projector plus the label the prompt gives it (e.g. a timestamp or page). */
class Frame(val label: String, val image: RgbImage)

/**
 * Turns user media into RGB frames for Qwen3.5-2B's vision projector (llama.cpp mtmd):
 *  - images: decoded and downscaled (long side ≤ 768 px);
 *  - videos: frames sampled at 1 fps, keeping only scene changes when the clip is longer than
 *    the tier cap (4/16/32), each with its mm:ss timestamp (CORE §14);
 *  - PDFs: pages rendered with Android's PdfRenderer (document reader / OCR by the model);
 *  - camera: a captured preview bitmap.
 */
object MediaInput {
    const val MAX_SIDE = 768

    fun toRgb(src: Bitmap, maxSide: Int = MAX_SIDE): RgbImage {
        val scale = maxSide.toFloat() / max(src.width, src.height)
        val bmp = if (scale < 1f) Bitmap.createScaledBitmap(src, (src.width * scale).toInt().coerceAtLeast(1), (src.height * scale).toInt().coerceAtLeast(1), true) else src
        val w = bmp.width; val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        val rgb = ByteArray(w * h * 3)
        for (i in px.indices) {
            val c = px[i]
            rgb[i * 3] = Color.red(c).toByte(); rgb[i * 3 + 1] = Color.green(c).toByte(); rgb[i * 3 + 2] = Color.blue(c).toByte()
        }
        return RgbImage(w, h, rgb)
    }

    suspend fun image(context: Context, uri: Uri): Frame? = withContext(Dispatchers.IO) {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
        var sample = 1
        while (max(opts.outWidth, opts.outHeight) / (sample * 2) >= MAX_SIDE) sample *= 2
        val bmp = context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: return@withContext null
        Frame("image", toRgb(bmp))
    }

    fun bitmap(bmp: Bitmap, label: String = "camera") = Frame(label, toRgb(bmp))

    private fun mmss(ms: Long) = "%02d:%02d".format(ms / 60000, (ms / 1000) % 60)

    /** Small grey thumbnail used to detect scene changes. */
    private fun signature(b: Bitmap): IntArray {
        val s = Bitmap.createScaledBitmap(b, 16, 16, true)
        return IntArray(256) { i -> val c = s.getPixel(i % 16, i / 16); (Color.red(c) + Color.green(c) + Color.blue(c)) / 3 }
    }

    data class VideoSample(val frames: List<Frame>, val durationMs: Long, val coverage: String)

    suspend fun video(context: Context, uri: Uri, maxFrames: Int): VideoSample = withContext(Dispatchers.IO) {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(context, uri)
            val dur = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val seconds = (dur / 1000).coerceAtLeast(1)
            // 1 fps candidates (thinned for long clips), then keep scene changes up to the cap
            val step = max(1000L, (dur / 240).coerceAtLeast(1000L))
            val cands = mutableListOf<Pair<Long, Bitmap>>()
            var t = 0L
            while (t <= dur && cands.size < 240) {
                r.getFrameAtTime(t * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let { cands += t to it }
                t += step
            }
            val keep = if (cands.size <= maxFrames) cands else {
                val sigs = cands.map { signature(it.second) }
                val diffs = sigs.indices.map { i -> if (i == 0) Int.MAX_VALUE else sigs[i].indices.sumOf { abs(sigs[i][it] - sigs[i - 1][it]) } }
                val chosen = diffs.indices.sortedByDescending { diffs[it] }.take(maxFrames).sorted()
                chosen.map { cands[it] }
            }
            val frames = keep.map { (ms, b) -> Frame(mmss(ms), toRgb(b, 512)) }
            val coverage = "analysed ${frames.size} frames sampled from ${cands.size} one-per-${step / 1000}s candidates" +
                (if (cands.size > maxFrames) " (scene changes kept)" else "") + ", 00:00 to ${mmss(dur)} of a ${seconds}s clip"
            VideoSample(frames, dur, coverage)
        } finally { runCatching { r.release() } }
    }

    suspend fun pdfPages(context: Context, uri: Uri, maxPages: Int): Pair<List<Frame>, Int> = withContext(Dispatchers.IO) {
        val pfd: ParcelFileDescriptor = context.contentResolver.openFileDescriptor(uri, "r") ?: return@withContext emptyList<Frame>() to 0
        pfd.use {
            PdfRenderer(it).use { pdf ->
                val n = pdf.pageCount
                val frames = (0 until minOf(n, maxPages)).map { i ->
                    pdf.openPage(i).use { page ->
                        val scale = 1024f / max(page.width, page.height)
                        val bmp = Bitmap.createBitmap((page.width * scale).toInt().coerceAtLeast(1), (page.height * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                        bmp.eraseColor(Color.WHITE)
                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        Frame("page ${i + 1}", toRgb(bmp, 1024))
                    }
                }
                frames to n
            }
        }
    }
}
