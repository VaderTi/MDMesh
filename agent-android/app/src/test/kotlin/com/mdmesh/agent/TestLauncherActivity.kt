package com.mdmesh.agent

import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import org.robolectric.shadows.ShadowPackageManager

/** Register an actual launcher entry so package removal and intent matching use the same component. */
internal fun ShadowPackageManager.addLauncherActivity(pkg: String, category: String = Intent.CATEGORY_LAUNCHER) {
    val component = ComponentName(pkg, "$pkg.Main")
    addActivityIfNotPresent(component).exported = true
    addIntentFilterForActivity(component, IntentFilter(Intent.ACTION_MAIN).apply { addCategory(category) })
}
