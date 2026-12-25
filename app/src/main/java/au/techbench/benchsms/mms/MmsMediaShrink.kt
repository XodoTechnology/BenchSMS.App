package au.techbench.benchsms.mms

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Shrinks MMS media parts to fit the carrier PDU budget. Images are
 * decoded, downscaled and recompressed as JPEG; videos are replaced by a
 * poster frame (real transcoding is not feasible on-device). Returns null
 * when the parts still exceed the budget after the most aggressive pass.
 */
object MmsMediaShrink {

    // MmsService refuses to read a PDU larger than the carrier's
    // maxMessageSize (2MB on Telstra) -- keep margin for part headers.
    const val PART_BUDGET = 1_900_000

    private const val MAX_DIM = 1280

    // (max dimension, jpeg quality) per pass, escalating
    private val PASSES = listOf(1280 to 80, 960 to 60, 640 to 45)

    fun fits(parts: List<MmsComposer.Part>) =
        parts.sumOf { it.data.size } <= PART_BUDGET

    fun shrink(ctx: Context, parts: List<MmsComposer.Part>): List<MmsComposer.Part>? {
        if (fits(parts)) return parts
        val out = parts.toMutableList()
        val orig = parts.map { it.data }
        for ((dim, q) in PASSES) {
            for (i in out.indices) {
                if (fits(out)) return out
                val c = shrinkOne(ctx, out[i], orig[i], dim, q) ?: continue
                if (c.data.size < out[i].data.size) out[i] = c
            }
        }
        return if (fits(out)) out else null
    }

    private fun shrinkOne(
        ctx: Context, p: MmsComposer.Part, orig: ByteArray, dim: Int, q: Int
    ): MmsComposer.Part? {
        val mime = p.contentType.lowercase()
        return when {
            mime.startsWith("image/") ->
                compressImage(orig, dim, q)?.let { jpgName(p.name)?.let { n ->
                    MmsComposer.Part("image/jpeg", n, it) } }
            mime.startsWith("video/") ->
                // Already a poster frame from an earlier pass? Then it is
                // image/jpeg now and handled by the image branch above.
                videoPoster(ctx, orig)?.let { bytes ->
                    MmsComposer.Part("image/jpeg", jpgName(p.name) ?: "video_preview.jpg", bytes)
                }
            else -> null
        }
    }

    private fun jpgName(name: String): String? {
        val base = name.substringBeforeLast('.').ifBlank { "media" }
        return "$base.jpg"
    }

    private fun compressImage(data: ByteArray, maxDim: Int, quality: Int): ByteArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxDim ||
            bounds.outHeight / (sample * 2) >= maxDim
        ) sample *= 2

        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bmp = BitmapFactory.decodeByteArray(data, 0, data.size, opts) ?: return null
        val scaled = scaleTo(bmp, maxDim)
        val bos = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, quality, bos)
        if (scaled != bmp) scaled.recycle()
        bmp.recycle()
        return bos.toByteArray()
    }

    private fun scaleTo(bmp: Bitmap, maxDim: Int): Bitmap {
        val longest = maxOf(bmp.width, bmp.height)
        if (longest <= maxDim) return bmp
        val s = maxDim.toFloat() / longest
        return Bitmap.createScaledBitmap(
            bmp,
            (bmp.width * s).toInt().coerceAtLeast(1),
            (bmp.height * s).toInt().coerceAtLeast(1),
            true
        )
    }

    private fun videoPoster(ctx: Context, data: ByteArray): ByteArray? {
        val f = File(ctx.cacheDir, "mms/tmp_${System.nanoTime()}.video")
        return try {
            f.writeBytes(data)
            val mmr = MediaMetadataRetriever()
            try {
                mmr.setDataSource(f.absolutePath)
                val frame = mmr.getFrameAtTime(0) ?: return null
                val scaled = scaleTo(frame, MAX_DIM)
                val bos = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, 80, bos)
                if (scaled != frame) scaled.recycle()
                frame.recycle()
                bos.toByteArray()
            } finally {
                mmr.release()
            }
        } catch (e: Exception) {
            null
        } finally {
            f.delete()
        }
    }
}
