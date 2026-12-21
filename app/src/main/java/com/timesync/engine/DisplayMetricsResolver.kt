package com.timesync.engine

import android.content.Context
import android.graphics.Point
import android.graphics.Rect
import android.os.Build
import android.view.WindowInsets
import android.view.WindowManager

data class ActiveViewport(
    val widthPx: Int,
    val heightPx: Int,
    val densityDpi: Int,
    val insetLeftPx: Int = 0,
    val insetTopPx: Int = 0
)

object DisplayMetricsResolver {
    fun resolve(context: Context): ActiveViewport {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val dm = context.resources.displayMetrics
        val dpi = dm.densityDpi.coerceAtLeast(1)

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = wm.currentWindowMetrics
            val bounds: Rect = metrics.bounds
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            )
            ActiveViewport(
                widthPx = bounds.width().coerceAtLeast(1),
                heightPx = bounds.height().coerceAtLeast(1),
                densityDpi = dpi,
                insetLeftPx = insets.left,
                insetTopPx = insets.top
            )
        } else {
            @Suppress("DEPRECATION")
            val display = wm.defaultDisplay
            val outSize = Point()
            @Suppress("DEPRECATION")
            display?.getRealSize(outSize)
            val w = if (outSize.x > 0) outSize.x else dm.widthPixels
            val h = if (outSize.y > 0) outSize.y else dm.heightPixels
            ActiveViewport(
                widthPx = w.coerceAtLeast(1),
                heightPx = h.coerceAtLeast(1),
                densityDpi = dpi
            )
        }
    }
}
