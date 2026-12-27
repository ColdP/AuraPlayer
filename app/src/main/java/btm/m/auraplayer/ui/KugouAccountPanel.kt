// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import btm.m.auraplayer.AuraViewModel
import btm.m.auraplayer.data.KugouAccountApi
import btm.m.auraplayer.data.KugouCloudPlaylist
import btm.m.auraplayer.data.KugouProfile
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

@Composable
internal fun KugouAccountPanel(model: AuraViewModel, pluginId: String, revision: Long) {
    val store = model.app.workshop
    val creds = remember(pluginId, revision) { store.getSourceCredentials(pluginId) }
    val base = creds.baseUrl
    val session = remember(pluginId, revision) { store.getKugouSession(pluginId, base) }
    val api = remember(creds) {
        if (KugouAccountApi.scope(base) != null) store.kugouAccountApi(creds) else null
    }
    var login by remember(pluginId, creds, session) { mutableIntStateOf(0) }
    var qrActive by remember(pluginId, creds, session) { mutableStateOf(false) }
    var qr by remember(pluginId, creds, session) { mutableStateOf<Bitmap?>(null) }
    var scanned by remember(pluginId, creds, session) { mutableStateOf(false) }
    var failure by remember(pluginId, creds, session) { mutableStateOf(false) }

    LaunchedEffect(api, login, qrActive) {
        if (!qrActive || api == null) return@LaunchedEffect
        try {
            withTimeout(120_000) {
                val key = api.qrKey()
                qr = withContext(Dispatchers.Default) {
                    val size = 384
                    val matrix = QRCodeWriter().encode(api.qrUrl(key), BarcodeFormat.QR_CODE, size, size)
                    val pixels = IntArray(size * size) { i ->
                        if (matrix[i % size, i / size]) android.graphics.Color.BLACK else android.graphics.Color.WHITE
                    }
                    Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
                }
                while (true) {
                    delay(3000)
                    val status = api.qrStatus(key)
                    if (status.status == 0) break
                    if (status.status == 2) scanned = true
                    if (status.session != null) {
                        check(store.setKugouSession(pluginId, base, status.session))
                        return@withTimeout
                    }
                }
                failure = true
            }
        } catch (_: TimeoutCancellationException) {
            failure = true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failure = true
        } finally {
            qr = null
            qrActive = false
        }
    }

    var profile by remember(session, creds) { mutableStateOf<KugouProfile?>(null) }
    var playlists by remember(session, creds) { mutableStateOf<List<KugouCloudPlaylist>>(emptyList()) }
    var page by remember(session, creds) { mutableIntStateOf(1) }
    var refresh by remember(session, creds) { mutableIntStateOf(0) }
    var hasMore by remember(session, creds) { mutableStateOf(false) }
    var loading by remember(session, creds) { mutableStateOf(false) }
    var profileFailed by remember(session, creds) { mutableStateOf(false) }
    var playlistsFailed by remember(session, creds) { mutableStateOf(false) }
    LaunchedEffect(api, session, page, refresh) {
        if (api == null || session == null) return@LaunchedEffect
        loading = true
        playlistsFailed = false
        try {
            if (page == 1) {
                profileFailed = false
                try {
                    profile = api.profile(session)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    profileFailed = true
                }
            }
            val result = api.playlists(session, page)
            val previous = if (page == 1) emptyList() else playlists
            playlists = (previous + result.items).distinctBy { Triple(it.id, it.type, it.globalId) }
            hasMore = result.hasMore
            if (page == 1 && base.isBlank()) model.refreshKugouFavorites(pluginId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            playlistsFailed = true
        } finally {
            loading = false
        }
    }

    Group(tr("kugou_account", "酷狗账号")) {
        if (session == null) {
            Preference(
                title = tr("kugou_login", "酷狗 App 扫码登录"),
                summary = when {
                    api == null -> tr("kugou_account_https", "在连接配置中保存受信任的 HTTPS 自建服务后登录")
                    failure -> tr("kugou_qr_failed", "二维码已失效或请求失败，点击重新获取")
                    scanned && qrActive -> tr("kugou_qr_confirm", "已扫码，请在酷狗 App 确认")
                    base.isBlank() -> tr("kugou_qr_builtin", "使用酷狗 App 扫码确认，无需配置服务器")
                    else -> tr("kugou_qr_hint", "使用酷狗 App 扫码。登录会话会交给你配置的服务")
                },
            ) {
                if (api != null) {
                    if (qrActive) {
                        qrActive = false
                    } else {
                        scanned = false
                        failure = false
                        login++
                        qrActive = true
                    }
                }
            }
            qr?.let { bitmap ->
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Image(bitmap.asImageBitmap(), tr("kugou_login", "酷狗 App 扫码登录"), Modifier.size(208.dp))
                }
            }
        } else {
            val detail = profile
            val badge = when {
                profileFailed || detail?.membershipKnown != true -> tr("kugou_vip_unknown", "会员状态暂不可用")
                detail.vip && detail.expires.isNotBlank() ->
                    tr("kugou_vip_expiry", "酷狗会员 · %s 到期").format(detail.expires)
                detail.vip -> tr("kugou_vip_active", "酷狗会员")
                else -> tr("kugou_vip_inactive", "无有效会员")
            }
            Preference(
                title = detail?.name.orEmpty().ifBlank { "UID ${session.userId}" },
                summary = badge,
            ) {
                if (!loading) {
                    page = 1
                    refresh++
                }
            }
            Preference(
                title = tr("kugou_sync", "同步酷狗云歌单"),
                summary = when {
                    loading -> tr("loading", "加载中")
                    playlistsFailed -> tr("workshop_sync_error_short", "同步失败，点击重试")
                    else -> tr("kugou_sync_hint", "读取酷狗的自建和收藏歌单")
                },
            ) {
                if (!loading) {
                    page = 1
                    refresh++
                }
            }
            for (playlist in playlists) {
                Preference(title = playlist.title) {
                    model.openKugouAccountPlaylist(pluginId, playlist)
                }
            }
            if (hasMore) {
                Preference(title = tr("load_more", "加载更多")) {
                    if (!loading) {
                        if (playlistsFailed) refresh++ else page++
                    }
                }
            }
            Preference(title = tr("kugou_sign_out", "退出酷狗登录")) {
                store.setKugouSession(pluginId, base, null)
            }
        }
    }
}
