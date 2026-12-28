// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import btm.m.auraplayer.AuraApplication
import btm.m.auraplayer.playback.ListenBrainzClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import ui.feice.mochi.basic.MochiButton
import ui.feice.mochi.basic.MochiButtonStyle
import ui.feice.mochi.basic.Text as MochiText

@Composable
internal fun ListenBrainzSettingsPage(
    padding: PaddingValues,
) {
    val context = LocalContext.current
    val app = context.applicationContext as AuraApplication
    val store = app.listenBrainz
    val config = store.state
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    var tokenInput by remember { mutableStateOf("") }
    var apiRoot by remember(config.apiRoot) { mutableStateOf(config.apiRoot) }
    var validating by remember { mutableStateOf(false) }

    fun toast(message: String) = Toast.makeText(context, message, Toast.LENGTH_SHORT).show()

    AuraMochiTheme {
    LazyColumn(
        modifier = pageContentModifier(),
        state = listState,
        contentPadding = padding,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item("intro") {
            Group(tr("listenbrainz", "ListenBrainz")) {
                SwitchPreference(
                    title = tr("listenbrainz_enable", "上报听歌记录"),
                    summary = tr("listenbrainz_summary", "将本地、网易云、QQ 音乐等播放记录提交到 ListenBrainz，不影响网易云官方上报"),
                    checked = config.enabled,
                    onCheckedChange = { enabled ->
                        if (enabled && !store.state.tokenPresent && tokenInput.isBlank()) {
                            toast(tr("listenbrainz_need_token", "请先填写并验证 ListenBrainz 用户令牌"))
                        } else {
                            store.update(enabled = enabled)
                        }
                    },
                )
                Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        if (config.tokenPresent) {
                            tr("listenbrainz_connected", "已保存令牌%s").format(
                                config.userName.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty(),
                            )
                        } else {
                            tr("listenbrainz_token_summary", "在 listenbrainz.org 个人资料页复制 User token 后粘贴到这里")
                        },
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                    AuraTextField(
                        value = tokenInput,
                        onValueChange = { tokenInput = it },
                        label = tr("listenbrainz_token", "用户令牌"),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    AuraTextField(
                        value = apiRoot,
                        onValueChange = { apiRoot = it },
                        label = tr("listenbrainz_api_root", "API 地址"),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    MochiButton(
                        onClick = {
                            val token = tokenInput.trim().ifBlank { store.token() }
                            if (token.isBlank()) {
                                toast(tr("listenbrainz_need_token", "请先填写并验证 ListenBrainz 用户令牌"))
                                return@MochiButton
                            }
                            validating = true
                            scope.launch {
                                val result = withContext(Dispatchers.IO) {
                                    runCatching { ListenBrainzClient.validateToken(apiRoot, token) }
                                }
                                validating = false
                                result.onSuccess { user ->
                                    store.saveToken(token)
                                    store.update(apiRoot = apiRoot, userName = user)
                                    tokenInput = ""
                                    toast(tr("listenbrainz_valid", "令牌有效，已连接到 %s").format(user.ifBlank { "ListenBrainz" }))
                                }.onFailure {
                                    toast(tr("listenbrainz_invalid", "令牌无效或无法连接 ListenBrainz"))
                                }
                            }
                        },
                        enabled = !validating,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        MochiText(if (validating) tr("connecting", "正在连接…") else tr("listenbrainz_validate", "验证并保存"))
                    }
                    MochiButton(
                        onClick = {
                            store.update(apiRoot = apiRoot)
                            toast(tr("listenbrainz_saved", "ListenBrainz 设置已保存"))
                        },
                        modifier = Modifier.fillMaxWidth(),
                        style = MochiButtonStyle.Tonal,
                    ) { MochiText(tr("save", "保存")) }
                    if (config.tokenPresent) {
                        MochiButton(
                            onClick = {
                                store.clearToken()
                                store.update(enabled = false)
                                toast(tr("listenbrainz_cleared", "已清除 ListenBrainz 令牌"))
                            },
                            modifier = Modifier.fillMaxWidth(),
                            style = MochiButtonStyle.Tonal,
                        ) { MochiText(tr("listenbrainz_clear", "清除令牌")) }
                    }
                    Preference(tr("listenbrainz_open_site", "打开 ListenBrainz")) {
                        runCatching {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://listenbrainz.org/profile/")))
                        }
                    }
                }
            }
        }
    }
    }
}
