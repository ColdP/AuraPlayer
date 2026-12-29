// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.content.ComponentName
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import btm.m.auraplayer.data.LauncherIconMode

internal enum class LauncherIconAlias(val simpleName: String, val defaultEnabled: Boolean) {
    LIGHT("LauncherLight", defaultEnabled = true),
    DARK("LauncherDark", defaultEnabled = false),
}

internal data class LauncherIconAliasChange(
    val alias: LauncherIconAlias,
    val enable: Boolean,
)

internal fun isLauncherAliasEffectivelyEnabled(settingState: Int, defaultEnabled: Boolean): Boolean =
    when (settingState) {
        PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
        PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
        PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER,
        PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED -> false
        else -> defaultEnabled
    }

internal fun planLauncherIconChanges(
    useDarkIcon: Boolean,
    isEffectivelyEnabled: (LauncherIconAlias) -> Boolean,
): List<LauncherIconAliasChange> {
    val desired = if (useDarkIcon) {
        listOf(
            LauncherIconAlias.DARK to true,
            LauncherIconAlias.LIGHT to false,
        )
    } else {
        listOf(
            LauncherIconAlias.LIGHT to true,
            LauncherIconAlias.DARK to false,
        )
    }
    return desired.mapNotNull { (alias, wantEnabled) ->
        if (isEffectivelyEnabled(alias) == wantEnabled) null
        else LauncherIconAliasChange(alias, wantEnabled)
    }
}

internal class LauncherIconController(
    private val app: Application,
    private val modeProvider: () -> LauncherIconMode,
    private val onAliasesChanged: () -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val launchingActivities = mutableSetOf<Int>()
    private val startedActivities = mutableSetOf<Int>()
    private var pendingSync = false
    private val backgroundApplyRunnable = Runnable { flushIfBackgroundSafe() }

    init {
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityPreCreated(activity: Activity, savedInstanceState: Bundle?) {
                launchingActivities.add(System.identityHashCode(activity))
                mainHandler.removeCallbacks(backgroundApplyRunnable)
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                launchingActivities.add(System.identityHashCode(activity))
                mainHandler.removeCallbacks(backgroundApplyRunnable)
            }

            override fun onActivityStarted(activity: Activity) {
                val id = System.identityHashCode(activity)
                launchingActivities.remove(id)
                startedActivities.add(id)
                mainHandler.removeCallbacks(backgroundApplyRunnable)
            }

            override fun onActivityResumed(activity: Activity) = Unit

            override fun onActivityPaused(activity: Activity) = Unit

            override fun onActivityStopped(activity: Activity) {
                val id = System.identityHashCode(activity)
                launchingActivities.remove(id)
                startedActivities.remove(id)
                if (pendingSync && !activity.isChangingConfigurations && !hasForegroundOrLaunchingActivity()) {
                    mainHandler.removeCallbacks(backgroundApplyRunnable)
                    flushNow(modeProvider(), app.resources.configuration)
                }
            }

            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

            override fun onActivityDestroyed(activity: Activity) {
                val id = System.identityHashCode(activity)
                launchingActivities.remove(id)
                startedActivities.remove(id)
                if (pendingSync && !activity.isChangingConfigurations && !hasForegroundOrLaunchingActivity()) {
                    mainHandler.removeCallbacks(backgroundApplyRunnable)
                    flushNow(modeProvider(), app.resources.configuration)
                }
            }
        })
    }

    fun onApplicationCreated(mode: LauncherIconMode, configuration: Configuration) {
        scheduleBackgroundSyncIfNeeded(mode, configuration)
    }

    fun onConfigurationChanged(newConfig: Configuration) {
        if (modeProvider() != LauncherIconMode.SYSTEM) return
        scheduleBackgroundSyncIfNeeded(LauncherIconMode.SYSTEM, newConfig)
    }

    fun onModeChanged(mode: LauncherIconMode, configuration: Configuration): Boolean {
        val changes = computeChanges(mode, configuration)
        if (changes.isEmpty()) {
            pendingSync = false
            mainHandler.removeCallbacks(backgroundApplyRunnable)
            return true
        }
        if (hasForegroundOrLaunchingActivity() || isProcessForegroundUi()) {
            pendingSync = true
            mainHandler.removeCallbacks(backgroundApplyRunnable)
            return true
        }
        mainHandler.removeCallbacks(backgroundApplyRunnable)
        return applyChanges(mode, changes)
    }

    private fun scheduleBackgroundSyncIfNeeded(mode: LauncherIconMode, configuration: Configuration) {
        val changes = computeChanges(mode, configuration)
        if (changes.isEmpty()) {
            pendingSync = false
            mainHandler.removeCallbacks(backgroundApplyRunnable)
            return
        }
        pendingSync = true
        mainHandler.removeCallbacks(backgroundApplyRunnable)
        if (!hasForegroundOrLaunchingActivity()) {
            mainHandler.postDelayed(backgroundApplyRunnable, BACKGROUND_APPLY_DELAY_MS)
        }
    }

    private fun flushIfBackgroundSafe() {
        if (!pendingSync) return
        if (hasForegroundOrLaunchingActivity() || isProcessForegroundUi()) return
        flushNow(modeProvider(), app.resources.configuration)
    }

    private fun flushNow(mode: LauncherIconMode, configuration: Configuration): Boolean {
        val changes = computeChanges(mode, configuration)
        if (changes.isEmpty()) {
            pendingSync = false
            return true
        }
        val applied = applyChanges(mode, changes)
        if (applied) {
            pendingSync = false
        }
        return applied
    }

    private fun hasForegroundOrLaunchingActivity(): Boolean =
        launchingActivities.isNotEmpty() || startedActivities.isNotEmpty()

    private fun isProcessForegroundUi(): Boolean {
        val info = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(info)
        return info.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND ||
            info.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE
    }

    private fun computeChanges(mode: LauncherIconMode, configuration: Configuration): List<LauncherIconAliasChange> {
        val systemDark = configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        val useDarkIcon = mode.usesDarkIcon(systemDark)
        val pm = app.packageManager
        val basePkg = MainActivity::class.java.packageName
        return planLauncherIconChanges(useDarkIcon) { alias ->
            val component = ComponentName(app.packageName, "$basePkg.${alias.simpleName}")
            isLauncherAliasEffectivelyEnabled(pm.getComponentEnabledSetting(component), alias.defaultEnabled)
        }
    }

    private fun applyChanges(mode: LauncherIconMode, changes: List<LauncherIconAliasChange>): Boolean {
        val basePkg = MainActivity::class.java.packageName
        return runCatching {
            val settings = changes.map { change ->
                val component = ComponentName(app.packageName, "$basePkg.${change.alias.simpleName}")
                val state = if (change.enable) {
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                } else {
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                }
                PackageManager.ComponentEnabledSetting(component, state, PackageManager.DONT_KILL_APP)
            }
            app.packageManager.setComponentEnabledSettings(settings)
            onAliasesChanged()
        }.onFailure {
            Log.w("AuraLauncherIcon", "Could not apply launcher icon mode $mode", it)
        }.isSuccess
    }

    companion object {
        private const val BACKGROUND_APPLY_DELAY_MS = 1_000L
    }
}
