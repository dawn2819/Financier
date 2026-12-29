package com.financier.app.common

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.widget.ImageView
import androidx.annotation.DrawableRes
import androidx.collection.LruCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

/**
 * Memory-bounded LruCache for avatar bitmaps decoded at exact view dimensions and RGB_565 config,
 * preventing repeated Main-Thread / disk decodes across Dashboard and Profile tab transitions.
 */
object AvatarBitmapCache {

    private const val MAX_CACHE_BYTES = 2 * 1024 * 1024 // 2 MiB ceiling
    private const val MIN_TARGET_PX = 48

    private val cache = object : LruCache<String, Bitmap>(MAX_CACHE_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int =
            value.allocationByteCount.coerceAtLeast(1)
    }

    fun dpToTargetPx(context: Context, dp: Int): Int {
        val density = context.resources.displayMetrics.density.coerceAtLeast(1f)
        return (dp * density).roundToInt().coerceAtLeast(MIN_TARGET_PX)
    }

    fun bindAvatar(
        imageView: ImageView,
        avatarPath: String?,
        sizeDp: Int,
        @DrawableRes fallbackRes: Int,
        scope: CoroutineScope
    ) {
        if (avatarPath.isNullOrBlank()) {
            imageView.setImageResource(fallbackRes)
            return
        }
        val file = File(avatarPath)
        val targetPx = dpToTargetPx(imageView.context, sizeDp)
        getCached(file, targetPx)?.let { cached ->
            imageView.setImageBitmap(cached)
            return
        }
        val expectedPath = file.absolutePath
        imageView.tag = expectedPath
        scope.launch(Dispatchers.IO) {
            val bitmap = runCatching { loadOrDecode(file, targetPx) }.getOrNull()
            withContext(Dispatchers.Main) {
                if (imageView.tag != expectedPath) return@withContext
                if (bitmap != null) {
                    imageView.setImageBitmap(bitmap)
                } else {
                    imageView.setImageResource(fallbackRes)
                }
            }
        }
    }

    fun getCached(file: File, targetSizePx: Int): Bitmap? {
        if (!file.exists()) return null
        val key = buildCacheKey(file, targetSizePx.coerceAtLeast(MIN_TARGET_PX))
        val cached = cache.get(key) ?: return null
        return if (cached.isRecycled) {
            cache.remove(key)
            null
        } else {
            cached
        }
    }

    fun loadOrDecode(file: File, targetSizePx: Int): Bitmap? {
        if (!file.exists()) return null
        val normalizedTarget = targetSizePx.coerceAtLeast(MIN_TARGET_PX)
        getCached(file, normalizedTarget)?.let { return it }

        return ScreenPerfTracker.traceSection("AvatarBitmapCache.decode") {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            val srcW = bounds.outWidth
            val srcH = bounds.outHeight
            if (srcW <= 0 || srcH <= 0) return@traceSection null

            val sampleSize = calculateInSampleSize(srcW, srcH, normalizedTarget, normalizedTarget)
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                // Avatar files are opaque JPEGs; RGB_565 uses 2 bytes/pixel instead of 4 bytes/pixel.
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            val decoded = BitmapFactory.decodeFile(file.absolutePath, decodeOpts) ?: return@traceSection null
            val key = buildCacheKey(file, normalizedTarget)
            cache.put(key, decoded)
            decoded
        }
    }

    fun invalidatePath(path: String?) {
        if (path.isNullOrBlank()) return
        val prefix = "$path|"
        val snapshot = cache.snapshot()
        for (key in snapshot.keys) {
            if (key.startsWith(prefix)) {
                cache.remove(key)
            }
        }
    }

    fun clear() {
        cache.evictAll()
    }

    fun calculateInSampleSize(
        srcWidth: Int,
        srcHeight: Int,
        reqWidth: Int,
        reqHeight: Int
    ): Int {
        if (srcWidth <= 0 || srcHeight <= 0 || reqWidth <= 0 || reqHeight <= 0) return 1
        var inSampleSize = 1
        if (srcHeight > reqHeight || srcWidth > reqWidth) {
            val halfHeight = srcHeight / 2
            val halfWidth = srcWidth / 2
            while ((halfHeight / inSampleSize) >= reqHeight && (halfWidth / inSampleSize) >= reqWidth) {
                inSampleSize *= 2
            }
        }
        return inSampleSize
    }

    internal fun buildCacheKey(file: File, targetSizePx: Int): String =
        "${file.absolutePath}|${file.lastModified()}|$targetSizePx"
}
