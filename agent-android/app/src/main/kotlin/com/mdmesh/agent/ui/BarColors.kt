package com.mdmesh.agent.ui

import android.app.Activity
import androidx.annotation.ColorInt
import androidx.core.view.WindowCompat

/** Set each transparent bar's icon contrast from the background beneath it. */
fun Activity.updateSystemBarIcons(@ColorInt statusBar: Int, @ColorInt navigationBar: Int = statusBar) {
    WindowCompat.getInsetsController(window, window.decorView).apply {
        isAppearanceLightStatusBars = SystemBars.isLight(statusBar)
        isAppearanceLightNavigationBars = SystemBars.isLight(navigationBar)
    }
}
