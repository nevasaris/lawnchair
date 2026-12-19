package app.lawnchair.icons

import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.drawable.Drawable

/**
 * A bitmap icon that also carries themed art, used like an adaptive icon's monochrome layer: the
 * bitmap is drawn where icons keep their colours, [monochrome] only where themed icons are shown.
 */
class MonochromeBitmapDrawable(
    res: Resources,
    bitmap: Bitmap,
    isFromIconPack: Boolean,
    val monochrome: Drawable,
) : ExtendedBitmapDrawable(res, bitmap, isFromIconPack)
