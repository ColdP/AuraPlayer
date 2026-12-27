// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui

import android.widget.Toast
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import btm.m.auraplayer.LauncherShortcut
import btm.m.auraplayer.LauncherShortcuts
import top.yukonga.miuix.kmp.symbol.Symbol
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal fun launcherShortcutSettingsTitle() = tr("launcher_shortcuts_title", "桌面快捷方式")

@Composable
internal fun LauncherShortcutSettingsPage(
    shortcuts: LauncherShortcuts,
    padding: PaddingValues,
    cloudEnabled: Boolean,
) {
    val context = LocalContext.current
    val hint = tr(
        "launcher_shortcuts_hint",
        "将项目拖过分隔线或点击图标来显示或隐藏，再拖动调整顺序。长按桌面的 Aura 图标，最多显示排在前面的 %1\$d 项。",
    ).format(shortcuts.maxVisibleCount)
    ItemOrderPage(
        persistedLayout = shortcuts.layout,
        padding = padding,
        normalize = { it.normalized(LauncherShortcut.ids) },
        title = { LauncherShortcut.fromId(it)?.label().orEmpty() },
        onLayoutChange = { next ->
            shortcuts.update(next).also { saved ->
                if (!saved) {
                    Toast.makeText(
                        context,
                        tr("launcher_shortcuts_update_failed", "桌面快捷方式更新失败，请稍后重试"),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        },
        hint = if (cloudEnabled) hint else "$hint\n${tr("launcher_shortcuts_cloud_disabled", "云端功能关闭时，云端快捷方式暂不显示。")}",
        icon = { id ->
            LauncherShortcut.fromId(id)?.let {
                Symbol(
                    it.icon,
                    contentDescription = null,
                    modifier = Modifier.size(22.dp),
                    tint = MiuixTheme.colorScheme.onSurface,
                )
            }
        },
        showHiddenAction = true,
    )
}
