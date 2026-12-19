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

import android.annotation.TargetApi
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.InsetDrawable
import android.os.Build
import androidx.annotation.WorkerThread
import app.lawnchair.icons.CustomAdaptiveIconDrawable
import com.android.launcher3.icons.BaseIconFactory
import com.android.launcher3.icons.BitmapInfo
import com.android.launcher3.icons.IconNormalizer
import com.android.launcher3.icons.IconNormalizer.ICON_VISIBLE_AREA_FACTOR
import com.android.launcher3.icons.IconThemeController
import com.android.launcher3.icons.SourceHint
import com.android.launcher3.icons.ThemedBitmap
import com.android.launcher3.icons.mono.MonoIconThemeController
import com.android.launcher3.icons.mono.MonoThemedBitmap
import com.android.launcher3.icons.mono.ThemedIconDrawable
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Themed icon controller used by Lawnchair.
 *
 * Native `<monochrome>` layers are always handled by the AOSP [MonoIconThemeController]. When
 * [shouldForceThemeIcon] is set, icons without one get a mask from [MonochromeMaskGenerator]. The
 * mask is stored as a regular [MonoThemedBitmap], so caching, colours, shape clipping, sizing and
 * padding are identical to native themed icons.
 *
 * Generation runs wherever [BaseIconFactory.createBadgedIconBitmap] runs, which is the icon
 * cache worker thread, never the UI thread.
 *
 * @param skipGeneration returns true for icons that must keep their original look even when
 *   forced, such as icons the user picked manually
 */
@TargetApi(Build.VERSION_CODES.TIRAMISU)
class LawnchairMonoIconThemeController(
    val shouldForceThemeIcon: Boolean,
    private val colorProvider: (Context) -> IntArray = ThemedIconDrawable.Companion::getColors,
    private val skipGeneration: (SourceHint) -> Boolean = { false },
) : IconThemeController {

    private val delegate = MonoIconThemeController(
        shouldForceThemeIcon = false,
        colorProvider = colorProvider,
    )

    override val themeID: String get() = delegate.themeID

    override fun createThemedBitmap(
        icon: AdaptiveIconDrawable,
        info: BitmapInfo,
        factory: BaseIconFactory,
        sourceHint: SourceHint?,
    ): ThemedBitmap? {
        delegate.createThemedBitmap(icon, info, factory, sourceHint)?.let { return it }
        if (!canGenerate(sourceHint)) return null
        return generateThemedBitmap(icon, info, factory)
    }

    /**
     * Creates a generated themed bitmap for a drawable that [BaseIconFactory] did not wrap into an
     * adaptive icon (legacy icons with wrapping disabled, icon pack bitmaps).
     */
    @WorkerThread
    fun createThemedBitmapForNonAdaptive(
        icon: Drawable,
        info: BitmapInfo,
        factory: BaseIconFactory,
        sourceHint: SourceHint?,
    ): ThemedBitmap? {
        if (!canGenerate(sourceHint)) return null
        val scale = IconNormalizer(factory.iconBitmapSize).getScale(icon) *
            BaseIconFactory.LEGACY_ICON_SCALE
        val inset = (1f - scale) / 2f
        val wrapped = CustomAdaptiveIconDrawable(
            ColorDrawable(Color.TRANSPARENT),
            InsetDrawable(icon, inset),
        )
        return generateThemedBitmap(wrapped, info, factory)
    }

    override fun decode(
        data: ByteArray,
        info: BitmapInfo,
        factory: BaseIconFactory,
        sourceHint: SourceHint,
    ): ThemedBitmap = delegate.decode(data, info, factory, sourceHint)

    override fun createThemedAdaptiveIcon(
        context: Context,
        originalIcon: AdaptiveIconDrawable,
        info: BitmapInfo?,
    ): AdaptiveIconDrawable = delegate.createThemedAdaptiveIcon(context, originalIcon, info)

    // User-provided file drawables (e.g. contact photo shortcuts) make poor masks; AOSP skips
    // them as well.
    private fun canGenerate(sourceHint: SourceHint?) =
        shouldForceThemeIcon &&
            sourceHint?.isFileDrawable != true &&
            (sourceHint == null || !skipGeneration(sourceHint))

    @WorkerThread
    private fun generateThemedBitmap(
        icon: AdaptiveIconDrawable,
        info: BitmapInfo,
        factory: BaseIconFactory,
    ): ThemedBitmap? {
        val iconSize = max(info.icon.width, 1)
        // Same canvas as AOSP MonochromeIconFactory: the full adaptive icon viewport.
        val extra = AdaptiveIconDrawable.getExtraInsetFraction()
        val size = max((iconSize * 2 / (1 + 2 * extra)).roundToInt(), 1)

        val foreground = rasterize(icon.foreground, size) ?: IntArray(size * size)
        val background = rasterize(icon.background, size)
        val mask = MonochromeMaskGenerator.generate(foreground, background, size)

        val maskBitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ALPHA_8)
        maskBitmap.copyPixelsFromBuffer(ByteBuffer.wrap(mask))

        val mono = MonoIconThemeController.ClippedMonoDrawable(
            AlphaMaskDrawable(maskBitmap),
            factory.getShapePath(icon, Rect(0, 0, iconSize, iconSize)),
        )
        val result = MonoThemedBitmap(
            factory.createIconBitmap(mono, ICON_VISIBLE_AREA_FACTOR, BaseIconFactory.MODE_ALPHA),
            factory.whiteShadowLayer,
            colorProvider,
        )
        maskBitmap.recycle()
        return result
    }

    private fun rasterize(drawable: Drawable?, size: Int): IntArray? {
        drawable ?: return null
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val oldBounds = Rect(drawable.bounds)
        drawable.setBounds(0, 0, size, size)
        drawable.draw(Canvas(bitmap))
        drawable.bounds = oldBounds
        val pixels = IntArray(size * size)
        bitmap.getPixels(pixels, 0, size, 0, 0, size, size)
        bitmap.recycle()
        return pixels
    }

    private class AlphaMaskDrawable(private val mask: Bitmap) : Drawable() {
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply { color = Color.WHITE }
        private val src = Rect(0, 0, mask.width, mask.height)

        override fun draw(canvas: Canvas) {
            canvas.drawBitmap(mask, src, bounds, paint)
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }
}
