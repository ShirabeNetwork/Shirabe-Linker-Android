package network.shirabe.linker.service

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import network.shirabe.linker.core.AppIconVariant

/**
 * Switches between the 6 neutral ECG `<activity-alias>` launcher icons using
 * `PackageManager.setComponentEnabledSetting(..., DONT_KILL_APP)`.
 */
class AppIconManager(context: Context) {
    private val appContext = context.applicationContext
    private val pm = appContext.packageManager
    private val pkg = appContext.packageName

    fun currentIcon(): AppIconVariant {
        for (variant in AppIconVariant.entries) {
            val state = pm.getComponentEnabledSetting(ComponentName(pkg, variant.aliasClassName))
            if (state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED) {
                return variant
            }
        }
        // Fallback: if all are DEFAULT, return the manifest-enabled default icon.
        return AppIconVariant.defaultVariant
    }

    fun setIcon(target: AppIconVariant) {
        // Enable the target alias first so the launcher always sees at least one valid entry point.
        pm.setComponentEnabledSetting(
            ComponentName(pkg, target.aliasClassName),
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
            PackageManager.DONT_KILL_APP,
        )
        for (variant in AppIconVariant.entries) {
            if (variant == target) continue
            pm.setComponentEnabledSetting(
                ComponentName(pkg, variant.aliasClassName),
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP,
            )
        }
    }
}
