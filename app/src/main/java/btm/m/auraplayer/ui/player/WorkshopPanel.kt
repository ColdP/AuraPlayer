// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui.player

import android.annotation.SuppressLint
import android.net.Uri
import android.webkit.*
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import btm.m.auraplayer.AuraViewModel
import btm.m.auraplayer.data.WorkshopPack
import btm.m.auraplayer.ui.I18n
import btm.m.auraplayer.ui.tr
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Text
import java.util.UUID

private const val POLICY = "default-src 'none'; script-src 'self'; style-src 'self'; " +
    "img-src 'self'; font-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'; worker-src 'none'"

private class PanelClient(
    val pack: WorkshopPack,
    val action: (Uri) -> Unit,
    val close: () -> Unit,
) : WebViewClient() {
    val origin: Uri = Uri.parse("https://${UUID.randomUUID()}.invalid")
    val entry = "$origin/panel/index.html"
    var ready by mutableStateOf(false)

    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
        val url = request.url
        fun deny() = WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden", emptyMap(), null)
        if (url.scheme != "https" || url.authority != origin.authority || request.method != "GET") return deny()
        val path = url.path?.removePrefix("/") ?: return deny()
        if (!path.startsWith("panel/") && !path.startsWith("textures/")) return deny()
        val type = when (path.substringAfterLast('.')) {
            "html" -> "text/html"
            "js" -> "application/javascript"
            "css" -> "text/css"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "jpg" -> "image/jpeg"
            "woff2" -> "font/woff2"
            else -> return deny()
        }
        val bytes = runCatching { pack.read(path) }.getOrNull() ?: return deny()
        return WebResourceResponse(type, "UTF-8", 200, "OK", mapOf(
            "Content-Security-Policy" to POLICY, "Cache-Control" to "no-store",
            "X-Content-Type-Options" to "nosniff",
        ), bytes.inputStream())
    }

    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
        if (ready && request.isForMainFrame && request.hasGesture() && request.url.scheme == "aura-mod") {
            action(request.url)
        }
        return true
    }

    override fun onPageFinished(view: WebView, url: String) {
        ready = url == entry
    }

    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
        ready = false
        close()
        return true
    }
}

private fun AuraViewModel.panelAction(uri: Uri) {
    val value = uri.lastPathSegment?.toIntOrNull()
    when (uri.host) {
        "toggle" -> togglePlayback()
        "previous" -> previous()
        "next" -> next()
        "seek" -> if (value != null && value >= 0 && duration > 0) seekTo(value.toLong())
        "speed" -> if (value != null && value in 50..200) changePlaybackSpeed(value / 100f, custom = true)
        "sleep" -> if (value != null && value in 1..120) setSleepTimer(value)
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun WorkshopPanel(model: AuraViewModel, pack: WorkshopPack, name: String, close: () -> Unit) {
    var active by remember { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) {
        active = true
        onPauseOrDispose { active = false }
    }
    val client = remember(pack) { PanelClient(pack, { if (active) model.panelAction(it) }, close) }
    val language = I18n.language
    val track = model.current
    val token = remember(track?.key) { UUID.randomUUID().toString() }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(Color(0xff151615)).safeDrawingPadding()) {
            Row(Modifier.fillMaxWidth().padding(start = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(name, Modifier.weight(1f), color = Color.White, maxLines = 1)
                Text(tr("close", "关闭"), Modifier.clickable(onClick = close).padding(16.dp), color = Color.White)
            }
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { context ->
                    WebView(context).apply {
                        importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
                        isLongClickable = false
                        setOnLongClickListener { true }
                        settings.apply {
                            allowFileAccess = false
                            allowContentAccess = false
                            blockNetworkLoads = true
                            domStorageEnabled = false
                            setGeolocationEnabled(false)
                            cacheMode = WebSettings.LOAD_NO_CACHE
                            javaScriptEnabled = true
                        }
                        setDownloadListener { _, _, _, _, _ -> }
                        webViewClient = client
                        loadUrl(client.entry)
                    }
                },
                onRelease = { it.destroy() },
                update = { web ->
                    if (active) web.onResume() else web.onPause()
                    if (active && client.ready && track != null) {
                        val state = JSONObject().put("type", "aura.state").put("language", language)
                            .put("track", token).put("title", track.title.take(256)).put("artist", track.artist.take(256))
                            .put("album", track.album.take(256)).put("position", model.position)
                            .put("duration", model.duration).put("playing", model.playing)
                            .put("speed", model.playbackSpeed)
                        web.postWebMessage(WebMessage(state.toString()), client.origin)
                    }
                },
            )
        }
    }
}
