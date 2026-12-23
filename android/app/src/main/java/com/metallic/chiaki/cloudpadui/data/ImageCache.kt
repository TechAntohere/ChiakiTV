package com.metallic.chiaki.cloudpadui.data

import android.content.Context
import coil.request.CachePolicy
import coil.request.ImageRequest

/**
 * A URL may change after a catalog refresh; the identity of the game's art does not.
 * Explicit decode dimensions matter here: a manually-built Coil request otherwise
 * decodes at source size before Compose knows the destination size, causing large
 * bitmap allocations and visible GC/upload stalls while navigating.
 */
fun stableImageRequest(
    context: Context,
    url: String,
    stableKey: String,
    // tiles are 130-185 dp; at the 1280-dp design scale that is <= ~370 px even on the Tab S9
    width: Int = 384,
    height: Int = 384
): ImageRequest =
    ImageRequest.Builder(context)
        .data(url)
        .size(width, height)
        .memoryCacheKey(stableKey)
        .diskCacheKey(stableKey)
        .memoryCachePolicy(CachePolicy.ENABLED)
        .diskCachePolicy(CachePolicy.ENABLED)
        .networkCachePolicy(CachePolicy.ENABLED)
        .crossfade(false)
        .build()

/**
 * Crops a logo to its visible pixels. Store logos often carry wide transparent margins (Fortnite's): fitted to a corner,
 * the image sat there but its ink showed up mid-box.
 */
object TrimTransparent : coil.transform.Transformation {
    override val cacheKey = "trimTransparent"
    override suspend fun transform(input: android.graphics.Bitmap, size: coil.size.Size): android.graphics.Bitmap {
        val w = input.width; val h = input.height
        if (!input.hasAlpha() || w == 0 || h == 0) return input
        val px = IntArray(w * h)
        input.getPixels(px, 0, w, 0, 0, w, h)
        var l = w; var t = h; var r = -1; var b = -1
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                if ((px[row + x] ushr 24) > 8) {
                    if (x < l) l = x
                    if (x > r) r = x
                    if (y < t) t = y
                    b = y
                }
            }
        }
        if (r < 0) return input   // nothing visible: leave it
        if (l == 0 && t == 0 && r == w - 1 && b == h - 1) return input
        return android.graphics.Bitmap.createBitmap(input, l, t, r - l + 1, b - t + 1)
    }
}
