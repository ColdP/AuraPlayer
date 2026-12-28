// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import btm.m.auraplayer.AuraViewModel
import btm.m.auraplayer.audio.AmbientPreset
import btm.m.auraplayer.audio.OutputWaveform
import btm.m.auraplayer.data.Song
import btm.m.auraplayer.playback.DEFAULT_PLAYBACK_SPEED
import btm.m.auraplayer.playback.PLAYBACK_SPEED_PRESETS
import btm.m.auraplayer.ui.player.ambientPresetLabel
import btm.m.auraplayer.ui.player.rememberPlayerMonetPalette
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import ui.feice.mochi.basic.MochiButton
import ui.feice.mochi.basic.MochiButtonStyle
import java.util.Calendar
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

private const val BEAT_LAB_PREFS = "aura.beat_lab"
private const val KEY_BEST_SCORE = "rhythm_best_score"
private const val LANE_COUNT = 4
private const val HIT_LINE_FRAC = 0.84f
private const val NOTE_SPEED_PER_SEC = 0.72f
private const val WINDOW_PERFECT = 0.055f
private const val WINDOW_GREAT = 0.11f
private const val WINDOW_GOOD = 0.165f

private enum class BeatLabTab { RHYTHM, BPM_RADAR, ORACLE }

private class RhythmNote(var lane: Int, var y: Float, var alive: Boolean = true, var judged: Boolean = false)
private class HitRing(var lane: Int, var progress: Float, var color: Color, var alive: Boolean = true)

private class RhythmGameEngine(initialBest: Int) {
    val notes = ArrayList<RhythmNote>(48)
    val rings = ArrayList<HitRing>(16)
    val laneFlash = FloatArray(LANE_COUNT)
    val bandAvg = FloatArray(LANE_COUNT)
    val lastSpawnSec = FloatArray(LANE_COUNT) { -10f }

    var running = false
    var elapsedSec = 0f
    var demoBeatAccum = 0f
    var demoStep = 0
    var score = 0
    var combo = 0
    var maxCombo = 0
    var bestScore = initialBest
    var totalJudged = 0
    var hitCount = 0
    var lastJudgeKind = 0 // 0=none, 1=perfect, 2=great, 3=good, 4=miss
    var lastJudgeTimer = 0f
    var liveDetected = false
    var dirtyScore = false
    var newBestAchieved = false

    val accuracyPercent: Int
        get() = if (totalJudged <= 0) 100 else ((hitCount.toFloat() / totalJudged) * 100f).roundToInt().coerceIn(0, 100)

    fun reset() {
        notes.clear()
        rings.clear()
        laneFlash.fill(0f)
        bandAvg.fill(0f)
        lastSpawnSec.fill(-10f)
        elapsedSec = 0f
        demoBeatAccum = 0f
        demoStep = 0
        score = 0
        combo = 0
        maxCombo = 0
        totalJudged = 0
        hitCount = 0
        lastJudgeKind = 0
        lastJudgeTimer = 0f
        newBestAchieved = false
        dirtyScore = true
    }

    fun step(dt: Float, spectrum: FloatArray?, hasFreshAudio: Boolean) {
        for (i in 0 until LANE_COUNT) {
            laneFlash[i] = (laneFlash[i] - dt * 4.5f).coerceAtLeast(0f)
        }
        if (lastJudgeTimer > 0f) {
            lastJudgeTimer = (lastJudgeTimer - dt).coerceAtLeast(0f)
        }
        for (ring in rings) {
            if (!ring.alive) continue
            ring.progress += dt * 3.1f
            if (ring.progress >= 1f) ring.alive = false
        }
        for (i in rings.lastIndex downTo 0) {
            if (!rings[i].alive) rings.removeAt(i)
        }

        if (!running) return
        elapsedSec += dt
        liveDetected = hasFreshAudio && spectrum != null && spectrum.size >= OutputWaveform.SPECTRUM_BANDS

        if (liveDetected && spectrum != null) {
            var spawned = 0
            for (lane in 0 until LANE_COUNT) {
                val b0 = spectrum[lane * 2]
                val b1 = spectrum[lane * 2 + 1]
                val energy = (b0 + b1) * 0.5f
                val avg = bandAvg[lane]
                bandAvg[lane] = avg + (energy - avg) * (dt * 3.2f).coerceIn(0f, 1f)
                val threshold = max(0.11f, avg * 1.38f + 0.045f)
                val minGap = if (lane == 0 || lane == 1) 0.24f else 0.28f
                if (energy > threshold && (elapsedSec - lastSpawnSec[lane]) >= minGap && spawned < 2) {
                    spawnNote(lane)
                    spawned++
                }
            }
        } else {
            // Fun 116 BPM fallback groove so the game is always playable even when paused.
            val stepSec = 60f / 116f / 2f
            demoBeatAccum += dt
            while (demoBeatAccum >= stepSec) {
                demoBeatAccum -= stepSec
                val pattern = DEMO_PATTERNS[demoStep % DEMO_PATTERNS.size]
                if (pattern >= 0) spawnNote(pattern)
                if (demoStep % 8 == 0) spawnNote((pattern + 2) % LANE_COUNT)
                demoStep++
            }
        }

        val travel = NOTE_SPEED_PER_SEC * dt
        for (note in notes) {
            if (!note.alive) continue
            note.y += travel
            if (!note.judged && note.y > HIT_LINE_FRAC + WINDOW_GOOD + 0.03f) {
                note.judged = true
                note.alive = false
                registerJudge(4, note.lane, Color(0xFFFF5C77))
            } else if (note.y > 1.12f) {
                note.alive = false
            }
        }
        for (i in notes.lastIndex downTo 0) {
            if (!notes[i].alive) notes.removeAt(i)
        }
    }

    private fun spawnNote(lane: Int) {
        lastSpawnSec[lane] = elapsedSec
        if (notes.size < 42) notes.add(RhythmNote(lane, -0.05f))
    }

    fun tapLane(lane: Int, laneColor: Color): Int {
        if (lane !in 0 until LANE_COUNT) return 0
        laneFlash[lane] = 1f
        if (!running) return 0
        var best: RhythmNote? = null
        var bestDist = Float.MAX_VALUE
        for (note in notes) {
            if (!note.alive || note.judged || note.lane != lane) continue
            val d = abs(note.y - HIT_LINE_FRAC)
            if (d < bestDist) {
                bestDist = d
                best = note
            }
        }
        val target = best
        if (target != null && bestDist <= WINDOW_GOOD) {
            target.judged = true
            target.alive = false
            val kind = when {
                bestDist <= WINDOW_PERFECT -> 1
                bestDist <= WINDOW_GREAT -> 2
                else -> 3
            }
            registerJudge(kind, lane, laneColor)
            return kind
        }
        rings.add(HitRing(lane, 0.1f, laneColor.copy(alpha = 0.45f)))
        return 0
    }

    private fun registerJudge(kind: Int, lane: Int, color: Color) {
        lastJudgeKind = kind
        lastJudgeTimer = 0.72f
        totalJudged++
        if (kind == 4) {
            combo = 0
        } else {
            hitCount++
            combo++
            if (combo > maxCombo) maxCombo = combo
            val basePts = when (kind) {
                1 -> 300
                2 -> 200
                else -> 100
            }
            val mult = 1 + (combo / 10).coerceAtMost(4)
            score += basePts * mult
            if (score > bestScore) {
                bestScore = score
                newBestAchieved = true
            }
            rings.add(HitRing(lane, 0f, color))
        }
        dirtyScore = true
    }

    private companion object {
        val DEMO_PATTERNS = intArrayOf(0, -1, 2, -1, 1, 3, -1, 2, 0, -1, 3, 1, -1, 2, 0, -1)
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
internal fun AuraBeatLabPage(
    model: AuraViewModel,
    padding: PaddingValues,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val waveform = model.app.effects.outputWaveform
    val currentSong = model.current
    val artwork = currentSong?.artwork.orEmpty()
    val palette = rememberPlayerMonetPalette(artwork)
    val accent = remember(palette, currentSong?.key) {
        if (currentSong != null) Color(palette.primary.tone(62)) else Color(0xFF6E92D8)
    }
    val secondaryAccent = remember(palette, currentSong?.key) {
        if (currentSong != null) Color(palette.tertiary.tone(68)) else Color(0xFFB388FF)
    }

    var activeTab by remember { mutableStateOf(BeatLabTab.RHYTHM) }

    LifecycleResumeEffect(waveform) {
        waveform.spectrumEnabled = true
        onPauseOrDispose { waveform.spectrumEnabled = false }
    }

    AuraMochiTheme {
        LazyColumn(
            modifier = pageContentModifier(),
            contentPadding = padding,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
        item("track_strip") {
            BeatLabTrackStrip(
                song = currentSong,
                playing = model.playing,
                accent = accent,
                onTogglePlay = {
                    view.performAuraHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                    model.togglePlayback()
                },
                onNext = {
                    view.performAuraHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                    model.next()
                },
            )
        }
        item("tabs") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(MiuixTheme.colorScheme.surfaceContainer)
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                val tabs = listOf(
                    BeatLabTab.RHYTHM to tr("beat_lab_tab_rhythm", "音符捕手"),
                    BeatLabTab.BPM_RADAR to tr("beat_lab_tab_bpm", "拍速雷达"),
                    BeatLabTab.ORACLE to tr("beat_lab_tab_oracle", "今日乐签"),
                )
                for ((tab, label) in tabs) {
                    val selected = activeTab == tab
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (selected) accent.copy(alpha = 0.22f) else Color.Transparent)
                            .clickable {
                                if (!selected) {
                                    view.performAuraHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                    activeTab = tab
                                }
                            }
                            .padding(vertical = 10.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = label,
                            color = if (selected) accent else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            fontSize = 13.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        item("content") {
            AnimatedContent(
                targetState = activeTab,
                transitionSpec = { fadeIn() togetherWith fadeOut() },
                label = "beatLabTabContent",
            ) { tab ->
                when (tab) {
                    BeatLabTab.RHYTHM -> RhythmCatcherSection(
                        context = context,
                        waveform = waveform,
                        musicPlaying = model.playing,
                        accent = accent,
                        secondaryAccent = secondaryAccent,
                    )
                    BeatLabTab.BPM_RADAR -> BpmRadarSection(
                        model = model,
                        waveform = waveform,
                        accent = accent,
                        secondaryAccent = secondaryAccent,
                    )
                    BeatLabTab.ORACLE -> MusicOracleSection(
                        model = model,
                        accent = accent,
                        secondaryAccent = secondaryAccent,
                    )
                }
            }
        }
        }
    }
}

@Composable
private fun BeatLabTrackStrip(
    song: Song?,
    playing: Boolean,
    accent: Color,
    onTogglePlay: () -> Unit,
    onNext: () -> Unit,
) {
    val surface = MiuixTheme.colorScheme.surfaceContainer
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(surface)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Artwork(song?.artwork.orEmpty(), Modifier.size(44.dp), cornerRadius = 12.dp)
        Column(Modifier.weight(1f)) {
            Text(
                text = song?.title ?: tr("beat_lab_title", "律动实验室"),
                style = MiuixTheme.textStyles.body1,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = song?.artist ?: tr("beat_lab_subtitle", "音符捕手 · 拍速雷达 · 今日乐签"),
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Box(
            modifier = Modifier
                .size(38.dp)
                .clip(CircleShape)
                .background(accent.copy(alpha = 0.18f))
                .clickable(onClick = onTogglePlay),
            contentAlignment = Alignment.Center,
        ) {
            ui.feice.mochi.icons.MochiIonicon(
                name = if (playing) "pause" else "play",
                style = ui.feice.mochi.icons.MochiIconStyle.Filled,
                tint = accent,
            )
        }
        Box(
            modifier = Modifier
                .size(38.dp)
                .clip(CircleShape)
                .background(MiuixTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
                .clickable(onClick = onNext),
            contentAlignment = Alignment.Center,
        ) {
            ui.feice.mochi.icons.MochiIonicon(
                name = "play-forward",
                style = ui.feice.mochi.icons.MochiIconStyle.Filled,
                tint = MiuixTheme.colorScheme.onSurface,
            )
        }
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
private fun RhythmCatcherSection(
    context: Context,
    waveform: OutputWaveform,
    musicPlaying: Boolean,
    accent: Color,
    secondaryAccent: Color,
) {
    val view = LocalView.current
    val prefs = remember(context) { context.getSharedPreferences(BEAT_LAB_PREFS, Context.MODE_PRIVATE) }
    val engine = remember { RhythmGameEngine(prefs.getInt(KEY_BEST_SCORE, 0)) }
    val laneColors = remember(accent, secondaryAccent) {
        arrayOf(
            accent,
            lerp(accent, secondaryAccent, 0.35f),
            lerp(accent, secondaryAccent, 0.72f),
            secondaryAccent,
        )
    }
    // Precompute per-lane colors and normalized vertical brushes to avoid per-frame allocations at 120 Hz.
    val noteOuterColors = remember(laneColors) { Array(LANE_COUNT) { laneColors[it].copy(alpha = 0.34f) } }
    val noteInnerColors = remember(laneColors) { Array(LANE_COUNT) { lerp(laneColors[it], Color.White, 0.38f) } }
    val trailBrushes = remember(laneColors) {
        Array(LANE_COUNT) { lane ->
            Brush.verticalGradient(
                listOf(Color.Transparent, laneColors[lane].copy(alpha = 0.55f)),
                startY = 0f,
                endY = 1f,
            )
        }
    }
    val flashBrushes = remember(laneColors) {
        Array(LANE_COUNT) { lane ->
            Brush.verticalGradient(
                listOf(Color.Transparent, laneColors[lane]),
                startY = 0f,
                endY = 1f,
            )
        }
    }

    var frameTick by remember { mutableIntStateOf(0) }
    var runningUi by remember { mutableStateOf(false) }
    var scoreUi by remember { mutableIntStateOf(0) }
    var comboUi by remember { mutableIntStateOf(0) }
    var bestUi by remember { mutableIntStateOf(engine.bestScore) }
    var accuracyUi by remember { mutableIntStateOf(100) }
    var liveModeUi by remember { mutableStateOf(false) }
    var judgeKindUi by remember { mutableIntStateOf(0) }

    LaunchedEffect(waveform) {
        var lastNanos = 0L
        while (isActive) {
            withFrameNanos { now ->
                val dt = if (lastNanos == 0L) 0.016f else ((now - lastNanos) / 1_000_000_000f).coerceIn(0f, 0.05f)
                lastNanos = now
                val snap = waveform.snapshot
                val fresh = musicPlaying && snap != null && (now - snap.updatedNanos) < 280_000_000L
                engine.step(dt, snap?.spectrum, fresh)
                if (engine.dirtyScore) {
                    engine.dirtyScore = false
                    scoreUi = engine.score
                    comboUi = engine.combo
                    bestUi = engine.bestScore
                    accuracyUi = engine.accuracyPercent
                    judgeKindUi = if (engine.lastJudgeTimer > 0f) engine.lastJudgeKind else 0
                    if (engine.newBestAchieved) {
                        engine.newBestAchieved = false
                        prefs.edit().putInt(KEY_BEST_SCORE, engine.bestScore).apply()
                    }
                } else if (judgeKindUi != 0 && engine.lastJudgeTimer <= 0f) {
                    judgeKindUi = 0
                }
                if (liveModeUi != engine.liveDetected) liveModeUi = engine.liveDetected
                frameTick++
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // HUD metrics row
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(MiuixTheme.colorScheme.surfaceContainer)
                .padding(horizontal = 14.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            BeatStatItem(tr("beat_lab_score", "得分"), scoreUi.toString(), accent)
            BeatStatItem(tr("beat_lab_combo", "连击"), "${comboUi}×", secondaryAccent)
            BeatStatItem(tr("beat_lab_accuracy", "准度"), "$accuracyUi%", MiuixTheme.colorScheme.onSurface)
            BeatStatItem(tr("beat_lab_best", "最高"), bestUi.toString(), MiuixTheme.colorScheme.onSurfaceVariantSummary)
        }

        // Playfield Canvas
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(380.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(
                    Brush.verticalGradient(
                        listOf(
                            Color(0xFF0B0E17),
                            Color(0xFF101524),
                            Color(0xFF161A2C),
                        ),
                    ),
                )
                .pointerInput(laneColors) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent()
                            if (event.type == PointerEventType.Press) {
                                val w = size.width.coerceAtLeast(1)
                                for (change in event.changes) {
                                    if (!change.previousPressed && change.pressed) {
                                        val lane = ((change.position.x / w) * LANE_COUNT).toInt().coerceIn(0, LANE_COUNT - 1)
                                        val judged = engine.tapLane(lane, laneColors[lane])
                                        when (judged) {
                                            1 -> view.performAuraHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                                            2, 3 -> view.performAuraHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                            else -> view.performAuraHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                                        }
                                        change.consume()
                                    }
                                }
                            }
                        }
                    }
                },
        ) {
            Canvas(Modifier.fillMaxSize()) {
                // Read tick strictly inside Canvas draw scope so Compose never recomposes at 60-120 Hz.
                val _tick = frameTick
                val laneW = size.width / LANE_COUNT
                val hitY = size.height * HIT_LINE_FRAC
                val padInset = 10.dp.toPx()
                val padW = (laneW - 20.dp.toPx()).coerceAtLeast(8f)
                val padH = 18.dp.toPx()
                val padCorner = CornerRadius(9.dp.toPx(), 9.dp.toPx())
                val trailH = 44.dp.toPx()
                val trailW = laneW * 0.60f
                val outerW = laneW * 0.76f
                val outerH = 22.dp.toPx()
                val outerHalfH = 11.dp.toPx()
                val outerCorner = CornerRadius(11.dp.toPx(), 11.dp.toPx())
                val innerW = laneW * 0.62f
                val innerH = 14.dp.toPx()
                val innerHalfH = 7.dp.toPx()
                val innerCorner = CornerRadius(7.dp.toPx(), 7.dp.toPx())
                val flashTop = size.height * 0.2f
                val flashH = size.height * 0.8f
                val lineStroke = 1.dp.toPx()
                val unitTrailCorner = CornerRadius(
                    10.dp.toPx() / trailW.coerceAtLeast(1f),
                    10.dp.toPx() / trailH.coerceAtLeast(1f),
                )

                // Lane backgrounds & flash
                for (lane in 0 until LANE_COUNT) {
                    val left = lane * laneW
                    val flash = engine.laneFlash[lane]
                    if (flash > 0.01f) {
                        withTransform({
                            translate(left, flashTop)
                            scale(laneW, flashH, Offset.Zero)
                        }) {
                            drawRect(
                                brush = flashBrushes[lane],
                                topLeft = Offset.Zero,
                                size = Size(1f, 1f),
                                alpha = flash * 0.28f,
                            )
                        }
                    }
                    if (lane > 0) {
                        drawLine(
                            color = Color.White.copy(alpha = 0.07f),
                            start = Offset(left, 0f),
                            end = Offset(left, size.height),
                            strokeWidth = lineStroke,
                        )
                    }
                    // Receptor pad at hit line
                    drawRoundRect(
                        color = laneColors[lane].copy(alpha = 0.16f + flash * 0.45f),
                        topLeft = Offset(left + padInset, hitY - 9.dp.toPx()),
                        size = Size(padW, padH),
                        cornerRadius = padCorner,
                    )
                }

                // Glowing hit line
                drawLine(
                    color = Color.White.copy(alpha = 0.35f),
                    start = Offset(0f, hitY),
                    end = Offset(size.width, hitY),
                    strokeWidth = 2.dp.toPx(),
                )

                // Falling notes with luminous trails
                for (note in engine.notes) {
                    if (!note.alive) continue
                    val lane = note.lane
                    val cx = (lane + 0.5f) * laneW
                    val cy = note.y * size.height
                    withTransform({
                        translate(cx - trailW * 0.5f, cy - trailH)
                        scale(trailW, trailH, Offset.Zero)
                    }) {
                        drawRoundRect(
                            brush = trailBrushes[lane],
                            topLeft = Offset.Zero,
                            size = Size(1f, 1f),
                            cornerRadius = unitTrailCorner,
                        )
                    }
                    drawRoundRect(
                        color = noteOuterColors[lane],
                        topLeft = Offset(cx - outerW * 0.5f, cy - outerHalfH),
                        size = Size(outerW, outerH),
                        cornerRadius = outerCorner,
                    )
                    drawRoundRect(
                        color = noteInnerColors[lane],
                        topLeft = Offset(cx - innerW * 0.5f, cy - innerHalfH),
                        size = Size(innerW, innerH),
                        cornerRadius = innerCorner,
                    )
                }

                // Expanding shockwave rings
                for (ring in engine.rings) {
                    if (!ring.alive) continue
                    val cx = (ring.lane + 0.5f) * laneW
                    val radius = (12.dp.toPx() + ring.progress * 44.dp.toPx())
                    drawCircle(
                        color = ring.color.copy(alpha = (1f - ring.progress) * 0.85f),
                        radius = radius,
                        center = Offset(cx, hitY),
                        style = Stroke(width = (3.5f * (1f - ring.progress * 0.6f)).dp.toPx()),
                    )
                }
            }

            // Top badge showing live audio detection vs demo beat
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 12.dp)
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.10f))
                    .padding(horizontal = 12.dp, vertical = 5.dp),
            ) {
                Text(
                    text = if (liveModeUi) tr("beat_lab_live_mode", "实时频谱驱动") else tr("beat_lab_demo_mode", "律动演示模式 · 116 BPM"),
                    color = Color.White.copy(alpha = 0.86f),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                )
            }

            // Judgement label
            if (judgeKindUi != 0) {
                val (label, color) = when (judgeKindUi) {
                    1 -> tr("beat_lab_judge_perfect", "PERFECT") to Color(0xFFFFD166)
                    2 -> tr("beat_lab_judge_great", "GREAT") to Color(0xFF7CE8FF)
                    3 -> tr("beat_lab_judge_good", "GOOD") to Color(0xFF9BF6B0)
                    else -> tr("beat_lab_judge_miss", "MISS") to Color(0xFFFF6B81)
                }
                Text(
                    text = label,
                    color = color,
                    fontSize = 26.sp,
                    fontWeight = FontWeight.ExtraBold,
                    modifier = Modifier.align(Alignment.Center),
                )
            } else if (!runningUi) {
                Text(
                    text = tr("beat_lab_rhythm_hint", "点击下方开始，在光晕落到判定线时点击对应轨道"),
                    color = Color.White.copy(alpha = 0.72f),
                    fontSize = 13.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.align(Alignment.Center).padding(horizontal = 28.dp),
                )
            }
        }

        // Control buttons
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            MochiButton(
                onClick = {
                    runningUi = !runningUi
                    engine.running = runningUi
                    view.performAuraHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                },
                modifier = Modifier.weight(1f),
                style = MochiButtonStyle.Filled,
            ) {
                ui.feice.mochi.basic.Text(
                    if (runningUi) tr("beat_lab_pause", "暂停") else tr("beat_lab_start", "开始挑战"),
                )
            }
            MochiButton(
                onClick = {
                    engine.reset()
                    scoreUi = 0
                    comboUi = 0
                    accuracyUi = 100
                    judgeKindUi = 0
                    view.performAuraHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                },
                modifier = Modifier.weight(1f),
                style = MochiButtonStyle.Tonal,
            ) {
                ui.feice.mochi.basic.Text(tr("beat_lab_reset", "重置"))
            }
        }
    }
}

@Composable
private fun BeatStatItem(label: String, value: String, color: Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, fontSize = 11.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
        Text(value, fontSize = 18.sp, fontWeight = FontWeight.Bold, color = color)
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
private fun BpmRadarSection(
    model: AuraViewModel,
    waveform: OutputWaveform,
    accent: Color,
    secondaryAccent: Color,
) {
    val view = LocalView.current
    val tapTimes = remember { mutableStateListOf<Long>() }
    var measuredBpm by remember { mutableFloatStateOf(0f) }
    var stabilityPct by remember { mutableIntStateOf(0) }
    val rippleProgress = remember { Animatable(1f) }
    val scope = rememberCoroutineScope()
    val smoothedSpectrum = remember { FloatArray(OutputWaveform.SPECTRUM_BANDS) }
    val radarBars = remember(accent, secondaryAccent) {
        val barCount = 32
        val bandLast = (OutputWaveform.SPECTRUM_BANDS - 1).coerceAtLeast(1)
        Array(barCount) { i ->
            val angle = (i.toFloat() / barCount) * (2f * PI.toFloat()) - (PI.toFloat() / 2f)
            val mirror = if (i < barCount / 2) {
                i.toFloat() / (barCount / 2 - 1)
            } else {
                (barCount - 1 - i).toFloat() / (barCount / 2 - 1)
            }
            val bandPos = mirror * bandLast
            val i0 = bandPos.toInt().coerceIn(0, bandLast)
            val i1 = (i0 + 1).coerceIn(0, bandLast)
            RadarBarSpec(
                cosA = cos(angle),
                sinA = sin(angle),
                i0 = i0,
                i1 = i1,
                frac = bandPos - i0,
                color = lerp(accent, secondaryAccent, mirror),
            )
        }
    }
    var frameTick by remember { mutableIntStateOf(0) }
    var ringEnergy by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(waveform) {
        while (isActive) {
            withFrameNanos { now ->
                val snap = waveform.snapshot
                val fresh = model.playing && snap != null && (now - snap.updatedNanos) < 280_000_000L && snap.spectrum.size >= OutputWaveform.SPECTRUM_BANDS
                var sum = 0f
                for (i in smoothedSpectrum.indices) {
                    val target = if (fresh && snap != null) snap.spectrum[i] else 0.08f + 0.05f * sin(now / 700_000_000f + i * 0.7f).toFloat()
                    val rate = if (target > smoothedSpectrum[i]) 0.30f else 0.12f
                    smoothedSpectrum[i] += (target - smoothedSpectrum[i]) * rate
                    sum += smoothedSpectrum[i]
                }
                ringEnergy = sum / smoothedSpectrum.size
                frameTick++
            }
        }
    }

    val onTapBpm: () -> Unit = {
        val now = SystemClock.elapsedRealtime()
        if (tapTimes.isNotEmpty() && now - tapTimes.last() > 2500L) {
            tapTimes.clear()
        }
        tapTimes.add(now)
        while (tapTimes.size > 9) tapTimes.removeAt(0)
        if (tapTimes.size >= 2) {
            val intervals = FloatArray(tapTimes.size - 1) { (tapTimes[it + 1] - tapTimes[it]).toFloat() }
            val avg = intervals.average().toFloat().coerceAtLeast(150f)
            measuredBpm = (60_000f / avg).coerceIn(30f, 260f)
            val variance = intervals.map { (it - avg) * (it - avg) }.average()
            val stdDev = sqrt(variance).toFloat()
            stabilityPct = (100f - (stdDev / avg) * 180f).roundToInt().coerceIn(0, 100)
        }
        view.performAuraHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
        scope.launch {
            rippleProgress.snapTo(0f)
            rippleProgress.animateTo(1f, spring(dampingRatio = 0.7f, stiffness = Spring.StiffnessLow))
        }
    }

    val tempoLabel = when {
        measuredBpm <= 0f -> "—"
        measuredBpm < 66f -> "Largo"
        measuredBpm < 76f -> "Adagio"
        measuredBpm < 108f -> "Andante"
        measuredBpm < 120f -> "Moderato"
        measuredBpm < 156f -> "Allegro"
        measuredBpm < 176f -> "Vivace"
        else -> "Presto"
    }

    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 360-degree Polar Spectrum Radar & Tap Pad
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(310.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(MiuixTheme.colorScheme.surfaceContainer)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onTapBpm,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val _tick = frameTick
                val cx = size.width * 0.5f
                val cy = size.height * 0.5f
                val baseR = min(size.width, size.height) * 0.25f
                val maxBar = min(size.width, size.height) * 0.17f
                val rProg = rippleProgress.value

                if (rProg < 0.99f) {
                    drawCircle(
                        color = accent.copy(alpha = (1f - rProg) * 0.45f),
                        radius = baseR + rProg * maxBar * 1.45f,
                        center = Offset(cx, cy),
                        style = Stroke(width = 3.dp.toPx()),
                    )
                }

                // Soft glowing inner halo
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            accent.copy(alpha = 0.26f + ringEnergy * 0.30f),
                            secondaryAccent.copy(alpha = 0.09f),
                            Color.Transparent,
                        ),
                        center = Offset(cx, cy),
                        radius = baseR * (1.25f + ringEnergy * 0.45f),
                    ),
                    radius = baseR * (1.25f + ringEnergy * 0.45f),
                    center = Offset(cx, cy),
                )

                // 32 mirrored radial spectrum bars (precomputed trig & colors)
                val minLenPx = 6.dp.toPx()
                val strokeWidthPx = 4.5.dp.toPx()
                for (bar in radarBars) {
                    val level = (smoothedSpectrum[bar.i0] * (1f - bar.frac) + smoothedSpectrum[bar.i1] * bar.frac).coerceIn(0.05f, 1f)
                    val len = minLenPx + maxBar * level
                    val endR = baseR + len
                    drawLine(
                        color = bar.color,
                        start = Offset(cx + bar.cosA * baseR, cy + bar.sinA * baseR),
                        end = Offset(cx + bar.cosA * endR, cy + bar.sinA * endR),
                        strokeWidth = strokeWidthPx,
                        cap = StrokeCap.Round,
                    )
                }
            }

            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = if (measuredBpm > 0f) measuredBpm.roundToInt().toString() else tr("beat_lab_bpm_tap", "TAP"),
                    fontSize = 38.sp,
                    fontWeight = FontWeight.ExtraBold,
                    color = accent,
                )
                Text(
                    text = if (measuredBpm > 0f) "BPM · $tempoLabel" else tr("beat_lab_bpm_hint", "跟着鼓点轻敲雷达"),
                    fontSize = 12.sp,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
                if (tapTimes.size >= 3) {
                    Text(
                        text = tr("beat_lab_bpm_stability", "稳定度 %d%%").format(stabilityPct),
                        fontSize = 11.sp,
                        color = secondaryAccent,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
        }

        if (measuredBpm > 0f) {
            MochiButton(
                onClick = {
                    tapTimes.clear()
                    measuredBpm = 0f
                    stabilityPct = 0
                },
                modifier = Modifier.fillMaxWidth(),
                style = MochiButtonStyle.Tonal,
            ) {
                ui.feice.mochi.basic.Text(tr("beat_lab_reset", "重置"))
            }
        }

        // One-tap Mood Speeds
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(20.dp))
                .background(MiuixTheme.colorScheme.surfaceContainer)
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = tr("beat_lab_mood_speeds", "氛围变速"),
                style = MiuixTheme.textStyles.body1,
                fontWeight = FontWeight.SemiBold,
            )
            val moodSpeeds = listOf(
                0.85f to tr("beat_lab_speed_slowed", "Slowed"),
                0.92f to tr("beat_lab_speed_tipsy", "微醺"),
                DEFAULT_PLAYBACK_SPEED to tr("beat_lab_speed_normal", "原速"),
                1.12f to tr("beat_lab_speed_breezy", "轻快"),
                1.25f to tr("beat_lab_speed_nightcore", "Nightcore"),
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for ((speed, name) in moodSpeeds) {
                    val active = abs(model.playbackSpeed - speed) < 0.01f
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (active) accent.copy(alpha = 0.22f) else MiuixTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
                            .clickable {
                                view.performAuraHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                val isPreset = PLAYBACK_SPEED_PRESETS.any { abs(it - speed) < 0.001f }
                                model.changePlaybackSpeed(speed, custom = !isPreset)
                            }
                            .padding(vertical = 10.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                text = String.format(Locale.US, "%.2fx", speed).replace(".00x", "x"),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (active) accent else MiuixTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = name,
                                fontSize = 10.sp,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }
    }
}

private data class OracleDraw(
    val gradeIndex: Int,
    val luckySong: Song?,
    val prophecy: String,
    val preset: AmbientPreset,
    val seed: Int,
)

@Composable
private fun MusicOracleSection(
    model: AuraViewModel,
    accent: Color,
    secondaryAccent: Color,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val shakeOffset = remember { Animatable(0f) }
    val ambientState by model.app.ambientSoundscape.state.collectAsState()
    var appliedToast by remember { mutableStateOf(false) }

    val dailySeed = remember {
        val cal = Calendar.getInstance()
        cal.get(Calendar.YEAR) * 10000 + (cal.get(Calendar.MONTH) + 1) * 100 + cal.get(Calendar.DAY_OF_MONTH)
    }

    val curatedFortunes = listOf(
        tr("beat_lab_fortune_1", "今晚的耳机里，藏着刚好接住情绪的那一拍。"),
        tr("beat_lab_fortune_2", "把音量再调大两格，世界会稍微安静一点。"),
        tr("beat_lab_fortune_3", "适合重听一首很久没点开的老歌，你会听出新的前奏。"),
        tr("beat_lab_fortune_4", "慢半拍不是落后，只是在等副歌慢慢落下来。"),
        tr("beat_lab_fortune_5", "今天的幸运频率藏在温暖的低频与细微的黑胶底噪里。"),
        tr("beat_lab_fortune_6", "如果此刻不知去哪，就让下一首随机歌曲替你决定。"),
    )
    val grades = listOf(
        tr("beat_lab_grade_great", "大吉 · 绝响共鸣"),
        tr("beat_lab_grade_good", "中吉 · 律动顺遂"),
        tr("beat_lab_grade_gentle", "小吉 · 温柔回响"),
        tr("beat_lab_grade_secret", "奇遇 · 隐藏彩蛋"),
        tr("beat_lab_grade_calm", "雅韵 · 静水深流"),
    )

    fun buildDraw(seed: Int): OracleDraw {
        val rng = Random(seed)
        val pool = when {
            model.songs.isNotEmpty() -> model.songs
            model.downloadedSongs.isNotEmpty() -> model.downloadedSongs
            model.queue.isNotEmpty() -> model.queue
            else -> listOfNotNull(model.current)
        }
        val luckySong = if (pool.isNotEmpty()) pool[rng.nextInt(pool.size)] else null
        val lyricPool = model.lyrics.mapNotNull { line ->
            val t = line.text?.trim().orEmpty()
            t.takeIf { it.length in 6..36 && !it.contains("作词") && !it.contains("作曲") && !it.contains("编曲") }
        }
        val prophecy = if (lyricPool.isNotEmpty() && rng.nextFloat() < 0.55f) {
            "「${lyricPool[rng.nextInt(lyricPool.size)]}」"
        } else {
            curatedFortunes[rng.nextInt(curatedFortunes.size)]
        }
        val presets = AmbientPreset.entries
        return OracleDraw(
            gradeIndex = rng.nextInt(grades.size),
            luckySong = luckySong,
            prophecy = prophecy,
            preset = presets[rng.nextInt(presets.size)],
            seed = seed,
        )
    }

    var draw by remember(dailySeed) { mutableStateOf(buildDraw(dailySeed)) }

    val triggerDraw: () -> Unit = {
        appliedToast = false
        val nextSeed = (SystemClock.elapsedRealtime() xor (draw.seed.toLong() * 31L)).toInt()
        draw = buildDraw(nextSeed)
        view.performAuraHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        scope.launch {
            shakeOffset.snapTo(18f)
            shakeOffset.animateTo(0f, spring(dampingRatio = 0.25f, stiffness = Spring.StiffnessMedium))
        }
    }

    // Accelerometer shake-to-draw listener (gracefully omitted if unavailable)
    DisposableEffect(context) {
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val accel = sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        if (sm == null || accel == null) return@DisposableEffect onDispose {}
        var lastShakeMs = 0L
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val x = event.values[0]
                val y = event.values[1]
                val z = event.values[2]
                val mag = sqrt(x * x + y * y + z * z)
                if (mag > 15.8f) {
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastShakeMs > 1200L) {
                        lastShakeMs = now
                        triggerDraw()
                    }
                }
            }
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        sm.registerListener(listener, accel, SensorManager.SENSOR_DELAY_UI)
        onDispose { sm.unregisterListener(listener) }
    }

    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .graphicsLayer { translationX = shakeOffset.value }
                .clip(RoundedCornerShape(26.dp))
                .background(
                    Brush.linearGradient(
                        listOf(
                            accent.copy(alpha = 0.20f),
                            secondaryAccent.copy(alpha = 0.14f),
                            MiuixTheme.colorScheme.surfaceContainer,
                        ),
                    ),
                )
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(accent.copy(alpha = 0.22f))
                        .padding(horizontal = 12.dp, vertical = 5.dp),
                ) {
                    Text(
                        text = grades[draw.gradeIndex.coerceIn(0, grades.lastIndex)],
                        color = accent,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
                Text(
                    text = tr("beat_lab_oracle_hint", "摇晃手机或点击重抽"),
                    fontSize = 11.sp,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = tr("beat_lab_oracle_lyric_label", "今日乐语"),
                    fontSize = 11.sp,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
                Text(
                    text = draw.prophecy,
                    fontSize = 18.sp,
                    lineHeight = 26.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MiuixTheme.colorScheme.onSurface,
                )
            }

            val lucky = draw.luckySong
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(MiuixTheme.colorScheme.surface.copy(alpha = 0.55f))
                    .padding(10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Artwork(lucky?.artwork.orEmpty(), Modifier.size(48.dp), cornerRadius = 12.dp)
                Column(Modifier.weight(1f)) {
                    Text(
                        text = tr("beat_lab_oracle_lucky_track", "幸运曲目"),
                        fontSize = 11.sp,
                        color = accent,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = lucky?.title ?: tr("beat_lab_oracle_no_track", "导入歌曲即可抽取幸运曲目"),
                        style = MiuixTheme.textStyles.body1,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (lucky != null) {
                        Text(
                            text = lucky.artist,
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (lucky != null) {
                    MochiButton(
                        onClick = {
                            view.performAuraHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                            model.play(listOf(lucky), start = 0)
                        },
                        style = MochiButtonStyle.Filled,
                    ) {
                        ui.feice.mochi.basic.Text(tr("beat_lab_oracle_play_track", "播放"))
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(MiuixTheme.colorScheme.surface.copy(alpha = 0.55f))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        text = tr("beat_lab_oracle_ambient_label", "搭配伴听氛围"),
                        fontSize = 11.sp,
                        color = secondaryAccent,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = ambientPresetLabel(draw.preset.id),
                        style = MiuixTheme.textStyles.body1,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Spacer(Modifier.width(8.dp))
                val alreadyActive = ambientState.enabled && ambientState.activePresetId == draw.preset.id
                MochiButton(
                    onClick = {
                        view.performAuraHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                        model.app.ambientSoundscape.applyPreset(draw.preset)
                        model.app.ambientSoundscape.setEnabled(true)
                        appliedToast = true
                    },
                    style = if (alreadyActive) MochiButtonStyle.Filled else MochiButtonStyle.Tonal,
                ) {
                    ui.feice.mochi.basic.Text(
                        if (alreadyActive || appliedToast) tr("beat_lab_oracle_applied", "已开启")
                        else tr("beat_lab_oracle_apply_ambient", "一键开启"),
                    )
                }
            }
        }

        MochiButton(
            onClick = triggerDraw,
            modifier = Modifier.fillMaxWidth(),
            style = MochiButtonStyle.Filled,
        ) {
            ui.feice.mochi.basic.Text(tr("beat_lab_oracle_draw", "摇一摇 / 抽取新乐签"))
        }
    }
}

private class RadarBarSpec(
    val cosA: Float,
    val sinA: Float,
    val i0: Int,
    val i1: Int,
    val frac: Float,
    val color: Color,
)
