package app.strata.browser.util

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/**
 * The app icon: each choice is a launcher entry (an activity-alias of BrowserActivity in the
 * manifest), and exactly one is enabled. The Material You icon uses the device's dynamic colors,
 * so it needs Android 12+.
 */
object AppIcons {
    enum class Choice(val alias: String, val label: String) {
        COLORFUL("app.strata.browser.LauncherColorful", "Colorful"),
        MATERIAL_YOU("app.strata.browser.LauncherMaterialYou", "Material You"),
    }

    val available: List<Choice>
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Choice.entries else listOf(Choice.COLORFUL)

    fun current(context: Context): Choice {
        val pm = context.packageManager
        val material = runCatching {
            pm.getComponentEnabledSetting(ComponentName(context.packageName, Choice.MATERIAL_YOU.alias))
        }.getOrDefault(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)
        return if (material == PackageManager.COMPONENT_ENABLED_STATE_ENABLED) Choice.MATERIAL_YOU else Choice.COLORFUL
    }

    fun set(context: Context, choice: Choice) {
        if (choice !in available || choice == current(context)) return
        val pm = context.packageManager
        // Enable the new entry before disabling the old one, so there is never no launcher entry.
        runCatching {
            pm.setComponentEnabledSetting(ComponentName(context.packageName, choice.alias),
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
            for (other in Choice.entries) if (other != choice) {
                pm.setComponentEnabledSetting(ComponentName(context.packageName, other.alias),
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
            }
        }
    }
}
