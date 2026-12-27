// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.data

import org.json.JSONObject

enum class WorkshopWidgetAction { PREVIOUS, PLAY_PAUSE, NEXT, FAVORITE }
enum class WorkshopWidgetSubtitle { ARTIST, UP_NEXT, QUALITY }

data class WorkshopWidgetPayload(
    val background: Int,
    val foreground: Int,
    val accent: Int,
    val showArtwork: Boolean,
    val showProgress: Boolean,
    val subtitle: WorkshopWidgetSubtitle,
    val actions: List<WorkshopWidgetAction>,
)

internal const val WORKSHOP_WIDGET_BACKGROUND = "widget/background.png"
private val widgetColor = Regex("#[0-9a-fA-F]{6}")

internal fun parseWorkshopWidget(payload: JSONObject): WorkshopWidgetPayload {
    require(payload.keys().asSequence().toSet() == setOf("widget")) { "INVALID_WIDGET_PAYLOAD" }
    val widget = payload.getJSONObject("widget")
    require(widget.keys().asSequence().all {
        it in setOf("background", "foreground", "accent", "showArtwork", "showProgress", "subtitle", "actions")
    }) { "UNKNOWN_WIDGET_FIELD" }

    fun color(key: String, default: String): Int {
        val value = if (widget.has(key)) widget.get(key) as? String else default
        require(value != null && widgetColor.matches(value)) { "INVALID_WIDGET_COLOR" }
        return 0xFF000000.toInt() or value.substring(1).toInt(16)
    }
    fun flag(key: String): Boolean = if (widget.has(key)) {
        requireNotNull(widget.get(key) as? Boolean) { "INVALID_WIDGET_FLAG" }
    } else true

    val raw = widget.optJSONArray("actions")
    require(raw != null || !widget.has("actions")) { "INVALID_WIDGET_ACTIONS" }
    val actions = if (raw == null) {
        listOf(WorkshopWidgetAction.PREVIOUS, WorkshopWidgetAction.PLAY_PAUSE, WorkshopWidgetAction.NEXT)
    } else {
        require(raw.length() in 1..3) { "INVALID_WIDGET_ACTIONS" }
        List(raw.length()) { index -> WorkshopWidgetAction.valueOf(raw.getString(index)) }
    }
    require(actions.distinct().size == actions.size) { "DUPLICATE_WIDGET_ACTION" }

    return WorkshopWidgetPayload(
        background = color("background", "#171D2A"),
        foreground = color("foreground", "#F4F7FF"),
        accent = color("accent", "#9AF2CD"),
        showArtwork = flag("showArtwork"),
        showProgress = flag("showProgress"),
        subtitle = WorkshopWidgetSubtitle.valueOf(widget.optString("subtitle", "ARTIST")),
        actions = actions,
    )
}
