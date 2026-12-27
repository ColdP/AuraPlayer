// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import btm.m.auraplayer.AuraViewModel
import btm.m.auraplayer.data.DEFAULT_SPLASH_DURATION_MS
import btm.m.auraplayer.data.MotionPhotoInfo
import btm.m.auraplayer.data.MotionPhotoSupport
import btm.m.auraplayer.data.SPLASH_DURATION_MS_RANGE
import btm.m.auraplayer.data.SPLASH_IMAGE_BLUR_DP_RANGE
import btm.m.auraplayer.data.SPLASH_IMAGE_SCRIM_PERCENT_RANGE
import btm.m.auraplayer.data.SplashAccentMode
import btm.m.auraplayer.data.SplashBackgroundMode
import btm.m.auraplayer.data.SplashExitTransition
import btm.m.auraplayer.data.SplashLayoutStyle
import btm.m.auraplayer.data.SplashLivePhotoPlayMode
import btm.m.auraplayer.data.SplashPreset
import btm.m.auraplayer.data.SplashScreenConfig
import btm.m.auraplayer.data.SplashThemeMode
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Music1
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.Locale
import kotlin.math.roundToInt

private enum class SplashTextFieldTarget {
    TITLE,
    TAGLINE,
}

private const val MAX_SPLASH_IMAGE_RAW_BYTES = 48 * 1024 * 1024
private const val MAX_SPLASH_VIDEO_BYTES = 120L * 1024L * 1024L

private sealed interface PickedSplashMedia {
    class ImageOrLive(
        val bytes: ByteArray,
        val extension: String,
    ) : PickedSplashMedia

    class Video(
        val stagedFile: File,
        val extension: String,
        val thumbnail: Bitmap?,
    ) : PickedSplashMedia
}

private object SplashBackgroundMedia {
    private const val PREFIX = "splash-bg"
    private const val STAGING_PREFIX = "splash-staging"

    private fun directory(context: Context): File =
        File(context.filesDir, "splash-assets").apply { mkdirs() }

    suspend fun pick(context: Context, uri: Uri): PickedSplashMedia = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val mime = resolver.getType(uri).orEmpty().lowercase(Locale.ROOT)
        val uriExt = uri.lastPathSegment
            ?.substringAfterLast('.', "")
            ?.lowercase(Locale.ROOT)
            ?.takeIf { it.length in 2..5 }
        val isVideo = mime.startsWith("video/") || isSplashVideoMedia("file.${uriExt.orEmpty()}")

        if (isVideo) {
            val ext = when {
                mime.contains("webm") -> "webm"
                mime.contains("quicktime") -> "mov"
                mime.contains("x-matroska") || mime.contains("mkv") -> "mkv"
                mime.contains("3gpp") -> "3gp"
                uriExt != null && isSplashVideoMedia("file.$uriExt") -> uriExt
                else -> MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
                    ?.lowercase(Locale.ROOT)
                    ?.takeIf { isSplashVideoMedia("file.$it") }
                    ?: "mp4"
            }
            val dir = directory(context)
            clearStaging(dir)
            val staged = File(dir, "$STAGING_PREFIX-${System.currentTimeMillis()}.$ext")
            try {
                var total = 0L
                val buf = ByteArray(64 * 1024)
                resolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(staged).use { output ->
                        while (true) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            total += read
                            require(total <= MAX_SPLASH_VIDEO_BYTES) { "VIDEO_TOO_LARGE" }
                            output.write(buf, 0, read)
                        }
                    }
                } ?: error("VIDEO_UNREADABLE")
                require(total > 0L) { "EMPTY_VIDEO" }
                val retriever = MediaMetadataRetriever()
                val thumb = try {
                    retriever.setDataSource(staged.absolutePath)
                    val hasVideo = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO)
                    val w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                    val h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                    require(hasVideo != null || (w > 0 && h > 0)) { "INVALID_VIDEO" }
                    retriever.getScaledFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 640, 640)
                        ?: retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        ?: retriever.frameAtTime
                } finally {
                    runCatching { retriever.release() }
                }
                PickedSplashMedia.Video(staged, ext, thumb)
            } catch (e: Exception) {
                staged.delete()
                throw e
            }
        } else {
            val bytes = resolver.openInputStream(uri)?.use { it.readNBytes(MAX_SPLASH_IMAGE_RAW_BYTES + 1) }
                ?: error("IMAGE_UNREADABLE")
            require(bytes.size <= MAX_SPLASH_IMAGE_RAW_BYTES) { "IMAGE_TOO_LARGE" }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var width = bounds.outWidth
            var height = bounds.outHeight
            var detectedMime = bounds.outMimeType ?: mime
            if (width <= 0 || height <= 0) {
                val header = runCatching {
                    var resolvedW = 0
                    var resolvedH = 0
                    var resolvedMime = ""
                    ImageDecoder.decodeDrawable(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { _, info, _ ->
                        resolvedW = info.size.width
                        resolvedH = info.size.height
                        resolvedMime = info.mimeType
                    }
                    Triple(resolvedW, resolvedH, resolvedMime)
                }.getOrNull()
                if (header != null) {
                    width = header.first
                    height = header.second
                    if (header.third.isNotBlank()) detectedMime = header.third
                }
            }
            require(width > 0 && height > 0 && width <= 20_000 && height <= 20_000) { "INVALID_IMAGE" }
            val ext = MotionPhotoSupport.inferExtensionFromBytes(bytes, detectedMime)
            PickedSplashMedia.ImageOrLive(bytes, ext)
        }
    }

    suspend fun save(context: Context, media: PickedSplashMedia): String = withContext(Dispatchers.IO) {
        val dir = directory(context)
        val ext = when (media) {
            is PickedSplashMedia.ImageOrLive -> media.extension.ifBlank { "jpg" }
            is PickedSplashMedia.Video -> media.extension.ifBlank { "mp4" }
        }
        val target = File(dir, "$PREFIX-${System.currentTimeMillis()}.$ext")
        when (media) {
            is PickedSplashMedia.ImageOrLive -> target.writeBytes(media.bytes)
            is PickedSplashMedia.Video -> {
                if (!media.stagedFile.renameTo(target)) {
                    media.stagedFile.copyTo(target, overwrite = true)
                    media.stagedFile.delete()
                }
            }
        }
        dir.listFiles()?.forEach { file ->
            if ((file.name.startsWith("$PREFIX-") || file.name.startsWith("$STAGING_PREFIX-")) &&
                file.absolutePath != target.absolutePath
            ) {
                file.delete()
            }
        }
        Uri.fromFile(target).toString()
    }

    suspend fun clear(context: Context) = withContext(Dispatchers.IO) {
        val dir = directory(context)
        dir.listFiles()?.forEach { file ->
            if (file.name.startsWith("$PREFIX-") || file.name.startsWith("$STAGING_PREFIX-")) {
                file.delete()
            }
        }
    }

    suspend fun clearStaging(context: Context) = withContext(Dispatchers.IO) {
        clearStaging(directory(context))
    }

    private fun clearStaging(dir: File) {
        dir.listFiles()?.forEach { file ->
            if (file.name.startsWith("$STAGING_PREFIX-")) file.delete()
        }
    }
}

@Composable
internal fun SplashSettingsPage(
    model: AuraViewModel,
    padding: PaddingValues,
    onPreviewSplash: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings = model.settings.value
    val splash = settings.splash
    val currentArtwork = model.current?.artwork.orEmpty()
    val backdrop = LocalToolbarBackdrop.current
    val listState = rememberLazyListState()

    var previewAccentColor by remember { mutableStateOf<Int?>(null) }
    var previewReplayNonce by remember { mutableIntStateOf(0) }
    var imageSheetOpen by remember { mutableStateOf(false) }
    var textTarget by remember { mutableStateOf<SplashTextFieldTarget?>(null) }
    var textDraft by remember { mutableStateOf("") }
    var confirmReset by remember { mutableStateOf(false) }

    val previewEnter = remember { Animatable(1f) }
    LaunchedEffect(previewReplayNonce, splash.preset, splash.resolvedLayoutStyle()) {
        previewEnter.snapTo(0f)
        previewEnter.animateTo(
            targetValue = 1f,
            animationSpec = tween(durationMillis = 420, easing = CubicBezierEasing(0.22f, 1f, 0.36f, 1f)),
        )
    }

    fun updateSplash(transform: (SplashScreenConfig) -> SplashScreenConfig) {
        model.updateSettings { it.copy(splash = transform(it.splash).normalized()) }
    }

    HandleSettingsHighlightScroll(listState) { targetId ->
        when (targetId) {
            "splash_enable" -> 0
            "splash_presets", "splash_duration", "splash_exit_transition", "splash_tap_to_skip",
            "splash_background", "splash_custom_image", "splash_brand_copy",
            -> 1
            else -> null
        }
    }

    val exitTransitionOptions = SplashExitTransition.entries
    val exitTransitionLabels = listOf(
        tr("splash_exit_fade", "淡出"),
        tr("splash_exit_scale_blur", "微缩弥散"),
        tr("splash_exit_slide_up", "上滑揭幕"),
        tr("splash_exit_zoom_out", "柔焦拉近"),
    )

    val themeModeOptions = SplashThemeMode.entries
    val themeModeLabels = listOf(
        tr("splash_theme_follow_app", "跟随应用"),
        tr("splash_theme_light", "始终浅色"),
        tr("splash_theme_dark", "始终深色"),
    )

    val backgroundOptions = SplashBackgroundMode.entries
    val backgroundLabels = listOf(
        tr("splash_follow_preset", "跟随预设"),
        tr("splash_bg_aurora", "流光动态"),
        tr("splash_bg_solid", "纯色画布"),
        tr("splash_bg_gradient", "线性渐变"),
        tr("splash_bg_track_cover", "正在播放封面"),
        tr("splash_bg_custom_media", "自定义图片 / 视频"),
    )

    val livePhotoModes = SplashLivePhotoPlayMode.entries
    val livePhotoModeLabels = listOf(
        tr("splash_live_mode_off", "关闭实况"),
        tr("splash_live_mode_once", "播放一次"),
        tr("splash_live_mode_reverse", "倒放"),
        tr("splash_live_mode_ping_pong", "往复"),
    )

    val isCustomVideo = remember(splash.customImagePath) { isSplashVideoMedia(splash.customImagePath) }
    val customMotionInfo by produceState(MotionPhotoInfo(), splash.customImagePath, isCustomVideo) {
        value = if (isCustomVideo) MotionPhotoInfo() else MotionPhotoSupport.inspectAsync(splash.customImagePath)
    }

    val accentOptions = SplashAccentMode.entries
    val accentLabels = listOf(
        tr("cutout_ring_color_follow_theme", "跟随主题色"),
        tr("cutout_ring_color_follow_cover", "跟随封面取色"),
        tr("cutout_ring_color_custom", "自定义颜色"),
    )

    val layoutOptions = SplashLayoutStyle.entries
    val layoutLabels = listOf(
        tr("splash_follow_preset", "跟随预设"),
        tr("splash_layout_centered", "居中经典"),
        tr("splash_layout_bottom", "底部对齐"),
        tr("splash_layout_editorial", "极简留白"),
    )

    val resolvedBg = splash.resolvedBackgroundMode()

    LazyColumn(
        modifier = pageContentModifier(),
        state = listState,
        contentPadding = padding,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Standalone top master toggle card (no SmallTitle, matching CutoutRing & Appearance conventions).
        item(key = "splash_master_toggle") {
            SettingsHighlightItem("splash_enable") {
                SeamlessCard(
                    modifier = Modifier.fillMaxWidth(),
                    cornerRadius = 26.dp,
                    insideMargin = PaddingValues(0.dp),
                ) {
                    SwitchPreference(
                        title = tr("splash_enable", "启用启动界面"),
                        summary = tr("splash_enable_summary", "冷启动应用时展示自定义开屏动画与品牌画面"),
                        checked = splash.enabled,
                        onCheckedChange = { checked -> updateSplash { it.copy(enabled = checked) } },
                    )
                }
            }
        }

        item(key = "splash_settings_body") {
            BlurAnimatedVisibility(
                visible = splash.enabled,
                label = "splash-settings-body",
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    // Live interactive preview + curated preset strip
                    SettingsHighlightItem("splash_presets") {
                        SplashPreviewAndPresetsCard(
                            config = splash,
                            currentArtwork = currentArtwork,
                            previewAccentColor = previewAccentColor,
                            enterProgress = previewEnter.value,
                            replayNonce = previewReplayNonce,
                            onReplayPreview = { previewReplayNonce++ },
                            onFullscreenPreview = onPreviewSplash,
                            onSelectPreset = { preset ->
                                previewAccentColor = null
                                updateSplash { it.applyPreset(preset) }
                            },
                        )
                    }

                    // Group 1: Timing & Interaction
                    Group(tr("splash_group_timing", "时长与交互")) {
                        SettingsHighlightItem("splash_duration") {
                            val durationSec = splash.durationMs / 1000f
                            val durationRangeSec = SPLASH_DURATION_MS_RANGE.first / 1000f..SPLASH_DURATION_MS_RANGE.last / 1000f
                            EditableSliderPreference(
                                title = tr("splash_duration", "启动界面时长"),
                                value = durationSec,
                                valueText = formatSplashDuration(splash.durationMs),
                                valueRange = durationRangeSec,
                                steps = (SPLASH_DURATION_MS_RANGE.last - SPLASH_DURATION_MS_RANGE.first) / 100 - 1,
                                defaultValue = DEFAULT_SPLASH_DURATION_MS / 1000f,
                                onValueChange = { seconds ->
                                    val nextMs = ((seconds * 10f).roundToInt() * 100)
                                        .coerceIn(SPLASH_DURATION_MS_RANGE)
                                    if (nextMs != splash.durationMs) {
                                        updateSplash { it.copy(durationMs = nextMs) }
                                    }
                                },
                                onValueChangeFinished = {},
                            )
                        }
                        SettingsHighlightItem("splash_exit_transition") {
                            GlassDropdownPreference(
                                title = tr("splash_exit_transition", "退出动效"),
                                items = exitTransitionLabels,
                                selectedIndex = exitTransitionOptions.indexOf(splash.exitTransition).coerceAtLeast(0),
                                backdrop = backdrop,
                            ) { index ->
                                updateSplash { it.copy(exitTransition = exitTransitionOptions[index]) }
                            }
                        }
                        SettingsHighlightItem("splash_tap_to_skip") {
                            SwitchPreference(
                                title = tr("splash_tap_to_skip", "点击屏幕跳过"),
                                summary = tr("splash_tap_to_skip_summary", "展示期间轻点画面即可立即进入应用"),
                                checked = splash.tapToSkip,
                                onCheckedChange = { checked -> updateSplash { it.copy(tapToSkip = checked) } },
                            )
                        }
                        BlurAnimatedVisibility(
                            visible = splash.tapToSkip,
                            label = "splash-skip-hint-option",
                        ) {
                            SwitchPreference(
                                title = tr("splash_show_skip_hint", "显示跳过倒计时"),
                                summary = tr("splash_show_skip_hint_summary", "在右上角显示轻盈的倒计时跳过胶囊"),
                                checked = splash.showSkipHint,
                                onCheckedChange = { checked -> updateSplash { it.copy(showSkipHint = checked) } },
                            )
                        }
                    }

                    // Group 2: Visuals & Background
                    Group(tr("splash_group_visual", "画面与背景")) {
                        SettingsHighlightItem("splash_background") {
                            Column(Modifier.fillMaxWidth()) {
                                GlassDropdownPreference(
                                    title = tr("splash_theme_mode", "外观主题"),
                                    items = themeModeLabels,
                                    selectedIndex = themeModeOptions.indexOf(splash.themeMode).coerceAtLeast(0),
                                    backdrop = backdrop,
                                ) { index ->
                                    updateSplash { it.copy(themeMode = themeModeOptions[index]) }
                                }
                                GlassDropdownPreference(
                                    title = tr("splash_background_style", "背景样式"),
                                    items = backgroundLabels,
                                    selectedIndex = backgroundOptions.indexOf(splash.backgroundMode).coerceAtLeast(0),
                                    backdrop = backdrop,
                                ) { index ->
                                    updateSplash { it.copy(backgroundMode = backgroundOptions[index]) }
                                }
                            }
                        }

                        BlurAnimatedVisibility(
                            visible = resolvedBg == SplashBackgroundMode.CUSTOM_IMAGE,
                            label = "splash-custom-image-options",
                        ) {
                            SettingsHighlightItem("splash_custom_image") {
                                Column(Modifier.fillMaxWidth()) {
                                    Preference(
                                        title = tr("splash_custom_media", "自定义背景媒体"),
                                        summary = when {
                                            splash.customImagePath.isNotBlank() && isCustomVideo ->
                                                "${tr("local_image_selected", "已自定义")} · ${tr("splash_media_video_badge", "视频")}"
                                            splash.customImagePath.isNotBlank() && customMotionInfo.isDynamic ->
                                                "${tr("local_image_selected", "已自定义")} · ${tr("splash_media_live_badge", "实况照片")}"
                                            splash.customImagePath.isNotBlank() ->
                                                tr("local_image_selected", "已自定义")
                                            else ->
                                                tr("splash_custom_media_default", "未选择（支持图片、实况照片与视频）")
                                        },
                                    ) {
                                        imageSheetOpen = true
                                    }
                                    BlurAnimatedVisibility(
                                        visible = !isCustomVideo && customMotionInfo.isDynamic,
                                        label = "splash-live-photo-play-mode",
                                    ) {
                                        GlassDropdownPreference(
                                            title = tr("splash_live_photo_mode", "实况播放模式"),
                                            items = livePhotoModeLabels,
                                            selectedIndex = livePhotoModes.indexOf(splash.livePhotoPlayMode).coerceAtLeast(0),
                                            backdrop = backdrop,
                                        ) { index ->
                                            updateSplash { it.copy(livePhotoPlayMode = livePhotoModes[index]) }
                                        }
                                    }
                                    SliderPreference(
                                        title = tr("splash_image_blur", "背景模糊强度"),
                                        value = splash.imageBlurDp.toFloat(),
                                        range = SPLASH_IMAGE_BLUR_DP_RANGE.first.toFloat()..SPLASH_IMAGE_BLUR_DP_RANGE.last.toFloat(),
                                        valueText = "${splash.imageBlurDp} dp",
                                        steps = SPLASH_IMAGE_BLUR_DP_RANGE.last - SPLASH_IMAGE_BLUR_DP_RANGE.first - 1,
                                        defaultValue = 0f,
                                    ) { blur ->
                                        updateSplash { it.copy(imageBlurDp = blur.roundToInt()) }
                                    }
                                    SliderPreference(
                                        title = tr("splash_image_scrim", "背景压暗程度"),
                                        value = splash.imageScrimPercent.toFloat(),
                                        range = SPLASH_IMAGE_SCRIM_PERCENT_RANGE.first.toFloat()..SPLASH_IMAGE_SCRIM_PERCENT_RANGE.last.toFloat(),
                                        valueText = "${splash.imageScrimPercent}%",
                                        steps = SPLASH_IMAGE_SCRIM_PERCENT_RANGE.last - SPLASH_IMAGE_SCRIM_PERCENT_RANGE.first - 1,
                                        defaultValue = 32f,
                                    ) { scrim ->
                                        updateSplash { it.copy(imageScrimPercent = scrim.roundToInt()) }
                                    }
                                }
                            }
                        }

                        GlassDropdownPreference(
                            title = tr("splash_accent_source", "强调色来源"),
                            items = accentLabels,
                            selectedIndex = accentOptions.indexOf(splash.accentMode).coerceAtLeast(0),
                            backdrop = backdrop,
                        ) { index ->
                            val next = accentOptions[index]
                            if (next != SplashAccentMode.CUSTOM) previewAccentColor = null
                            updateSplash { it.copy(accentMode = next) }
                        }

                        BlurAnimatedVisibility(
                            visible = splash.accentMode == SplashAccentMode.CUSTOM,
                            label = "splash-custom-accent-color",
                        ) {
                            ThemeSeedColorPreference(
                                title = tr("splash_custom_accent", "自定义强调色"),
                                color = previewAccentColor ?: splash.customAccentColor,
                                onPreviewColor = { previewAccentColor = it },
                                onDismissPreview = { previewAccentColor = null },
                                onColorChange = { color ->
                                    previewAccentColor = null
                                    updateSplash {
                                        it.copy(
                                            accentMode = SplashAccentMode.CUSTOM,
                                            customAccentColor = color,
                                        )
                                    }
                                },
                            )
                        }
                    }

                    // Group 3: Brand, Layout & Copy
                    SettingsHighlightItem("splash_brand_copy") {
                        Group(tr("splash_group_brand", "品牌与文案")) {
                            GlassDropdownPreference(
                                title = tr("splash_layout_style", "画面排版"),
                                items = layoutLabels,
                                selectedIndex = layoutOptions.indexOf(splash.layoutStyle).coerceAtLeast(0),
                                backdrop = backdrop,
                            ) { index ->
                                updateSplash { it.copy(layoutStyle = layoutOptions[index]) }
                            }
                            SwitchPreference(
                                title = tr("splash_show_logo", "显示应用图标"),
                                checked = splash.showLogo,
                                onCheckedChange = { checked -> updateSplash { it.copy(showLogo = checked) } },
                            )
                            SwitchPreference(
                                title = tr("splash_show_title", "显示品牌标题"),
                                checked = splash.showTitle,
                                onCheckedChange = { checked -> updateSplash { it.copy(showTitle = checked) } },
                            )
                            BlurAnimatedVisibility(
                                visible = splash.showTitle,
                                label = "splash-custom-title-row",
                            ) {
                                Preference(
                                    title = tr("splash_custom_title", "自定义标题"),
                                    summary = splash.customTitle.trim().ifBlank { "Aura Player" },
                                ) {
                                    textDraft = splash.customTitle
                                    textTarget = SplashTextFieldTarget.TITLE
                                }
                            }
                            SwitchPreference(
                                title = tr("splash_show_tagline", "显示标语"),
                                checked = splash.showTagline,
                                onCheckedChange = { checked -> updateSplash { it.copy(showTagline = checked) } },
                            )
                            BlurAnimatedVisibility(
                                visible = splash.showTagline,
                                label = "splash-custom-tagline-row",
                            ) {
                                Preference(
                                    title = tr("splash_custom_tagline", "自定义标语"),
                                    summary = splash.customTagline.trim().ifBlank {
                                        tr("splash_default_tagline", "聆听纯粹之声")
                                    },
                                ) {
                                    textDraft = splash.customTagline
                                    textTarget = SplashTextFieldTarget.TAGLINE
                                }
                            }
                            SwitchPreference(
                                title = tr("splash_show_version", "显示版本号"),
                                checked = splash.showVersion,
                                onCheckedChange = { checked -> updateSplash { it.copy(showVersion = checked) } },
                            )
                            SwitchPreference(
                                title = tr("splash_show_progress", "显示启动进度条"),
                                checked = splash.showProgressBar,
                                onCheckedChange = { checked -> updateSplash { it.copy(showProgressBar = checked) } },
                            )
                            Preference(
                                title = tr("splash_reset_defaults", "恢复默认设置"),
                                summary = tr("splash_reset_defaults_summary", "将启动界面预设、时长与自定义外观还原为初始值"),
                            ) {
                                confirmReset = true
                            }
                        }
                    }
                }
            }
        }
    }

    SplashImagePickerSheet(
        show = imageSheetOpen,
        savedPath = splash.customImagePath,
        onDismiss = { imageSheetOpen = false },
        onSaved = { path -> updateSplash { it.copy(customImagePath = path) } },
    )

    val editingText = textTarget
    val textTitle = when (editingText) {
        SplashTextFieldTarget.TITLE -> tr("splash_custom_title", "自定义标题")
        SplashTextFieldTarget.TAGLINE -> tr("splash_custom_tagline", "自定义标语")
        null -> ""
    }
    val textPlaceholder = when (editingText) {
        SplashTextFieldTarget.TITLE -> "Aura Player"
        SplashTextFieldTarget.TAGLINE -> tr("splash_default_tagline", "聆听纯粹之声")
        null -> ""
    }
    AuraInputSheet(
        show = editingText != null,
        title = textTitle,
        summary = tr("splash_text_blank_hint", "留空将恢复默认文案"),
        onDismissRequest = { textTarget = null },
        confirmLabel = tr("save", "保存"),
        onConfirm = {
            val trimmed = textDraft.trim()
            when (editingText) {
                SplashTextFieldTarget.TITLE -> updateSplash { it.copy(customTitle = trimmed) }
                SplashTextFieldTarget.TAGLINE -> updateSplash { it.copy(customTagline = trimmed) }
                null -> Unit
            }
            textTarget = null
        },
    ) {
        MochiFormField(
            value = textDraft,
            onValueChange = { next ->
                val maxLen = if (editingText == SplashTextFieldTarget.TITLE) 40 else 64
                if (next.length <= maxLen) textDraft = next
            },
            singleLine = true,
            label = textPlaceholder,
            useLabelAsPlaceholder = true,
            modifier = Modifier.fillMaxWidth(),
        )
    }

    WindowDialog(
        show = confirmReset,
        title = tr("splash_reset_confirm_title", "恢复启动界面默认设置？"),
        summary = tr("splash_reset_confirm_summary", "将重置预设、显示时长、自定义文案与背景图片设置"),
        onDismissRequest = { confirmReset = false },
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            GlassDialogButton({ confirmReset = false }, Modifier.weight(1f)) {
                Text(tr("cancel", "取消"))
            }
            GlassDialogButton(
                onClick = {
                    previewAccentColor = null
                    confirmReset = false
                    scope.launch { SplashBackgroundMedia.clear(context) }
                    model.updateSettings { it.copy(splash = SplashScreenConfig()) }
                },
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.buttonColorsPrimary(),
            ) {
                Text(tr("reset", "重置"))
            }
        }
    }
}

@Composable
private fun SplashPreviewAndPresetsCard(
    config: SplashScreenConfig,
    currentArtwork: String,
    previewAccentColor: Int?,
    enterProgress: Float,
    replayNonce: Int,
    onReplayPreview: () -> Unit,
    onFullscreenPreview: () -> Unit,
    onSelectPreset: (SplashPreset) -> Unit,
) {
    val scheme = MiuixTheme.colorScheme
    val dark = scheme.surface.luminance() < 0.5f
    val frameShape = RoundedCornerShape(24.dp)

    SeamlessCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 26.dp,
        insideMargin = PaddingValues(16.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // Centered realistic phone-ratio live preview stage
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .width(156.dp)
                        .height(276.dp)
                        .clip(frameShape)
                        .border(
                            width = 1.dp,
                            color = scheme.outline.copy(alpha = if (dark) 0.40f else 0.25f),
                            shape = frameShape,
                        )
                        .clickable(onClick = onReplayPreview),
                ) {
                    SplashScreenStage(
                        config = config,
                        currentArtwork = currentArtwork,
                        previewAccentColor = previewAccentColor,
                        enterProgress = enterProgress,
                        elapsedProgress = 0.62f,
                        remainingMs = config.durationMs,
                        animateMotion = true,
                        applySafeInsets = false,
                        replayNonce = replayNonce,
                        isInteractiveSkipVisible = config.tapToSkip && config.showSkipHint,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }

            // Summary + Single Primary CTA
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = splashPresetLabel(config.preset),
                        style = MiuixTheme.textStyles.body1,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${formatSplashDuration(config.durationMs)} · ${splashPresetDescription(config.preset)}",
                        style = MiuixTheme.textStyles.body2,
                        color = scheme.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                GlassDialogButton(
                    onClick = onFullscreenPreview,
                    colors = ButtonDefaults.buttonColorsPrimary(),
                ) {
                    Text(tr("splash_fullscreen_preview", "全屏预览"))
                }
            }

            HorizontalDivider(color = scheme.outline.copy(alpha = 0.16f))

            // Curated built-in preset gallery strip
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = tr("splash_presets_title", "内置预设"),
                    style = MiuixTheme.textStyles.body2,
                    fontWeight = FontWeight.Medium,
                    color = scheme.onSurfaceVariantSummary,
                )
                LazyRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(SplashPreset.entries, key = { it.key }) { preset ->
                        SplashPresetTile(
                            preset = preset,
                            selected = config.preset == preset,
                            baseConfig = config,
                            currentArtwork = currentArtwork,
                            onClick = { onSelectPreset(preset) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SplashPresetTile(
    preset: SplashPreset,
    selected: Boolean,
    baseConfig: SplashScreenConfig,
    currentArtwork: String,
    onClick: () -> Unit,
) {
    val scheme = MiuixTheme.colorScheme
    val borderColor by animateColorAsState(
        targetValue = if (selected) scheme.primary else scheme.outline.copy(alpha = 0.25f),
        animationSpec = tween(220),
        label = "splashPresetTileBorder",
    )
    val labelColor by animateColorAsState(
        targetValue = if (selected) scheme.primary else scheme.onSurfaceVariantSummary,
        animationSpec = tween(220),
        label = "splashPresetTileLabel",
    )
    val previewConfig = remember(preset, baseConfig.themeMode, baseConfig.customImagePath, baseConfig.accentMode, baseConfig.customAccentColor) {
        baseConfig.applyPreset(preset).copy(
            showSkipHint = false,
            showVersion = false,
        )
    }
    val tileShape = RoundedCornerShape(16.dp)

    Column(
        modifier = Modifier
            .width(78.dp)
            .clip(RoundedCornerShape(18.dp))
            .selectable(
                selected = selected,
                role = Role.RadioButton,
                onClick = onClick,
            )
            .padding(vertical = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .width(74.dp)
                .height(114.dp)
                .clip(tileShape)
                .border(
                    width = if (selected) 2.5.dp else 1.dp,
                    color = borderColor,
                    shape = tileShape,
                ),
        ) {
            SplashScreenStage(
                config = previewConfig,
                currentArtwork = currentArtwork,
                enterProgress = 1f,
                elapsedProgress = 0.5f,
                animateMotion = false,
                applySafeInsets = false,
                isInteractiveSkipVisible = false,
                compactThumbnail = true,
                modifier = Modifier.fillMaxSize(),
            )
        }
        Text(
            text = splashPresetLabel(preset),
            style = MiuixTheme.textStyles.footnote1,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = labelColor,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun SplashImagePickerSheet(
    show: Boolean,
    savedPath: String,
    onDismiss: () -> Unit,
    onSaved: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var draftMedia by remember(show, savedPath) { mutableStateOf<PickedSplashMedia?>(null) }
    var draftCleared by remember(show, savedPath) { mutableStateOf(false) }
    var selecting by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    val savedIsVideo = remember(savedPath) { isSplashVideoMedia(savedPath) }
    val savedVideoThumb by produceState<ImageBitmap?>(null, savedPath, savedIsVideo, draftCleared) {
        value = if (!draftCleared && savedIsVideo && savedPath.isNotBlank()) {
            loadSplashVideoThumbnail(savedPath, maxEdge = 640)?.asImageBitmap()
        } else {
            null
        }
    }

    val pickMedia = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        selecting = true
        scope.launch {
            try {
                draftMedia = SplashBackgroundMedia.pick(context, uri)
                draftCleared = false
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                errorMessage = tr("splash_media_pick_failed", "无法读取所选媒体，请选择有效的图片、实况照片或不超过 120 MB 的视频")
            } finally {
                selecting = false
            }
        }
    }

    fun dismissAndCleanup() {
        scope.launch { SplashBackgroundMedia.clearStaging(context) }
        onDismiss()
    }

    AuraInputSheet(
        show = show,
        title = tr("splash_custom_media", "自定义背景媒体"),
        dismissEnabled = !selecting,
        onDismissRequest = ::dismissAndCleanup,
        confirmEnabled = !selecting,
        confirmLabel = tr("save", "保存"),
        onConfirm = {
            val picked = draftMedia
            val cleared = draftCleared
            if (picked == null && !cleared) {
                dismissAndCleanup()
                return@AuraInputSheet
            }
            selecting = true
            scope.launch {
                try {
                    val nextPath = if (picked != null) {
                        SplashBackgroundMedia.save(context, picked)
                    } else {
                        SplashBackgroundMedia.clear(context)
                        ""
                    }
                    onSaved(nextPath)
                    onDismiss()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    errorMessage = tr("splash_media_pick_failed", "无法读取所选媒体，请选择有效的图片、实况照片或不超过 120 MB 的视频")
                } finally {
                    selecting = false
                }
            }
        },
    ) {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            Box(
                modifier = Modifier
                    .widthIn(max = 180.dp)
                    .fillMaxWidth()
                    .aspectRatio(9f / 16f)
                    .clip(RoundedCornerShape(22.dp))
                    .background(MiuixTheme.colorScheme.surfaceContainer),
                contentAlignment = Alignment.Center,
            ) {
                val activePath = if (draftCleared) "" else savedPath
                val picked = draftMedia
                when {
                    picked is PickedSplashMedia.Video && picked.thumbnail != null -> {
                        Image(
                            bitmap = picked.thumbnail.asImageBitmap(),
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    picked is PickedSplashMedia.ImageOrLive -> {
                        AsyncImage(
                            model = ImageRequest.Builder(context)
                                .data(picked.bytes)
                                .size(640)
                                .build(),
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    savedVideoThumb != null -> {
                        Image(
                            bitmap = savedVideoThumb!!,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    activePath.isNotBlank() && !savedIsVideo -> {
                        AsyncImage(
                            model = ImageRequest.Builder(context)
                                .data(activePath)
                                .size(640)
                                .build(),
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    else -> {
                        Image(
                            imageVector = MiuixIcons.Symbol.Music1.toImageVector(),
                            contentDescription = null,
                            modifier = Modifier.size(36.dp),
                            colorFilter = ColorFilter.tint(MiuixTheme.colorScheme.primary),
                        )
                    }
                }
            }
        }
        AuraSheetListCard {
            MochiSheetListRow(
                title = tr("select_file", "选择文件"),
                chevron = true,
                enabled = !selecting,
                onClick = { pickMedia.launch(arrayOf("image/*", "video/*")) },
            )
            MochiSheetListRow(
                title = tr("restore", "恢复"),
                enabled = !selecting && !draftCleared && (draftMedia != null || savedPath.isNotBlank()),
                onClick = {
                    draftMedia = null
                    draftCleared = true
                },
            )
        }
    }

    WindowDialog(
        show = errorMessage != null,
        title = tr("notice", "提示"),
        summary = errorMessage,
        onDismissRequest = { errorMessage = null },
    ) {
        GlassDialogButton({ errorMessage = null }, Modifier.fillMaxWidth()) {
            Text(tr("ok", "确定"))
        }
    }
}

internal fun splashPresetLabel(preset: SplashPreset): String = when (preset) {
    SplashPreset.AURA_FLOW -> tr("splash_preset_aura_flow", "流光极境")
    SplashPreset.EDITORIAL_MINIMAL -> tr("splash_preset_editorial", "极简画廊")
    SplashPreset.VINYL_STAGE -> tr("splash_preset_vinyl", "黑胶律动")
    SplashPreset.COVER_AMBIENT -> tr("splash_preset_cover", "封面氛围")
    SplashPreset.GLASS_PRISM -> tr("splash_preset_prism", "液态棱镜")
    SplashPreset.POSTER_IMAGE -> tr("splash_preset_poster", "自定义海报")
}

private fun splashPresetDescription(preset: SplashPreset): String = when (preset) {
    SplashPreset.AURA_FLOW -> tr("splash_preset_aura_flow_desc", "柔光流动与居中品牌标识")
    SplashPreset.EDITORIAL_MINIMAL -> tr("splash_preset_editorial_desc", "纯净留白与左下排版")
    SplashPreset.VINYL_STAGE -> tr("splash_preset_vinyl_desc", "黑胶唱片与声波脉冲")
    SplashPreset.COVER_AMBIENT -> tr("splash_preset_cover_desc", "随当前歌曲封面变化")
    SplashPreset.GLASS_PRISM -> tr("splash_preset_prism_desc", "磨砂棱镜与进度指示")
    SplashPreset.POSTER_IMAGE -> tr("splash_preset_poster_desc", "全屏背景海报与底部文案")
}

private fun formatSplashDuration(durationMs: Int): String {
    val seconds = durationMs / 1000f
    return tr("splash_duration_seconds", "%.1f 秒").format(Locale.US, seconds)
}
