// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.contactswriter

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

/**
 * Downscales contact photo bytes to fit ContactsContract's inline
 * `Photo.PHOTO` BLOB column. Plan §8 / §12.5 — the inline column
 * accepts ≤ ~96KB; larger payloads either silently fail at the
 * provider or land in `RawContacts.DisplayPhoto` via an output stream
 * (the latter is deferred to the complete version).
 *
 * Strategy:
 *   1. If the input is already under the byte cap, pass through.
 *   2. Otherwise decode the bitmap, re-encode as JPEG at decreasing
 *      quality until the bytes fit OR quality bottoms out.
 *   3. If a single re-encode pass still doesn't fit, halve the
 *      dimensions and try again.
 *   4. Last-resort: drop the photo (return null) — better no thumbnail
 *      than a write that breaks the whole RawContact apply.
 *
 * Pure side-effect-free function; tests can run under Robolectric
 * (BitmapFactory has a Robolectric shadow). The current production
 * path tolerates either Robolectric or device execution.
 */
object PhotoDownscaler {

    /** ContactsContract's documented soft cap for the inline Photo column. */
    const val MAX_INLINE_PHOTO_BYTES = 96 * 1024

    /** Bottom of the JPEG quality slide before we resort to dimension halving. */
    private const val MIN_JPEG_QUALITY = 40

    /** Lowest dimension we'll downscale to before giving up. */
    private const val MIN_DIMENSION = 64

    /**
     * @return bytes ≤ [MAX_INLINE_PHOTO_BYTES] suitable for the inline
     *         Photo column, or null if the bitmap couldn't be decoded
     *         OR couldn't be compressed small enough.
     */
    fun downscale(bytes: ByteArray): ByteArray? {
        if (bytes.isEmpty()) return null
        if (bytes.size <= MAX_INLINE_PHOTO_BYTES) return bytes

        val original = decodeBounded(bytes) ?: return null
        return try {
            tryFit(original)
        } finally {
            if (!original.isRecycled) original.recycle()
        }
    }

    /** The longest side a photo is decoded at; no screen shows a contact photo larger. */
    private const val MAX_DECODE_DIMENSION = 2048

    /**
     * Decodes [bytes] at no more than [maxDimension] px on the longest side, or null when they
     * are no image. The size is read from the header first and the decoder samples a larger
     * image down as it reads: a photo from the server is untrusted, and a file of a few
     * kilobytes can declare a bitmap of gigabytes (review 2026-12-24). An image that still does
     * not fit in memory gives no photo instead of ending the sync.
     */
    internal fun decodeBounded(bytes: ByteArray, maxDimension: Int = MAX_DECODE_DIMENSION): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > maxDimension) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        return try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        } catch (_: OutOfMemoryError) {
            null
        }
    }

    /** The box Proton's client fits a contact photo to: `[V]` WebClients `CONTACT_IMG_SIZE`. */
    const val PROTON_PHOTO_SIZE = 180

    private const val FULL_QUALITY = 100

    /**
     * The photo as Proton's own client sends it (ADR-0017, 2026-10-15): fitted to
     * [PROTON_PHOTO_SIZE] px and encoded as JPEG at full quality. A JPEG already that small is
     * returned as it is, so a photo that came from Proton is never re-encoded. Null when the
     * bytes are no image.
     */
    fun fitForProton(bytes: ByteArray): ByteArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val small = bounds.outWidth <= PROTON_PHOTO_SIZE && bounds.outHeight <= PROTON_PHOTO_SIZE
        if (small && bounds.outMimeType == "image/jpeg") return bytes
        val original = decodeBounded(bytes) ?: return null
        val fitted = fit(original)
        return ByteArrayOutputStream().use { out ->
            fitted.compress(Bitmap.CompressFormat.JPEG, FULL_QUALITY, out)
            if (fitted !== original) fitted.recycle()
            original.recycle()
            out.toByteArray()
        }
    }

    /** Halves while more than twice too big, then scales to the box: a smooth result, as the web client's. */
    private fun fit(original: Bitmap): Bitmap {
        var bitmap = original
        while (maxOf(bitmap.width, bitmap.height) > 2 * PROTON_PHOTO_SIZE) {
            val half = Bitmap.createScaledBitmap(bitmap, bitmap.width / 2, bitmap.height / 2, true)
            if (bitmap !== original) bitmap.recycle()
            bitmap = half
        }
        val scale = PROTON_PHOTO_SIZE.toDouble() / maxOf(bitmap.width, bitmap.height)
        if (scale >= 1.0) return bitmap
        val width = (bitmap.width * scale).roundToInt().coerceAtLeast(1)
        val height = (bitmap.height * scale).roundToInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(bitmap, width, height, true)
        if (bitmap !== original) bitmap.recycle()
        return scaled
    }

    private fun tryFit(original: Bitmap): ByteArray? {
        var width = original.width
        var height = original.height
        var bitmap = original

        while (true) {
            // Slide quality down from 90 to MIN_JPEG_QUALITY in 10-point steps.
            for (quality in 90 downTo MIN_JPEG_QUALITY step 10) {
                val out = ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
                val candidate = out.toByteArray()
                if (candidate.size <= MAX_INLINE_PHOTO_BYTES) return candidate
            }
            // Halve dimensions and try again.
            width /= 2
            height /= 2
            if (width < MIN_DIMENSION || height < MIN_DIMENSION) return null
            val scaled = Bitmap.createScaledBitmap(bitmap, width, height, /* filter */ true)
            if (bitmap !== original && !bitmap.isRecycled) bitmap.recycle()
            bitmap = scaled
        }
    }
}
