/*
 * Copyright 2026, Lawnchair
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package app.lawnchair.icons.mono

import android.content.ComponentName
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.os.Process
import android.platform.uiautomatorhelpers.DeviceHelpers.context
import android.util.DisplayMetrics
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SmallTest
import com.android.launcher3.icons.BaseIconFactory
import com.android.launcher3.icons.BitmapInfo
import com.android.launcher3.icons.SourceHint
import com.android.launcher3.icons.ThemedBitmap
import com.android.launcher3.icons.cache.LauncherActivityCachingLogic
import com.android.launcher3.icons.mono.MonoIconThemeControllerTest.Companion.ensureBitmapSerializationSupported
import com.android.launcher3.icons.mono.MonoThemedBitmap
import com.android.launcher3.util.ComponentKey
import com.google.common.truth.Truth.assertThat
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@SmallTest
@RunWith(AndroidJUnit4::class)
class LawnchairMonoIconThemeControllerTest {

    private val iconFactory = BaseIconFactory(context, DisplayMetrics.DENSITY_MEDIUM, 48)
    private val forced = LawnchairMonoIconThemeController(shouldForceThemeIcon = true)
    private val notForced = LawnchairMonoIconThemeController(shouldForceThemeIcon = false)

    @Before
    fun setUp() {
        // Mask generation and serialization use ALPHA_8 pixel buffers.
        ensureBitmapSerializationSupported()
    }

    @Test
    fun `native monochrome icon is themed with or without forcing`() {
        val icon = adaptive(ColorDrawable(Color.BLUE), ColorDrawable(Color.WHITE), monochrome = glyph())

        assertThat(notForced.themed(icon)).isNotNull()
        assertThat(forced.themed(icon)).isNotNull()
    }

    @Test
    fun `native monochrome is preferred over generation`() {
        val icon = adaptive(ColorDrawable(Color.BLUE), ColorDrawable(Color.WHITE), monochrome = glyph())
        val info = iconFactory.createBadgedIconBitmap(icon)

        val native = notForced.createThemedBitmap(icon, info, iconFactory)!!
        val withForce = forced.createThemedBitmap(icon, info, iconFactory)!!

        assertThat(withForce.serialize()).isEqualTo(native.serialize())
    }

    @Test
    fun `adaptive icon without monochrome is only themed when forced`() {
        val icon = adaptive(ColorDrawable(Color.BLUE), glyph(), monochrome = null)

        assertThat(notForced.themed(icon)).isNull()
        val themed = forced.themed(icon)
        assertThat(themed).isInstanceOf(MonoThemedBitmap::class.java)
        assertThat(themed!!.serialize().any { it != 0.toByte() }).isTrue()
    }

    @Test
    fun `file drawables are not generated`() {
        val icon = adaptive(ColorDrawable(Color.BLUE), glyph(), monochrome = null)
        val info = iconFactory.createBadgedIconBitmap(icon)
        val hint = SourceHint(
            key = ComponentKey(ComponentName("a", "a"), Process.myUserHandle()),
            logic = LauncherActivityCachingLogic,
            isFileDrawable = true,
        )

        assertThat(forced.createThemedBitmap(icon, info, iconFactory, hint)).isNull()
    }

    @Test
    fun `legacy bitmap icon is themed when forced`() {
        val legacy = BitmapDrawable(context.resources, legacyBitmap())
        val info = iconFactory.createBadgedIconBitmap(legacy)

        val themed = forced.createThemedBitmapForNonAdaptive(legacy, info, iconFactory, null)
        assertThat(themed).isInstanceOf(MonoThemedBitmap::class.java)
        // The red plate is removed, only the ring remains: far less coverage than the icon.
        val iconPixels = IntArray(info.icon.width * info.icon.height)
        info.icon.getPixels(iconPixels, 0, info.icon.width, 0, 0, info.icon.width, info.icon.height)
        val iconCoverage = iconPixels.count { Color.alpha(it) > 128 }
        val maskCoverage = themed!!.serialize().count { (it.toInt() and 0xFF) > 128 }
        assertThat(maskCoverage).isGreaterThan(0)
        assertThat(maskCoverage.toFloat()).isLessThan(iconCoverage * 0.7f)
        assertThat(notForced.createThemedBitmapForNonAdaptive(legacy, info, iconFactory, null))
            .isNull()
    }

    @Test
    fun `transparent icon yields an empty mask`() {
        val icon = adaptive(ColorDrawable(Color.TRANSPARENT), ColorDrawable(Color.TRANSPARENT), null)

        val themed = forced.themed(icon)!!

        assertThat(themed.serialize().all { it == 0.toByte() }).isTrue()
    }

    @Test
    fun `complex multicolor icon is not a solid silhouette`() {
        val icon = adaptive(null, BitmapDrawable(context.resources, multicolorBitmap()), null)

        assertNotSolid(forced.themed(icon)!!)
    }

    @Test
    fun `generated bitmap survives serialization`() {
        val icon = adaptive(ColorDrawable(Color.BLUE), glyph(), monochrome = null)
        val info = iconFactory.createBadgedIconBitmap(icon)
        val themed = forced.createThemedBitmap(icon, info, iconFactory)!!
        val hint = SourceHint(
            key = ComponentKey(ComponentName("a", "a"), Process.myUserHandle()),
            logic = LauncherActivityCachingLogic,
        )

        assertThat(forced.decode(themed.serialize(), info, iconFactory, hint))
            .isNotSameInstanceAs(ThemedBitmap.NOT_SUPPORTED)
    }

    private fun LawnchairMonoIconThemeController.themed(icon: AdaptiveIconDrawable): ThemedBitmap? =
        createThemedBitmap(icon, iconFactory.createBadgedIconBitmap(icon), iconFactory)

    private fun adaptive(bg: Drawable?, fg: Drawable?, monochrome: Drawable?) =
        AdaptiveIconDrawable(bg, fg, monochrome)

    /** White disc on transparent, as a foreground or monochrome layer. */
    private fun glyph(): Drawable {
        val bitmap = Bitmap.createBitmap(108, 108, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).drawCircle(54f, 54f, 20f, Paint().apply { color = Color.WHITE })
        return BitmapDrawable(context.resources, bitmap)
    }

    /** Opaque red square with a white ring: a typical pre-adaptive icon. */
    private fun legacyBitmap(): Bitmap {
        val bitmap = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.RED)
        val ring = Paint().apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 12f
        }
        canvas.drawCircle(48f, 48f, 24f, ring)
        return bitmap
    }

    /** Four coloured quadrants filling the whole layer. */
    private fun multicolorBitmap(): Bitmap {
        val bitmap = Bitmap.createBitmap(108, 108, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint()
        listOf(Color.RED, Color.YELLOW, Color.BLUE, Color.GREEN).forEachIndexed { i, c ->
            paint.color = c
            val x = (i % 2) * 54f
            val y = (i / 2) * 54f
            canvas.drawRect(x, y, x + 54f, y + 54f, paint)
        }
        return bitmap
    }

    private fun assertNotSolid(themed: ThemedBitmap) {
        val pixels = themed.serialize()
        val content = pixels.count { it != 0.toByte() }
        val solid = pixels.count { (it.toInt() and 0xFF) > 217 }
        assertThat(content).isGreaterThan(0)
        assertThat(solid.toFloat()).isLessThan(content * 0.85f)
    }
}
