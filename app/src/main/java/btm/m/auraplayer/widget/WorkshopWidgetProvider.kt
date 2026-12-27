// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.widget

import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import btm.m.auraplayer.AuraApplication
import btm.m.auraplayer.data.WorkshopCategory
import btm.m.auraplayer.ui.I18n
import btm.m.auraplayer.ui.tr

class WorkshopWidgetProvider : BaseAuraWidgetProvider() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == WorkshopWidgetBindings.ACTION_PINNED) {
            val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
            val pluginId = intent.data?.lastPathSegment
            if (pluginId != null && WorkshopWidgetBindings.owns(context, id) &&
                WorkshopWidgetBindings.enabledPlugins(context).any { it.manifest.id == pluginId }
            ) {
                WorkshopWidgetBindings.bind(context, id, pluginId)
                WidgetUpdateCoordinator.requestUpdate(context)
            }
            return
        }
        super.onReceive(context, intent)
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        WorkshopWidgetBindings.delete(context, appWidgetIds)
    }

    override fun onRestored(context: Context, oldWidgetIds: IntArray, newWidgetIds: IntArray) {
        WorkshopWidgetBindings.restore(context, oldWidgetIds, newWidgetIds)
        WidgetUpdateCoordinator.requestUpdate(context)
    }
}

internal object WorkshopWidgetBindings {
    const val ACTION_PINNED = "btm.m.auraplayer.widget.WORKSHOP_PINNED"

    fun component(context: Context) = ComponentName(context, WorkshopWidgetProvider::class.java)

    fun owns(context: Context, id: Int): Boolean =
        id != AppWidgetManager.INVALID_APPWIDGET_ID &&
            AppWidgetManager.getInstance(context)?.getAppWidgetInfo(id)?.provider == component(context)

    fun enabledPlugins(context: Context) = (context.applicationContext as AuraApplication).workshop.state.value.installed
        .filter { it.enabled && it.manifest.category == WorkshopCategory.WIDGET && it.manifest.widgetPayload != null }

    private fun prefs(context: Context) = context.getSharedPreferences("aura.widget.workshop", Context.MODE_PRIVATE)

    fun pluginId(context: Context, widgetId: Int): String? = prefs(context).getString(widgetId.toString(), null)

    fun bind(context: Context, widgetId: Int, pluginId: String) {
        prefs(context).edit().putString(widgetId.toString(), pluginId).apply()
    }

    fun delete(context: Context, ids: IntArray) {
        prefs(context).edit().apply { ids.forEach { remove(it.toString()) } }.apply()
    }

    fun restore(context: Context, oldIds: IntArray, newIds: IntArray) {
        val restored = oldIds.zip(newIds).map { (oldId, newId) -> newId to pluginId(context, oldId) }
        prefs(context).edit().apply {
            oldIds.forEach { remove(it.toString()) }
            restored.forEach { (id, plugin) -> if (plugin != null) putString(id.toString(), plugin) }
        }.apply()
    }

    fun requestPin(context: Context, pluginId: String): Boolean {
        val manager = AppWidgetManager.getInstance(context) ?: return false
        if (!manager.isRequestPinAppWidgetSupported || enabledPlugins(context).none { it.manifest.id == pluginId }) return false
        val intent = Intent(context, WorkshopWidgetProvider::class.java)
            .setAction(ACTION_PINNED)
            .setData(Uri.Builder().scheme("aura").authority("widget-pin")
                .appendPath(java.util.UUID.randomUUID().toString()).appendPath(pluginId).build())
        // The host adds EXTRA_APPWIDGET_ID after placement. The target and plugin are fixed by Aura.
        val callback = PendingIntent.getBroadcast(context, 0, intent,
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_ONE_SHOT)
        return runCatching { manager.requestPinAppWidget(component(context), null, callback) }
            .getOrDefault(false).also { if (!it) callback.cancel() }
    }

    fun configure(context: Context, id: Int): PendingIntent {
        val intent = Intent(context, WorkshopWidgetConfigureActivity::class.java)
            .setAction(AppWidgetManager.ACTION_APPWIDGET_CONFIGURE)
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
        return PendingIntent.getActivity(context, id, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }
}

class WorkshopWidgetConfigureActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(RESULT_CANCELED)
        val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        if (intent.action != AppWidgetManager.ACTION_APPWIDGET_CONFIGURE || !WorkshopWidgetBindings.owns(this, id)) {
            finish()
            return
        }
        val plugins = WorkshopWidgetBindings.enabledPlugins(this)
        if (plugins.isEmpty()) {
            Toast.makeText(this, tr("workshop_widget_no_plugins", "请先在 Aura 工坊启用一个小部件插件"), Toast.LENGTH_LONG).show()
            finish()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(tr("workshop_widget_choose", "选择工坊小部件"))
            .setItems(plugins.map { it.manifest.localizedName(I18n.language) }.toTypedArray()) { _, index ->
                val pluginId = plugins[index].manifest.id
                if (WorkshopWidgetBindings.owns(this, id) &&
                    WorkshopWidgetBindings.enabledPlugins(this).any { it.manifest.id == pluginId }
                ) {
                    WorkshopWidgetBindings.bind(this, id, pluginId)
                    WidgetUpdateCoordinator.requestUpdate(this)
                    setResult(RESULT_OK, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id))
                }
                finish()
            }
            .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }
}
