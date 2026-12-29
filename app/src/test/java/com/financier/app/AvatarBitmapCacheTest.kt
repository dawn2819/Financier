package com.financier.app

import android.graphics.Bitmap
import com.financier.app.common.AvatarBitmapCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AvatarBitmapCacheTest {

    @Test
    fun calculateInSampleSize_downsamplesOversizedImagesByPowerOfTwo() {
        assertEquals(8, AvatarBitmapCache.calculateInSampleSize(4000, 3000, 216, 216))
        assertEquals(2, AvatarBitmapCache.calculateInSampleSize(512, 512, 144, 144))
        assertEquals(1, AvatarBitmapCache.calculateInSampleSize(128, 128, 216, 216))
        assertEquals(1, AvatarBitmapCache.calculateInSampleSize(0, 0, 144, 144))
    }

    @Test
    fun loadOrDecode_cachesBitmapAndInvalidatesCleanly() {
        AvatarBitmapCache.clear()
        val tempFile = File.createTempFile("avatar_cache_test", ".jpg")
        try {
            val source = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888)
            FileOutputStream(tempFile).use { out ->
                source.compress(Bitmap.CompressFormat.JPEG, 90, out)
            }
            source.recycle()

            assertNull(AvatarBitmapCache.getCached(tempFile, 144))

            val first = AvatarBitmapCache.loadOrDecode(tempFile, 144)
            assertNotNull(first)
            assertTrue(first!!.width <= 256)
            assertTrue(first.height <= 256)

            val hit = AvatarBitmapCache.getCached(tempFile, 144)
            assertSame(first, hit)

            AvatarBitmapCache.invalidatePath(tempFile.absolutePath)
            assertNull(AvatarBitmapCache.getCached(tempFile, 144))
        } finally {
            AvatarBitmapCache.clear()
            tempFile.delete()
        }
    }
}
