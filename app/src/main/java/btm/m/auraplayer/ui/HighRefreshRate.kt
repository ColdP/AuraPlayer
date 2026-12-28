// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui

import android.app.Activity
import android.content.Context
import android.os.Build
import android.view.Display
import androidx.compose.ui.Modifier
import androidx.compose.ui.preferredFrameRate

/**
 * Returns the highest refresh rate supported by the active display resolution,
 * avoiding a stale 60 Hz reading when LTPO/ARR is temporarily idling.
 */
internal fun Context.resolvePeakRefreshRateHz(): Float = runCatching {
    val activeDisplay = display ?: return@runCatching 60f
    val activeMode = activeDisplay.mode
    val bestRate = activeDisplay.supportedModes
        .asSequence()
        .filter { mode ->
            mode.physicalWidth == activeMode.physicalWidth &&
                mode.physicalHeight == activeMode.physicalHeight
        }
        .maxOfOrNull(Display.Mode::getRefreshRate)
        ?: activeDisplay.refreshRate
    bestRate.coerceIn(60f, 240f)
}.getOrDefault(60f)

/**
 * Hints Android's DisplayModeDirector / ARR pipeline to allow peak refresh rate
 * on active frames without forcing a fixed mode switch when the current VRR mode
 * already exposes that peak rate (for example HyperOS mode 2 at 120 Hz).
 */
internal fun Activity.applyPreferredHighRefreshRate(enabled: Boolean = true) {
    val attrs = window.attributes
    var changed = false
    if (!enabled) {
        if (attrs.preferredRefreshRate != 0f) {
            attrs.preferredRefreshRate = 0f
            changed = true
        }
        if (attrs.preferredDisplayModeId != 0) {
            attrs.preferredDisplayModeId = 0
            changed = true
        }
        if (changed) window.attributes = attrs
        return
    }
    val activeDisplay = display
    if (activeDisplay != null) {
        val activeMode = activeDisplay.mode
        val bestMode = activeDisplay.supportedModes
            .asSequence()
            .filter { mode ->
                mode.physicalWidth == activeMode.physicalWidth &&
                    mode.physicalHeight == activeMode.physicalHeight
            }
            .maxByOrNull(Display.Mode::getRefreshRate)
        if (bestMode != null) {
            if (attrs.preferredRefreshRate != bestMode.refreshRate) {
                attrs.preferredRefreshRate = bestMode.refreshRate
                changed = true
            }
            val targetModeId = if (activeMode.refreshRate < bestMode.refreshRate - 0.5f) {
                bestMode.modeId
            } else {
                0
            }
            if (attrs.preferredDisplayModeId != targetModeId) {
                attrs.preferredDisplayModeId = targetModeId
                changed = true
            }
        }
    }
    if (changed) window.attributes = attrs
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
        window.setFrameRateBoostOnTouchEnabled(true)
    }
}

/**
 * Votes for peak refresh rate on Android 15+ ARR only on frames Compose draws,
 * so static idle content can still step down via LTPO.
 */
internal fun Modifier.requestHighRefreshRateIfSupported(peakRefreshRateHz: Float): Modifier =
    if (peakRefreshRateHz > 60.5f) preferredFrameRate(peakRefreshRateHz) else this
