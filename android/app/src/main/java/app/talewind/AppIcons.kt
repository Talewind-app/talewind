package app.talewind

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import androidx.annotation.ColorRes
import androidx.annotation.DrawableRes

/** A launcher icon the user can pick. Each one is an `activity-alias` in the manifest. */
enum class AppIcon(val alias: String, val label: String, @DrawableRes val foreground: Int, @ColorRes val background: Int) {
    GreenLight("Icon_green_light", "Green", R.drawable.ic_launcher_fg_green_light, R.color.icon_bg_light),
    GreenDark("Icon_green_dark", "Green tile", R.drawable.ic_launcher_fg_green_dark, R.color.icon_bg_green),
    BlueLight("Icon_blue_light", "Blue", R.drawable.ic_launcher_fg_blue_light, R.color.icon_bg_light),
    BlueDark("Icon_blue_dark", "Blue tile", R.drawable.ic_launcher_fg_blue_dark, R.color.icon_bg_blue),
    WindowsLight("Icon_windows_light", "Four colors", R.drawable.ic_launcher_fg_windows_light, R.color.icon_bg_light),
    WindowsDark("Icon_windows_dark", "Four colors, dark", R.drawable.ic_launcher_fg_windows_dark, R.color.icon_bg_windows),
}

object AppIcons {
    private fun component(context: Context, icon: AppIcon) = ComponentName(context, "${context.packageName}.${icon.alias}")

    /** The icon whose alias is enabled. The manifest enables GreenLight until the user picks another. */
    fun current(context: Context): AppIcon {
        val pm = context.packageManager
        return AppIcon.entries.firstOrNull { icon ->
            when (pm.getComponentEnabledSetting(component(context, icon))) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
                PackageManager.COMPONENT_ENABLED_STATE_DEFAULT -> icon == AppIcon.GreenLight
                else -> false
            }
        } ?: AppIcon.GreenLight
    }

    /** Enables the chosen alias first, then disables the rest, so there's always a launcher entry. */
    fun set(context: Context, choice: AppIcon) {
        val pm = context.packageManager
        val flags = PackageManager.DONT_KILL_APP
        pm.setComponentEnabledSetting(component(context, choice), PackageManager.COMPONENT_ENABLED_STATE_ENABLED, flags)
        AppIcon.entries.filter { it != choice }.forEach {
            pm.setComponentEnabledSetting(component(context, it), PackageManager.COMPONENT_ENABLED_STATE_DISABLED, flags)
        }
    }
}
